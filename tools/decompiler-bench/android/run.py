#!/usr/bin/env python3
import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tarfile
import time

HERE = Path(__file__).resolve().parent
PACKAGE = "com.njlabs.showjava"
JOBS = "no_backup/decompile-jobs"
WORKER = PACKAGE + ":decompile"
ACTIVE = {"QUEUED", "RUNNING", "CANCELLING"}
MARK = re.compile(r"^\s*(\d+\.\d+)\s+(\d+)\s+\d+\s+I\s+(?:MemoryProbe:\s*|System\.out:\s+MemoryProbe )(\w+)(.*)$",
                  re.MULTILINE)
METHOD = re.compile(rb"\bpublic static int (method\d{3})\s*\(\s*int\s+\w+\s*\)")
ERROR = re.compile(rb"Method not decompiled|JADX (?:ERROR|WARN)|Couldn't be decompiled|couldn't be decompiled|Bytecode dump:")
WORKER_CRASH = re.compile(r"FATAL EXCEPTION:[^\n]*\n[^\n]*Process: " + re.escape(WORKER)
                          + r", PID: \d+\n[^\n]*")


class Device:
    def __init__(self, serial):
        socket = os.environ.get("ADB_SERVER_SOCKET", "")
        if not re.fullmatch(r"tcp:1\d{4}", socket) or not re.fullmatch(r"emulator-\d+", serial):
            raise ValueError("Set ADB_SERVER_SOCKET to a private five-digit port and select an emulator")
        roster = subprocess.check_output(["adb", "devices"], text=True).splitlines()[1:]
        if [line.split() for line in roster if line.strip()] != [[serial, "device"]]:
            raise RuntimeError(f"Expected only {serial} on {socket}: {roster}")
        self.adb = ["adb", "-s", serial]

    def run(self, *args, check=True, timeout=30, stdout=subprocess.PIPE):
        return subprocess.run([*self.adb, *args], check=check, timeout=timeout,
                              stdout=stdout, stderr=subprocess.PIPE).stdout

    def state(self):
        data = self.run("exec-out", "run-as", PACKAGE, "cat", f"{JOBS}/state.json", check=False)
        return json.loads(data) if data.startswith(b"{") else {}

    def launch(self, *extras, restart=False):
        options = ("-S",) if restart else ()
        output = self.run("shell", "am", "start", "-W", *options, "-n",
                          f"{PACKAGE}/.jobs.MemoryProbeActivity", *extras)
        if b"Status: ok" not in output:
            raise RuntimeError(output.decode(errors="replace"))
        return output

    def stage(self, path):
        self.run("shell", "run-as", PACKAGE, "mkdir", "-p", "files")
        remote = f"/data/local/tmp/memory-probe-{path.name}"
        self.run("push", str(path), remote, timeout=90)
        try:
            self.run("shell", "run-as", PACKAGE, "cp", remote, f"files/{path.name}")
        finally:
            self.run("shell", "rm", remote)


def write_json(path, value):
    path.write_text(json.dumps(value, indent=2) + "\n")


def published_result(snapshot):
    if "results" in snapshot:
        return next(iter(snapshot["results"]), None)
    return snapshot.get("result")


def hash_file(path):
    digest = hashlib.sha256()
    with path.open("rb") as data:
        for block in iter(lambda: data.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def mark_rows(log):
    return [{"stage": stage, "timestamp": float(timestamp), "pid": int(pid), **{
        name: int(value) for name, value in re.findall(r"(used|max)=(\d+)", fields)
    }} for timestamp, pid, stage, fields in MARK.findall(log)]


def read_csv(path):
    with path.open(newline="") as data:
        return list(csv.DictReader(data))


def summarize_memory(folder, marks):
    starts = [row for row in marks if row["stage"] not in ("RECOVERED", "STAGE_START", "STAGED")]
    stage_times = [(row["timestamp"], row["stage"]) for row in starts
                   if row["stage"] != "MANAGED_SAMPLE" and not row["stage"].endswith("_GC")]

    def stage_at(timestamp):
        return next((stage for start, stage in reversed(stage_times) if start <= timestamp), "staging")

    processes = read_csv(folder / "memory/processes.csv")
    samples = read_csv(folder / "memory/samples.csv")
    managed = [(row["used"], row["timestamp"]) for row in starts if "used" in row]
    result = {}
    for name, series, pss, clock in (
        ("app", samples, "app_pss_kib", "end_epoch_s"),
        ("worker", [row for row in processes if row["process"] == WORKER], "pss_kib", "epoch_s"),
        ("main", [row for row in processes if row["process"] == PACKAGE], "pss_kib", "epoch_s"),
    ):
        values = [(int(row[pss]), float(row[clock])) for row in series if row[pss]]
        peak, measured = max(values, default=(0, 0))
        result[f"{name}_peak_pss_kib"] = peak
        result[f"{name}_peak_after"] = stage_at(measured)
        stage_peaks = {}
        for kib, epoch in values:
            stage = stage_at(epoch)
            stage_peaks[stage] = max(kib, stage_peaks.get(stage, 0))
        result[f"{name}_stage_peaks_kib"] = stage_peaks
    result["sample_count"] = len(samples)
    result["incomplete_pss_samples"] = sum(row["status"] != "ok" for row in samples)
    if managed:
        maximum, epoch = max(managed)
        result["worker_peak_managed_bytes"] = maximum
        result["worker_peak_managed_after"] = stage_at(epoch)
        by_stage = {}
        for used, epoch in managed:
            stage = stage_at(epoch)
            by_stage[stage] = max(used, by_stage.get(stage, 0))
        result["worker_stage_managed_bytes"] = by_stage
    result["worker_pids"] = sorted({int(row["pid"]) for row in processes if row["process"] == WORKER}
                                   | {row["pid"] for row in starts})
    return result


def sources(device, folder, job, expected_units):
    archive = folder / "sources.tar"
    with archive.open("wb") as output:
        device.run("exec-out", "run-as", PACKAGE, "tar", "-cf", "-", "-C", f"{JOBS}/{job}/sources", ".",
                   stdout=output, timeout=90)
    methods = units = offsets = total = 0
    checks = {}
    missing = []
    errors = []
    hashes = {}
    unit_indices = set()
    with tarfile.open(archive) as files:
        for entry in sorted(files.getmembers(), key=lambda item: item.name):
            if not entry.isfile():
                continue
            name = entry.name.removeprefix("./")
            base = Path(name).name
            source = files.extractfile(entry).read()
            hashes[name] = hashlib.sha256(source).hexdigest()
            total += len(source)
            if ERROR.search(source):
                errors.append(name)
            if match := re.fullmatch(r"Unit(\d{4})\.java", base):
                index = int(match[1])
                unit_indices.add(index)
                seen = set(METHOD.findall(source))
                if expected_units is not None:
                    expected = {f"method{i:03}".encode() for i in range((4, 24, 96, 224)[index % 4])}
                    if seen != expected:
                        missing.append(name)
                units += 1
                offsets += bool(re.search(rb"\bclass Offset\b", source))
                methods += len(seen)
            if base == "Fixture.java":
                checks["fixture_evaluate_and_parser"] = all(fragment in source for fragment in (
                    b"evaluate(", b"Parser", b"Unit0000.method003(", b"Unit0001.method023(",
                    b"Unit0002.method095(", b"NumberFormatException"))
            if base == "CrossDex.java":
                checks["cross_dex_calls"] = all(fragment in source for fragment in (
                    b"Unit0007.method223(", b"Unit0799.method223("))
            if base == "SymbolUse.java":
                checks["resource_symbol"] = b"R.xml.fixture" in source
    if expected_units is not None:
        checks.setdefault("fixture_evaluate_and_parser", False)
        checks["unit_count"] = units == expected_units and unit_indices == set(range(expected_units))
        checks["nested_offset_count"] = offsets == expected_units
        checks["method_names_per_unit"] = not missing
    (folder / "sources.sha256").write_text("".join(f"{digest}  {name}\n" for name, digest in hashes.items()))
    return dict(output_count=len(hashes), output_bytes=total, unit_count=units, nested_offsets=offsets,
                unit_method_count=methods, coverage_checks=checks, method_mismatch_files=missing,
                decompile_warning_files=errors)


def run(device, folder, engine, fixture, retained, background, preserve, timeout):
    folder.mkdir()
    device.run("shell", "am", "force-stop", PACKAGE)
    if device.run("shell", "pidof", WORKER, check=False).strip():
        raise RuntimeError("Prior worker still running")
    if not preserve:
        device.run("shell", "run-as", PACKAGE, "rm", "-rf", JOBS, "no_backup/memory-probe-staged")
    previous = device.state()
    (folder / "exit-before.txt").write_bytes(device.run("shell", "dumpsys", "activity", "exit-info",
                                                         PACKAGE, check=False))
    device.run("logcat", "-c")
    result = "TIMEOUT"
    snapshot = previous
    started = time.monotonic()
    backgrounded = None
    recovered = None
    logpath = folder / "logcat.txt"
    with logpath.open("wb") as logs, (folder / "sampler.log").open("wb") as sampler_log:
        logcat = subprocess.Popen([*device.adb, "logcat", "-b", "main", "-b", "system", "-b", "crash",
                                   "-b", "events", "-v", "epoch", "-s", "MemoryProbe", "System.out",
                                   "DecompileService", "DecompileJobStore", "AndroidRuntime", "ActivityManager",
                                   "am_proc_died", "am_proc_start", "am_kill", "lmkd", "wjava:decompile"],
                                  stdout=logs, stderr=subprocess.STDOUT)
        sampler = subprocess.Popen([sys.executable, str(HERE.parent / "sample-memory.py"),
                                    str(folder / "memory"), "--serial", device.adb[-1], "--interval", "0.5",
                                    "--local"],
                                   stdout=sampler_log, stderr=subprocess.STDOUT)
        try:
            for _ in range(100):
                if (folder / "memory/samples.csv").exists():
                    break
                if sampler.poll() is not None:
                    raise RuntimeError("Memory sampler stopped before the run")
                time.sleep(0.2)
            else:
                raise TimeoutError("Memory sampler did not start")
            time.sleep(1)
            (folder / "launch.txt").write_bytes(device.launch("--es", "fixture", fixture, "--es", "engine",
                                                               engine, "--ez", "retained", str(retained).lower()))
            deadline = time.monotonic() + timeout
            while time.monotonic() < deadline:
                log = logpath.read_text(errors="replace")
                if background and backgrounded is None and "MemoryProbe ENGINE_START" in log:
                    device.run("shell", "input", "keyevent", "KEYCODE_HOME")
                    backgrounded = time.time()
                try:
                    observed = device.state()
                except subprocess.TimeoutExpired:
                    continue
                if observed:
                    snapshot = observed
                job = snapshot.get("job", {})
                if job.get("id") and job["id"] != previous.get("job", {}).get("id"):
                    if job["phase"] not in ACTIVE:
                        result = job["phase"]
                        break
                    crash = WORKER_CRASH.search(log)
                    if crash and not device.run("shell", "pidof", WORKER, check=False).strip():
                        result = "WORKER_OOM" if "OutOfMemoryError" in crash[0] else "WORKER_CRASH"
                        (folder / "recovery-launch.txt").write_bytes(device.launch(restart=True))
                        recovery_deadline = time.monotonic() + 15
                        while time.monotonic() < recovery_deadline:
                            recovered = device.state()
                            if recovered.get("job", {}).get("phase") == "INTERRUPTED":
                                break
                            time.sleep(0.2)
                        if recovered and recovered.get("job", {}).get("phase") == "INTERRUPTED":
                            entries = device.run("shell", "run-as", PACKAGE, "ls", "-1", JOBS).decode().splitlines()
                            previous_result = published_result(previous)
                            write_json(folder / "recovery.json", dict(
                                state=recovered, previous_result=previous_result,
                                last_result_preserved=previous_result == published_result(recovered),
                                failed_directory_removed=job["id"] not in entries))
                        break
                time.sleep(0.8)
            elapsed = time.monotonic() - started
            time.sleep(2)
        finally:
            for process in (sampler, logcat):
                process.terminate()
                process.wait(timeout=15)
    (folder / "exit-after.txt").write_bytes(device.run("shell", "dumpsys", "activity", "exit-info",
                                                        PACKAGE, check=False))
    write_json(folder / "state.json", snapshot)
    marks = mark_rows(logpath.read_text(errors="replace"))
    summary = dict(engine=engine, fixture=fixture, retained=retained, background_epoch=backgrounded,
                   result=result, elapsed_s=round(elapsed, 3),
                   marks=[row for row in marks if row["stage"] != "MANAGED_SAMPLE"],
                   **summarize_memory(folder, marks))
    if result == "SUCCEEDED":
        job = snapshot["job"]["id"]
        published = published_result(snapshot)
        if published is None or published["id"] != job:
            raise RuntimeError("A successful run did not publish its own output")
        units = 800 if fixture.startswith("large") else 8 if fixture.startswith("small") else None
        summary.update(sources(device, folder, job, units))
        if summary["output_count"] != published["fileCount"]:
            raise RuntimeError("Published source count differs from saved state")
        if fixture == "large-cross.apk":
            summary["coverage_checks"].setdefault("cross_dex_calls", False)
        if fixture == "symbols.apk":
            summary["coverage_checks"].setdefault("resource_symbol", False)
    write_json(folder / "summary.json", summary)
    print(f"{folder.name} {result} worker={summary['worker_peak_pss_kib']} KiB", flush=True)
    return result


def main():
    parser = argparse.ArgumentParser(description="Measure fresh workers on a disposable private ADB emulator.")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--install", type=Path, help="benchmark APK from prepare.py")
    parser.add_argument("--fixtures", type=Path, required=True)
    parser.add_argument("--timeout", type=int, default=300)
    parser.add_argument("--preserve-results", action="store_true")
    parser.add_argument("output", type=Path)
    parser.add_argument("cases", nargs="+", metavar="LABEL:ENGINE:FILE[:retained|background]")
    args = parser.parse_args()
    cases = []
    for case in args.cases:
        match = re.fullmatch(r"([A-Za-z0-9_-]+):(JADX|VINEFLOWER):([A-Za-z0-9_-]+\.(?:apk|jar))(?::(retained|background))?", case)
        if not match:
            parser.error(f"invalid case: {case}")
        cases.append(match.groups())
    device = Device(args.serial)
    args.output.mkdir()
    if args.install:
        (args.output / "install.txt").write_bytes(device.run("install", "-r", "--no-streaming",
                                                              str(args.install), timeout=120))
        (args.output / "apk.sha256").write_text(f"{hash_file(args.install)}  {args.install.name}\n")
    inputs = sorted({fixture for _, _, fixture, _ in cases})
    for fixture in inputs:
        device.stage(args.fixtures / fixture)
    (args.output / "inputs.sha256").write_text("".join(
        f"{hash_file(args.fixtures / name)}  {name}\n" for name in inputs))
    for label, engine, fixture, mode in cases:
        run(device, args.output / label, engine, fixture, mode == "retained", mode == "background",
            args.preserve_results, args.timeout)
    device.run("shell", "am", "force-stop", PACKAGE)


if __name__ == "__main__":
    main()
