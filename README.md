# Show Java

<img src="docs/assets/show-java-logo.png" alt="Show Java logo" width="96">

Show Java is an ad-free, offline APK, JAR, and DEX decompiler for Android 10 and newer. It reconstructs Java source on your device. [Google Play listing](https://play.google.com/store/apps/details?id=com.njlabs.showjava) · [Legacy releases](https://github.com/niranjan94/show-java/releases)

Optional per-app network observation uses a local Android VPN to forward live connections to their original destinations. Connection metadata stays on the device. [Network observation guide](APP_GUIDE.md#observe-an-apps-network-connections)

## Formats and engines

| Input | Decompiler |
|---|---|
| APK and installed apps | JADX 1.5.6 by default, CFR 0.152, or Vineflower 1.12.0 |
| Raw DEX | JADX 1.5.6 |
| JAR | CFR 0.152 by default, JADX 1.5.6, or Vineflower 1.12.0 |

Choose a file through Android's document picker, open or share a supported file from another app, or choose a visible launchable app directly. Show Java processes the base APK and splits currently installed for that app together. For CFR and Vineflower jobs, dex2jar converts APK bytecode to JVM class files in the decompilation worker. Browse the resulting Java in the app and export it as a ZIP to a location you choose.

Result History keeps the newest result and up to nine older results sharing 256 MiB. Open results can defer cleanup. Legacy History can open an existing `show-java/sources` folder in place with a read-only grant.

Full APK resource extraction is deferred, and legacy ODEX files show an unsupported message. Large Vineflower jobs can hit Android's heap ceiling. A failed job preserves your earlier results.

## Build

Use JDK 17, Android SDK 37.1, Android NDK 28.2.13676358, and CMake 3.22.1 from the Android SDK. The Gradle wrapper builds the debug APK and unsigned release bundle. [Build instructions and verification](MODERNIZATION.md#build-the-modern-app)

```sh
./gradlew assembleDebug bundleRelease
```

The Android workflow runs unit tests and debug and release lint on pushes and pull requests for `modernization/compose-ci` and `development`. Successful runs deliver an ARM64 debug APK, an unsigned, minified release bundle, and checksums. Both packages bundle HotSpot. Pushing a `play-internal/<versionCode>` tag signs the release bundle with the Play upload key and publishes it to internal testing. [Play setup and release instructions](.github/PLAY_INTERNAL.md) · [Android workflow](https://github.com/niranjan94/show-java/actions/workflows/android.yml)

Settings includes the privacy policy for offline viewing. [Privacy policy](app/src/main/assets/privacy-policy.txt)

## Contributing to ShowJava

Head over [here](https://github.com/niranjan94/show-java/blob/master/CONTRIBUTING.md) to know more about how to contribute, report bugs and request feature additions.

## Open Source License

Unless explicitly stated otherwise all files in this repository are licensed under the [GNU General Public License v3.0](https://www.gnu.org/licenses/gpl-3.0-standalone.html). All projects **must** properly attribute [The Original Source](https://github.com/niranjan94/show-java). 
    
    Show Java - A java/apk decompiler for android
    Copyright (C) 2019 Niranjan Rajendran

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.

An unmodified copy of the above license text must be included in all forks.

To obtain the software under a different license, please contact [Niranjan Rajendran](https://niranjan.io) at `me <at> niranjan.io`.

## External Credits

1. A Big-Huge Thanks to Lee Benfield ([lee@benf.org](mailto:lee@benf.org)) for his awesome CFR - Class File Reader
2. Panxiaobo ([pxb1988@gmail.com](mailto:pxb1988@gmail.com)) for dex2jar.
3. [Hsiafan](https://github.com/hsiafan/apk-parser) for apk-parser.
4. [Ben Gruver](https://github.com/JesusFreke/) for dexlib2.
5. [skylot](https://github.com/skylot/jadx) for JaDX.
6. [JetBrains](https://github.com/JetBrains) for FernFlower analytical decompiler.
7. [The Vineflower contributors](https://github.com/Vineflower/vineflower) for continuing Fernflower.

> Android, Google Play and the Google Play logo are trademarks of Google LLC.
