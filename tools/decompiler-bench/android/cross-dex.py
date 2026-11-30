#!/usr/bin/env python3
import argparse
from pathlib import Path
import re
import shutil
import struct
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

PACKAGE = "org/showjava/bench"
TARGETS = ("Unit0007", "Unit0799")
SOURCE = """package org.showjava.bench;

public final class CrossDex {
    public static int evaluate(int seed) {
        return Unit0007.method223(seed) + Unit0799.method223(seed);
    }
}
"""


def dex_types(data):
    def u32(offset):
        return struct.unpack_from("<I", data, offset)[0]

    def descriptor(index):
        string = u32(u32(68) + 4 * index)
        position = u32(u32(60) + 4 * string)
        while data[position] & 128:
            position += 1
        position += 1
        return data[position:data.index(0, position)]

    references = {descriptor(index) for index in range(u32(64))}
    definitions = {descriptor(u32(u32(100) + 32 * index)) for index in range(u32(96))}
    return definitions, references


def main():
    parser = argparse.ArgumentParser(description="Add a cross-DEX caller to an existing large synthetic APK.")
    parser.add_argument("apk", type=Path)
    parser.add_argument("jar", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--d8", default="d8")
    args = parser.parse_args()

    descriptors = {f"L{PACKAGE}/{target};".encode() for target in TARGETS}
    owners = {}
    with ZipFile(args.apk) as original:
        shards = [name for name in original.namelist() if re.fullmatch(r"classes\d*\.dex", name)]
        for name in shards:
            definitions, _ = dex_types(original.read(name))
            for target in descriptors & definitions:
                if target in owners:
                    parser.error(f"{target!r} appears in more than one original shard")
                owners[target] = name
        if set(owners) != descriptors or len(set(owners.values())) != len(descriptors):
            parser.error(f"target classes must be in separate original shards, found {owners!r}")
        shard_number = max(int(name.removeprefix("classes").removesuffix(".dex") or 1) for name in shards) + 1

    with TemporaryDirectory() as temporary:
        work = Path(temporary)
        source = work / "CrossDex.java"
        source.write_text(SOURCE)
        subprocess.run(["javac", "--release", "8", "-classpath", args.jar, "-d", work, source], check=True)
        subprocess.run([args.d8, "--min-api", "21", "--classpath", args.jar, "--output", work,
                        work / PACKAGE / "CrossDex.class"], check=True)
        caller = (work / "classes.dex").read_bytes()
    definitions, references = dex_types(caller)
    if definitions != {f"L{PACKAGE}/CrossDex;".encode()} or descriptors - references:
        raise RuntimeError("The compiled caller must reference both original shards")

    with args.apk.open("rb") as original, args.output.open("xb") as result:
        shutil.copyfileobj(original, result)
    shard = f"classes{shard_number}.dex"
    with ZipFile(args.output, "a") as result:
        result.writestr(ZipInfo(shard, (2000, 1, 1, 0, 0, 0)), caller, compress_type=ZIP_DEFLATED)
    for target, original_shard in sorted(owners.items()):
        print(f"{shard} references {target.decode()} from {original_shard}")


if __name__ == "__main__":
    main()
