# Show Java Pro restoration

The modern app restores existing one-time Pro purchases. The legacy Pro benefit was ad removal. The modern app has no ads and offers restoration only. The Pro dialog shows the entitlement status and offers a manual restore. The app also reconciles on launch, on resume, and when Play reports purchase updates. [Play Billing integration](https://developer.android.com/google/play/billing/integrate)

## Build configuration

Supply both settings in the release environment using Gradle properties or their environment variable equivalents. When both forms are set for a setting, the Gradle property takes precedence. An absent or invalid setting disables billing, including any verifier request. The legacy code reads a sample SKU and backend when local keys are missing, and can write a Pro flag before verification succeeds. The modern app uses a separate, no-backup store and never reads that flag.

| Gradle property | Environment variable | Value |
| --- | --- | --- |
| `showjava.pro.productId` | `SHOWJAVA_PRO_PRODUCT_ID` | The confirmed one-time, non-consumable Pro product ID for `com.njlabs.showjava` |
| `showjava.pro.verifierUrl` | `SHOWJAVA_PRO_VERIFIER_URL` | The confirmed HTTPS verifier endpoint, including its path, without user information, a query, or a fragment |

Both values are embedded in the APK. Keep service account credentials and any backend authentication secrets on the server. Billing Library 9.1.0 is pinned in the app module. Google lists August 31, 2028 as the deadline to submit new apps and updates with version 9. [Release notes](https://developer.android.com/google/play/billing/release-notes) · [Version deadlines](https://developer.android.com/google/play/billing/deprecation-faq)

## Verifier contract

The client sends an HTTPS `POST` with `Content-Type: application/json`. The body has exactly `packageName`, `productId`, and `token` string fields. The verifier uses server-side Google Play credentials to look up the token, checks that it covers the expected app and product and represents a completed, valid entitlement, and responds with HTTP `200` and a JSON object containing `packageName`, `productId`, and `status` strings. The package and product must match the request. [Verify purchases](https://developer.android.com/google/play/billing/security) · [One-time purchase lookup](https://developers.google.com/android-publisher/api-ref/rest/v3/purchases.productsv2/getproductpurchasev2)

Return `verified` for a completed valid purchase, `not_owned` for a definitive invalid or revoked entitlement, and a non-`200` status for transient failures such as Play API timeouts or credential errors. A Play purchase still pending must never return `verified`. The client treats an unrecognized or invalid response, a redirect, or a transport failure as inconclusive. The legacy `isPurchased` and `orderId` response alone cannot grant entitlement in the modern client. Confirm or adapt the real verifier to this contract before enabling the build.

A verified entitlement is saved before acknowledgement, using a purchase-token fingerprint scoped to the package, product, and verifier endpoint. Rotating any of these values requires a fresh verification. Failed queries and inconclusive verification preserve the last verified entitlement in a build with the same configuration. A successful inventory showing no applicable completed purchase, or a definitive denial of the cached token, clears it. An unrelated purchase update cannot clear it. The client acknowledges only verified, unacknowledged purchases and can retry on the next reconciliation. Google recommends server-side acknowledgement when available. Confirm who owns acknowledgement and its retry path in production. [Purchase processing](https://developer.android.com/google/play/billing/integrate#process) · [Billing security](https://developer.android.com/google/play/billing/security)

## Release verification still required

- Confirm the exact historical non-consumable SKU and its availability for restoration in the existing Play listing. Confirm the deployed verifier, its contract, its Play API authorization and revocation handling, and the acknowledgement path.
- Confirm Play App Signing lineage and the highest Play `versionCode`. Verify a same-signature update from the legacy app to the modern app. [App signing](https://developer.android.com/studio/publish/app-signing)
- Use a Play-enabled test environment with an account that owns legacy Pro. Test automatic and manual restore after upgrade and clean install. Exercise another Play account with no entitlement, pending-to-completed and canceled payment, acknowledgement, refunded and revoked purchases, Play and verifier outages, and offline restart after successful verification. Check that a legacy cached flag by itself grants nothing. [Play Billing testing](https://developer.android.com/google/play/billing/test)

Run the local fake billing and verifier-contract tests with `./gradlew :app:testDebugUnitTest`. The tests use synthetic purchase records and perform no Play or verifier network requests.
