package com.appactor.android.models

/**
 * Canonical configuration surface for AppActor on Android.
 *
 * Compact configuration options passed to `AppActor.configure`.
 * Advanced runtime overrides stay internal to the SDK.
 */
public class AppActorOptions @JvmOverloads constructor(
    public val logLevel: AppActorLogLevel? = null,
    public val platformInfo: AppActorPlatformInfo? = null,
    public val identityTokenProvider: AppActorIdentityTokenProvider? = null,
) {
    public operator fun component1(): AppActorLogLevel? = logLevel

    public operator fun component2(): AppActorPlatformInfo? = platformInfo

    public operator fun component3(): AppActorIdentityTokenProvider? = identityTokenProvider

    public fun copy(
        logLevel: AppActorLogLevel? = this.logLevel,
        platformInfo: AppActorPlatformInfo? = this.platformInfo,
    ): AppActorOptions = AppActorOptions(
        logLevel = logLevel,
        platformInfo = platformInfo,
        identityTokenProvider = this.identityTokenProvider,
    )

    public fun copy(
        logLevel: AppActorLogLevel?,
        platformInfo: AppActorPlatformInfo?,
        identityTokenProvider: AppActorIdentityTokenProvider?,
    ): AppActorOptions = AppActorOptions(
        logLevel = logLevel,
        platformInfo = platformInfo,
        identityTokenProvider = identityTokenProvider,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AppActorOptions) return false
        return logLevel == other.logLevel &&
            platformInfo == other.platformInfo &&
            identityTokenProvider == other.identityTokenProvider
    }

    override fun hashCode(): Int {
        var result = logLevel?.hashCode() ?: 0
        result = 31 * result + (platformInfo?.hashCode() ?: 0)
        result = 31 * result + (identityTokenProvider?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String {
        val providerState = if (identityTokenProvider != null) "set" else "null"
        return "AppActorOptions(logLevel=$logLevel, platformInfo=$platformInfo, identityTokenProvider=$providerState)"
    }
}

internal fun AppActorOptions.toLegacyOptions(): AppActorConfiguration.Options {
    return AppActorConfiguration.Options(
        logLevel = logLevel,
        verifyResponseSignatures = true,
        requireResponseSignatures = true,
        platformInfo = platformInfo,
        identityTokenProvider = identityTokenProvider,
    )
}
