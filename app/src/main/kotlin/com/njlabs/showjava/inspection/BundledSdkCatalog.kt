package com.njlabs.showjava.inspection

import kotlinx.serialization.Serializable

@Serializable
internal data class BundledSdkInventory(
    val matches: List<BundledSdkMatch>,
    val complete: Boolean,
    val coverage: List<InspectionCoverage> = emptyList(),
)

@Serializable
internal data class BundledSdkMatch(
    val id: String,
    val name: String,
    val vendor: String,
    val purpose: BundledSdkPurpose,
    val evidence: List<BundledSdkEvidence>,
)

@Serializable
internal enum class BundledSdkPurpose { ADVERTISING, ATTRIBUTION, ANALYTICS, CRASH_REPORTING, ERROR_MONITORING }

@Serializable
internal data class BundledSdkEvidence(val partOrdinal: Int, val dexEntry: String, val descriptor: String)

internal data class BundledSdkSignature(
    val id: String,
    val name: String,
    val vendor: String,
    val purpose: BundledSdkPurpose,
    val first: String,
    val second: String,
)

// See docs/bundled-sdk-signatures.md for the released artifacts used to verify the descriptors.
internal val bundledSdkCatalog = listOf(
    BundledSdkSignature(
        "adjust", "Adjust", "Adjust", BundledSdkPurpose.ATTRIBUTION,
        "Lcom/adjust/sdk/Adjust;", "Lcom/adjust/sdk/AdjustConfig;",
    ),
    BundledSdkSignature(
        "firebase-crashlytics", "Firebase Crashlytics", "Google", BundledSdkPurpose.CRASH_REPORTING,
        "Lcom/google/firebase/crashlytics/FirebaseCrashlytics;", "Lcom/google/firebase/crashlytics/CrashlyticsRegistrar;",
    ),
    BundledSdkSignature(
        "google-mobile-ads", "Google Mobile Ads", "Google", BundledSdkPurpose.ADVERTISING,
        "Lcom/google/android/gms/ads/MobileAds;", "Lcom/google/android/gms/ads/AdActivity;",
    ),
    BundledSdkSignature(
        "mixpanel", "Mixpanel", "Mixpanel", BundledSdkPurpose.ANALYTICS,
        "Lcom/mixpanel/android/mpmetrics/MixpanelAPI;", "Lcom/mixpanel/android/mpmetrics/MPConfig;",
    ),
    BundledSdkSignature(
        "sentry-android", "Sentry Android", "Sentry", BundledSdkPurpose.ERROR_MONITORING,
        "Lio/sentry/android/core/SentryAndroid;", "Lio/sentry/android/core/SentryAndroidOptions;",
    ),
)
