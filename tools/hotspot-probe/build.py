#!/usr/bin/env python3
import argparse
import json
from pathlib import Path
import shutil
import subprocess
import zipfile


HERE = Path(__file__).resolve().parent
ABI = "arm64-v8a"
LAUNCHER = "libhotspot_probe.so"


def run(*command):
    subprocess.run(command, check=True)


def build(args):
    output = args.output.resolve()
    runtime = args.runtime.resolve()
    native_libraries = runtime / "jniLibs" / ABI
    assets = runtime / "assets/hotspot"
    if not (native_libraries / "libjvm.so").is_file() or not (assets / "lib/modules").is_file():
        raise ValueError("The runtime must supply libjvm.so and lib/modules")
    if (native_libraries / LAUNCHER).exists() or (assets / "heap-probe.jar").exists():
        raise ValueError("The build supplies the native launcher and heap probe JAR")

    output.mkdir()
    work = output / "build"
    work.mkdir()
    launcher = work / LAUNCHER
    compiler = args.ndk / "toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang"
    run(compiler, "-O2", "-Wall", "-Wextra", "-Werror", "-Wl,--export-dynamic-symbol=dladdr",
        "-Wl,--export-dynamic-symbol=dl_iterate_phdr",
        "-Wl,-z,max-page-size=16384", HERE / "launcher.c", "-ldl", "-o", launcher)

    app_classes = work / "app-classes"
    heap_classes = work / "heap-classes"
    app_classes.mkdir()
    heap_classes.mkdir()
    app_jar = work / "app.jar"
    heap_jar = work / "heap-probe.jar"
    run("javac", "--release", "8", "-classpath", args.android_jar,
        "-d", app_classes, HERE / "ProbeActivity.java")
    run("javac", "--release", "17", "-d", heap_classes, HERE / "HeapProbe.java")
    run("jar", "--create", "--file", app_jar, "-C", app_classes, ".")
    run("jar", "--create", "--file", heap_jar, "-C", heap_classes, ".")
    run(args.build_tools / "d8", "--lib", args.android_jar, "--min-api", "29", "--output", work, app_jar)

    resource_apk = work / "resources.apk"
    run(args.build_tools / "aapt2", "link", "--proto-format", "-I", args.android_jar,
        "--manifest", HERE / "AndroidManifest.xml", "-o", resource_apk)
    base = work / "base.zip"
    with zipfile.ZipFile(resource_apk) as resources, zipfile.ZipFile(base, "w", zipfile.ZIP_DEFLATED) as module:
        module.writestr("manifest/AndroidManifest.xml", resources.read("AndroidManifest.xml"))
        if "resources.pb" in resources.namelist():
            module.writestr("resources.pb", resources.read("resources.pb"))
        module.write(work / "classes.dex", "dex/classes.dex")
        module.write(heap_jar, "assets/hotspot/heap-probe.jar")
        module.write(launcher, f"lib/{ABI}/{LAUNCHER}")
        for library in sorted(native_libraries.iterdir()):
            if not library.is_file() or library.is_symlink() or not library.match("lib*.so"):
                raise ValueError(f"Unsupported native library entry: {library}")
            module.write(library, f"lib/{ABI}/{library.name}")
        for asset in sorted(assets.rglob("*")):
            if asset.is_symlink() or asset.match("*.so"):
                raise ValueError(f"Runtime assets cannot contain native libraries or symlinks: {asset}")
            if asset.is_file():
                module.write(asset, f"assets/hotspot/{asset.relative_to(assets).as_posix()}")

    config = work / "bundle-config.json"
    config.write_text(json.dumps({"optimizations": {"uncompressNativeLibraries": {"enabled": False}}}))
    bundle = output / "hotspot-probe.aab"
    bundletool = ("java", "-jar", args.bundletool)
    run(*bundletool, "build-bundle", f"--modules={base}", f"--config={config}", f"--output={bundle}")
    run(*bundletool, "validate", f"--bundle={bundle}")

    keystore = work / "debug.p12"
    run("keytool", "-genkeypair", "-keystore", keystore, "-storetype", "PKCS12", "-storepass", "android",
        "-alias", "androiddebugkey", "-dname", "CN=HotSpot Probe", "-keyalg", "RSA", "-keysize", "2048",
        "-validity", "30")
    apks = output / "hotspot-probe.apks"
    run(*bundletool, "build-apks", f"--bundle={bundle}", f"--output={apks}", "--mode=universal",
        f"--ks={keystore}", "--ks-pass=pass:android", "--ks-key-alias=androiddebugkey", "--key-pass=pass:android")
    apk = output / "hotspot-probe.apk"
    with zipfile.ZipFile(apks) as collection, collection.open("universal.apk") as source, apk.open("wb") as target:
        shutil.copyfileobj(source, target)
    with zipfile.ZipFile(apk) as archive:
        if archive.getinfo(f"lib/{ABI}/{LAUNCHER}").compress_type != zipfile.ZIP_DEFLATED:
            raise ValueError("Bundle-derived APK will not extract the native launcher")
    run(args.build_tools / "apksigner", "verify", apk)
    print(apk)


def main():
    parser = argparse.ArgumentParser(description="Build the standalone Android HotSpot heap probe")
    parser.add_argument("runtime", type=Path)
    parser.add_argument("output", type=Path)
    for name in ("android-jar", "build-tools", "bundletool", "ndk"):
        parser.add_argument(f"--{name}", type=Path, required=True)
    build(parser.parse_args())


if __name__ == "__main__":
    main()
