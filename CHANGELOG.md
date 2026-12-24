# Changelog

## 0.0.3

- Added parameterless `AppActorWebPurchaseRedemptionResult.Expired` (`404` with `error.code == "redemption_token_expired"`), mapped to `"expired"` in `appactor-plugin`. **Breaking for exhaustive `when` expressions** over `AppActorWebPurchaseRedemptionResult`.
- Switched `redeemWebPurchase` to single-execution `executeWrite` with snapshot/identity guards on POST, error mapping, follow-up refresh, and fallback publication so identity transitions never trigger a second POST or publish stale customer info.
- Marked the Stripe redemption POST body `isOneShot() = true` (in-memory `ByteArray` so request-binding signatures still verify) to prevent OkHttp and nonce-replay `409` retries from resending a redemption token.
- Sent an internal, in-memory 32-byte URL-safe base64 `retryKey` per `(session, epoch, appUserId, token)` cleared on identity transitions (`logIn`, `logOut`, `reset`).

## 0.0.2

- Added typed integration context API (`AppActorIntegrationIdentifier`, `AppActorIntegrationConsentPurpose`, `AppActorIntegrationConsentDecision`, `AppActorIntegrationEnvironment`) and 5 public suspend methods (`setIntegrationConsent`, `setIntegrationIdentifier`, `setIntegrationIdentifiers`, `clearIntegrationIdentifier`, opt-in `collectDeviceIdentifiers()`).
- Added fail-closed Tink Keystore AEAD encrypted install sessions, proofs, and command queues with nonce-required response signing and an offline-logout narrowing queue.
- Attached `integrationInstallId` non-blockingly on receipt requests while preserving billing `installId` and the existing public ABI (zero breaking changes).
- Added optional reflection-based `AdvertisingIdClient` lookup on `Dispatchers.IO` with narrow ProGuard keep rules, zero new Gradle dependencies, and zero `AD_ID` manifest permission.
- Added `appactor-plugin` bridge support for all 5 integration methods and `options.integration_environment`.

## 0.0.1

Initial release. Android SDK for AppActor subscriptions, purchases and entitlements in Kotlin.
