# Changelog

## 0.1.20

- Avoid resending an unchanged device profile after first launch when custom attributes are still pending. Custom attributes keep their own retries.

## 0.1.19

- Send the device profile and fetch customer info in one signed request on eligible anonymous first launches. Concurrent customer reads share the startup request.
- Keep unconfirmed profile changes queued for retry and reuse the latest device information before the first receipt.

## 0.1.18

- Cross-fade replaced and reset screens over 500 ms. Push and back slide in the appropriate direction for the layout.
- Respect reduced motion, keep bottom sheets separate and prevent outgoing screens from handling input during a transition.

## 0.1.17

- Prioritize media for the first two screens or carousel pages during preload and presentation. Start up to three videos in parallel and continue later downloads in the background.
- Respect carousel state and explicit navigation targets, skip poster requests, and share image transfers across sizes.
- Discard stale previews after a reset, including previews waiting for a cache write.

## 0.1.16

- Limited carousel composition to adjacent pages, released hidden video players, and shared one motion observer per flow.
- Fixed currency precision, prepaid plan comparisons, regional language fallback, and localized TalkBack labels.
- Fixed repeated embedded loads, offscreen back handling and countdown actions, and full-screen Activity opacity.

## 0.1.14

- Play purchases now report a null transaction ID when the order ID is missing or blank. The purchase token remains the original transaction ID.
- Screen purchase events carry package and product identifiers across all outcomes. Queued purchases preserve available entitlements, and restore failures include the SDK error code when available.

## 0.1.13

- Stabilized embedded screen lifecycle handling, user attribute condition evaluation, and retry handling for mixed-offering flows.
- Improved stretched row layouts, nested horizontal scrolling, shadow insets, and sequence playback timing.
- Added two-phase priority-lane media preloading with URL-level image coalescing and upscale guards.

## 0.1.12

- Improved presentation locking, checkout handling, full-area hit-testing, and window inset/IME coordination.
- Enhanced countdown and progress rendering, image EXIF orientation and sizing, text/rich-text rendering, timeline motion, and marquee gestures.

## 0.1.11

- Added embeddable Jetpack Compose screen views (`AppActorScreen`), global `onEvent` callbacks, `dismissOnPurchase`, `dismiss()`, and `isPresenting`.
- Removed deprecated `ScreenHandle` and permission handler APIs and fixed coroutine scope cleanup leaks.

## 0.1.10

- Added dynamic `safeTop`/`safeBottom` element inset support and frame-0 preloaded image caching.

## 0.1.9

- Emitted unregistered `ScreenEvent.CustomAction` events directly through `onEvent`.

## 0.1.8

- Added `requestReview` actions, screen `onAppear` hooks, and post-action navigation support.

## 0.1.7

- Added dynamic paywall binding, onboarding answer binding, carousel and accordion controls, and image focal-point alignment.

## 0.1.6

- Improved blur rendering, carousel navigation, state-bound text updates, accordion state, and divider layout.

## 0.1.5

Cross-platform plugin bridge support for provider JWT authentication (`appactor-plugin`).

- Added `set_identity_token_provider_enabled`, `complete_identity_token_request`, `log_in_with_identity_token`, and the `identity_token_requested` event to `appactor-plugin` for Flutter, React Native, and Capacitor wrappers.

## 0.1.4

Provider JWT authentication, synchronous configuration, and streamlined Compose & Web2App ergonomics.

- Added `AppActorIdentityTokenProvider`, `AppActorOptions.identityTokenProvider`, `AppActor.setIdentityTokenProvider(...)`, and `AppActor.logInWithIdentityToken()` with dual-header authentication (`X-API-Key` + `Authorization: Bearer <jwt>`) and single-retry `401` token refresh.
- Made `AppActor.configure(...)` synchronous (`@JvmOverloads`) so it can be called directly from `Application.onCreate()` without launching a coroutine.
- Added safe `Intent` web-purchase redemption helpers: `AppActor.parseAsWebPurchaseRedemption(intent, matching)` and `AppActor.redeemWebPurchase(intent, matching)`.
- Added `AppActorUI.presentPlacementIfNeeded(...)` and the `PresentAppActorScreenIfNeeded(...)` Jetpack Compose helper.

## 0.1.3

Faster screen media loading, automatic telemetry flushing, and UI polish.

- Added flow media preloading and background placement warmup for remote images and MP4 videos.
- Added a bounded 75 MiB on-disk LRU cache for remote MP4 videos and moved video player release off the main thread.
- Added automatic telemetry flushes on app backgrounding and network recovery.
- Persisted local targeting attributes across launches while preserving pending attribute overrides.
- Polished RTL layout, accessibility labels, sequence playback, picker scrolling, checkout period formatting, and expanded built-in UI localization to 17 locales.

## 0.1.2

Streamlined startup logging.

- Logged SDK version and masked API key suffix (`...XXXX`) at `info` level once local `configure(...)` completes.
- Added a single `info`-level startup timing summary (`Ready in X ms (configure: X ms · api: X ms · billing: X ms)`) when background startup finishes.

## 0.1.1

Consolidated the Android SDK into 3 Maven Central artifacts (`appactor-android`, `appactor-ui`, `appactor-plugin`).

- Folded `appactor-screens` into `appactor-ui` with internal visibility so the public API surface of `appactor-android` and `appactor-ui` remains unchanged.
- Folded `appactor-ui-plugin` into `appactor-plugin` for a single unified billing and modal UI bridge dependency.
- Tightened UI bridge parameter validation for integral floating-point timeouts (for example `1000.0`), strict date attribute object keys, blank optional `action_id` rejection, and trimmed custom action names while preserving exact correlation ID matching.

## 0.1.0

Initial public release of the AppActor Android SDK.

- In-app purchases, subscriptions, entitlements, offerings, and durable offline receipt retry queue for Google Play Billing.
- Customer identity management, attributes, profile context, and optional typed integration context (`setIntegrationConsent`, `setIntegrationIdentifier`, `setIntegrationIdentifiers`, `clearIntegrationIdentifier`, `collectDeviceIdentifiers`).
- Web purchase redemption (`redeemWebPurchase`) with single-execution write semantics and `Expired` result handling.
- Ed25519 response signature verification and encrypted local session/proof storage.
- Remote screens and placements support (`appactor-screens`, `appactor-ui`) and cross-platform bridge (`appactor-plugin`).
