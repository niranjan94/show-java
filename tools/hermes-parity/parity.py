#!/usr/bin/env python3
"""Compare the pinned decoder's static output with Meta hbcdump for an owned fixture."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import zipfile


MAGIC = 0x1F1903C103BC1FC6
MAX_FIXTURE_BYTES = 16 * 1024 * 1024
OPCODE_TABLE_ID = 2**32 - 1
STRING_OPERAND = re.compile(r"^OPERAND_STRING_ID\((\w+),\s*(\d+)\)", re.MULTILINE)
FUNCTION = re.compile(r"([\da-f]+) <_(\d+)>:")
INSTRUCTION = re.compile(r"([\da-f]+):\s+((?:[\da-f]{2} )+)\s*(\w+)(?:\s+(.*))?")
STRING_ENTRY = re.compile(r"[si]\d+\[(?:ASCII|UTF-16), -?\d+\.\.-?\d+\](?: #[\dA-F]+)?: .*")
RAW_FUNCTION = re.compile(r"^(?:Function|NCFunction)<.*>(\d+)\(")
SWITCH_CASE = re.compile(r"^   (\d+) : (-?\d+)$")


def run_to_file(command, path):
    with path.open("wb") as output:
        subprocess.run(command, stdout=output, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                       env={**os.environ, "LC_ALL": "C"}, timeout=120, check=True)


def read_fixture(path, entry):
    if entry is None:
        with path.open("rb") as fixture:
            data = fixture.read(MAX_FIXTURE_BYTES + 1)
    else:
        with zipfile.ZipFile(path) as archive:
            matches = [member for member in archive.infolist() if member.filename == entry]
            if len(matches) != 1:
                raise ValueError(f"expected one APK entry at {entry}")
            with archive.open(matches[0]) as fixture:
                data = fixture.read(MAX_FIXTURE_BYTES + 1)
    if len(data) > MAX_FIXTURE_BYTES:
        raise ValueError("fixture exceeds the host test byte limit")
    if len(data) < 12:
        raise ValueError("fixture header is truncated")
    magic, version = struct.unpack_from("<QI", data)
    if magic != MAGIC:
        raise ValueError("fixture is missing the Hermes execution magic")
    return data, version


def parse_oracle_disassembly(path, string_operands):
    functions = {}
    start = None
    version = None
    for line in path.read_text(encoding="utf-8").splitlines():
        if match := re.search(r"file format HBC-(\d+)$", line):
            version = int(match[1])
        elif match := FUNCTION.fullmatch(line):
            start = int(match[1], 16)
            function_id = int(match[2])
            if function_id in functions:
                raise ValueError(f"duplicate oracle function {function_id}")
            functions[function_id] = []
        elif match := INSTRUCTION.fullmatch(line.rstrip()):
            if start is None:
                raise ValueError("oracle instruction precedes its function")
            relative_offset = int(match[1], 16) - start
            bytecode = bytes.fromhex(match[2])
            name = match[3]
            operands = []
            for index, token in enumerate(match[4].split(", ") if match[4] else []):
                if token.startswith("%r"):
                    operands.append(["register", int(token[2:])])
                elif token.startswith("$0x"):
                    kind = "string" if (name, index) in string_operands else "value"
                    operands.append([kind, int(token[3:], 16)])
                else:
                    operands.append(["jump", int(token, 16) - start])
            functions[function_id].append([relative_offset, len(bytecode), bytecode[0], name, operands])
        elif re.match(r"^\w+:", line) and line != "Disassembly of section .text:":
            raise ValueError(f"unrecognized oracle instruction {line[:160]}")
    opcode_instructions = functions.pop(OPCODE_TABLE_ID, None)
    if version is None or not functions or not opcode_instructions:
        raise ValueError("empty or unrecognized hbcdump objdump output")
    opcodes = [[opcode, length, name, [operand[0] for operand in operands]]
               for _, length, opcode, name, operands in opcode_instructions]
    return version, functions, opcodes


def oracle_string_lines(path):
    with path.open(encoding="utf-8") as oracle:
        for line in oracle:
            if line == "Global String Table:\n":
                break
        else:
            return []
        result = []
        for line in oracle:
            value = line.removesuffix("\n")
            if not value:
                break
            if not STRING_ENTRY.fullmatch(value):
                raise ValueError(f"unrecognized oracle string {value[:160]}")
            left, text = value.split(": ", 1)
            identity, encoding_range = left.split("[", 1)
            encoding, span = encoding_range.split("]", 1)[0].split(", ", 1)
            start, end = (int(bound) for bound in span.split(".."))
            result.append((int(identity[1:]), encoding == "UTF-16", end - start + 1, text))
        return result


def oracle_switch_tables(path):
    tables = {}
    function_id = None
    kind = None
    cases = None
    with path.open(encoding="utf-8", errors="replace") as oracle:
        for line in oracle:
            if match := RAW_FUNCTION.match(line):
                function_id = int(match[1])
                kind = None
            elif line.rstrip() == " Jump Tables:":
                kind = "number"
                cases = None
            elif line.rstrip() == " String switch Tables:":
                kind = "string"
                cases = None
            elif kind is not None and line.startswith("  offset "):
                if function_id is None:
                    raise ValueError("oracle switch table precedes its function")
                cases = []
                tables.setdefault(function_id, []).append([kind, int(line[9:]), cases])
            elif kind is not None:
                if match := SWITCH_CASE.fullmatch(line.rstrip()):
                    if cases is None:
                        raise ValueError("oracle switch case precedes its table")
                    cases.append([int(match[1]), int(match[2])])
                else:
                    kind = None
    return tables


def parse_probe(path):
    version = None
    opcodes = []
    strings = []
    identities = {}
    instructions = {}
    switches = {}
    function_id = None
    with path.open(encoding="utf-8") as output:
        for line in output:
            kind, *data = json.loads(line)
            if kind == "version" and version is None:
                version, = data
            elif kind == "opcode":
                opcodes.append(data)
            elif kind == "string":
                strings.append(data)
            elif kind == "function":
                function_id, *identity = data
                if function_id in identities:
                    raise ValueError(f"duplicate decoder function {function_id}")
                identities[function_id] = identity
                instructions[function_id] = []
            elif kind == "instruction" and function_id is not None:
                instructions[function_id].append(data)
            elif kind == "switch" and function_id is not None:
                switches.setdefault(function_id, []).append(data)
            else:
                raise ValueError(f"unexpected decoder record {kind}")
    if version is None or not identities:
        raise ValueError("decoder produced no functions")
    return version, opcodes, strings, identities, instructions, switches


def compare(logs, version, string_operands):
    oracle_version, oracle_instructions, oracle_opcodes = parse_oracle_disassembly(logs / "meta-objdump.txt", string_operands)
    metadata = json.loads((logs / "meta-functions.json").read_text(encoding="utf-8"))
    identities = {row["FunctionID"]: [row["Offset"], row["Size"], row["Name"]] for row in metadata}
    probe_version, probe_opcodes, probe_strings, probe_identities, probe_instructions, probe_switches = parse_probe(logs / "decoder.jsonl")
    if oracle_version != version or probe_version != version:
        raise ValueError(f"version mismatch: header {version}, oracle {oracle_version}, decoder {probe_version}")
    if identities.keys() != probe_identities.keys() or identities.keys() != oracle_instructions.keys():
        raise ValueError("function IDs differ between the outputs")
    for function_id, expected in identities.items():
        actual = probe_identities[function_id]
        if expected != actual:
            raise ValueError(f"function {function_id}: oracle identity {expected}, decoder identity {actual}")
        oracle_rows = oracle_instructions[function_id]
        probe_rows = probe_instructions[function_id]
        for oracle_row, probe_row in zip(oracle_rows, probe_rows):
            if oracle_row != probe_row:
                raise ValueError(f"function {function_id}: oracle instruction {oracle_row}, decoder instruction {probe_row}")
        if len(oracle_rows) != len(probe_rows):
            raise ValueError(f"function {function_id}: oracle has {len(oracle_rows)} instructions, decoder has {len(probe_rows)}")
        if sum(row[1] for row in oracle_rows) != expected[1]:
            raise ValueError(f"function {function_id}: oracle bytes disagree with function size")
    strings = oracle_string_lines(logs / "meta-raw.txt")
    for (expected_id, expected_utf16, expected_length, expected_text), (actual_id, utf16, text) in zip(strings, probe_strings):
        data = text.encode("utf-16-le" if utf16 else "utf-8")
        rendered = "".join(chr(byte) if not utf16 and 32 <= byte <= 126 else f"\\x{byte:02X}" for byte in data)
        if (actual_id, utf16, len(data), rendered) != (expected_id, expected_utf16, expected_length, expected_text):
            raise ValueError(f"string {expected_id}: oracle value {expected_text[:100]!r}, decoder value {rendered[:100]!r}")
    if len(strings) != len(probe_strings):
        raise ValueError(f"oracle has {len(strings)} strings, decoder has {len(probe_strings)}")
    oracle_switches = oracle_switch_tables(logs / "meta-raw.txt")
    for function_id in oracle_switches.keys() | probe_switches.keys():
        expected_tables = oracle_switches.get(function_id, [])
        actual_tables = sorted(probe_switches.get(function_id, []), key=lambda table: table[0])
        if expected_tables != actual_tables:
            raise ValueError(f"function {function_id}: switch case branches differ")
    switch_cases = sum(len(cases) for tables in oracle_switches.values() for _, _, cases in tables)
    rows = [row for function in oracle_instructions.values() for row in function]
    jumps = sum(operand[0] == "jump" for row in rows for operand in row[4])
    references = sum(operand[0] == "string" for row in rows for operand in row[4])
    if not jumps or not references:
        raise ValueError("fixture must exercise direct branches and string references")
    return (len(identities), len(rows), jumps, switch_cases, references, len(strings)), oracle_opcodes, probe_opcodes


def compare_opcodes(oracle_opcodes, probe_opcodes):
    for expected, actual in zip(oracle_opcodes, probe_opcodes):
        if expected != actual:
            raise ValueError(f"oracle opcode {expected}, decoder opcode {actual}")
    if len(oracle_opcodes) != len(probe_opcodes):
        raise ValueError(f"oracle has {len(oracle_opcodes)} opcodes, decoder has {len(probe_opcodes)}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("fixture", type=Path, help="Hermes bytecode or an owned fixture APK")
    parser.add_argument("--apk-entry", help="read this exact APK archive member")
    parser.add_argument("--hbcdump", required=True, type=Path)
    parser.add_argument("--bytecode-list", required=True, type=Path,
                        help="BytecodeList.def from the exact matching hbcdump revision")
    parser.add_argument("--decoder", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path, help="new scratch directory for comparison logs")
    arguments = parser.parse_args()
    try:
        data, version = read_fixture(arguments.fixture, arguments.apk_entry)
        string_operands = {(name, int(index) - 1) for name, index in STRING_OPERAND.findall(
            arguments.bytecode_list.read_text(encoding="utf-8"))}
        if not string_operands:
            raise ValueError("no string operands in the pinned BytecodeList.def")
        if version == 98:
            # The v98 definition documents Arg4 as a string table index but annotates only the Long opcode.
            string_operands.add(("DefineOwnById", 3))
        logs = arguments.output.resolve()
        logs.mkdir(parents=True)
        fixture = logs / "fixture.hbc"
        fixture.write_bytes(data)
        print(f"HBC {version}, {len(data)} bytes, SHA-256 {hashlib.sha256(data).hexdigest()}", flush=True)
        hbcdump = arguments.hbcdump.resolve()
        run_to_file([hbcdump, "--objdump-disassemble", "--list-opcodes", "-c", "disassemble;quit", fixture], logs / "meta-objdump.txt")
        run_to_file([hbcdump, "--raw-disassemble", "-c", "disassemble;quit", fixture], logs / "meta-raw.txt")
        run_to_file([hbcdump, "-c", "function-info;quit", fixture], logs / "meta-functions.json")
        run_to_file([arguments.decoder.resolve(), fixture], logs / "decoder.jsonl")
        stats, oracle_opcodes, probe_opcodes = compare(logs, version, string_operands)
        functions, instructions, jumps, switch_cases, references, strings = stats
        print(f"Fixture parity passed: {functions} functions, {instructions} instructions, "
              f"{jumps} direct jump targets, {switch_cases} switch case targets, "
              f"{references} string references, {strings} string values", flush=True)
        compare_opcodes(oracle_opcodes, probe_opcodes)
        print(f"Opcode table parity passed: {len(oracle_opcodes)} definitions")
    except (OSError, ValueError, subprocess.SubprocessError, zipfile.BadZipFile) as error:
        parser.exit(1, f"Parity failed: {error}\n")


if __name__ == "__main__":
    main()
