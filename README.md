<h1 align="center" style="border-bottom: none">
<b>
    <a href="https://appactor.com">
        AppActor
    </a>
</b>
<br>In-App Purchase Infrastructure
<br>for Android
</h1>

<p align="center">
<a href="https://github.com/appactor/appactor-android-sdk/blob/main/LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg"></a>
<img src="https://img.shields.io/badge/Android-26%2B-green.svg">
<img src="https://img.shields.io/badge/Kotlin-2.0%2B-purple.svg">
</p>

AppActor handles in-app purchases, subscriptions, and entitlements so you can focus on building your app.

## Installation

Add `mavenCentral()` to your dependency repositories. Then add the [AppActor Android SDK](https://central.sonatype.com/artifact/com.appactor.sdk/appactor-android/0.0.3) in your app module.

```kotlin
dependencies {
    implementation("com.appactor.sdk:appactor-android:0.0.3")
}
```

The Flutter, React Native and Capacitor bridges use `com.appactor.sdk:appactor-plugin:0.0.3`, which pulls in the core library. Native Android apps only need `appactor-android`.

If migrating from the older `com.appactor` group, replace its dependency in Gradle. Using both groups in one app can cause duplicate classes. Keep your existing Kotlin imports and application ID.

## API usage

Use `offering(key)` for a single offering and `experiment(key)` for a typed experiment. Pass an `AppActorPackage` to `purchase`. A successful `logOut()` returns Unit. Read customer and purchase timestamps directly as nullable `java.time.Instant` values.

## Quick Start

```kotlin
// Configure once (non-blocking: loads local identity & verified disk cache synchronously,
// then runs startup sync & refresh asynchronously in the background).
AppActor.shared.configure(
    context = applicationContext,
    apiKey = "pk_YOUR_API_KEY",
)

// Fetch offerings (keys in offerings.all are offering.offeringKey)
val offerings = AppActor.shared.offerings()

// Make a purchase (pass upgrade/downgrade options directly to purchase)
when (val result = AppActor.shared.purchase(activity, offerings.current?.monthly!!)) {
    is AppActorPurchaseResult.Success -> {
        val isPremium = result.customerInfo.hasActiveEntitlement("premium")
    }
    is AppActorPurchaseResult.Queued -> {
        // Offline or transient backend failure: purchase receipt is durably queued for retry.
    }
    AppActorPurchaseResult.Pending -> Unit
    AppActorPurchaseResult.Cancelled -> Unit
}

// Check entitlements
val info = AppActor.shared.getCustomerInfo()
val isPremium = info.hasActiveEntitlement("premium")
```

## Offerings & Experiments

```kotlin
// All offerings, or one by its offering key (the dashboard "lookup key")
val offerings = AppActor.shared.offerings()
offerings.current                          // the current offering (or experiment target override)
offerings.allOfferings                     // List<AppActorOffering>, current first
offerings["onboarding"]                    // by offeringKey
val onboarding = AppActor.shared.offering("onboarding")   // fetch + lookup in one call

// Evaluate an experiment (uses 5-minute batch cache or fetches, auto-reporting explicit exposures)
val paywall = AppActor.shared.experiment("paywall_test")
if (paywall.isVariant("annual_first")) {
    showAnnualFirst()
}
paywall.variantKey                         // "control", "annual_first", … or null when not enrolled

val showOnboarding = AppActor.shared.experiment("has_onboard").boolValue(defaultValue = true)
val title = AppActor.shared.experiment("onboarding_flow")["title"]?.stringValue ?: "Welcome"
```

## Payment Restore & Retry Policy

`configure()` returns immediately once the local user identity and verified local caches are loaded,
then runs billing warmup, webhook-less Play purchase reconciliation, and customer refresh in the
background. Foreground returns perform throttled Play purchase snapshot syncing for renewals,
auto-renew changes, and lapsed subscriptions. It does not perform a user-visible Google Play restore flow.

Initialize AppActor only from your app's main process. The SDK maintains local
receipt queue and posted-ledger state on disk and assumes a single AppActor
runtime is writing that state. Apps that declare services or other Android
processes should guard `configure()` with their own main-process check.

For anonymous users, an app reinstall creates a new local AppActor user unless
your app passes a stable `appUserId`. To recover previous Play Store purchases
after reinstall, call `syncPurchases()` from your own account recovery flow or
show a user-triggered restore button that calls `restorePurchases()`.

Apps with their own account system should configure AppActor with the same stable
`appUserId` for that account on every install. That keeps entitlements attached to
the account and avoids relying on restore as the primary identity mechanism.

Consumable, token, and credit products should be granted only after your backend
accepts the receipt and AppActor returns `AppActorPurchaseResult.Success`.
Offline or retryable receipt failures return `AppActorPurchaseResult.Queued` and
remain durably scheduled (including via OS `JobScheduler` + connectivity callbacks)
without being consumed or marked as final backend credit grants.

## Customer Attributes & Profile Context

`setAttributes()` is for developer-defined custom attributes. Custom keys cannot
start with `$`, `appactor.`, or `integration.`; pass a `null` map value, or call
`unsetAttribute()`, to remove a custom attribute. Use `setEmail()`,
`setDisplayName()`, and `setPhoneNumber()` for standard profile fields.

System profile context is collected automatically during `configure()`. The SDK
sends canonical `$...` profile keys such as app version, SDK version, locale,
timezone, platform, and device model into profile-current storage instead of the
custom attributes list.

## Documentation

Visit [appactor.com/docs](https://appactor.com/docs) for full documentation.

## Contributing

- Open an issue for bug reports or feature requests
- Email us at [sdk@appactor.com](mailto:sdk@appactor.com)

## License

MIT License. See [LICENSE](LICENSE) for details.
