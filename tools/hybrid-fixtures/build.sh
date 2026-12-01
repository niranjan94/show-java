#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 2 ]]; then
  echo "Usage: $0 {cordova|ionic-capacitor|nativescript|react-native-text|react-native-hermes} OUTPUT_DIRECTORY" >&2
  exit 2
fi

fixture=$1
case "$fixture" in
  cordova|ionic-capacitor|nativescript|react-native-text) project=$fixture ;;
  react-native-hermes) project=react-native-text ;;
  *) echo "Unknown fixture $fixture" >&2; exit 2 ;;
esac

source_dir=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$2"
output_dir=$(cd "$2" && pwd)
apk="$output_dir/$fixture.apk"
if [[ -e "$apk" ]]; then
  echo "Fixture already exists at $apk" >&2
  exit 2
fi
work_dir=$(mktemp -d "$output_dir/$fixture.XXXXXX")
cp -R "$source_dir/$project/." "$work_dir/"
echo "Build log: $work_dir/build.log"

(
  cd "$work_dir"
  export CI=true
  export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$output_dir/.gradle}"
  export GRADLE_OPTS="${GRADLE_OPTS:-} -Dorg.gradle.daemon=false -Dorg.gradle.workers.max=2"
  pnpm install --frozen-lockfile --ignore-scripts --reporter=append-only

  case "$fixture" in
    cordova)
      node build.cjs
      built=android/app/build/outputs/apk/release/app-release-unsigned.apk
      ;;
    ionic-capacitor)
      pnpm exec vite build
      pnpm exec cap add android
      (cd android && ./gradlew --no-daemon --max-workers=2 assembleRelease)
      built=android/app/build/outputs/apk/release/app-release-unsigned.apk
      ;;
    nativescript)
      keytool -genkeypair -keystore "$work_dir/fixture.p12" -storetype PKCS12 -storepass android \
        -keypass android -alias fixture -dname "CN=Show Java fixture" -keyalg RSA -keysize 2048 -validity 3650
      NS_SKIP_ENV_CHECK=1 pnpm exec ns build android --release --pnpm \
        --key-store-path "$work_dir/fixture.p12" --key-store-password android \
        --key-store-alias fixture --key-store-alias-password android
      built=platforms/android/app/build/outputs/apk/release/app-release.apk
      ;;
    react-native-text|react-native-hermes)
      node prepare.cjs
      use_hermes=false
      if [[ "$fixture" == react-native-hermes ]]; then use_hermes=true; fi
      (
        cd app
        pnpm install --frozen-lockfile --ignore-scripts --reporter=append-only
        cd android
        ./gradlew --no-daemon --max-workers=2 -PreactNativeArchitectures=x86_64 "-PhermesEnabled=$use_hermes" assembleRelease
      )
      built=app/android/app/build/outputs/apk/release/app-release.apk
      ;;
  esac
  python3 "$source_dir/verify.py" "$fixture" "$built" > "$work_dir/manifest.json"
  cp "$built" "$apk"
  cp "$work_dir/manifest.json" "$output_dir/$fixture.json"
) > "$work_dir/build.log" 2>&1

echo "$apk"
