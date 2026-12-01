#!/usr/bin/env python3
"""Compare the app's bounded decoder and rendered instructions with Meta hbcdump."""

import argparse
import base64
from collections import defaultdict, deque
import json
from pathlib import Path
import re
import subprocess

from parity import (
    RAW_FUNCTION, STRING_OPERAND, compare_opcodes, oracle_string_lines, oracle_switch_tables,
    parse_oracle_disassembly, read_fixture, run_to_file,
)


APP_INSTRUCTION = re.compile(r"(0x[\da-f]+)  (\w+)(?: (.*))?")
APP_STRING = re.compile(r'str#(\d+) ("(?:[^"\\]|\\.)*")(…)?')
ORACLE_HANDLER = re.compile(r"\d+: start = (\d+), end = (\d+), target = (\d+)")


def role(code):
    if code in "rR":
        return "register"
    if code in "jJ":
        return "jump"
    if code in "sSt":
        return "string"
    return "value"


def string_token(token, strings):
    match = APP_STRING.match(token)
    if not match:
        raise ValueError(f"invalid rendered string operand {token[:120]}")
    index, value, truncated = match.groups()
    index = int(index)
    utf16, length, oracle = strings[index]
    text = json.loads(value)
    data = text.encode("utf-16-le" if utf16 else "latin1", errors="surrogatepass")
    rendered = "".join(chr(byte) if not utf16 and 32 <= byte <= 126 else f"\\x{byte:02X}" for byte in data)
    if truncated:
        if not oracle.startswith(rendered) or len(data) >= length:
            raise ValueError(f"string {index} preview disagrees with oracle")
    elif len(data) != length or rendered != oracle:
        raise ValueError(f"string {index} value disagrees with oracle")
    return index, token[match.end():]


def app_operands(text, signature, strings):
    values = []
    for code in signature:
        kind = role(code)
        if kind == "string":
            value, text = string_token(text, strings)
        else:
            token, separator, remainder = text.partition(", ")
            text = separator + remainder
            if kind == "register":
                value = int(token.removeprefix("r"))
            elif kind == "jump":
                value = int(token.removeprefix("@"), 16)
            elif code in "fFgG":
                value = int(token.split("#", 1)[1])
            elif code == "m":
                value = int(token) % (1 << 64)
            elif code == "d":
                value = int(token.rsplit("(", 1)[1].removesuffix(")"), 16)
            else:
                value = int(token, 16)
        values.append([kind, value])
        text = text.removeprefix(", ")
    if text:
        raise ValueError(f"unexpected operands {text[:120]}")
    return values


def oracle_exceptions(path):
    handlers = defaultdict(list)
    with path.open(encoding="utf-8") as rows:
        for line in rows:
            if match := RAW_FUNCTION.match(line):
                function_id = int(match[1])
            elif match := ORACLE_HANDLER.fullmatch(line.rstrip()):
                handlers[function_id].append(tuple(map(int, match.groups())))
    return handlers


def compare(probe, oracle, version, string_operands):
    oracle_version, instructions, opcode_rows = parse_oracle_disassembly(oracle / "meta-objdump.txt", string_operands)
    if oracle_version != version:
        raise ValueError(f"expected HBC-{version} from hbcdump, got HBC-{oracle_version}")
    metadata = json.loads((oracle / "meta-functions.json").read_text(encoding="utf-8"))
    strings = {index: (utf16, length, text) for index, utf16, length, text in oracle_string_lines(oracle / "meta-raw.txt")}
    switches = oracle_switch_tables(oracle / "meta-raw.txt")
    exceptions = oracle_exceptions(oracle / "meta-raw.txt")
    signatures = []
    switch_count = 0
    with probe.open(encoding="utf-8") as rows:
        if next(rows).strip() != f"HBC-{version}":
            raise ValueError("production decoder version differs")
        actual_opcodes = []
        for _ in opcode_rows:
            index, length, name, signature = next(rows).removesuffix("\n").split("\t")
            actual_opcodes.append([int(index), int(length), name, list(map(role, signature))])
            signatures.append(signature)
        compare_opcodes(opcode_rows, actual_opcodes)
        for function in metadata:
            function_id = function["FunctionID"]
            fid, offset, length, encoded_name = next(rows).removesuffix("\n").split("\t")
            actual = [int(fid), int(offset), int(length), base64.b64decode(encoded_name).decode()]
            expected = [function_id, function["Offset"], function["Size"], function["Name"]]
            if actual != expected:
                raise ValueError(f"function identity differs: {actual} vs {expected}")
            if not next(rows).startswith(f"Function #{function_id} "):
                raise ValueError(f"missing rendered header for function {function_id}")
            switch_rows = defaultdict(deque)
            for kind, delta, cases in switches.get(function_id, []):
                switch_rows[kind, delta].append(cases)

            for position, width, opcode, name, operands in instructions[function_id]:
                line = next(rows).rstrip("\n")
                match = APP_INSTRUCTION.fullmatch(line)
                if not match or (int(match[1], 16), match[2], actual_opcodes[opcode][1]) != (position, name, width):
                    raise ValueError(f"function {function_id}, expected {name} at 0x{position:x}, got {line[:120]}")
                actual_operands = app_operands(match[3] or "", signatures[opcode], strings)
                if actual_operands != operands:
                    raise ValueError(f"function {function_id} at 0x{position:x}: {actual_operands} vs {operands}")
                if name not in {"UIntSwitchImm", "SwitchImm", "StringSwitchImm"}:
                    continue
                kind = "string" if name == "StringSwitchImm" else "number"
                delta = operands[2 if kind == "string" else 1][1]
                for ordinal, relative in switch_rows[kind, delta].popleft():
                    switch_count += 1
                    case, separator, branch = next(rows).rstrip("\n").removeprefix("    case ").rpartition(" -> @")
                    if not separator or int(branch, 16) != position + relative:
                        raise ValueError(f"function {function_id} at 0x{position:x}: switch branch differs")
                    if kind == "string":
                        _, remainder = string_token(case, strings)
                        if remainder:
                            raise ValueError(f"function {function_id} at 0x{position:x}: invalid case label")
                    elif int(case) != ordinal:
                        raise ValueError(f"function {function_id} at 0x{position:x}: switch case label differs")
            if any(switch_rows.values()):
                raise ValueError(f"unmatched switch tables in function {function_id}")
            for start, end, target in exceptions.get(function_id, []):
                if next(rows).strip() != f"catch {start:#x}..{end:#x} -> @{target:#x}":
                    raise ValueError(f"exception table differs for function {function_id}")
        if next(rows, None) is not None:
            raise ValueError("production decoder emitted unrecognized trailing results")
    instruction_count = sum(len(rows) for rows in instructions.values())
    print(f"HBC-{version} production parity passed for {len(metadata)} functions, "
          f"{instruction_count} instructions, {switch_count} switch targets and {len(opcode_rows)} opcode definitions")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("fixture", type=Path)
    parser.add_argument("--apk-entry", help="read this exact APK archive member")
    parser.add_argument("--hbcdump", required=True, type=Path)
    parser.add_argument("--bytecode-list", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path, help="new scratch directory for comparison logs")
    parser.add_argument("--probe", nargs=argparse.REMAINDER, required=True, help="command for the compiled Kotlin probe, last option")
    args = parser.parse_args()
    try:
        body, version = read_fixture(args.fixture, args.apk_entry)
        string_operands = {(name, int(index) - 1) for name, index in STRING_OPERAND.findall(
            args.bytecode_list.read_text(encoding="utf-8"))}
        if version == 98:
            string_operands.add(("DefineOwnById", 3))
        reports = args.output.resolve()
        reports.mkdir(parents=True)
        fixture = reports / "fixture.hbc"
        fixture.write_bytes(body)
        hbcdump = args.hbcdump.resolve()
        run_to_file([hbcdump, "--objdump-disassemble", "--list-opcodes", "-c", "disassemble;quit", fixture], reports / "meta-objdump.txt")
        run_to_file([hbcdump, "--raw-disassemble", "-c", "disassemble;quit", fixture], reports / "meta-raw.txt")
        run_to_file([hbcdump, "-c", "function-info;quit", fixture], reports / "meta-functions.json")
        probe = reports / "production.txt"
        run_to_file([*args.probe, fixture], probe)
        compare(probe, reports, version, string_operands)
    except (OSError, ValueError, KeyError, IndexError, StopIteration, subprocess.SubprocessError) as error:
        parser.exit(1, f"Production parity failed: {error}\n")


if __name__ == "__main__":
    main()
