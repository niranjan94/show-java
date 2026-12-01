# Hybrid code browser

The browser scans a single staged APK snapshot on-device. A snapshot contains the selected standalone APK or the installed base APK and splits present when the app was staged. Each packaged file is identified by snapshot ID, zero-based APK part ordinal, and exact archive path. The same path in two parts produces distinct files. A restored browser route checks the staged snapshot ID before opening it. Active reads and exports retain the selected input for the duration of the operation. Hybrid results are available through the workspace while the input is staged. History holds saved Java results and APK inspection reports.

## Discovery and coverage

The scan inventories supported extensions and probes plausible asset entries for JavaScript or the Hermes header. It reports framework evidence from package contents, including runtime names, known asset paths, and Metro signatures. Frameworks can overlap. An Expo label describes the embedded update scope of the APK. Coverage applies to the APK parts supplied. Runtime downloads, Metro servers, private runtime files, and unavailable splits are outside that scope.

The coverage row reports the number of fully examined part indexes, even when an examination skipped some entries. **Scan complete** means all supplied parts were examined with zero recorded gaps. **Scan partial** means at least one part was examined or one file was found and a gap remains. **Scan failed** means the scan could neither complete a part nor list a file. **Scan cancelled** preserves discoveries already published. Coverage details report observed facts as **Info**, ambiguous or unsafe archive paths as **Review**, and work skipped due to read failures or budgets as **Not checked**.

The browser opens one archive at a time. It checks the central directory before creating the ZIP reader. Wrong or ambiguous entries are skipped where the archive is otherwise readable. The scan checks header and text prefixes. Raw export checks exact inflated size and CRC before the provider document is treated as saved.

## Limits

The 2 GiB staging allowance is shared across installed APK parts. Hybrid operations apply these additional ceilings.

| Operation | Ceiling |
| --- | --- |
| APK directory indexing | 50,000 entries and 16 MiB of central-directory data per part. 100,000 entries and 32 MiB of central-directory data across the APK set. |
| Hybrid path and inventory | 1,024 characters and 32 segments per path, 10,000 listed artifacts, and 16 evidence rows per framework. |
| Candidate probes | 25,000 probes and 8 MiB of inflated bytes in total. At most 4 KiB per text candidate. Hermes detection examines the first 12 bytes. |
| Text previews | Nominal 64 KiB segments, adjusted at UTF-8 and CRLF boundaries, with a 32 MiB previewable prefix per entry. Later segments can replay inflated bytes up to that bound. |
| Packaged source maps | 16 MiB per map and 16 MiB of embedded source text, up to 10,000 sources. The JSON document allows 32 levels of nesting and 200,000 values and keys. An indexed map can contain up to 256 embedded sections with four levels of index nesting. |
| Inline source maps | The final 1 MiB of generated code is checked for a bounded JSON data URL when the generated entry is within the preview byte ceiling. |
| JavaScript formatting | 2 MiB of input, 4 MiB of output, 64 levels of nesting, and a one-second formatting ceiling. The formatter can decline incomplete or ambiguous syntax. |
| Hermes disassembly | 64 MiB of input, 200,000 functions, and 2,000,000 string entries. The browser requests up to 64 function rows at a time. Each function can use up to 1 MiB of instruction bytes, 16,384 switch cases, and 16,384 exception handlers. Each worker response is capped at 512 KiB before publication. Function list names use up to 512 UTF-8 bytes, and string operands show up to 96 code units. |
| Export | 128 MiB of inflated or generated content and 128 MiB of bytes written to the destination per operation. ZIP metadata and the manifest count toward the output limits. |
| Operation timing | The browser checks cancellation and a 30-second elapsed budget while reading, processing, and writing. Provider and OS calls can delay a checkpoint. |

The browser renders JavaScript, HTML, configuration, and embedded map text in the source viewer. Formatted text is a separate preview that leaves the raw artifact unchanged. Preview line numbers and byte ranges apply to the displayed segment, including when a long minified line spans segments.

## Hermes disassembly

The app disassembles standard execution-form Hermes v96 and v98. It validates the selected bundle's checksum and tables, then checks the selected function's instruction boundaries and operand indexes. The viewer shows byte offsets, operands, direct and switch branch destinations, referenced strings, and exception handlers. Built-in operands are numeric. Unsupported versions and forms, malformed bytecode, worker failures, interrupted work, and quota limits have distinct messages. Raw export stays available for all recognized forms.

Each request uses a fresh Android isolated service. The app validates and copies one archive entry into private scratch, opens it read-only, unlinks the path, and passes the descriptor to the worker. The worker receives the input descriptor and a pipe for its response. The broker caps the response before publication and accepts it after successful completion. It waits up to five seconds for binding and fifteen seconds for the response. The worker checks a twelve-second processing deadline. Cancellation closes the pipe and unbinds the service. The parser is Kotlin code and adds no ABI-specific libraries.

## Source maps and exports

A bundle can declare a local source-map path or a bounded inline JSON map. The browser accepts a relative reference that normalizes to an APK path and looks up the entry within the same part. A sibling map identified by filename is labelled adjacent. A manual association is labelled **User-associated source map** when matching evidence is unavailable. Source names and source roots are display metadata. External URLs, external indexed-map sections, and sources without embedded text remain inert. Indexed-map sections use the source ordinal and section ordinals for provenance. The viewer does not expose line or column mapping navigation.

A selection ZIP records its schema version, staged snapshot ID, scan outcome, part coverage, and each artifact's kind, size, original path, and ZIP path. The folder prefix `parts/<one-based-part>/<one-based-file>/` gives each raw artifact a distinct location. A map extract uses `map-sources/<one-based-source>/` and includes the map and bundle provenance in the manifest. A generated Hermes export uses `disassembly/parts/<one-based-part>/functions/<function-id>.txt` and records the original bundle, bytecode version, and function ID. A cancelled or failed save attempts to delete the partial provider document and surfaces a message if removal fails. The app keeps a private export record and any persisted write grant so startup can retry incomplete cleanup.

## Release verification

Host tests exercise archive and split identity, source maps, formatting, bounded previews, worker quotas, and raw byte round trips. The owned framework apps and APK verification script are in [Android hybrid fixtures](../tools/hybrid-fixtures/README.md). The [Hermes parity suite](../tools/hermes-parity/README.md) compares the production decoder with the matching Meta `hbcdump` output.

The scanner completed the owned release APK matrix on the host JVM. It identified Cordova (3 artifacts), Ionic on Capacitor (23), NativeScript (8), Expo with embedded Hermes v96 (2), React Native with packaged JavaScript (1), and React Native with Hermes v96 (1). The React Native JavaScript bundle also opened a bounded first preview. The Ionic bundle formatted successfully and its packaged map exposed the owned source text.

Run the [browser smoke test](../tools/hybrid-browser-smoke.py) against a disposable emulator and the debug APK. The test installs and signs its own two-part fixture and uses Android's document picker to save exports.

```sh
python3 tools/hybrid-browser-smoke.py --sdk "$ANDROID_HOME" --serial emulator-5554 \
  --app app/build/outputs/apk/debug/app-debug.apk \
  --hermes tools/hermes-parity/fixtures/react-native-0.84.hbc.fixture
```

The [Hermes smoke test](../tools/hybrid-hermes-smoke.py) checks both supported profiles and raw and generated export through the document picker.

```sh
python3 tools/hybrid-hermes-smoke.py --sdk "$ANDROID_HOME" --serial emulator-5554 \
  --app app/build/outputs/apk/debug/app-debug.apk
```

API 37 smoke coverage included Android Open with, installed split paths, raw and ZIP export byte comparison, segment navigation, formatting, referenced map sources, and route restoration after process death. A save to the Downloads provider survived a force-stop with its SHA-256 intact. A separate save interrupted after 3,670,016 bytes was removed when the app restarted with a persisted write grant.

On API 29, the app imported APKs through the Android document picker and Sharesheet. It displayed both supported Hermes versions and saved generated disassembly with the original bundle identity. Raw export stayed available for malformed, unsupported, and oversized input. Cancellation and injected termination of a confirmed isolated worker both produced an interrupted state. Retrying on the same snapshot started a fresh isolated process and restored function pagination. A signed minified ART-only APK also decoded v98 and recovered from injected worker termination on API 29. Its largest process-start-triggered worker PSS sample was 56,171 KiB over eight samples.

The small device fixture measured 13,185 bytes for the base and 8,679 bytes for the split. A UI observation of the standalone inventory took 6.54 s with 71,684 KiB app PSS. The first segmented preview took 4.15 s with 76,780 KiB app PSS. The timings include UI automation overhead and the PSS values are samples. Archive scans and JavaScript previews run in the app process.

On an API 37 x86_64 emulator with 4 KiB pages, accessibility events measured 495 ms for inventory and 380 ms for the first 64 KiB text preview from the 25,450,108-byte React Native release APK. The sampled peak app PSS was 96,461 KiB. The 27,639,434-byte Expo release APK completed inventory in 913 ms and opened Hermes metadata in 95 ms. Its 6,897-function bundle took 1,322 ms to show the first function page and 1,807 ms to open the first disassembly. The sampled app PSS was 99,508 KiB. The 1,025,140-byte spool was observed during the request and the scratch directory retained no files afterward.

TalkBack 17 focused and activated the Hermes function browser and a function using touch exploration and double-tap gestures on API 37. A 92,001-function stress fixture confirmed cancellation after the isolated PID started and successful retry. The ARM64 release app reached a sampled peak of 45,873 KiB PSS over 87 samples. One process-start-triggered sample measured the isolated worker at 9,900 KiB PSS. The [device probe](../tools/hybrid-device-probe/README.md) reproduces the Sharesheet, accessibility, and worker recovery checks.

The ARM64 release bundle with the existing HotSpot runtime measured 38,362,055 bytes. Bundletool 1.18.3 generated a 30,465,559-byte base APK, a 4,773,142-byte ARM64 split, and a 20,627-byte English split for an API 37 device specification. The release APK passed `zipalign -c -P 16 4` and all 16 packaged ARM64 libraries had 16 KiB ELF load alignment.

The API 37 emulator verified both Hermes versions in a signed minified ART-only APK. A separate official API 37 Google APIs guest reported a 16,384-byte page size and passed both profiles, raw byte comparison, and generated ZIP verification in the signed minified ART build. The production-equivalent splits installed with an ARM64 primary ABI on that guest and passed disassembly and generated ZIP verification for both profiles through Android's native bridge. The 16 KiB ARM64 run verified v98 raw export before the host memory guard stopped the guest. The v96 raw export and the delta and oversized fallback steps were unobserved on that guest.

Device runs use the [capped host benchmark setup](../tools/decompiler-bench/README.md).
