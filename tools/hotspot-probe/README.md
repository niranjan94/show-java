# Android HotSpot heap probe

This standalone ARM64 app compares the ART heap reported by the Android parent with the heap available to a bundled HotSpot child. Build it on Linux with Python 3.12+, JDK 17+, Android Build Tools 37, the Android 37.1 platform, NDK r28c, and the standalone bundletool JAR.

Prepare a runtime with `python3 tools/hotspot-probe/prepare-runtime.py "$runtime"`. The default is Termux OpenJDK 17.0.21.1. The script checks each upstream archive against a pinned SHA-256 and uses `dpkg-deb` for Termux packages. Select `--provider pojav` to reproduce the first proof with the 2021 Pojav OpenJDK 17 build. Use a 4 KiB device for either runtime. The Termux package includes a 4 KiB-aligned `libandroid-spawn.so`.

The build reads the following files.

```text
runtime/
  jniLibs/arm64-v8a/libjvm.so
  jniLibs/arm64-v8a/lib*.so
  assets/hotspot/lib/modules
  assets/hotspot/...
```

The native directory contains unpacked ARM64 Bionic shared libraries. The assets directory contains the corresponding JDK runtime data. The build adds its own native launcher and synthetic heap test.

```sh
systemd-run --user --scope -p MemoryMax=6G -p MemorySwapMax=0 -p OOMPolicy=kill \
    python3 tools/hotspot-probe/build.py "$runtime" "$scratch/probe" \
    --android-jar "$sdk/platforms/android-37.1/android.jar" \
    --build-tools "$sdk/build-tools/37.0.0" \
    --bundletool "$bundletool" --ndk "$ndk"
```

Point the output at a new directory. The script validates the bundle and creates a debug-signed universal APK from it. You can also use bundletool to build and install device-specific splits from the same bundle. The APK uses legacy native library packaging so the package manager installs the launcher as an executable file. The app copies runtime data into its private directory and links its JDK library paths to the installer-owned binaries.

The launcher calls `JNI_CreateJavaVM` directly. In the Termux child on Android 12 and above, it applies the pointer-tagging compatibility setting normally applied by Termux's Java launcher. [Termux launcher patch](https://github.com/termux/termux-packages/blob/master/packages/openjdk-17/0021-Add-workaround-for-tagged-pointers-on-Android-12.patch)

Launch `com.njlabs.showjava.hotspotprobe/.ProbeActivity` and inspect the `HotspotProbe` Logcat tag. `ART` reports the parent heap ceiling. `CHILD_STARTED` identifies the native subprocess. `VM` reports the child runtime and heap ceiling requested with `-Xmx1024m`. `TOUCHED` begins a ten-second hold after writing a value to every 4 KiB of 640 MiB of Java arrays. `VERIFIED` reports the checksum read back from the same arrays. Success requires `VERIFIED bytes=671088640` and `CHILD_EXIT status=0`.

## App integration

The Gradle build can bundle HotSpot for ARM64. It packages the shared CFR, JADX, and Vineflower adapters in the worker JAR alongside the runtime image. Android extracts the native launcher and shared libraries at installation. Eligible ARM64 devices running Android 12 or newer use HotSpot by default for all three engines when available memory permits it. The app uses ART if HotSpot is unavailable or the worker fails to start.

```sh
python3 tools/hotspot-probe/prepare-runtime.py --headless "$runtime"
./gradlew :app:assembleDebug -PhotspotRuntimeDir="$runtime" -PhotspotNdkDir="$ndk"
```

Use `:app:bundleRelease` with the same Gradle properties to build an Android App Bundle. The `--headless` preparation uses `jlink` from JDK 17 to build a smaller module image from the Termux JMODs. Omit the option to package the full module image. Builds without `hotspotRuntimeDir` run all three engines on ART.

The prebuilt `libandroid-spawn.so` targets 4 KiB pages. Add `--spawn-ndk "$ndk"` to rebuild it from pinned Termux sources with 16 KiB ELF alignment. The rebuild includes the corresponding BSD license in the runtime. For offline preparation, place `posix_spawn.cpp`, `posix_spawn.h` and `LICENSE` from the pinned revision under `libandroid-spawn/` in the archive directory. The rebuilt runtime libraries and launcher pass static 16 KiB ELF alignment checks. Runtime verification on a 16 KiB Android device is pending.
