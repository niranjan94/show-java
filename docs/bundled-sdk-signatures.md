# Bundled SDK signature sources

Each signature requires both listed class definitions. The descriptors were verified in `classes.jar` inside the corresponding published AAR. The APK scan reads DEX class definitions and records the APK part and DEX member for each match. The catalog covers Android/JVM code and runs locally, without decompilation.

| SDK | Published Android artifact used for verification | Required class definitions |
| --- | --- | --- |
| Adjust | [`com.adjust.sdk:adjust-android:5.4.1`](https://repo.maven.apache.org/maven2/com/adjust/sdk/adjust-android/5.4.1/adjust-android-5.4.1.aar) | `com.adjust.sdk.Adjust`, `com.adjust.sdk.AdjustConfig` |
| Firebase Crashlytics | [`com.google.firebase:firebase-crashlytics:19.4.4`](https://dl.google.com/dl/android/maven2/com/google/firebase/firebase-crashlytics/19.4.4/firebase-crashlytics-19.4.4.aar) | `com.google.firebase.crashlytics.FirebaseCrashlytics`, `com.google.firebase.crashlytics.CrashlyticsRegistrar` |
| Google Mobile Ads | [`com.google.android.gms:play-services-ads-lite:23.6.0`](https://dl.google.com/dl/android/maven2/com/google/android/gms/play-services-ads-lite/23.6.0/play-services-ads-lite-23.6.0.aar) | `com.google.android.gms.ads.MobileAds`, `com.google.android.gms.ads.AdActivity` |
| Mixpanel | [`com.mixpanel.android:mixpanel-android:7.5.0`](https://repo.maven.apache.org/maven2/com/mixpanel/android/mixpanel-android/7.5.0/mixpanel-android-7.5.0.aar) | `com.mixpanel.android.mpmetrics.MixpanelAPI`, `com.mixpanel.android.mpmetrics.MPConfig` |
| Sentry Android | [`io.sentry:sentry-android-core:8.0.0`](https://repo.maven.apache.org/maven2/io/sentry/sentry-android-core/8.0.0/sentry-android-core-8.0.0.aar) | `io.sentry.android.core.SentryAndroid`, `io.sentry.android.core.SentryAndroidOptions` |

The artifact versions document the sources of the signatures. A match identifies bundled SDK code with those class names. The SDK version, initialization, and runtime activity are unknown. Shrinking, relocation, obfuscation, or missing splits can prevent a match.
