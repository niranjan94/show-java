#!/usr/bin/env python3
import argparse
import csv
from pathlib import Path
import re
import subprocess
import time


def adb_output(adb, *args):
    try:
        result = subprocess.run([*adb, *args], capture_output=True, text=True,
                                errors="replace", timeout=15)
    except subprocess.TimeoutExpired:
        return False, "adb command timed out after 15 seconds\n"
    if result.returncode != 0:
        return False, result.stdout + result.stderr
    return True, result.stdout


def package_processes(adb, package):
    ok, output = adb_output(adb, "shell", "ps", "-A", "-o", "PID,ARGS")
    lines = output.splitlines()
    header = lines[0].split() if lines else []
    if ok and len(header) == 2 and header[0] == "PID" and header[1] in ("ARGS", "CMD", "COMMAND"):
        rows = [line.split()[:2] for line in lines[1:]]
    else:
        ok, output = adb_output(adb, "shell", "ps")
        lines = output.splitlines()
        header = lines[0].split() if lines else []
        if not ok or "PID" not in header or header[-1] not in ("NAME", "CMD", "COMMAND"):
            return None, output
        pid_index = header.index("PID")
        rows = [(fields[pid_index], fields[-1]) for line in lines[1:]
                if len(fields := line.split()) > pid_index + 1]

    processes = {}
    for row in rows:
        if len(row) == 2:
            pid, name = row
            if pid.isdecimal() and (name == package or name.startswith(package + ":")):
                processes[int(pid)] = name
    return processes, "".join(f"{pid} {name}\n" for pid, name in sorted(processes.items()))


def total_pss(output, pid, name):
    header = re.search(r"^\*\* MEMINFO in pid (\d+) \[([^]]+)\] \*\*\s*$", output, re.MULTILINE)
    if header and (header[1], header[2]) == (str(pid), name):
        total = re.search(r"^\s*TOTAL(?: PSS:)?\s+(\d+)\b", output, re.MULTILINE)
        if total:
            return int(total[1])
    return None


def write_metadata(adb, package, output):
    probes = (
        ("get-serialno",),
        ("shell", "date", "+%s"),
        ("shell", "getprop", "ro.product.model"),
        ("shell", "getprop", "ro.build.fingerprint"),
        ("shell", "getprop", "ro.build.version.sdk"),
        ("shell", "getprop", "ro.product.cpu.abilist"),
        ("shell", "getprop", "ro.config.low_ram"),
        ("shell", "getprop", "dalvik.vm.heapgrowthlimit"),
        ("shell", "getprop", "dalvik.vm.heapsize"),
        ("shell", "cat", "/proc/meminfo"),
        ("shell", "dumpsys", "package", package),
    )
    with (output / "device.txt").open("w", encoding="utf-8") as log:
        for probe in probes:
            started = time.time()
            ok, data = adb_output(adb, *probe)
            log.write(f"\n{started:.3f} {time.time():.3f} {' '.join(probe)} ok={ok}\n{data}")


def sample(adb, package, output, interval, limit, local):
    meminfo = ["shell", "dumpsys", "meminfo"]
    if local:
        meminfo.append("--local")
    with ((output / "samples.csv").open("w", newline="", encoding="utf-8") as summaries,
          (output / "processes.csv").open("w", newline="", encoding="utf-8") as processes,
          (output / "meminfo.log").open("w", encoding="utf-8") as raw):
        summary_rows = csv.writer(summaries)
        process_rows = csv.writer(processes)
        summary_rows.writerow(["sample", "start_epoch_s", "end_epoch_s", "process_count",
                               "app_pss_kib", "status"])
        process_rows.writerow(["sample", "epoch_s", "pid", "process", "pss_kib"])

        number = 0
        while limit is None or number < limit:
            number += 1
            tick = time.monotonic()
            started = time.time()
            roster, listing = package_processes(adb, package)
            raw.write(f"\nSample {number}, process roster at {started:.3f}\n{listing}")

            pss_values = []
            for pid, name in sorted((roster or {}).items()):
                measured = time.time()
                ok, details = adb_output(adb, *meminfo, str(pid))
                pss = total_pss(details, pid, name) if ok else None
                raw.write(f"\nPID {pid} {name} at {measured:.3f}, ok={ok}\n{details}")
                process_rows.writerow([number, f"{measured:.3f}", pid, name, pss])
                pss_values.append(pss)

            complete = roster is not None and None not in pss_values
            status = "ok" if complete else "incomplete"
            count = len(roster) if roster is not None else None
            summary_rows.writerow([number, f"{started:.3f}", f"{time.time():.3f}", count,
                                   sum(pss_values) if complete else None, status])
            for stream in summaries, processes, raw:
                stream.flush()
            if limit is None or number < limit:
                time.sleep(max(0, interval - (time.monotonic() - tick)))


def main():
    parser = argparse.ArgumentParser(description="Sample Show Java's process and app-wide PSS via read-only adb probes.")
    parser.add_argument("output", type=Path, help="new output directory")
    parser.add_argument("--package", default="com.njlabs.showjava", help="Android application ID")
    parser.add_argument("--serial", help="adb serial, if more than one device is connected")
    parser.add_argument("--interval", type=float, default=1, help="minimum seconds between sample starts")
    parser.add_argument("--samples", type=int, help="stop after this many samples")
    parser.add_argument("--local", action="store_true", help="collect PSS without calling into the sampled processes")
    args = parser.parse_args()
    if not (0 < args.interval < float("inf")) or (args.samples is not None and args.samples < 1):
        parser.error("interval and sample count must be positive")
    if not re.fullmatch(r"[a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z][a-zA-Z0-9_]*)*", args.package):
        parser.error("invalid Android application ID")
    if args.output.exists():
        parser.error("output must be a new directory")

    adb = ["adb", "-s", args.serial] if args.serial else ["adb"]
    try:
        ok, state = adb_output(adb, "get-state")
        if not ok or state.strip() != "device":
            parser.exit(1, f"adb device unavailable: {state.strip()}\n")
        args.output.mkdir()
        write_metadata(adb, args.package, args.output)
        print(f"Writing memory samples to {args.output}", flush=True)
        sample(adb, args.package, args.output, args.interval, args.samples, args.local)
    except KeyboardInterrupt:
        pass
    except FileNotFoundError as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
