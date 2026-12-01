#!/usr/bin/env python3

import argparse
import hashlib
import json
from pathlib import Path
import struct
import zipfile


def verify(fixture, apk):
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        hermes_version = None
        if "AndroidManifest.xml" not in names or "classes.dex" not in names:
            raise ValueError("Expected an Android APK with a manifest and DEX")
        if fixture == "cordova":
            paths = ["assets/www/cordova.js", "assets/www/index.html", "assets/www/fixture.js"]
            require_text(archive, paths[2], "Cordova fixture ready")
        elif fixture == "ionic-capacitor":
            assets = "assets/public/assets/"
            script = next(name for name in names if name.startswith(assets + "ionic-") and name.endswith(".js"))
            paths = ["assets/capacitor.config.json", "assets/public/index.html", script, script + ".map"]
            require_text(archive, paths[1], "<ion-content>")
            require_text(archive, script, "Ionic fixture ready")
        elif fixture == "nativescript":
            runtime = next(name for name in names if name.startswith("lib/") and name.endswith("/libNativeScript.so"))
            paths = [runtime, "assets/app/bundle.mjs"]
            require_text(archive, paths[1], "NativeScript fixture")
        else:
            paths = ["assets/index.android.bundle"]
            if fixture == "react-native-hermes":
                with archive.open(paths[0]) as content:
                    magic, hermes_version = struct.unpack("<QI", content.read(12))
                if magic != 0x1F1903C103BC1FC6:
                    raise ValueError("Expected the Hermes execution header")
            else:
                require_text(archive, paths[0], "React Native text fixture")
        artifacts = []
        for path in paths:
            with archive.open(path) as content:
                artifacts.append({"path": path, "bytes": archive.getinfo(path).file_size, "sha256": digest(content)})
        if hermes_version is not None:
            artifacts[0]["hermesVersion"] = hermes_version
    with apk.open("rb") as content:
        return {
            "fixture": fixture,
            "bytes": apk.stat().st_size,
            "sha256": digest(content),
            "artifacts": artifacts,
        }


def require_text(archive, path, text):
    with archive.open(path) as entry:
        payload = entry.read(4 * 1024 * 1024 + 1)
    if len(payload) > 4 * 1024 * 1024 or text not in payload.decode("utf-8"):
        raise ValueError(f"Expected fixture text in {path}")


def digest(stream):
    return hashlib.file_digest(stream, "sha256").hexdigest()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "fixture",
        choices=("cordova", "ionic-capacitor", "nativescript", "react-native-text", "react-native-hermes"),
    )
    parser.add_argument("apk", type=Path)
    args = parser.parse_args()
    print(json.dumps(verify(args.fixture, args.apk), indent=2))


if __name__ == "__main__":
    main()
