#!/usr/bin/env bash
set -euo pipefail

source_dir="$(cd "$(dirname "$0")" && pwd)"
sdk="${ANDROID_HOME:?Set ANDROID_HOME to your Android SDK}"
build_tools="$sdk/build-tools/37.0.0"
android="$sdk/platforms/android-34/android.jar"
output="${1:?Pass a new output directory}"
mkdir "$output"
cd "$output"
mkdir classes dex assets
python3 - <<'PY'
import zipfile

with zipfile.ZipFile("assets/fixture.apk", "w") as apk:
    apk.writestr("assets/public/from-share.js", 'function shareFixture() { return "shared"; }\n')
PY
javac --release 11 -classpath "$android" -d classes "$source_dir"/src/org/showjava/verification/*.java
"$build_tools/d8" --lib "$android" --min-api 29 --output dex classes/org/showjava/verification/*.class
"$build_tools/aapt2" link -I "$android" --manifest "$source_dir/AndroidManifest.xml" -A assets -o fixture.apk
python3 - <<'PY'
import zipfile

with zipfile.ZipFile("fixture.apk", "a") as apk:
    apk.write("dex/classes.dex", "classes.dex")
PY
"$build_tools/zipalign" -f 4 fixture.apk aligned.apk
keytool -genkeypair -alias fixture -dname 'CN=Local hybrid verification' -keyalg RSA -keysize 2048 \
    -validity 30 -storetype PKCS12 -keystore fixture.p12 -storepass fixture-only -noprompt
"$build_tools/apksigner" sign --ks fixture.p12 --ks-pass pass:fixture-only --v4-signing-enabled false \
    --out hybrid-device-probe.apk aligned.apk
