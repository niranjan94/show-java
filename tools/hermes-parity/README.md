# Hermes bytecode parity

This host harness compares the app's bounded Kotlin decoder against Meta's `hbcdump` on repository-owned fixtures. It compiles the same reader and opcode tables used by the Android worker. The profiles cover execution bytecode v96 and v98.

## Fixture matrix

| Fixture | Pinned Hermes source revision | HBC from file header | Functions | Instructions | Direct and switch targets | String references |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| React Native 0.84.0 default Hermes V1 compiler `250829098.0.7` | `c9c70ee6cbd9cbbb2639f5337e59ec1441a28556` | 98 | 6 | 119 | 5 direct, 21 switch | 39 |
| React Native 0.75.5 Hermes compiler | `53ff6df3af18e250c29a74f34273f50dbfa410dc` | 96 | 6 | 139 | 14 direct, 11 switch | 49 |
| Expo SDK 55 embedded Android release bundle, compiler `0.14.1` | `5a1485fd688eafdf40637f4f2f44ec830f099b80` | 96 | 6,897 | 190,576 | 15,061 direct, 800 switch | 48,644 |

The production decoder matched all three fixtures in the matrix. The harness compares function ID, byte offset, byte length, and name, followed by each instruction's position, length, opcode, and operands. It checks registers, signed immediates, exact floating-point bits, direct and switch targets, exception ranges, and string IDs and rendered values. Long string previews are checked against the corresponding prefix in Meta's string table. Built-in operands stay numeric.

`hbcdump --list-opcodes` supplies the complete table from each matching build. The v98 profile passed all 219 definitions after deriving the fourth operand of `DefineOwnById` from the source comment. Both v96 runs passed the standard 192 definitions. The app reports v96 instructions from the optional `HERMES_RUN_WASM` set as unsupported. The checked-in profiles are generated from MIT-licensed Meta definitions. The license is included in the app under **Settings > About > Open-source licences**. [Meta v98 bytecode list](https://github.com/meta/hermes/blob/c9c70ee6cbd9cbbb2639f5337e59ec1441a28556/include/hermes/BCGen/HBC/BytecodeList.def) · [Meta v96 bytecode list](https://github.com/meta/hermes/blob/53ff6df3af18e250c29a74f34273f50dbfa410dc/include/hermes/BCGen/HBC/BytecodeList.def) · [MIT license](../../app/src/main/assets/licenses/Hermes-MIT.txt)

## Reproduce the comparison

Use Python 3.10 or later, JDK 17, the Kotlin 2.4 CLI, a C++ host compiler, CMake 3.31, Ninja, and ICU headers and libraries. Run these commands from the repository root.

```sh
scratch=$(mktemp -d /tmp/showjava-hermes.XXXXXX)
rn84=c9c70ee6cbd9cbbb2639f5337e59ec1441a28556
legacy=53ff6df3af18e250c29a74f34273f50dbfa410dc
expo_pin=5a1485fd688eafdf40637f4f2f44ec830f099b80

fetch_source() {
    repo=$1
    pin=$2
    digest=$3
    archive="$scratch/$pin.tar.gz"
    curl -fsSL "https://codeload.github.com/$repo/tar.gz/$pin" -o "$archive" &&
        printf '%s  %s\n' "$digest" "$archive" | sha256sum -c - &&
        tar -xf "$archive" -C "$scratch"
}

fetch_source meta/hermes "$rn84" 7b7ec729954b862acbefd93989acd2b785dcb2b89cd977fda06ecf60ad303769
fetch_source meta/hermes "$legacy" 1e71021ce269b9b9fcfc14aa517fc007d46b4ec11bbefaa97f00e192eb86ba0b
fetch_source meta/hermes "$expo_pin" 9153c8f6e691af70a1d21c1cc0edf50e20a7689186a184bc818679a68ff0e92c

for pin in "$rn84" "$legacy" "$expo_pin"; do
    cmake -S "$scratch/hermes-$pin" -B "$scratch/build-$pin" -G Ninja \
        -DCMAKE_BUILD_TYPE=Release -DHERMES_ENABLE_TEST_SUITE=OFF \
        -DCMAKE_C_FLAGS_RELEASE='-O1 -DNDEBUG' -DCMAKE_CXX_FLAGS_RELEASE='-O1 -DNDEBUG' \
        -DHERMES_ALLOW_BOOST_CONTEXT=0 -DHERMES_SLOW_DEBUG=OFF
    cmake --build "$scratch/build-$pin" --target hermesc hbcdump --parallel 4 \
        > "$scratch/build-$pin.log" 2>&1
done

decoder_dir=app/src/main/kotlin/com/njlabs/showjava/hybrid/hermes
kotlinc "$decoder_dir/HermesDecoder.kt" "$decoder_dir/HermesFormat.kt" \
    "$decoder_dir/HermesOpcodes.kt" tools/hermes-parity/ProductionProbe.kt \
    -include-runtime -d "$scratch/production-probe.jar"

test_parity() {
    pin=$1
    report=$2
    shift 2
    python3 tools/hermes-parity/production_parity.py "$@" \
        --hbcdump "$scratch/build-$pin/bin/hbcdump" \
        --bytecode-list "$scratch/hermes-$pin/include/hermes/BCGen/HBC/BytecodeList.def" \
        --output "$scratch/$report" \
        --probe java -XX:-UsePerfData -jar "$scratch/production-probe.jar"
}
```

Check that generation from the pinned sources produces the app's checked-in profiles.

```sh
python3 tools/hermes-parity/generate_opcodes.py \
    --v96 "$scratch/hermes-$legacy/include/hermes/BCGen/HBC/BytecodeList.def" \
    --v98 "$scratch/hermes-$rn84/include/hermes/BCGen/HBC/BytecodeList.def" \
    --output "$scratch/HermesOpcodes.kt"
cmp "$scratch/HermesOpcodes.kt" "$decoder_dir/HermesOpcodes.kt"
```

Build and hash the two small fixtures from the same relative source path. The file path can appear in debug metadata.

```sh
"$scratch/build-$rn84/bin/hermesc" -emit-binary -O -out "$scratch/rn84.hbc" \
    tools/hermes-parity/fixture.js
"$scratch/build-$legacy/bin/hermesc" -emit-binary -O -out "$scratch/legacy.hbc" \
    tools/hermes-parity/fixture.js
sha256sum "$scratch/rn84.hbc" "$scratch/legacy.hbc"

test_parity "$rn84" rn84-parity "$scratch/rn84.hbc"
test_parity "$legacy" legacy-parity "$scratch/legacy.hbc"
```

The recorded SHA-256 for `rn84.hbc` is `29f4a4ead8219a1e5b2db43911bb26ed370505e1330a4e199c7baf7db986cddd`. The recorded SHA-256 for `legacy.hbc` is `f89d85c4a36ffd3c80c521db2827f9be99afe272a9b4225243855b0b4117c2c8`. Bytecode versions are read from the generated headers.

### Expo embedded release

Use JDK 17, Node 24, pnpm 12.9.1, Android SDK platform 36, build tools 36.0.0, NDK `27.1.12297006`, and CMake `3.22.1`. The Android release variant packages the Metro output with the Expo update manifest. The fixture sets update launch checks to `NEVER` and uses a reserved `.invalid` URL.

```sh
mkdir "$scratch/expo"
cp -a tools/hermes-parity/expo/. "$scratch/expo/"
(
    cd "$scratch/expo" || exit
    export EXPO_NO_TELEMETRY=1 CI=1
    pnpm install --frozen-lockfile --ignore-scripts
    pnpm exec expo prebuild --no-install --platform android
    cd android || exit
    ./gradlew --no-daemon --max-workers=2 :app:assembleRelease -PreactNativeArchitectures=x86_64 \
        > "$scratch/expo-build.log" 2>&1
)
apk="$scratch/expo/android/app/build/outputs/apk/release/app-release.apk"
unzip -p "$apk" assets/app.manifest
test_parity "$expo_pin" expo-parity "$apk" --apk-entry assets/index.android.bundle
```

The recorded release APK was 27,639,434 bytes. Its `assets/index.android.bundle` was 1,025,140 bytes with SHA-256 `729fa9225a3b97623e313d6ae0a48752e18cf5f9f92e714cc69a0ca8c6698813` across both builds. Expo adds a build-specific ID and timestamp to `assets/app.manifest`. The ZIP itself also contains signing and packaging metadata. The comparison reads the selected archive entry and saves all three Meta reports and the production decoder output in the scratch report directory. [Expo embedded manifests](https://docs.expo.dev/versions/v55.0.0/sdk/manifests/) · [React Native 0.83.10 Hermes pin](https://github.com/facebook/react-native/blob/v0.83.10/packages/react-native/sdks/.hermesversion)

## Prior Rust candidate evaluation

Rust library revision `ad4c924720848a26136a56688b70339fe9ea7aba` carries an MIT license. The candidate parser keeps owned copies of instruction data and the original input. It materializes decoded string tables, returns a `Vec<Instruction>` with per-instruction operand vectors, and its formatter constructs a complete `String`. A streaming consumer of the formatter output alone would leave allocations in all of these steps. A single Linux x86-64 probe invocation on the Expo bundle took 0.08 s and peaked at 6,716 KiB RSS while writing 15,881,352 bytes of JSON. [MIT license](https://github.com/SymbioticSec/hermes-decomp/blob/ad4c924720848a26136a56688b70339fe9ea7aba/LICENSE) · [Parser](https://github.com/SymbioticSec/hermes-decomp/blob/ad4c924720848a26136a56688b70339fe9ea7aba/crates/hbc-decomp/src/file/parser/parsing.rs) · [Instruction decoder](https://github.com/SymbioticSec/hermes-decomp/blob/ad4c924720848a26136a56688b70339fe9ea7aba/crates/hbc-decomp/src/file/parser/instructions.rs) · [Formatter](https://github.com/SymbioticSec/hermes-decomp/blob/ad4c924720848a26136a56688b70339fe9ea7aba/crates/hbc-decomp/src/disasm.rs)

The historical probe matched observed instructions on both v96 fixtures. Its exact opcode table also contained the 14 optional Wasm definitions. The probe cross-linked for `aarch64-linux-android` and `x86_64-linux-android` against API 29 with NDK r28c. All ELF load segments reported `0x4000` alignment. The stripped standalone executables were 2,567,136 and 2,638,976 bytes respectively. The app's Kotlin decoder uses DEX and adds no ABI-specific libraries. [Android page-size requirements](https://developer.android.com/guide/practices/page-sizes) · [Hybrid verification](../../docs/HYBRID_CODE.md)

```sh
decoder_pin=ad4c924720848a26136a56688b70339fe9ea7aba
fetch_source SymbioticSec/hermes-decomp "$decoder_pin" 4f4d1bd35c160836a67766cf6bd766a6c7760906db32dd177a950a582360e242
candidate="$scratch/hermes-decomp-$decoder_pin"
cp tools/hermes-parity/decoder_probe.rs "$candidate/crates/hbc-decomp/examples/show_java_parity.rs"
cargo build --locked --release --jobs 2 --manifest-path "$candidate/Cargo.toml" \
    --package hbc-decomp --example show_java_parity > "$scratch/decoder-build.log" 2>&1
python3 tools/hermes-parity/parity.py "$scratch/rn84.hbc" \
    --decoder "$candidate/target/release/examples/show_java_parity" \
    --hbcdump "$scratch/build-$rn84/bin/hbcdump" \
    --bytecode-list "$scratch/hermes-$rn84/include/hermes/BCGen/HBC/BytecodeList.def" \
    --output "$scratch/rust-rn84-parity"

android_tools="$ANDROID_HOME/ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-x86_64/bin"
rustup target add aarch64-linux-android x86_64-linux-android
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$android_tools/aarch64-linux-android29-clang"
export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$android_tools/x86_64-linux-android29-clang"
for abi in aarch64-linux-android x86_64-linux-android; do
    RUSTFLAGS='-C link-arg=-Wl,-z,max-page-size=16384' \
        cargo build --locked --release --jobs 2 --manifest-path "$candidate/Cargo.toml" \
            --package hbc-decomp --example show_java_parity --target "$abi" \
            > "$scratch/build-$abi.log" 2>&1
    "$android_tools/llvm-strip" -o "$scratch/probe-$abi" \
        "$candidate/target/$abi/release/examples/show_java_parity"
    "$android_tools/llvm-readelf" -W -l -d "$scratch/probe-$abi"
    wc -c "$scratch/probe-$abi"
done
```
