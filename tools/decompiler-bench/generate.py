#!/usr/bin/env python3
import argparse
import os
from pathlib import Path
import random
import re
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo


HERE = Path(__file__).resolve().parent
FIXTURES = HERE / "fixtures"
PROFILES = {"small": 8, "large": 800}
METHOD_COUNTS = (4, 24, 96, 224)


def run(*command, cwd=None):
    subprocess.run(command, cwd=cwd, check=True)


def versioned_paths(root, pattern):
    if not root.is_dir():
        return []
    versions = []
    for path in root.iterdir():
        match = re.fullmatch(pattern, path.name)
        if match:
            versions.append((tuple(map(int, match[1].split("."))), path))
    return [path for _, path in sorted(versions, reverse=True)]


def sdk_tools(args):
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    build_tools = args.build_tools
    android_jar = args.android_jar
    if sdk:
        sdk = Path(sdk).expanduser()
        if build_tools is None:
            builds = versioned_paths(sdk / "build-tools", r"(\d+(?:\.\d+)*)")
            build_tools = next((path for path in builds if (path / "d8").is_file()), None)
        if android_jar is None:
            platforms = versioned_paths(sdk / "platforms", r"android-(\d+(?:\.\d+)*)")
            jars = (path / "android.jar" for path in platforms)
            android_jar = next((jar for jar in jars if jar.is_file()), None)

    path = str(build_tools) if build_tools is not None else None
    return shutil.which("d8", path=path), shutil.which("aapt2", path=path), android_jar


def write_unit(destination, template, index):
    class_name = f"Unit{index:04}"
    methods = []
    for method in range(METHOD_COUNTS[index % len(METHOD_COUNTS)]):
        previous = f"method{method - 1:03}"
        bodies = (
            f"value + {index + method}",
            f"Offset.shift(value) - {method}",
            f"{previous}(value) ^ {index + method}",
            f"value < 0 ? {previous}(0) : {previous}(value) + {method}",
        )
        methods.append(
            f"    public static int method{method:03}(int value) {{\n"
            f"        return {bodies[method % len(bodies)]};\n"
            "    }"
        )

    source = template.replace("@CLASS@", class_name).replace("@INDEX@", str(index))
    source = source.replace("@METHODS@", "\n\n".join(methods))
    (destination / f"{class_name}.java").write_text(source, encoding="utf-8")


def build_jar(output, staging, profile, unit_count):
    sources = staging / "sources"
    classes = staging / "classes"
    sources.mkdir()
    classes.mkdir()
    shutil.copyfile(FIXTURES / "Fixture.java", sources / "Fixture.java")
    template = (FIXTURES / "Unit.java.in").read_text(encoding="utf-8")
    for index in range(unit_count):
        write_unit(sources, template, index)

    run("javac", "--release", "8", "-encoding", "UTF-8", "-d", classes,
        *sorted(sources.glob("*.java")))
    entries = sorted(path.relative_to(classes).as_posix() for path in classes.rglob("*.class"))
    class_list = staging / "classes.list"
    class_list.write_text("\n".join(entries) + "\n", encoding="utf-8")
    jar = output / f"{profile}.jar"
    run("jar", "--create", "--file", jar, "--no-manifest", "--date=2000-01-01T00:00:00Z",
        f"@{class_list}", cwd=classes)
    print(f"{jar} ({len(entries)} class files)", flush=True)
    return jar


def build_apk(output, staging, profile, dex_files, aapt2, android_jar):
    manifest = staging / "AndroidManifest.xml"
    source = (FIXTURES / "AndroidManifest.xml.in").read_text(encoding="utf-8")
    manifest.write_text(source.replace("@PROFILE@", profile), encoding="utf-8")
    resources = staging / "resources.zip"
    run(aapt2, "compile", "--dir", FIXTURES / "res", "-o", resources)
    apk = output / f"{profile}.apk"
    run(aapt2, "link", "-I", android_jar, "--manifest", manifest, "-o", apk, resources)
    with ZipFile(apk, "a") as archive:
        for dex in dex_files:
            entry = ZipInfo(dex.name, (2000, 1, 1, 0, 0, 0))
            archive.writestr(entry, dex.read_bytes(), compress_type=ZIP_DEFLATED)
    print(f"{apk} ({len(dex_files)} DEX files)", flush=True)


def add_apk_asset(output, size_mib):
    apk = output / f"small-asset-{size_mib}.apk"
    shutil.copyfile(output / "small.apk", apk)
    entry = ZipInfo("assets/elevation-grid.bin", (2000, 1, 1, 0, 0, 0))
    entry.compress_type = ZIP_DEFLATED
    rng = random.Random(0)
    blank_tiles = bytes(7 * 4096)
    with ZipFile(apk, "a") as archive:
        with archive.open(entry, "w") as asset:
            for _ in range(size_mib * 32):
                asset.write(blank_tiles)
                asset.write(rng.randbytes(4096))
    print(f"{apk} ({entry.file_size} asset bytes, {entry.compress_size} compressed)", flush=True)


def main():
    parser = argparse.ArgumentParser(description="Build synthetic JAR, DEX, and APK inputs for Show Java.")
    parser.add_argument("output", type=Path, help="new output directory outside the repository")
    parser.add_argument("--jar-only", action="store_true", help="skip Android outputs")
    parser.add_argument("--build-tools", type=Path, help="Android SDK build-tools version directory")
    parser.add_argument("--android-jar", type=Path, help="Android SDK platform android.jar")
    parser.add_argument("--apk-asset-mib", type=int, help="add a companion small APK with a compressible asset of this size")
    args = parser.parse_args()
    output = args.output.expanduser().resolve()
    if output.is_relative_to(HERE.parents[1]):
        parser.error("output must be outside the repository")
    if output.exists():
        parser.error("output must be a new directory")
    if args.build_tools and not args.build_tools.is_dir():
        parser.error("--build-tools must name a directory")
    if args.android_jar and not args.android_jar.is_file():
        parser.error("--android-jar must name a file")

    d8, aapt2, android_jar = (None, None, None) if args.jar_only else sdk_tools(args)
    if args.apk_asset_mib is not None:
        if not 0 < args.apk_asset_mib < 2048:
            parser.error("--apk-asset-mib must be between 1 and 2047")
        if not (d8 and aapt2 and android_jar):
            parser.error("--apk-asset-mib requires D8, AAPT2, and android.jar")
    if not args.jar_only and not d8:
        print("D8 unavailable; generating JARs only.", file=sys.stderr)
    elif d8 and not (aapt2 and android_jar):
        print("AAPT2 or android.jar unavailable; skipping APKs.", file=sys.stderr)

    output.mkdir()
    for profile, unit_count in PROFILES.items():
        with TemporaryDirectory(dir=output) as temporary:
            staging = Path(temporary)
            jar = build_jar(output, staging, profile, unit_count)
            if not d8:
                continue

            dex_dir = output / f"{profile}-dex"
            dex_dir.mkdir()
            library = ["--lib", android_jar] if android_jar else []
            run(d8, "--min-api", "21", *library, "--output", dex_dir, jar)
            dex_files = sorted(dex_dir.glob("classes*.dex"))
            if not dex_files or (len(dex_files) == 1) != (profile == "small"):
                raise RuntimeError(f"unexpected number of DEX files for {profile}: {len(dex_files)}")
            print(f"{dex_dir} ({len(dex_files)} DEX files)", flush=True)
            if aapt2 and android_jar:
                build_apk(output, staging, profile, dex_files, aapt2, android_jar)
                if profile == "small" and args.apk_asset_mib is not None:
                    add_apk_asset(output, args.apk_asset_mib)


if __name__ == "__main__":
    main()
