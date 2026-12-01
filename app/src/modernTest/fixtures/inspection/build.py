#!/usr/bin/env python3
import argparse
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import zipfile


HERE = Path(__file__).resolve().parent
OUTPUT = HERE.parents[1] / "resources" / "inspection"


def run(*command):
    subprocess.run(command, check=True)


def build(sdk, build_tools, platform, output):
    tools = sdk / "build-tools" / build_tools
    android_jar = sdk / "platforms" / platform / "android.jar"
    output.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(prefix="inspection-fixture-") as scratch:
        work = Path(scratch)
        classes = work / "classes"
        dex = work / "dex"
        classes.mkdir()
        dex.mkdir()
        run("javac", "--release", "8", "-cp", android_jar, "-d", classes, HERE / "Launcher.java")
        run(tools / "d8", "--min-api", "29", "--lib", android_jar, "--output", dex,
            *classes.rglob("*.class"))
        compiled = work / "compiled.zip"
        qualified = work / "qualified.zip"
        run(tools / "aapt2", "compile", "--dir", HERE / "res", "-o", compiled)
        run(tools / "aapt2", "compile", "--dir", HERE / "qualified" / "res", "-o", qualified)

        keys = []
        for alias in ("fixture", "alternate"):
            key = work / f"{alias}.p12"
            run("keytool", "-genkeypair", "-alias", alias, "-dname", f"CN={alias}", "-keyalg", "RSA",
                "-keysize", "2048", "-validity", "10000", "-storetype", "PKCS12", "-keystore", key,
                "-storepass", "fixture-only", "-noprompt")
            keys.append(key)

        def link(name, manifest, *resources):
            apk = work / f"{name}.apk"
            run(tools / "aapt2", "link", "-I", android_jar, "--manifest", HERE / manifest, "-o", apk,
                *resources)
            if manifest == "base.xml":
                with zipfile.ZipFile(apk, "a", compression=zipfile.ZIP_DEFLATED) as archive:
                    archive.write(dex / "classes.dex", "classes.dex")
            return apk

        def sign(apk, destination, key):
            run(tools / "apksigner", "sign", "--ks", key, "--ks-pass", "pass:fixture-only",
                "--v3-signing-enabled", "true", "--v4-signing-enabled", "false",
                "--out", output / destination, apk)

        sign(link("base", "base.xml", compiled), "base.apk.fixture", keys[0])
        sign(link("base-qualified", "base.xml", compiled, qualified), "base-qualified.apk.fixture", keys[0])
        feature = link("feature", "feature.xml")
        sign(feature, "feature.apk.fixture", keys[0])
        sign(feature, "feature-mismatch.apk.fixture", keys[1])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Rebuild signed Android inspection test fixtures.")
    parser.add_argument("sdk", type=Path)
    parser.add_argument("--build-tools", default="37.0.0")
    parser.add_argument("--platform", default="android-37.1")
    parser.add_argument("--output", type=Path, default=OUTPUT)
    args = parser.parse_args()
    build(args.sdk, args.build_tools, args.platform, args.output)
