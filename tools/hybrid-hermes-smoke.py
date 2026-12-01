#!/usr/bin/env python3
"""Verify isolated Hermes disassembly and exports on a disposable Android emulator."""

import argparse
import json
from pathlib import Path
import re
import runpy
import struct
import tempfile
import zipfile


HERE = Path(__file__).resolve().parent
BROWSER_SMOKE = runpy.run_path(str(HERE / "hybrid-browser-smoke.py"))
PACKAGE = BROWSER_SMOKE["PACKAGE"]
HybridSmoke = BROWSER_SMOKE["HybridSmoke"]
FIXTURES = HERE / "hermes-parity" / "fixtures"
MAGIC = 0x1F1903C103BC1FC6
RELEASE_FIXTURES = (
    (98, "assets/current.hbc", "react-native-0.84.hbc.fixture", "0x2cc"),
    (96, "assets/legacy.hbc", "react-native-0.75.5.hbc.fixture", "0x2e4"),
)
MALFORMED = "assets/malformed.hbc"
UNSUPPORTED = "assets/unsupported.hbc"
DELTA = "assets/delta.hbc"
OVERSIZE = "assets/exceeds-limit.hbc"
GENERATED_ZIP = "hermes-disassembly.zip"


def make_fixture(destination):
    with zipfile.ZipFile(destination, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for _, archive_path, fixture, _ in RELEASE_FIXTURES:
            archive.write(FIXTURES / fixture, archive_path)
        archive.writestr(MALFORMED, struct.pack("<QI", MAGIC, 98))
        archive.writestr(UNSUPPORTED, struct.pack("<QI", MAGIC, 99))
        archive.writestr(DELTA, struct.pack("<QI", MAGIC ^ 0xFFFFFFFFFFFFFFFF, 98))
        with archive.open(OVERSIZE, "w") as entry:
            entry.write(struct.pack("<QI", MAGIC, 98))
            block = bytes(1024 * 1024)
            for _ in range(64):
                entry.write(block)


def save_generated(device, output, version, archive_path):
    device.tap("Export disassembly as ZIP")
    device.tap("Save", app=False)
    device.find("ZIP saved.")
    remote = ""
    for directory in ("/sdcard/Download", "/sdcard/Documents"):
        paths = device.adb("shell", "find", directory, "-name", GENERATED_ZIP).splitlines()
        if paths:
            assert len(paths) == 1, paths
            remote = paths[0]
            break
    assert remote.startswith("/sdcard/"), remote
    device.adb("pull", remote, str(output))
    try:
        with zipfile.ZipFile(output) as archive:
            manifest = json.loads(archive.read("manifest.json"))
            artifact, = manifest["artifacts"]
            assert artifact["kind"] == "hermes_disassembly", artifact
            assert artifact["hermesVersion"] == version and artifact["functionId"] == 0, artifact
            assert artifact["bundle"]["originalPath"] == archive_path, artifact
            assert artifact["bundle"]["partOrdinal"] == 0, artifact
            assert artifact["exportPath"] == "disassembly/parts/1/functions/0.txt", artifact
            assert b"DeclareGlobalVar" in archive.read(artifact["exportPath"])
    finally:
        device.adb("shell", "rm", remote)


def open_artifact(device, archive_path):
    try:
        device.seek(archive_path, click=True, timeout=4)
    except AssertionError:
        device.seek("Show all 6", click=True, contains=True)
        device.seek(archive_path, click=True)
    device.find("Recognised by the file header, not the file name")


def verify_release(device, work, version, archive_path, fixture, function_offset):
    open_artifact(device, archive_path)
    device.find(f"Hermes bytecode v{version}")
    device.tap("Browse functions")
    device.find("Hermes functions")
    device.find(f"Function 0 · Offset {function_offset}", contains=True)
    device.tap("Function 0", contains=True)
    device.find("Disassembly")
    device.find("DeclareGlobalVar", contains=True)
    save_generated(device, work / f"disassembly-{version}.zip", version, archive_path)
    device.tap("Export raw file")
    exported = device.save(archive_path.split("/")[-1], work)
    assert exported.read_bytes() == (FIXTURES / fixture).read_bytes()
    device.back()
    device.find("Hermes functions")
    device.back()
    device.find(f"Hermes bytecode v{version}")
    device.back()
    device.find("Scan complete", contains=True)
    print(f"PASS API {device.api} Hermes v{version}, function metadata, disassembly, raw and generated ZIP exports", flush=True)


def verify_failure(device, path, message, in_worker):
    open_artifact(device, path)
    if in_worker:
        device.tap("Browse functions")
    device.find(message)
    device.find("Export raw file", enabled=True)
    if in_worker:
        device.back()
        device.find("Recognised by the file header, not the file name")
    else:
        assert all(
            node.get("text") != "Browse functions" for node in device.ui().iter("node")
        ), path
    device.back()
    device.find("Scan complete", contains=True)
    print(f"PASS API {device.api} preserved raw export for {path}: {message}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk", required=True, type=Path)
    parser.add_argument("--serial", required=True, help="Disposable emulator. Show Java app data is cleared.")
    parser.add_argument("--app", required=True, type=Path, help="Hermes-enabled Show Java APK")
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d+", args.serial):
        parser.error("--serial must identify a disposable emulator")
    device = HybridSmoke(str(args.sdk / "platform-tools/adb"), args.serial)
    with tempfile.TemporaryDirectory(prefix="show-java-hermes-smoke-") as scratch:
        work = Path(scratch)
        fixture = work / "hermes-disassembly-fixture.apk"
        make_fixture(fixture)
        device.adb("install", "--user", "0", "-r", str(args.app))
        device.adb("shell", "pm", "clear", PACKAGE)
        device.start()
        device.adb("push", str(fixture), f"/sdcard/Download/{fixture.name}")
        print(f"Staged worker fixture through {device.select_download(fixture.name)}", flush=True)
        device.list()
        for case in RELEASE_FIXTURES:
            verify_release(device, work, *case)
        verify_failure(device, MALFORMED, "This Hermes bundle is malformed.", in_worker=True)
        verify_failure(device, UNSUPPORTED, "Disassembly is unavailable for this Hermes bytecode version.", in_worker=False)
        verify_failure(device, DELTA, "This Hermes delta bytecode form is unsupported.", in_worker=False)
        verify_failure(device, OVERSIZE, "Hermes disassembly exceeded its reading or output limits.", in_worker=True)


if __name__ == "__main__":
    main()
