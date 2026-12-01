# Android hybrid fixtures

These small apps exercise Android APKs produced by Cordova, Ionic with Capacitor, NativeScript, and React Native with JavaScriptCore or Hermes. The project sources and dependency locks are versioned. Generated APKs and signing keys stay in the output directory. Gradle's cache defaults to `.gradle` under that directory and honors an existing `GRADLE_USER_HOME`.

| Fixture | Pinned framework | Android SDK | JDK |
| --- | --- | --- | --- |
| `cordova` | Cordova Android 13.0.0 | API 34, build tools 34.0.0 | 17 |
| `ionic-capacitor` | Ionic 8.8.2, Capacitor 9.0.0 | API 37 | 21 or newer |
| `nativescript` | NativeScript Android 9.1.0 | API 35, build tools 35.0.1 | 17 |
| `react-native-text` | React Native 0.83.10, JSC 2026004.0.1 | API 36, build tools 36.0.0, NDK 27.1.12297006 | 17 |
| `react-native-hermes` | React Native 0.83.10, Hermes compiler 0.14.1 | API 36, build tools 36.0.0, NDK 27.1.12297006 | 17 |

Use Node.js 24, pnpm 12, and Python 3.11 or newer. Set `ANDROID_HOME` and `JAVA_HOME` to the SDK and JDK for the chosen fixture. Cordova also requires a bootstrap `gradle` on `PATH` to generate its Gradle 8.7 wrapper. The React Native build targets x86_64 for use on a host emulator.

```sh
tools/hybrid-fixtures/build.sh ionic-capacitor /tmp/show-java-hybrid-fixtures
```

Run one fixture build at a time. Each invocation creates a fresh build directory and prints its log path. A successful build publishes `<fixture>.apk` and `<fixture>.json` in the output directory. The JSON lists the APK and relevant archive entries with byte counts and SHA-256 digests. The release APKs are for inspection, with unsigned Cordova and Capacitor outputs and test keys used by NativeScript and React Native.

The Ionic fixture contains generated JavaScript chunks and an adjacent source map. The Cordova fixture uses the upstream Android platform to prepare its WebView runtime and the owned web entry page. The NativeScript fixture uses Webpack and the published Android runtime. The two React Native variants use the same official template, app package ID, and Metro release task. Their `assets/index.android.bundle` entries contain JavaScript text and Hermes bytecode respectively. The [Hermes parity fixtures](../hermes-parity/) cover compiler versions and Expo.

## Release archive checks

The host JVM scanner completed on each fixture APK and the [Expo release fixture](../hermes-parity/#expo-embedded-release). The generated Ionic source map contained 14 sources, including the owned app's embedded JavaScript. Its minified release bundle produced a 2,220-line formatted preview.

| Fixture | Framework evidence | Artifacts | Representative artifact |
| --- | --- | ---: | --- |
| Cordova | Cordova | 3 | `assets/www/cordova.js`, 63,747 bytes |
| Ionic on Capacitor | Ionic and Capacitor | 23 | `assets/public/assets/ionic-DKcQyLX9.js`, 79,295 bytes |
| NativeScript | NativeScript | 8 | `assets/app/bundle.mjs`, 1,846 bytes |
| React Native text | React Native | 1 | `assets/index.android.bundle`, 1,011,564 bytes of UTF-8 |
| React Native Hermes | React Native | 1 | `assets/index.android.bundle`, 931,144 bytes of Hermes v96 |
| Expo embedded update | Expo and React Native | 2 | `assets/index.android.bundle`, 1,025,140 bytes of Hermes v96 |
