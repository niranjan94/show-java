#!/usr/bin/env python3
import argparse
import hashlib
from pathlib import Path
import shutil
import subprocess
import tarfile
from tempfile import TemporaryDirectory
from urllib.parse import urlsplit
from urllib.request import urlopen


POJAV = (
    "https://github.com/PojavLauncherTeam/android-openjdk-build-multiarch/releases/"
    "download/jre17-ec28559/jre17-arm64-20210825-release.tar.xz",
    "c64583ac2e0ec8857e43456fa9adcf482c6a8e454a7133173bf15692d2478b8d",
)
TERMUX_BASE = "https://packages.termux.dev/apt/termux-main/pool/main/"
TERMUX_PACKAGES = (
    ("o/openjdk-17/openjdk-17_17.0.21.1_aarch64.deb",
     "2a5d2dd9da2bca153877b664a100495262562c4a7bb6c850b00c1d6412b4c6b8"),
    ("liba/libandroid-shmem/libandroid-shmem_0.7_aarch64.deb",
     "0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6"),
    ("liba/libandroid-spawn/libandroid-spawn_0.3_aarch64.deb",
     "7988fa788ef48ab5da9660443905a2e4099ac36221739d72f5c39acc644b4d1c"),
    ("libc/libc++/libc++_30_aarch64.deb",
     "53d0b84a7ba7459024257cb94d5b136fe13ef858567f65a8064b35950799f2ca"),
    ("z/zlib/zlib_1.4_aarch64.deb",
     "e3027565ae50bcd8ba5113c988b589754ae192c9cc3e6afbe3e4ed7c06b2598e"),
    ("c/ca-certificates-java/ca-certificates-java_1:2026.11.05-1_all.deb",
     "fec53dea27c7f765487e3c3b63faa7d6134d5b91cec609c02e9a86908d5b954c"),
)
TERMUX_SPAWN_SOURCE = (
    "https://raw.githubusercontent.com/termux/termux-packages/"
    "18e1ade601f424b7b2690607c50f5ca1fc6de0de/packages/libandroid-spawn/"
)
TERMUX_SPAWN_FILES = (
    ("posix_spawn.cpp", "5267405b1b14fcbe885bd815d9bd5dde94144dc90b319d6f4be17e47f43bcad3"),
    ("posix_spawn.h", "5cc27528237cf17727709eaab624f20878b71013b2eb265e3a6e6dae1e4294a0"),
    ("LICENSE", "511ce23b36ca7dd3858570d8ee3054ceed18e12d284f96661d030a82590a5954"),
)
JDK_LIBRARIES = (
    "server/libjvm.so",
    "libjava.so",
    "libjimage.so",
    "libzip.so",
    "libnio.so",
    "libnet.so",
    "libverify.so",
    "libmanagement.so",
    "libmanagement_ext.so",
)
# JADX uses java.desktop only for its GUI, graph rendering, and resource image decoding.
WORKER_MODULES = "java.sql,jdk.unsupported"


def checked_archive(url, expected_hash, archives, scratch):
    name = Path(urlsplit(url).path).name
    archive = (archives or scratch) / name
    if archives is None:
        with urlopen(url, timeout=90) as response, archive.open("wb") as output:
            shutil.copyfileobj(response, output)
    with archive.open("rb") as source:
        actual_hash = hashlib.file_digest(source, "sha256").hexdigest()
    if actual_hash != expected_hash:
        raise ValueError(f"SHA-256 mismatch for {name}: {actual_hash}")
    return archive


def stage_jdk(jdk, native, data):
    for name in JDK_LIBRARIES:
        library = jdk / "lib" / name
        shutil.copyfile(library, native / library.name)
    for name in ("modules", "tzdb.dat"):
        shutil.copyfile(jdk / "lib" / name, data / "lib" / name)
    shutil.copyfile(jdk / "release", data / "release")
    for name in ("conf", "legal"):
        shutil.copytree(jdk / name, data / name)
    shutil.copytree(jdk / "lib/security", data / "lib/security",
                    ignore=shutil.ignore_patterns("cacerts"))


def link_worker_modules(jdk, data, scratch):
    image = scratch / "worker-image"
    subprocess.run([
        "jlink", "-J-Xmx384m", "-J-XX:ActiveProcessorCount=2", "-J-XX:+UseSerialGC",
        "--module-path", jdk / "jmods", "--add-modules", WORKER_MODULES,
        "--strip-java-debug-attributes", "--strip-native-commands",
        "--no-header-files", "--no-man-pages", "--output", image,
    ], check=True)
    shutil.copyfile(image / "lib/modules", data / "lib/modules")
    shutil.copyfile(image / "release", data / "release")


def rebuild_spawn(ndk, archives, scratch, native, data):
    source = scratch / "libandroid-spawn"
    source.mkdir()
    cached = archives / "libandroid-spawn" if archives else None
    for name, expected_hash in TERMUX_SPAWN_FILES:
        downloaded = checked_archive(TERMUX_SPAWN_SOURCE + name, expected_hash, cached, scratch)
        shutil.copyfile(downloaded, source / name)

    compiler = ndk / "toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang++"
    subprocess.run([
        compiler, "-O2", "-fPIC", "-shared", "-Wl,-z,max-page-size=16384",
        "-Wl,-soname,libandroid-spawn.so", "-o", native / "libandroid-spawn.so", source / "posix_spawn.cpp",
    ], check=True)
    license_dir = data / "legal/libandroid-spawn"
    license_dir.mkdir()
    shutil.copyfile(source / "LICENSE", license_dir / "LICENSE")


def prepare(provider, archives, scratch, output, headless, spawn_ndk):
    native = output / "jniLibs/arm64-v8a"
    data = output / "assets/hotspot"
    native.mkdir(parents=True)
    (data / "lib").mkdir(parents=True)
    if provider == "pojav":
        url, sha256 = POJAV
        archive = checked_archive(url, sha256, archives, scratch)
        jdk = scratch / "pojav"
        with tarfile.open(archive, "r:xz") as source:
            source.extractall(jdk, filter="data")
        stage_jdk(jdk, native, data)
        shutil.copyfile(jdk / "lib/security/cacerts", data / "lib/security/cacerts")
        return

    extracted = scratch / "termux"
    for path, sha256 in TERMUX_PACKAGES:
        archive = checked_archive(TERMUX_BASE + path, sha256, archives, scratch)
        subprocess.run(["dpkg-deb", "-x", archive, extracted], check=True)
    prefix = extracted / "data/data/com.termux/files/usr"
    jdk = prefix / "lib/jvm/java-17-openjdk"
    stage_jdk(jdk, native, data)
    if headless:
        link_worker_modules(jdk, data, scratch)
    for name in ("libandroid-shmem.so", "libc++_shared.so"):
        shutil.copyfile(prefix / "lib" / name, native / name)
    if spawn_ndk:
        rebuild_spawn(spawn_ndk, archives, scratch, native, data)
    else:
        shutil.copyfile(prefix / "lib/libandroid-spawn.so", native / "libandroid-spawn.so")
    shutil.copyfile(prefix / "lib/libz.so.1.4", native / "libhotspot_z.so")
    shutil.copyfile(prefix / "etc/tls/certs/java/cacerts", data / "lib/security/cacerts")


def main():
    parser = argparse.ArgumentParser(description="Stage the pinned Android ARM64 HotSpot probe runtime.")
    parser.add_argument("output", type=Path, help="new staging directory outside the repository")
    parser.add_argument("--provider", choices=("pojav", "termux"), default="termux")
    parser.add_argument("--archives", type=Path, help="use locally downloaded archives with their upstream filenames")
    parser.add_argument("--headless", action="store_true", help="link only the Java modules required by the worker")
    parser.add_argument("--spawn-ndk", type=Path, help="rebuild libandroid-spawn with 16 KiB ELF alignment using this NDK")
    args = parser.parse_args()
    if args.headless and args.provider != "termux":
        parser.error("the headless image requires Termux JMODs")
    if args.spawn_ndk and args.provider != "termux":
        parser.error("the libandroid-spawn source rebuild requires the Termux runtime")
    if args.output.exists():
        parser.error("output already exists")
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(prefix="hotspot-runtime-", dir=args.output.parent) as temporary:
        scratch = Path(temporary)
        output = scratch / "prepared"
        prepare(args.provider, args.archives, scratch, output, args.headless, args.spawn_ndk)
        output.rename(args.output)


if __name__ == "__main__":
    main()
