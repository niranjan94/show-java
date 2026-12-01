#!/usr/bin/env python3
"""Verify TalkBack focus and activation with emulated touchscreen events."""

import argparse
from pathlib import Path
import re
import shlex
import subprocess
import time


PROBE = "org.showjava.verification/.AccessibilityProbe"
GESTURE = re.compile(r"(focusTap|activateDoubleTap)=(\d+),(\d+)")


class Touchscreen:
    def __init__(self, adb):
        self.adb = adb
        sizes = re.findall(r"(\d+)x(\d+)", self.command("shell", "wm", "size"))
        self.width, self.height = map(int, sizes[-1])
        self.tracking = 0

    def command(self, *args):
        return subprocess.run(
            [*self.adb, *args], check=True, capture_output=True, text=True, timeout=10,
        ).stdout

    def tap(self, x, y, hold):
        self.tracking += 1
        abs_x = x * 32767 // max(1, self.width - 1)
        abs_y = y * 32767 // max(1, self.height - 1)
        down = self.command(
            "emu", "event", "send", "3:47:0", f"3:57:{self.tracking}",
            f"3:53:{abs_x}", f"3:54:{abs_y}", "3:58:512", "3:48:10", "0:0:0",
        )
        if "OK" not in down:
            raise RuntimeError(down)
        time.sleep(hold)
        up = self.command("emu", "event", "send", "3:47:0", "3:57:-1", "0:0:0")
        if "OK" not in up:
            raise RuntimeError(up)


def verify(adb, focus, destination):
    touch = Touchscreen(adb)
    command = [
        *adb, "shell", "am", "instrument", "-w", "-e", "mode", "talkback",
        "-e", "focus", shlex.quote(focus), "-e", "destination", shlex.quote(destination), PROBE,
    ]
    verified = False
    with subprocess.Popen(command, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as probe:
        try:
            for line in probe.stdout:
                print(line, end="", flush=True)
                match = GESTURE.search(line)
                if match:
                    x, y = int(match[2]), int(match[3])
                    if match[1] == "focusTap":
                        touch.tap(x, y, 0.5)
                    else:
                        touch.tap(x, y, 0.05)
                        time.sleep(0.08)
                        touch.tap(x, y, 0.05)
                if line.strip() == "INSTRUMENTATION_RESULT: result=PASS":
                    verified = True
            return probe.wait(timeout=10) == 0 and verified
        finally:
            if probe.poll() is None:
                probe.terminate()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk", required=True, type=Path)
    parser.add_argument("--serial", required=True, help="Disposable emulator with TalkBack enabled")
    parser.add_argument("--focus", required=True, help="Control to focus through touch exploration")
    parser.add_argument("--destination", required=True, help="Text that appears after activation")
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d+", args.serial):
        parser.error("--serial must identify a disposable emulator")
    adb = [str(args.sdk / "platform-tools/adb"), "-s", args.serial]
    if not verify(adb, args.focus, args.destination):
        parser.exit(1, "TalkBack navigation was not verified\n")


if __name__ == "__main__":
    main()
