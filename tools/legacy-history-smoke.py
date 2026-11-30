#!/usr/bin/env python3
"""Exercise legacy history through DocumentsUI on a disposable API 29 emulator."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET


PACKAGE = "com.njlabs.showjava"
STAMP = "2019-01-02T03:04:05.000+0000"


def make_result(root, name, label, files, *, java=False, resources=False, **overrides):
    directory = root / name
    for relative, content in files.items():
        file = directory / relative
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_bytes(content)
    directory.mkdir(parents=True, exist_ok=True)
    info = {
        "package_label": label,
        "package_name": name,
        "has_java_sources": java,
        "has_xml_sources": resources,
        "created_at": STAMP,
        "updated_at": STAMP,
        "source_size": sum(map(len, files.values())),
    }
    (directory / "info.json").write_text(json.dumps(info | overrides), encoding="utf-8")


def fixtures(root):
    slug = "fixture-libraryjar"
    jar = f"{slug}-{hashlib.sha1(slug.encode()).hexdigest()[:8]}"
    java = {
        "src/java/Example.java": (b"// First page marker\n" + (b"// " + b"x" * 78 + b"\n") * 100
                                  + b"// Second page marker\nclass Example {}\n"),
    }
    resources = {
        "AndroidManifest.xml": b'<manifest package="fixture.resources" />\n',
        "src/res/xml/settings.xml": b'<settings enabled="true" />\n',
        "src/assets/data.bin": bytes(range(256)) * 2,
    }
    make_result(root, jar, "Java JAR fixture", java, java=True)
    make_result(root, "fixture.resources", "Resources fixture", resources, resources=True)
    make_result(root, "fixture.mixed", "Mixed fixture", java | resources, java=True, resources=True)
    make_result(root, "fixture.asset", "", {"src/assets/readme.txt": b"First-party asset\n"}, resources=True)
    make_result(root, "fixture.mismatch", "Mismatched fixture", java, java=True, package_name="../escape")
    make_result(root, "fixture.empty", "Empty fixture", {}, java=True)
    make_result(root, "fixture.flags", "Invalid flags fixture", java, has_java_sources="true")
    make_result(root, "fixture.malformed", "Malformed fixture", java, java=True)
    with (root / "fixture.malformed/info.json").open("a", encoding="utf-8") as metadata:
        metadata.write("/*")
    make_result(root, ".cache", "Cache fixture", java, java=True)


def snapshot(directory):
    return {file.relative_to(directory): file.read_bytes() for file in directory.rglob("*") if file.is_file()}


class Smoke:
    def __init__(self, adb, serial):
        self.command = [adb, "-s", serial]
        self.api = int(self.adb("shell", "getprop", "ro.build.version.sdk"))

    def adb(self, *args):
        return subprocess.run(self.command + list(args), check=True, capture_output=True, text=True, timeout=30).stdout

    def ui(self):
        dump = "/data/local/tmp/show-java-legacy-history-ui.xml"
        self.adb("shell", "uiautomator", "dump", dump)
        return ET.fromstring(self.adb("exec-out", "cat", dump))

    def find(self, label, *, click=False, enabled=False, app=True, contains=False, resource_id=None):
        deadline = time.monotonic() + 35
        query = label.casefold()
        last_xml = ""
        while time.monotonic() < deadline:
            try:
                root = self.ui()
            except (subprocess.SubprocessError, ET.ParseError):
                continue
            last_xml = ET.tostring(root, encoding="unicode")
            parents = {child: node for node in root.iter() for child in node}
            for node in root.iter("node"):
                if (node.get("package") == PACKAGE) != app:
                    continue
                if resource_id is not None and node.get("resource-id") != resource_id:
                    continue
                labels = (node.get("text", ""), node.get("content-desc", ""))
                if not any(query in value.casefold() if contains else query == value.casefold() for value in labels):
                    continue
                if click or enabled:
                    target = node
                    if app:
                        while target.get("clickable") != "true" and target in parents:
                            target = parents[target]
                        if target.get("clickable") != "true":
                            continue
                    if target.get("enabled") != "true":
                        continue
                    if click:
                        left, top, right, bottom = map(int, re.findall(r"\d+", target.attrib["bounds"]))
                        self.adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))
                return
        raise AssertionError(f"Could not find {label!r}\n{last_xml}")

    def tap(self, label, **options):
        self.find(label, click=True, **options)

    def launch(self):
        self.adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
        self.tap("Legacy history")

    def choose(self, folder, *segments):
        self.tap("Choose history folder")
        self.tap("Show roots", app=False)
        self.tap("Downloads", app=False, resource_id="android:id/title")
        for segment in (folder, *segments):
            self.tap(segment, app=False)
        self.tap("Allow access to", app=False, contains=True)
        self.tap("Allow", app=False)

    def assert_results(self):
        self.find("Choose history folder", enabled=True)
        self.find("Mixed fixture", contains=True)
        labels = ET.tostring(self.ui(), encoding="unicode")
        for valid in ("Java JAR fixture", "Resources fixture", "Mixed fixture", "fixture.asset"):
            assert valid in labels, labels
        for invalid in ("Mismatched fixture", "Malformed fixture", "Empty fixture", "Invalid flags fixture", "Cache fixture"):
            assert invalid not in labels, labels

    def assert_read_grant(self, folder):
        grants = self.adb("shell", "dumpsys", "activity", "permissions")
        selected = [
            entry for entry in re.split(r"(?=UriPermission\{)", grants)
            if f"targetPkg={PACKAGE}" in entry and folder in entry and re.search(r"persisted=0x[1-9]", entry)
        ]
        assert len(selected) == 1 and "%2Fshow-java%2Fsources " in selected[0], grants
        assert "persisted=0x1 " in selected[0], grants

    def browse(self):
        self.tap("Java JAR fixture", contains=True)
        for label in ("src", "java", "Example.java"):
            self.tap(label)
        self.find("// First page marker")
        self.tap("Next page")
        self.find("// Second page marker")
        self.tap("Previous page")
        self.find("// First page marker")
        for _ in range(4):
            self.tap("Back")
        self.tap("Resources fixture", contains=True)
        self.tap("AndroidManifest.xml")
        self.find('<manifest package="fixture.resources" />')
        self.tap("Back")
        for label in ("src", "res", "xml", "settings.xml"):
            self.tap(label)
        self.find('<settings enabled="true" />')
        for _ in range(4):
            self.tap("Back")
        for label in ("src", "assets", "data.bin"):
            self.tap(label)
        self.find("Binary preview of the first 256 bytes")
        self.find("00 01 02 03 04 05 06 07 08 09 0a 0b 0c 0d 0e 0f")
        for _ in range(4):
            self.tap("Back")
        self.tap("Mixed fixture", contains=True)
        self.find("AndroidManifest.xml")
        for label in ("src", "java", "Example.java"):
            self.tap(label)
        self.find("// First page marker")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", required=True, help="Serial of a disposable emulator with the debug app installed")
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d+", args.serial):
        parser.error("--serial must identify an Android emulator")

    smoke = Smoke(args.adb, args.serial)
    if smoke.api != 29:
        parser.error("This smoke test uses the API 29 DocumentsUI layout")
    with tempfile.TemporaryDirectory(prefix="show-java-history-") as temporary:
        local = Path(temporary)
        sources = local / "show-java/sources"
        fixtures(sources)
        before = snapshot(sources)
        remote = f"/sdcard/Download/{local.name}"
        smoke.adb("shell", "mkdir", remote)
        smoke.adb("push", str(local / "show-java"), remote)
        smoke.launch()
        smoke.choose(local.name, "show-java")
        smoke.assert_results()
        print(f"PASS API {smoke.api} parent folder import and metadata validation", flush=True)
        smoke.choose(local.name)
        smoke.find("Choose the show-java/sources folder or its show-java parent.")
        smoke.assert_results()
        smoke.choose(local.name, "show-java", "sources")
        smoke.assert_results()
        smoke.adb("shell", "am", "force-stop", PACKAGE)
        smoke.launch()
        smoke.assert_results()
        smoke.assert_read_grant(local.name)
        print(f"PASS API {smoke.api} sources folder import and process restart", flush=True)
        smoke.browse()
        smoke.adb("pull", f"{remote}/show-java/sources", str(local / "on-device"))
        assert snapshot(local / "on-device") == before, "Legacy history bytes changed"
    print("PASS legacy parent and sources picks, invalid selection, process restart, Java and resource previews, and original bytes")


if __name__ == "__main__":
    main()
