package com.appactor.android.models

import java.util.Locale

internal enum class AppActorIntegrationIdentifierScope(val wireValue: String) {
    Install("install"),
    User("user"),
}

public enum class AppActorIntegrationConsentPurpose(public val wireValue: String) {
    Attribution("attribution"),
    Advertising("advertising"),
    AnalyticsIdentity("analytics_identity");

    public companion object {
        public fun fromWireValue(value: String?): AppActorIntegrationConsentPurpose? {
            return entries.firstOrNull { it.wireValue == value }
        }
    }
}

public enum class AppActorIntegrationConsentDecision(public val wireValue: String) {
    Granted("granted"),
    Denied("denied");

    public companion object {
        public fun fromWireValue(value: String?): AppActorIntegrationConsentDecision? {
            return entries.firstOrNull { it.wireValue == value }
        }
    }
}

public enum class AppActorIntegrationEnvironment(public val wireValue: String) {
    Production("production"),
    Sandbox("sandbox");

    public companion object {
        public fun fromWireValue(value: String?): AppActorIntegrationEnvironment? {
            return entries.firstOrNull { it.wireValue == value }
        }
    }
}

/**
 * Developer-settable integration identifiers (16 keys).
 *
 * Excludes device-collector-only keys (`idfa`, `idfv`, `gps_adid`) and server-only keys
 * (`meta_external_id`).
 */
public enum class AppActorIntegrationIdentifier(public val wireValue: String) {
    // Install-scoped identifiers
    AppsFlyerId("appsflyer_id"),
    AdjustAdid("adjust_adid"),
    AppMetricaDeviceId("appmetrica_device_id"),
    SingularDeviceId("singular_device_id"),
    Ga4AppInstanceId("ga4_app_instance_id"),
    AmplitudeDeviceId("amplitude_device_id"),

    // User-scoped identifiers
    AppMetricaProfileId("appmetrica_profile_id"),
    BranchDeveloperIdentity("branch_developer_identity"),
    MetaFbc("meta_fbc"),
    MetaFbp("meta_fbp"),
    Ga4ClientId("ga4_client_id"),
    OneSignalExternalId("onesignal_external_id"),
    BrazeExternalId("braze_external_id"),
    PostHogDistinctId("posthog_distinct_id"),
    MixpanelDistinctId("mixpanel_distinct_id"),
    AmplitudeUserId("amplitude_user_id");

    internal val scopeKind: AppActorIntegrationIdentifierScope
        get() = when (this) {
            AppsFlyerId,
            AdjustAdid,
            AppMetricaDeviceId,
            SingularDeviceId,
            Ga4AppInstanceId,
            AmplitudeDeviceId,
            -> AppActorIntegrationIdentifierScope.Install

            AppMetricaProfileId,
            BranchDeveloperIdentity,
            MetaFbc,
            MetaFbp,
            Ga4ClientId,
            OneSignalExternalId,
            BrazeExternalId,
            PostHogDistinctId,
            MixpanelDistinctId,
            AmplitudeUserId,
            -> AppActorIntegrationIdentifierScope.User
        }

    internal val purpose: AppActorIntegrationConsentPurpose
        get() = when (this) {
            AppsFlyerId,
            AdjustAdid,
            AppMetricaDeviceId,
            SingularDeviceId,
            AppMetricaProfileId,
            BranchDeveloperIdentity,
            -> AppActorIntegrationConsentPurpose.Attribution

            MetaFbc,
            MetaFbp,
            -> AppActorIntegrationConsentPurpose.Advertising

            Ga4AppInstanceId,
            AmplitudeDeviceId,
            Ga4ClientId,
            OneSignalExternalId,
            BrazeExternalId,
            PostHogDistinctId,
            MixpanelDistinctId,
            AmplitudeUserId,
            -> AppActorIntegrationConsentPurpose.AnalyticsIdentity
        }

    internal val maxLength: Int
        get() = when (this) {
            AppsFlyerId,
            AdjustAdid,
            AppMetricaDeviceId,
            SingularDeviceId,
            Ga4AppInstanceId,
            AmplitudeDeviceId,
            MetaFbp,
            Ga4ClientId,
            -> 128

            PostHogDistinctId -> 200

            AppMetricaProfileId,
            BranchDeveloperIdentity,
            OneSignalExternalId,
            BrazeExternalId,
            MixpanelDistinctId,
            AmplitudeUserId,
            -> 256

            MetaFbc -> 512
        }

    internal val maxUtf8Bytes: Int?
        get() = if (this == PostHogDistinctId) 200 else null

    internal val bannedValuesLowercase: Set<String>
        get() = when (this) {
            PostHogDistinctId -> AppActorIntegrationValidation.POSTHOG_BANNED_PLACEHOLDER_IDS
            MixpanelDistinctId -> AppActorIntegrationValidation.MIXPANEL_BANNED_PLACEHOLDER_IDS
            AmplitudeDeviceId,
            AmplitudeUserId,
            -> AppActorIntegrationValidation.AMPLITUDE_BANNED_PLACEHOLDER_IDS
            else -> emptySet()
        }

    public companion object {
        public fun fromWireValue(value: String?): AppActorIntegrationIdentifier? {
            return entries.firstOrNull { it.wireValue == value }
        }
    }
}

internal object AppActorIntegrationEnvironmentResolver {
    fun resolve(
        explicitOverride: AppActorIntegrationEnvironment?,
        configurationEnvironment: AppActorEnvironment,
    ): AppActorIntegrationEnvironment {
        return explicitOverride ?: when (configurationEnvironment) {
            AppActorEnvironment.Production -> AppActorIntegrationEnvironment.Production
            AppActorEnvironment.Sandbox -> AppActorIntegrationEnvironment.Sandbox
        }
    }
}

internal object AppActorIntegrationValidation {
    const val POLICY_VERSION: String = "id-p1"
    const val MAX_CLIENT_SEQ: Long = 9_007_199_254_740_991L
    const val MAX_COMMANDS_PER_BATCH: Int = 50
    const val GPS_ADID_KEY: String = "gps_adid"
    private const val ZERO_UUID: String = "00000000-0000-0000-0000-000000000000"
    private val UUID_PATTERN = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    // Exact parity with appactor-final-api/src/services/integrations/identifiers/registry.ts
    val POSTHOG_BANNED_PLACEHOLDER_IDS: Set<String> = setOf(
        "null",
        "undefined",
        "none",
        "0",
        "anonymous",
        "guest",
        "distinct_id",
        "id",
        "email",
        "true",
        "false",
        "[object object]",
        "nan",
    )

    val MIXPANEL_BANNED_PLACEHOLDER_IDS: Set<String> = setOf(
        ZERO_UUID,
        "anon",
        "anonymous",
        "nil",
        "none",
        "null",
        "<nil>",
        "n/a",
        "na",
        "undefined",
        "unknown",
        "0",
        "-1",
        "true",
        "false",
        "[]",
        "{}",
    )

    val AMPLITUDE_BANNED_PLACEHOLDER_IDS: Set<String> = setOf(
        ZERO_UUID,
        "null",
        "undefined",
        "none",
        "n/a",
        "anonymous",
        "0",
        "-1",
    )

    fun validateIdentifierValue(identifier: AppActorIntegrationIdentifier, raw: String): String {
        if (raw.isEmpty()) {
            throw AppActorError.InvalidConfiguration("Integration identifier '${identifier.wireValue}' must not be empty.")
        }
        if (raw.length > identifier.maxLength) {
            throw AppActorError.InvalidConfiguration(
                "Integration identifier '${identifier.wireValue}' exceeds max length ${identifier.maxLength}.",
            )
        }
        val maxBytes = identifier.maxUtf8Bytes
        if (maxBytes != null && raw.toByteArray(Charsets.UTF_8).size > maxBytes) {
            throw AppActorError.InvalidConfiguration(
                "Integration identifier '${identifier.wireValue}' exceeds max length $maxBytes UTF-8 bytes.",
            )
        }
        if (containsControlFormatOrWhitespace(raw)) {
            throw AppActorError.InvalidConfiguration(
                "Integration identifier '${identifier.wireValue}' must not contain whitespace or control/format characters.",
            )
        }
        if (identifier.bannedValuesLowercase.contains(raw.trim().lowercase(Locale.ROOT))) {
            throw AppActorError.InvalidConfiguration(
                "Integration identifier '${identifier.wireValue}' uses a disallowed placeholder value.",
            )
        }
        return raw
    }

    fun validateIdentifierMap(
        identifiers: Map<AppActorIntegrationIdentifier, String>,
    ): Map<AppActorIntegrationIdentifier, String> {
        if (identifiers.isEmpty()) {
            throw AppActorError.InvalidConfiguration("Integration identifiers map must not be empty.")
        }
        return identifiers.entries.associate { (identifier, rawValue) ->
            identifier to validateIdentifierValue(identifier, rawValue)
        }
    }

    fun validateGpsAdid(raw: String?): String? {
        if (raw.isNullOrEmpty()) return null
        val normalized = raw.lowercase(Locale.ROOT)
        if (normalized == ZERO_UUID) return null
        return normalized.takeIf { UUID_PATTERN.matches(it) }
    }

    private fun containsControlFormatOrWhitespace(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            val charType = Character.getType(codePoint)
            if (charType == Character.CONTROL.toInt() ||
                charType == Character.FORMAT.toInt() ||
                charType == Character.SPACE_SEPARATOR.toInt() ||
                charType == Character.LINE_SEPARATOR.toInt() ||
                charType == Character.PARAGRAPH_SEPARATOR.toInt() ||
                Character.isWhitespace(codePoint)
            ) {
                return true
            }
            index += Character.charCount(codePoint)
        }
        return false
    }
}
