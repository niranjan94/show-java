# Hybrid browser device probe

This disposable Android fixture sends an owned APK through the Android Sharesheet and observes the Show Java accessibility tree. The probe can wait for an actual isolated Hermes worker before exercising cancellation or killing only that worker. Run it on the [capped single-emulator setup](../decompiler-bench/README.md#profile-the-modern-android-worker).

Build with JDK 17, Python 3, SDK platform 34, and build tools 37.0.0. Pass a new scratch directory. Run the following commands from the repository root with the private ADB server selected.

```sh
probe_output=$(mktemp -d)/probe
tools/hybrid-device-probe/build.sh "$probe_output"
adb -s emulator-5574 install "$probe_output/hybrid-device-probe.apk"
adb -s emulator-5574 shell am start -n org.showjava.verification/.ShareActivity
```

Choose Show Java from the Sharesheet and open **Browse hybrid code**. Open `assets/public/from-share.js` and verify it displays `function shareFixture()`.

For TalkBack, enable the device's TalkBack service and leave Show Java on the desired starting screen. The probe locates the requested control and sends a real emulator touchscreen gesture, waits for TalkBack accessibility focus, then double-taps and checks that the destination appears. This verifies focus and activation; a headless emulator cannot verify the spoken announcement.

```sh
python3 tools/hybrid-device-probe/talkback.py --sdk "$ANDROID_HOME" --serial emulator-5574 \
    --focus 'Browse functions' --destination 'Hermes functions'
```

For worker recovery, stage an APK containing a compiler-generated Hermes bundle with enough functions for the worker to remain visible. Use a pinned compiler from the [Hermes parity suite](../hermes-parity/README.md). The following example generates 92,000 named functions and packages the resulting bytecode.

```sh
python3 - "$probe_output/stress.js" <<'PY'
from pathlib import Path
import sys

with Path(sys.argv[1]).open("w", encoding="utf-8") as source:
    source.write("globalThis.generatedFunctions = [\n")
    for index in range(92_000):
        source.write(f"function owned{index:05d}(){{return {index};}},\n")
    source.write("];\n")
PY
"$hermesc" -emit-binary -O -out "$probe_output/stress.hbc" "$probe_output/stress.js"
python3 - "$probe_output" <<'PY'
from pathlib import Path
import sys
import zipfile

root = Path(sys.argv[1])
with zipfile.ZipFile(root / "stress.apk", "w", compression=zipfile.ZIP_DEFLATED) as apk:
    apk.write(root / "stress.hbc", "assets/stress.hbc")
PY
adb -s emulator-5574 push "$probe_output/stress.apk" /sdcard/Download/stress.apk
```

With TalkBack disabled, open `assets/stress.hbc` from the staged fixture. Run the probe with `mode cancel` to tap **Cancel disassembly** after observing the isolated process. Use `mode interrupt` on the same starting screen to force a crash of the observed worker PID. Both probes require the interrupted state. Tap **Try again** and verify **Showing 1–64 of 92,001 functions**. The crash probe creates an expected crash entry for the isolated fixture worker.

```sh
adb -s emulator-5574 shell am instrument -w -e mode cancel \
    -e focus "'Browse functions'" org.showjava.verification/.AccessibilityProbe
```

The `measure` mode accepts the same focus and destination labels. It reports Android elapsed milliseconds from accessibility activation to the first observation of the destination, polling every 20 ms. This includes app rendering and accessibility observation. Use the [PSS sampler](../decompiler-bench/sample-memory.py) with an interval of 0.15 seconds and `--local` for short worker requests.
