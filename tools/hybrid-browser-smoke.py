#!/usr/bin/env python3
"""Exercise hybrid APK browsing and byte-preserving export on a disposable Android emulator."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import runpy
import struct
import subprocess
import tempfile
import time
import zipfile


HERE = Path(__file__).resolve().parent
FIXTURES = HERE.parent / "app/src/test/resources/inspection"
legacy = runpy.run_path(str(HERE / "legacy-history-smoke.py"))
PACKAGE = legacy["PACKAGE"]
Smoke = legacy["Smoke"]
BUNDLE = "assets/public/minified.js"
SCRIPT = "assets/public/shared.js"
HERMES = "assets/renamed.data"
MAP = "assets/public/shared.js.map"
TYPESCRIPT = "export const restored: string = 'hello';\n"


def make_fixtures(sdk, local, hermes):
    build_tools = sdk / "build-tools/37.0.0"
    key = local / "fixture.p12"
    subprocess.run(
        ["keytool", "-genkeypair", "-alias", "fixture", "-dname", "CN=Local hybrid fixture",
         "-keyalg", "RSA", "-keysize", "2048", "-validity", "30", "-storetype", "PKCS12",
         "-keystore", str(key), "-storepass", "fixture-only", "-noprompt"],
        check=True, capture_output=True,
    )
    hbc = hermes.read_bytes() if hermes else struct.pack("<QI", 0x1F1903C103BC1FC6, 98)
    bundles = (
        {
            BUNDLE: b'const payload="' + ("é" * 200_000).encode("utf-8") + b'";',
            SCRIPT: b"function base(){let value=3;return value;}base();\n//# sourceMappingURL=shared.js.map\n",
            MAP: json.dumps({
                "version": 3, "sources": ["src/restored.ts", "src/missing.ts"], "names": [],
                "mappings": "", "sourcesContent": [TYPESCRIPT, None],
            }).encode(),
            "assets/capacitor.config.json": b'{"appName":"Hybrid fixture"}',
            "assets/public/index.html": b"<h1>Hybrid fixture</h1>",
            HERMES: hbc,
        },
        {
            SCRIPT: b"console.log('split here');\n",
            "assets/public/split-only.css": b"body { color: red; }\n",
        },
    )
    paths = []
    for name, source, entries in [
        ("capacitor-fixture.apk", "base", bundles[0]),
        ("feature.apk", "feature", bundles[1]),
    ]:
        unsigned = local / f"unsigned-{name}"
        with zipfile.ZipFile(FIXTURES / f"{source}.apk.fixture") as original:
            with zipfile.ZipFile(unsigned, "w", compression=zipfile.ZIP_DEFLATED) as output:
                for member in original.infolist():
                    if not member.filename.startswith("META-INF/"):
                        output.writestr(member, original.read(member))
                for path, data in entries.items():
                    output.writestr(path, data)
        aligned = local / f"aligned-{name}"
        subprocess.run([build_tools / "zipalign", "4", unsigned, aligned], check=True, capture_output=True)
        signed = local / name
        subprocess.run(
            [build_tools / "apksigner", "sign", "--ks", key, "--ks-pass", "pass:fixture-only",
             "--v4-signing-enabled", "false", "--out", signed, aligned],
            check=True, capture_output=True,
        )
        paths.append(signed)
    return paths, bundles


class HybridSmoke(Smoke):
    def sample_pss(self):
        output = self.adb("shell", "dumpsys", "meminfo", "--local", PACKAGE)
        match = re.search(r"TOTAL PSS:\s+([\d,]+)", output) or re.search(r"^\s+TOTAL\s+(\d+)", output, flags=re.M)
        if match:
            return f"{int(match.group(1).replace(',', '')):,} KiB"
        return "unavailable"

    def start(self):
        self.adb(
            "shell", "am", "start", "-W", "-a", "android.intent.action.MAIN",
            "-c", "android.intent.category.LAUNCHER", "-n", f"{PACKAGE}/.MainActivity",
        )

    def back(self):
        self.adb("shell", "input", "keyevent", "KEYCODE_BACK")

    def seek(self, label, *, click=False, contains=False, timeout=35):
        for _ in range(4):
            try:
                self.find(label, click=click, contains=contains, timeout=3)
                return
            except AssertionError:
                self.swipe(up=True)
        self.find(label, click=click, contains=contains, timeout=timeout)

    def swipe(self, *, up):
        root = self.ui()
        bounds = next(node.attrib["bounds"] for node in root.iter("node") if node.get("package") == PACKAGE)
        left, top, right, bottom = map(int, re.findall(r"\d+", bounds))
        height = bottom - top
        x = str((left + right) // 2)
        start, end = map(str, (top + 3 * height // 4, top + height // 3))
        self.adb("shell", "input", "swipe", x, start if up else end, x, end if up else start, "300")

    def long_press(self, label):
        root = self.ui()
        for node in root.iter("node"):
            if label not in node.get("text", ""):
                continue
            left, top, right, bottom = map(int, re.findall(r"\d+", node.attrib["bounds"]))
            x, y = str((left + right) // 2), str((top + bottom) // 2)
            self.adb("shell", "input", "swipe", x, y, x, y, "850")
            return
        raise AssertionError(f"No visible entry matching {label!r}")

    def downloads(self):
        for label in ("Show roots", "Show navigation drawer"):
            try:
                self.tap(label, app=False, timeout=5)
                break
            except AssertionError:
                pass
        self.tap("Downloads", app=False, timeout=10)

    def select_download(self, name):
        self.tap("Choose a file")
        try:
            self.tap(name, app=False, contains=True, timeout=5)
        except AssertionError:
            self.downloads()
            self.tap(name, app=False, contains=True)
        try:
            self.find("Open with", app=False, contains=True, timeout=6)
        except AssertionError:
            return "document picker"
        try:
            self.find("Open with Show Java", app=False, timeout=3)
        except AssertionError:
            self.tap("Show Java", app=False)
        self.tap("Just once", app=False)
        return "Android Open with"

    def save(self, filename, local):
        if filename == "hybrid-code.zip":
            destination = local
        else:
            destination = local / filename
        self.tap("Save", app=False)
        self.find("ZIP saved." if filename.endswith(".zip") else "File saved.")
        paths = self.adb("shell", "find", "/sdcard/Download", "-name", filename)
        if not paths.strip():
            paths = self.adb("shell", "find", "/sdcard/Documents", "-name", filename)
        path = next(iter(paths.strip().splitlines()), "")
        assert path.startswith("/sdcard/"), paths
        self.adb("pull", path, str(destination))
        self.adb("shell", "rm", path)
        return destination

    def list(self):
        self.seek("Browse hybrid code", click=True, contains=True)
        self.find("Scan complete", contains=True)

    def installed_set(self, paths):
        self.adb("install-multiple", "--user", "0", "-r", *map(str, paths))
        self.tap("Change")
        self.tap("Choose an installed app")
        self.tap("Inspection fixture", contains=True)
        self.list()
        self.find("2 of 2 parts", contains=True)
        rows = [node.get("text") for node in self.ui().iter("node") if node.get("text") == SCRIPT]
        assert len(rows) == 2, rows
        self.seek("assets/public/split-only.css")
        self.swipe(up=False)
        print("PASS installed split coverage, original part labels, and duplicate logical paths", flush=True)

    def preview_bundle(self):
        start = time.monotonic()
        self.seek(BUNDLE, click=True)
        self.find("Segment 1 of 7", contains=True)
        print(f"First preview observed in {time.monotonic() - start:.2f}s through UI automation; PSS {self.sample_pss()}", flush=True)
        self.tap("Next")
        self.find("Segment 2 of 7", contains=True)
        self.tap("Previous")
        self.find("Segment 1 of 7", contains=True)
        self.tap("Wrap lines")
        self.tap("Source actions")
        self.find("Copy segment")
        self.tap("Go to line…")
        self.find("Enter a line", contains=True)
        self.back()
        try:
            self.adb("shell", "wm", "size", "2440x1620")
            self.adb("shell", "wm", "density", "240")
            self.find(BUNDLE)
            self.find("Segment 1 of 7", contains=True)
        finally:
            self.adb("shell", "wm", "size", "reset")
            self.adb("shell", "wm", "density", "reset")
        self.find("Segment 1 of 7", contains=True)
        font = self.adb("shell", "settings", "get", "system", "font_scale").strip()
        self.adb("shell", "settings", "put", "system", "font_scale", "1.6")
        try:
            self.find("Next", enabled=True)
            self.find("Browse sources from map", enabled=True)
            self.find("Format JavaScript", enabled=True)
        finally:
            if font == "null":
                self.adb("shell", "settings", "delete", "system", "font_scale")
            else:
                self.adb("shell", "settings", "put", "system", "font_scale", font)
        self.find("Segment 1 of 7", contains=True)
        self.tap("Back")
        self.find("Scan complete", contains=True)
        print("PASS UTF-8 segmentation, reader actions, compact/expanded resizing, and enlarged-font controls", flush=True)

    def browse_map(self, local):
        self.seek(SCRIPT, click=True)
        self.tap("Format JavaScript")
        self.find("Formatted JavaScript preview")
        self.find("function base()", contains=True)
        self.tap("Format JavaScript")
        self.tap("Browse sources from map")
        self.find("Referenced source map", contains=True)
        self.find("No text in map")
        self.tap("src/restored.ts")
        self.find("Source from map")
        self.find("export const restored", contains=True)
        self.tap("Export source from map as ZIP")
        exported = self.save("hybrid-code.zip", local / "source.zip")
        with zipfile.ZipFile(exported) as archive:
            manifest = json.loads(archive.read("manifest.json"))
            item = manifest["artifacts"][0]
            assert item["kind"] == "map_source" and item["sourceName"] == "src/restored.ts", item
            assert archive.read(item["exportPath"]) == TYPESCRIPT.encode()
        self.back()
        self.back()
        self.back()
        print("PASS JavaScript formatting, source map provenance, missing text, and separate map-source export", flush=True)

    def export_files(self, local, bundles):
        self.seek(HERMES, click=True)
        self.find("Recognised by the file header, not the file name")
        self.tap("Export raw file")
        raw = self.save("renamed.data", local)
        assert hashlib.sha256(raw.read_bytes()).digest() == hashlib.sha256(bundles[0][HERMES]).digest()
        self.back()
        self.seek(HERMES)
        self.long_press(HERMES)
        self.find("1 selected · Export raw files")
        self.find("The ZIP contains the selected files", contains=True)
        self.tap("1 selected · Export raw files")
        exported = self.save("hybrid-code.zip", local / "packaged.zip")
        with zipfile.ZipFile(exported) as archive:
            manifest = json.loads(archive.read("manifest.json"))
            assert manifest["version"] == 1 and manifest["scanOutcome"] == "complete"
            assert len(manifest["parts"]) == 2
            item = manifest["artifacts"][0]
            assert item["originalPath"] == HERMES and item["partOrdinal"] == 0 and item["kind"] == "hermes", item
            assert archive.read(item["exportPath"]) == bundles[0][HERMES]
        self.tap("Clear selection")
        print("PASS Hermes header and byte-preserving raw and ZIP exports", flush=True)

    def restore_missing(self):
        self.back()
        self.list()
        self.adb("shell", "input", "keyevent", "KEYCODE_HOME")
        until = time.monotonic() + 15
        while time.monotonic() < until:
            activities = self.adb("shell", "dumpsys", "activity", "activities")
            foreground = next((
                row for row in activities.splitlines()
                if "topResumedActivity=" in row or "mResumedActivity:" in row
            ), "")
            if foreground and PACKAGE not in foreground:
                break
            time.sleep(0.2)
        else:
            raise AssertionError("Show Java did not enter the background")
        pid = self.adb("shell", "pidof", PACKAGE).strip()
        assert re.fullmatch(r"\d+", pid), pid
        self.adb("shell", "run-as", PACKAGE, "kill", "-9", pid)
        until = time.monotonic() + 15
        while time.monotonic() < until:
            result = subprocess.run(self.command + ["shell", "pidof", PACKAGE], check=False, capture_output=True)
            if not result.stdout.strip():
                break
            time.sleep(0.2)
        else:
            raise AssertionError("Android did not kill the background process")
        staging = "no_backup/staged-input"
        names = self.adb("shell", "run-as", PACKAGE, "ls", staging).splitlines()
        payloads = [name for name in names if re.fullmatch(r"[0-9a-f-]+\.apks?", name)]
        assert len(payloads) == 1, payloads
        self.adb("shell", "run-as", PACKAGE, "mv", f"{staging}/{payloads[0]}", "files/discarded-test-snapshot")
        self.start()
        self.find("Android closed Show Java in the background", contains=True)
        self.find("Export a ZIP to keep a copy of the files.")
        print("PASS typed route reopens its snapshot and reports missing staging after process death", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk", required=True, type=Path)
    parser.add_argument("--serial", required=True, help="Disposable emulator serial")
    parser.add_argument("--app", required=True, type=Path, help="Debug Show Java APK")
    parser.add_argument("--hermes", type=Path, help="Optional authentic Hermes HBC fixture")
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d+", args.serial):
        parser.error("--serial must identify a disposable emulator")
    device = HybridSmoke(str(args.sdk / "platform-tools/adb"), args.serial)
    with tempfile.TemporaryDirectory(prefix="show-java-hybrid-smoke-") as work:
        local = Path(work)
        paths, bundles = make_fixtures(args.sdk, local, args.hermes)
        print(f"APK bytes: Show Java {args.app.stat().st_size:,}; fixture parts {', '.join(str(path.stat().st_size) for path in paths)}", flush=True)
        device.adb("install", "--user", "0", "-r", str(args.app))
        device.start()
        remote = f"/sdcard/Download/{paths[0].name}"
        device.adb("push", str(paths[0]), remote)
        opened = device.select_download(paths[0].name)
        device.seek("Hint · Capacitor?", contains=True)
        start = time.monotonic()
        device.list()
        device.find("1 of 1 parts", contains=True)
        print(
            f"PASS {opened} and scan observed complete in {time.monotonic() - start:.2f}s through UI automation; "
            f"PSS {device.sample_pss()}",
            flush=True,
        )
        device.tap("Scan complete", contains=True)
        device.find("Capacitor", contains=True)
        device.tap("OK")
        device.preview_bundle()
        device.back()
        device.installed_set(paths)
        device.browse_map(local)
        device.export_files(local, bundles)
        device.restore_missing()


if __name__ == "__main__":
    main()
