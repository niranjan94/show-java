#!/usr/bin/env python3
"""Prepare and exercise a disposable minified Show Java recovery probe."""

import argparse
import json
from pathlib import Path
import re
import runpy
import shutil
import subprocess
import time
from zipfile import ZipFile


TOOLS = Path(__file__).resolve().parent
REPO = TOOLS.parent
PACKAGE = "com.njlabs.showjava"
SOURCES = Path("app/src/modern/kotlin/com/njlabs/showjava")
STAGING = "no_backup/staged-input"
JOBS = "no_backup/decompile-jobs"
LOW_SPACE = f"{STAGING}/recovery-probe-low-space"
HOLD = f"{JOBS}/recovery-probe-hold"
READY = f"{JOBS}/recovery-probe-ready"
CHECK_CANCELLATION_AT_PUBLISH = f"{JOBS}/recovery-probe-cancel-at-publish"
KILL_WORKER = f"{JOBS}/recovery-probe-kill-worker"


def replace(project, relative_path, before, after):
    path = project / relative_path
    source = path.read_text(encoding="utf-8")
    if source.count(before) != 1:
        raise ValueError(f"{relative_path}: expected one probe anchor {before!r}")
    path.write_text(source.replace(before, after), encoding="utf-8")


def prepare(project):
    project.mkdir()
    tracked_and_new = subprocess.check_output(
        ["git", "-C", REPO, "ls-files", "--cached", "--others", "--exclude-standard", "-z"],
    )
    for entry in sorted(set(tracked_and_new.decode().split("\0")) - {""}):
        path = REPO / entry
        if path.is_file():
            target = project / entry
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(path, target)

    replace(project, "app/build.gradle", "        release {\n", """        release {
            debuggable = true
            signingConfig = signingConfigs.debug
""")
    replace(
        project, SOURCES / "storage/StagedInputStore.kt", "(File) -> Long = File::getUsableSpace",
        """(File) -> Long = { directory ->
        if (directory.resolve("recovery-probe-low-space").isFile) 0L else directory.usableSpace
    }""",
    )
    replace(
        project, SOURCES / "jobs/DecompileJobStore.kt",
        """                access {
                    val state = read()
                    val current = checkNotNull(state.job?.takeIf { it.id == id })""",
        """                val hold = root.resolve("recovery-probe-hold")
                if (hold.isFile) {
                    root.resolve("recovery-probe-ready").writeText(id.toString())
                    val kill = root.resolve("recovery-probe-kill-worker")
                    while (hold.isFile) {
                        if (kill.isFile) android.os.Process.killProcess(android.os.Process.myPid())
                        Thread.sleep(25)
                    }
                }
                access {
                    val state = read()
                    val current = checkNotNull(state.job?.takeIf { it.id == id })""",
    )
    replace(
        project, SOURCES / "jobs/DecompileService.kt", "                    store.killIfCancelling(id, ::killWorker)",
        """                    if (!noBackupFilesDir.resolve(JOBS_DIRECTORY).resolve("recovery-probe-cancel-at-publish").isFile) {
                        store.killIfCancelling(id, ::killWorker)
                    }""",
    )
    print(f"Prepared minified, test-signed probe project at {project}")


def fixture(directory):
    source = directory / "Fixture.java"
    source.write_text(
        "package dev.recovery; public class Fixture { public int marker() { return 321; } }\n",
        encoding="utf-8",
    )
    subprocess.run(["javac", "-J-Xmx64m", "--release", "8", "-d", directory, source], check=True, timeout=30)
    jar = directory / "fixture.jar"
    name = "dev/recovery/Fixture.class"
    with ZipFile(jar, "w") as archive:
        archive.write(directory / name, name)
    return jar


class RecoverySmoke:
    def __init__(self, adb, serial, evidence):
        smoke = runpy.run_path(str(TOOLS / "legacy-history-smoke.py"))["Smoke"]
        self.device = smoke(adb, serial)
        self.evidence = evidence
        self.baseline_name = f"{evidence.name}-prior.jar"
        self.next_name = f"{evidence.name}-next.jar"
        self.prefix = "/sdcard/Download"
        self.baseline_sources = None

    def app(self, *args):
        return self.device.adb("shell", "run-as", PACKAGE, *args).strip()

    def state(self):
        return json.loads(self.app("cat", f"{JOBS}/state.json"))

    def wait_for(self, read, matches):
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline:
            try:
                value = read()
            except subprocess.CalledProcessError:
                time.sleep(0.2)
                continue
            if matches(value):
                return value
            time.sleep(0.2)
        raise AssertionError(f"Timed out waiting for probe condition. State: {self.state()}")

    def wait_phase(self, name, phase):
        def matches(snapshot):
            job = snapshot.get("job", {})
            if job.get("inputName") != name:
                return False
            if job["phase"] == phase:
                return True
            if job["phase"] not in {"QUEUED", "RUNNING", "CANCELLING"}:
                raise AssertionError(snapshot)
            return False

        return self.wait_for(self.state, matches)

    def select(self, name, *, first=False):
        if not first:
            phase = self.state()["job"]["phase"]
            self.device.tap("Choose another input" if phase == "SUCCEEDED" else "Change")
        self.device.tap("Choose a file")
        try:
            self.device.tap(name, app=False, contains=True, timeout=5)
        except AssertionError:
            try:
                self.device.tap("Show roots", app=False, timeout=5)
            except AssertionError:
                self.device.tap("Show navigation drawer", app=False, timeout=5)
            self.device.tap("Downloads", app=False)
            self.device.tap(name, app=False, contains=True)

    def decompile(self):
        self.device.tap("Decompile")

    def check_result(self, case):
        assert [item["id"] for item in self.state()["results"]] == [self.prior_id], self.state()
        self.device.tap("View history")
        self.device.tap(self.baseline_name, contains=True)
        for label in ("dev", "recovery", "Fixture.java"):
            self.device.tap(label)
        self.device.find("return 321", contains=True)
        self.device.tap("Export sources as ZIP")
        self.device.tap("Save", app=False)
        self.device.find("ZIP saved.")
        filename = self.baseline_name.removesuffix(".jar") + "-sources.zip"
        remote = self.device.adb("shell", "find", "/sdcard/Download", "-name", filename).strip()
        if not remote:
            remote = self.device.adb("shell", "find", "/sdcard/Documents", "-name", filename).strip()
        assert remote.startswith("/sdcard/") and "\n" not in remote, remote
        local = self.evidence / f"{case}.zip"
        self.device.adb("pull", remote, str(local))
        with ZipFile(local) as archive:
            files = {item.filename: archive.read(item) for item in archive.infolist() if not item.is_dir()}
        assert list(files) == ["dev/recovery/Fixture.java"], files.keys()
        assert b"return 321;" in files["dev/recovery/Fixture.java"], files
        if self.baseline_sources is None:
            self.baseline_sources = files
        assert files == self.baseline_sources, f"Changed export after {case}"
        self.device.adb("shell", "rm", remote)
        for _ in range(5):
            self.device.tap("Back")
        self.device.find("View history", enabled=True)
        print(f"PASS {case}: original result opens and exports unchanged", flush=True)

    def hold_publish(self, *, cancel=False):
        self.app("rm", "-f", READY)
        self.app("touch", HOLD)
        if cancel:
            self.app("touch", CHECK_CANCELLATION_AT_PUBLISH)
        self.decompile()
        ready = self.wait_for(lambda: self.app("cat", READY), bool)
        job = self.state()["job"]
        assert job["id"] == ready and job["phase"] == "RUNNING", job
        assert job["stage"] == "SAVING", job
        pending = f"{JOBS}/{ready}/sources.part/dev/recovery/Fixture.java"
        assert "return 321;" in self.app("cat", pending), pending
        self.device.find("Saving sources…")
        return ready

    def run(self, low_storage_message):
        device = self.device
        self.app("true")
        jar = fixture(self.evidence)
        for name in (self.baseline_name, self.next_name):
            remote = f"{self.prefix}/{name}"
            device.adb("push", str(jar), remote)
            device.adb("shell", "am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE",
                       "-d", f"file://{remote}")

        device.adb("shell", "wm", "size", "1440x1600")
        device.adb("shell", "wm", "density", "160")
        try:
            device.adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
            self.select(self.baseline_name, first=True)
            device.find(self.baseline_name, contains=True)
            self.decompile()
            prior = self.wait_phase(self.baseline_name, "SUCCEEDED")["results"]
            assert len(prior) == 1 and prior[0]["fileCount"] == 1, prior
            self.prior_id = prior[0]["id"]
            self.check_result("baseline")

            selection = self.app("ls", STAGING)
            self.app("touch", LOW_SPACE)
            self.select(self.next_name)
            device.find(low_storage_message, contains=True)
            self.app("rm", LOW_SPACE)
            assert self.app("ls", STAGING) == selection, "Failed import changed the staged payload"
            device.find(self.baseline_name, contains=True)
            self.check_result("low-space")

            self.select(self.next_name)
            device.find(self.next_name, contains=True)
            cancelled_id = self.hold_publish(cancel=True)
            for _ in range(3):
                if self.state()["job"]["phase"] == "CANCELLING":
                    break
                device.tap("Cancel")
                time.sleep(1)
            self.wait_phase(self.next_name, "CANCELLING")
            self.app("rm", HOLD)
            self.wait_phase(self.next_name, "CANCELLED")
            self.app("rm", CHECK_CANCELLATION_AT_PUBLISH)
            self.wait_for(lambda: self.app("ls", f"{JOBS}/{cancelled_id}"),
                          lambda entries: not any(entry.startswith("sources") for entry in entries.splitlines()))
            device.find("Decompilation cancelled")
            self.check_result("cancel-at-publication")

            dead_id = self.hold_publish()
            ui_pid = device.adb("shell", "pidof", PACKAGE).strip()
            worker_pid = device.adb("shell", "pidof", PACKAGE + ":decompile").strip()
            assert ui_pid.isdecimal() and worker_pid.isdecimal() and ui_pid != worker_pid, (ui_pid, worker_pid)
            self.app("touch", KILL_WORKER)
            recovered = self.wait_phase(self.next_name, "INTERRUPTED")
            assert recovered["job"]["stage"] == "SAVING", recovered
            assert device.adb("shell", "pidof", PACKAGE).strip() == ui_pid
            self.wait_for(lambda: self.app("ls", JOBS).splitlines(), lambda entries: dead_id not in entries)
            device.find("Decompilation interrupted")
            self.check_result("worker-death")
        finally:
            self.app("rm", "-f", LOW_SPACE, HOLD, READY, CHECK_CANCELLATION_AT_PUBLISH, KILL_WORKER)
            device.adb("shell", "wm", "size", "reset")
            device.adb("shell", "wm", "density", "reset")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    source = commands.add_parser("prepare", help="copy current, including uncommitted, sources into a scratch project")
    source.add_argument("project", type=Path)
    smoke = commands.add_parser("run", help="exercise the prepared APK on a disposable emulator")
    smoke.add_argument("--adb", default="adb")
    smoke.add_argument("--serial", required=True)
    smoke.add_argument("--low-storage-message", default="Free up space", help="text fragment shown by the app on low storage")
    smoke.add_argument("evidence", type=Path)
    args = parser.parse_args()

    if args.command == "prepare":
        project = args.project.resolve()
        if project.exists() or project.is_relative_to(REPO):
            parser.error("project must be a new directory outside the repository")
        prepare(project)
    else:
        if not re.fullmatch(r"emulator-\d+", args.serial):
            parser.error("--serial must identify a disposable emulator")
        if not re.fullmatch(r"[a-z][a-z0-9-]{0,39}", args.evidence.name):
            parser.error("evidence directory name must use only lowercase letters, digits and hyphens")
        args.evidence.mkdir()
        test = RecoverySmoke(args.adb, args.serial, args.evidence)
        if test.device.api not in (29, 37):
            parser.error("this smoke supports the API 29 and 37 DocumentsUI layouts")
        test.run(args.low_storage_message)


if __name__ == "__main__":
    main()
