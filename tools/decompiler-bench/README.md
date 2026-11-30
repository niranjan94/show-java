# Show Java decompiler memory checks

Use the small fixtures to check output and the large fixtures to compare memory across builds. All input classes and resources are synthetic.

## Generate the inputs

From the repository root, with Python 3.10+ and JDK 17+ (`javac` and `jar`) on `PATH`:

```sh
scratch=$(mktemp -d /tmp/showjava-bench.XXXXXX)
python3 tools/decompiler-bench/generate.py "$scratch/workloads"
```

The output directory must be new and outside the checkout. The generator finds installed SDK versions via `ANDROID_HOME` or `ANDROID_SDK_ROOT`, and falls back to `d8` and `aapt2` on `PATH` when no SDK build-tools directory is selected. D8 emits raw DEX at min API 21. AAPT2 and a platform `android.jar` add APK outputs. Use `--jar-only` for a JDK-only run or pass `--build-tools DIR --android-jar FILE` to pin SDK versions. Record the JDK and SDK versions and the input SHA-256 when comparing builds. Reuse the same generated files across a comparison.

| Profile | JAR / full APK classes | Declared `Unit` methods | DEX output |
| --- | ---: | ---: | --- |
| `small.jar`, `small.apk` | 18 | 696 | `small-dex/classes.dex` has all 18 classes |
| `large.jar`, `large.apk` | 1,602 | 69,600 | `large-dex/classes*.dex` together have all 1,602 classes |

Each `UnitNNNN` has a nested `Offset` class and 4, 24, 96, or 224 public methods, cycling by unit index. They use arithmetic, branches, and calls to the nested helper and to other methods. `Fixture` adds a switch, a loop, cross-class calls, and a nested `Parser` with exception handling. Counts exclude constructors and helper methods from the method column. The large profile exceeds the single-DEX method-reference limit. D8 versions can place classes in different shards. Use `large.apk` to exercise all shards together. A standalone large DEX shard covers only its own classes. Both APKs are unsigned file inputs with a compiled manifest and a small `res/xml/fixture.xml` resource. Open them in Show Java's file picker.

For a JADX APK input comparison, pass `--apk-asset-mib 128`. This adds `small-asset-128.apk`, which contains the same DEX and compiled resources as `small.apk` plus a deflated synthetic elevation grid. Compare both inputs across builds and verify that the relative paths and byte hashes of the published sources match. Record the asset's compressed and uncompressed sizes, which the generator prints.

```sh
java -cp "$scratch/workloads/small.jar" org.showjava.bench.Fixture 5
java -cp "$scratch/workloads/large.jar" org.showjava.bench.Fixture 5
```

Both commands print `35`. Check the following behavior in decompiled Java in addition to the app's terminal status. Engines may emit nested classes in the enclosing file or in separate files.

| Class or resource | Expected outcome |
| --- | --- |
| `Fixture.evaluate(5)` | `35`, including `Parser.parse("invalid")` returning `-1` |
| `Unit0000.method003(5)` | `14`, through `method002`, `method001`, and `Offset.shift` |
| `Unit0001.method023(5)` | `-8` |
| `Unit0007.method223(5)` | `176`, present in both profiles |
| `Unit0799.method223(5)` | `656`, present in the complete large workload |
| APK resources | Manifest package `org.showjava.bench.small` or `org.showjava.bench.large`, plus `<fixture workload="decompiler-bench" />` in the extracted XML |

## Sample a device run

Use a device with the desired Show Java build already installed and the fixtures accessible in its file picker. For each run, select the device with `ANDROID_SERIAL` if necessary. In a host terminal, start the following before beginning decompilation. Override `--package` if the build uses a different application ID.

```sh
run=$(mktemp -d /tmp/showjava-memory.XXXXXX)
pkg=com.njlabs.showjava
adb shell dumpsys activity exit-info "$pkg" > "$run/exit-before.txt" 2>&1
adb logcat -b main -b system -b events -b crash -v epoch -T 1 > "$run/logcat.txt" 2>&1 &
logcat_pid=$!
python3 tools/decompiler-bench/sample-memory.py "$run/memory" --package "$pkg" --interval 1
kill "$logcat_pid"
wait "$logcat_pid" 2>/dev/null
adb shell dumpsys activity exit-info "$pkg" > "$run/exit-after.txt" 2>&1
```

Allow at least five seconds of idle samples before tapping an engine and ten seconds after completion, failure, or the agreed time limit. Press Ctrl-C to stop sampling. The sampler's device probes are read-only. `device.txt` records the model, build fingerprint, API, ABI, RAM, heap settings, and installed package details. Record the Show Java revision and build variant, engine, input and hash, ignore-libraries, chunk size, memory threshold, max attempts, keep-intermediates, and whether the run used a fresh process and fresh output directory. Keep the same conditions and sampling interval across builds.

`processes.csv` gives proportional set size (PSS) in KiB by PID and process name, including the main process and any `PACKAGE:suffix` processes. `samples.csv` sums PSS across the processes observed in each sample, so the app-wide peak is the largest of those sums. An empty roster measures zero. An incomplete sample leaves the total blank and retains raw probe output in `meminfo.log`. Treat peaks as sampled values, since short-lived processes and spikes can fall between samples. Process readings within one sample are sequential. Use the start and end timestamps to identify samples that span a stage or lifecycle transition.

1. Run a small foreground fixture first. For the large comparison, run the same workload and engine at least three times in each mode, alternating between modes. Use the same device, app settings, and initial state. Avoid overlapping decompilations and start each run with fresh app output.
2. For foreground runs, leave the progress screen visible. For background runs, press Home as soon as the first extraction stage starts, mark the time, and keep Show Java in the background through completion or the same time limit. Use the notification or logs to identify the terminal result. Record whether you saw a success, an error, a retry, or a timeout.
3. In a second host terminal, record epoch timestamps with `date +%s` for decompilation start, Home, visible stage changes, and the terminal result. Match them against the sample timestamps. Use the device clock probe in `device.txt` to align `logcat -v epoch` with the host clock. In debug builds, correlate `[status]` logs with `jar-extraction` (input conversion or copy), `java-extraction` (decompilation), and `resources-extraction` (APK resources). The foreground progress labels include “Building JAR from Input”, “Decompiling to java”, and, for APK, “Extracting resources”. Use timestamped worker logs or notification changes for background stages. Record stages whose timing cannot be established as unknown.
4. Track PID disappearances and replacements in `processes.csv`. Correlate the process name, PID, and time with `am_proc_died`, `am_kill`, `am_proc_start`, `lmkd`, crash logs, or new entries in `exit-after.txt`. Exit history is available on Android 11 and newer. Record the exit reason and retry behavior when available. Keep Show Java's low-memory warning, a Java `OutOfMemoryError`, and an OS low-memory kill as distinct outcomes. Report a missing PID with no matching exit evidence as an unknown disappearance.
5. Report each run's result, duration, peak PSS per process, peak app-wide PSS, and the stage at each peak when known. Compare stage peaks only across runs with observed stage boundaries. Keep foreground and background results visible separately and include counts of failures and process deaths alongside the peak ranges.

## Profile the modern Android worker

Use a disposable AVD and a private local ADB server. Disable USB, mDNS, and automatic discovery of other emulators. Start the AVD above ADB's discovery range and check that the private server lists only its serial. The probe build exposes a fixture launcher for this local test. It drives the production staging, foreground service, job recovery, and publication code. Its foreground activity is a simple text view, so app-wide PSS includes the probe activity's main process.

Run one probe at a time. On a Linux host with systemd, start the emulator, private ADB server, and runner together in a capped user scope. For a 3 GiB guest, the measured setup used `MemoryMax=6G`, `MemorySwapMax=0`, and `OOMPolicy=kill`. Monitor host `MemAvailable` separately and stop the scope before the host runs short of memory. Record the scope's `memory.events` alongside the guest results to distinguish a host limit from an ART heap failure.

```sh
export ADB_SERVER_SOCKET=tcp:15574 ANDROID_ADB_SERVER_PORT=15574
export ADB_USB=0 ADB_MDNS=0 ADB_MDNS_AUTO_CONNECT=0 ADB_LOCAL_TRANSPORT_MAX_PORT=5554
adb -L "$ADB_SERVER_SOCKET" server nodaemon > "$scratch/adb.log" 2>&1 &
# Boot a disposable AVD on port 5574 using the same environment.
adb devices
```

Prepare a scratch project from the revision being measured and build its APK. Set `--normal-heap` to compare the normal Android heap with the app's `largeHeap` request on the same emulator. Compare the recorded `Runtime.maxMemory()` values. Set `--jadx-fallback-zip` to compare the existing fallback ZIP reader for APKs on API 35 and later. `--minified` also prepares a debug-signed, debuggable release variant for the probe. AGP disables optimization and obfuscation with this combination, so use a separate shipping release verification for those optimizations.

```sh
python3 tools/decompiler-bench/android/prepare.py "$scratch/project" --revision HEAD
(cd "$scratch/project" && ./gradlew :app:assembleDebug)
python3 tools/decompiler-bench/android/run.py --serial emulator-5574 \
    --install "$scratch/project/app/build/outputs/apk/debug/app-debug.apk" \
    --fixtures "$scratch/workloads" "$scratch/runs" \
    jadx-1:JADX:large.apk vf-1:VINEFLOWER:large.jar \
    jadx-2:JADX:large.apk vf-2:VINEFLOWER:large.jar \
    jadx-3:JADX:large.apk vf-3:VINEFLOWER:large.jar
```

Append `:retained` to a case to request explicit GC at engine boundaries while the measured graph remains reachable. Record those in a separate cohort because GC changes timing and allocation behavior. Vineflower marks the start and end of preprocessing before its first source. Both engines mark load, first and last source, close, and the worker's terminal state after validation and publication. Append `:background` to send the activity Home after engine start. The runner uses kernel-only `dumpsys meminfo --local` for PSS because the detailed probe can force GC in the measured process. The worker records managed heap usage from `Runtime` every 0.5 seconds and at stage boundaries. If the sampler exhausts the heap, it stops so the decompilation thread can handle its own allocation failure. The summary attributes samples to the most recent marker. Inspect the timestamps for samples spanning transitions.

Each case force-stops the app first and records its worker PID and heap ceiling. `--preserve-results` keeps the last completed result between cases. To test recovery, run a successful small case, the constrained large case, and a small retry in the same invocation. If the worker reports a fatal crash, the launcher reopens the store and records whether the interrupted job was cleaned up and its last successful result preserved. The logs retain the Android exit reason where available.

The large fixture exercises both DEX shards. If those shards contain no references to each other, add a caller in a third shard and verify that its output names methods in both originals. The helper validates target placement using the actual DEX class definitions and fails if D8 put both target classes in the same shard.

```sh
python3 tools/decompiler-bench/android/cross-dex.py "$scratch/workloads/large.apk" \
    "$scratch/workloads/large.jar" "$scratch/workloads/large-cross.apk" --d8 /path/to/d8
python3 tools/decompiler-bench/android/run.py --serial emulator-5574 \
    --fixtures "$scratch/workloads" "$scratch/cross-dex" cross:JADX:large-cross.apk
```

For successful jobs the runner saves the published source archive and per-file hashes. The summary checks all generated unit method declarations, nested offsets, and the representative fixture or cross-DEX references. With the earlier `symbols.apk` fixture, it also checks the decompiled `R.xml.fixture` reference.
