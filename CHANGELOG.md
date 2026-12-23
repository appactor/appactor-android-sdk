# Changelog

## 0.0.2

- Added typed integration context API (`AppActorIntegrationIdentifier`, `AppActorIntegrationConsentPurpose`, `AppActorIntegrationConsentDecision`, `AppActorIntegrationEnvironment`) and 5 public suspend methods (`setIntegrationConsent`, `setIntegrationIdentifier`, `setIntegrationIdentifiers`, `clearIntegrationIdentifier`, opt-in `collectDeviceIdentifiers()`).
- Added fail-closed Tink Keystore AEAD encrypted install sessions, proofs, and command queues with nonce-required response signing and an offline-logout narrowing queue.
- Attached `integrationInstallId` non-blockingly on receipt requests while preserving billing `installId` and the existing public ABI (zero breaking changes).
- Added optional reflection-based `AdvertisingIdClient` lookup on `Dispatchers.IO` with narrow ProGuard keep rules, zero new Gradle dependencies, and zero `AD_ID` manifest permission.
- Added `appactor-plugin` bridge support for all 5 integration methods and `options.integration_environment`.

## 0.0.1

Initial release. Android SDK for AppActor subscriptions, purchases and entitlements in Kotlin.
