package com.appactor.android.models

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class AppActorAttributesTests {

    @Test
    fun `attribute values encode supported primitive and array types`() {
        assertEquals(JsonPrimitive("hello"), AppActorAttributeValue.string("hello").toJsonElement())
        assertEquals(JsonPrimitive(42.0), AppActorAttributeValue.number(42.0).toJsonElement())
        assertEquals(JsonPrimitive(true), AppActorAttributeValue.bool(true).toJsonElement())
        assertEquals(
            JsonObject(
                mapOf(
                    "value" to JsonPrimitive("1970-01-01T00:00:00.000Z"),
                    "valueType" to JsonPrimitive("date"),
                ),
            ),
            AppActorAttributeValue.date(Date(0)).toJsonElement(),
        )
        assertEquals(
            JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b"))),
            AppActorAttributeValue.stringArray(listOf("a", "b")).toJsonElement(),
        )
    }

    @Test
    fun `a date attribute accepts any Date subclass`() {
        // java.sql.Date#toInstant always throws, so the formatter must not go through it.
        assertEquals(
            JsonPrimitive("1970-01-01T00:00:00.000Z"),
            (AppActorAttributeValue.date(java.sql.Date(0)).toJsonElement() as JsonObject)["value"],
        )
    }

    @Test
    fun `attribute PATCH values state the type of number and boolean arrays`() {
        // The backend would infer string_array for a bare [] and fix the key's definition to it.
        assertEquals(
            JsonObject(mapOf("value" to JsonArray(emptyList()), "valueType" to JsonPrimitive("number_array"))),
            AppActorAttributeValue.numberArray(emptyList()).toAttributePatchElement(),
        )
        assertEquals(
            JsonObject(mapOf("value" to JsonArray(emptyList()), "valueType" to JsonPrimitive("boolean_array"))),
            AppActorAttributeValue.boolArray(emptyList()).toAttributePatchElement(),
        )
        assertEquals(
            JsonObject(
                mapOf(
                    "value" to JsonArray(listOf(JsonPrimitive(1.5))),
                    "valueType" to JsonPrimitive("number_array"),
                ),
            ),
            AppActorAttributeValue.numberArray(listOf(1.5)).toAttributePatchElement(),
        )
        assertEquals(JsonPrimitive("a"), AppActorAttributeValue.string("a").toAttributePatchElement())
        assertEquals(
            JsonArray(listOf(JsonPrimitive(true))),
            AppActorAttributeValue.boolArray(listOf(true)).toJsonElement(),
        )
    }

    @Test
    fun `custom keys reject reserved prefixes, legacy aliases, and ad-id aliases while helpers use kept dollar keys`() {
        assertEquals("favorite_color", AppActorAttributesValidation.normalizeCustomKey(" favorite_color "))
        assertEquals("\$email", AppActorAttributesValidation.normalizeReservedKey("\$email"))

        val dollarFailure = runCatching {
            AppActorAttributesValidation.normalizeCustomKey("\$email")
        }.exceptionOrNull()
        assertTrue(dollarFailure is IllegalArgumentException)

        val appactorFailure = runCatching {
            AppActorAttributesValidation.normalizeCustomKey("appactor.internal")
        }.exceptionOrNull()
        assertTrue(appactorFailure is IllegalArgumentException)

        val integrationFailure = runCatching {
            AppActorAttributesValidation.normalizeCustomKey("integration.adjust_id")
        }.exceptionOrNull()
        assertTrue(integrationFailure is IllegalArgumentException)
        assertFalse(integrationFailure?.message.orEmpty().contains("setIntegrationIdentifier"))

        for (reservedAlias in listOf("appVersion", "platform", "userCountry", "attConsentStatus")) {
            val failure = runCatching {
                AppActorAttributesValidation.normalizeCustomKey(reservedAlias)
            }.exceptionOrNull()
            assertTrue("Expected '$reservedAlias' to be rejected", failure is IllegalArgumentException)
        }

        for (adAlias in listOf(
            "gps_adid", "gaid", "aaid", "aifa", "google_aid", "advertising_id", "ANDROID-ADID",
            "fire_adid", "amid", "amazon_adid", "idfa", "ios_ifa", "ifa",
        )) {
            val failure = runCatching {
                AppActorAttributesValidation.normalizeCustomKey(adAlias)
            }.exceptionOrNull()
            assertTrue("Expected ad alias '$adAlias' to be rejected", failure is IllegalArgumentException)
        }

        for (removedReserved in listOf(
            "\$fcmToken", "\$apnsToken", "\$idfa", "\$idfv", "\$attConsentStatus",
            "\$limitAdTracking", "\$tcString", "\$adUserData", "\$adPersonalization",
            "\$appsflyerId", "\$adjustId", "\$branchId", "\$onesignalId",
        )) {
            val failure = runCatching {
                AppActorAttributesValidation.normalizeReservedKey(removedReserved)
            }.exceptionOrNull()
            assertTrue("Expected removed reserved key '$removedReserved' to be rejected", failure is IllegalArgumentException)
        }

        val longKeyFailure = runCatching {
            AppActorAttributesValidation.normalizeCustomKey("a".repeat(65))
        }.exceptionOrNull()
        assertTrue(longKeyFailure is IllegalArgumentException)

        val invalidCharacterFailure = runCatching {
            AppActorAttributesValidation.normalizeCustomKey("bad key")
        }.exceptionOrNull()
        assertTrue(invalidCharacterFailure is IllegalArgumentException)
    }

    @Test
    fun `queued attribute key allowlist drops removed reserved, integration, and ad-id keys while keeping valid keys`() {
        for (kept in listOf(
            "tier", "favorite_color", "\$email", "\$displayName", "\$phoneNumber",
            "\$bundleId", "\$locale", "\$timezone", "\$platform", "\$deviceModel", "\$appVersion",
        )) {
            assertTrue("Expected '$kept' to be allowed", AppActorAttributesValidation.isAllowedQueuedAttributeKey(kept))
        }
        for (dropped in listOf(
            "\$fcmToken", "\$apnsToken", "\$idfa", "\$idfv", "\$attConsentStatus",
            "\$limitAdTracking", "\$limit_ad_tracking", "\$tcString", "\$adUserData",
            "\$adPersonalization", "\$clientIp", "\$clientUserAgent",
            "\$appsflyerId", "\$adjustId", "\$branchId", "\$firebaseAppInstanceId",
            "\$onesignalId", "\$airshipChannelId", "\$amplitudeId", "\$mixpanelDistinctId",
            "\$posthogDistinctId", "\$customerioId",
            "\$mediaSource", "\$campaign", "\$adGroup", "\$ad", "\$keyword", "\$creative",
            "integration.adjust_id", "INTEGRATION.custom", "attConsentStatus",
            "gps_adid", "gaid", "fire_adid", "amid", "idfa", "ANDROID-ADID",
        )) {
            assertFalse("Expected '$dropped' to be dropped", AppActorAttributesValidation.isAllowedQueuedAttributeKey(dropped))
        }
    }

    @Test
    fun `number values must be finite`() {
        val failure = runCatching {
            AppActorAttributeValue.number(Double.NaN)
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun `values enforce backend scale limits before queueing`() {
        val longStringFailure = runCatching {
            AppActorAttributesValidation.validateValue(AppActorAttributeValue.string("x".repeat(1_025)))
        }.exceptionOrNull()
        assertTrue(longStringFailure is IllegalArgumentException)

        val longArrayFailure = runCatching {
            AppActorAttributesValidation.validateValue(AppActorAttributeValue.stringArray(List(21) { "v$it" }))
        }.exceptionOrNull()
        assertTrue(longArrayFailure is IllegalArgumentException)
    }

    @Test
    fun `profile helpers validate email and phone formats`() {
        assertEquals(Unit, AppActorAttributesValidation.validateEmail("user@example.com"))
        assertEquals(Unit, AppActorAttributesValidation.validatePhoneNumber("+15551234567"))

        assertTrue(
            runCatching { AppActorAttributesValidation.validateEmail("bad-email") }.exceptionOrNull()
                is IllegalArgumentException,
        )
        assertTrue(
            runCatching { AppActorAttributesValidation.validatePhoneNumber("abc") }.exceptionOrNull()
                is IllegalArgumentException,
        )
    }
}
