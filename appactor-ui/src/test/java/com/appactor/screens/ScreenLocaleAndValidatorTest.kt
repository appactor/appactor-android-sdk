package com.appactor.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenLocaleAndValidatorTest {

    @Test
    fun `locale resolver matches 50-language closed table and canonical rules`() {
        assertEquals(50, ScreenLocaleResolver.supportedLanguages.size)

        assertEquals(ResolvedScreenLocale("de", ScreenTextDirection.LTR), ScreenLocaleResolver.resolve(listOf("de-AT")))
        assertEquals(ResolvedScreenLocale("de", ScreenTextDirection.LTR), ScreenLocaleResolver.resolve(listOf("de_DE")))
        assertEquals(ResolvedScreenLocale("no", ScreenTextDirection.LTR), ScreenLocaleResolver.resolve(listOf("nb-NO")))
        assertEquals(ResolvedScreenLocale("zh-Hans", ScreenTextDirection.LTR), ScreenLocaleResolver.resolve(listOf("zh-CN")))
        assertEquals(ResolvedScreenLocale("zh-Hans", ScreenTextDirection.LTR), ScreenLocaleResolver.resolve(listOf("zh-SG")))
        assertEquals(ResolvedScreenLocale("zh-Hant", ScreenTextDirection.LTR), ScreenLocaleResolver.resolve(listOf("zh-TW")))
        assertEquals(ResolvedScreenLocale("zh-Hant", ScreenTextDirection.LTR), ScreenLocaleResolver.resolve(listOf("zh-HK")))
        assertEquals(ResolvedScreenLocale("pt-PT", ScreenTextDirection.LTR), ScreenLocaleResolver.resolve(listOf("pt-PT")))
        assertEquals(ResolvedScreenLocale("pt-BR", ScreenTextDirection.LTR), ScreenLocaleResolver.resolve(listOf("pt")))
        assertEquals(ResolvedScreenLocale("en-US", ScreenTextDirection.LTR), ScreenLocaleResolver.resolve(listOf("en")))
        assertEquals(ResolvedScreenLocale("es-ES", ScreenTextDirection.LTR), ScreenLocaleResolver.resolve(listOf("es")))
        assertEquals(ResolvedScreenLocale("fr-FR", ScreenTextDirection.LTR), ScreenLocaleResolver.resolve(listOf("fr")))
        assertEquals(ResolvedScreenLocale("ar", ScreenTextDirection.RTL), ScreenLocaleResolver.resolve(listOf("ar")))
        assertEquals(ResolvedScreenLocale("he", ScreenTextDirection.RTL), ScreenLocaleResolver.resolve(listOf("he-IL")))
        assertEquals(ResolvedScreenLocale("he", ScreenTextDirection.RTL), ScreenLocaleResolver.resolve(listOf("iw_IL")))
        assertEquals(ResolvedScreenLocale("he", ScreenTextDirection.RTL), ScreenLocaleResolver.resolve(listOf("iw-IL")))
        assertEquals(ResolvedScreenLocale("id", ScreenTextDirection.LTR), ScreenLocaleResolver.resolve(listOf("in_ID")))
        assertEquals(ResolvedScreenLocale("fr-FR", ScreenTextDirection.LTR), ScreenLocaleResolver.resolve(listOf("fr-BE")))
        assertEquals(ResolvedScreenLocale("es-ES", ScreenTextDirection.LTR), ScreenLocaleResolver.resolve(listOf("es-AR")))
        assertEquals(ResolvedScreenLocale("pt-BR", ScreenTextDirection.LTR), ScreenLocaleResolver.resolve(listOf("pt-AO")))
        assertEquals(ResolvedScreenLocale("en-US", ScreenTextDirection.LTR), ScreenLocaleResolver.resolve(listOf("en-NZ")))
        assertEquals(ResolvedScreenLocale("ur", ScreenTextDirection.RTL), ScreenLocaleResolver.resolve(listOf("ur")))
        assertEquals(ResolvedScreenLocale("en-US", ScreenTextDirection.LTR), ScreenLocaleResolver.resolve(listOf("xx-YY")))
        assertEquals("zh-Hans", ScreenLocaleResolver.resolve(listOf("zh-Hans-TW")).language)
        assertEquals("zh-Hant", ScreenLocaleResolver.resolve(listOf("ZH_hant_CN")).language)
    }

    @Test
    fun `regional fallbacks take priority over the next preferred language`() {
        fun resolve(tag: String, vararg available: String) =
            ScreenLocaleResolver.resolve(listOf(tag, "tr"), available.toSet() + "tr").language

        assertEquals("es-MX", resolve("es_MX", "es-ES", "es-MX"))
        assertEquals("es-ES", resolve("es-MX", "es-ES"))
        assertEquals("es-419", resolve("es-419", "es-419", "es-MX", "es-ES"))
        assertEquals("es-MX", resolve("es-419", "es-ES", "es-MX"))
        assertEquals("es-ES", resolve("es-419", "es-ES"))
        assertEquals("fr-FR", resolve("fr-CA", "fr-FR"))
        assertEquals("pt-BR", resolve("pt-PT", "pt-BR"))
        assertEquals("en-US", resolve("en-GB", "en-US"))
        assertEquals("tr", resolve("en-GB", "en-AU"))
    }

    @Test
    fun `packBaseUrl rejects insecure, userinfo, query, and fragment`() {
        assertNotNull(ScreenPackValidator.validatePackBaseUrl("https://cdn.example.com"))
        assertNotNull(ScreenPackValidator.validatePackBaseUrl("https://cdn.example.com/root/"))
        assertNull(ScreenPackValidator.validatePackBaseUrl("http://cdn.example.com"))
        assertNull(ScreenPackValidator.validatePackBaseUrl("http://127.0.0.1:8080", allowInsecureLocalhost = false))
        assertNotNull(ScreenPackValidator.validatePackBaseUrl("http://127.0.0.1:8080", allowInsecureLocalhost = true))
        assertNotNull(ScreenPackValidator.validatePackBaseUrl("http://localhost:8080", allowInsecureLocalhost = true))
        assertNull(ScreenPackValidator.validatePackBaseUrl("https://user:pass@cdn.example.com"))
        assertNull(ScreenPackValidator.validatePackBaseUrl("https://@cdn.example.com"))
        assertNull(ScreenPackValidator.validatePackBaseUrl("https://cdn.example.com?foo=1"))
        assertNull(ScreenPackValidator.validatePackBaseUrl("https://cdn.example.com?"))
        assertNull(ScreenPackValidator.validatePackBaseUrl("https://cdn.example.com#frag"))
        assertNull(ScreenPackValidator.validatePackBaseUrl("https://cdn.example.com#"))
    }

    @Test
    fun `r2Key rejects traversal and non-canonical keys`() {
        val validKey = "packs/v1/${"a".repeat(32)}/${"0".repeat(64)}.json.gz"
        assertTrue(ScreenPackValidator.validateR2Key(validKey))
        assertFalse(ScreenPackValidator.validateR2Key("packs/v1/../${"a".repeat(32)}/${"0".repeat(64)}.json.gz"))
        assertFalse(ScreenPackValidator.validateR2Key("packs/v1/${"a".repeat(32)}/${"0".repeat(64)}.json"))
        assertFalse(ScreenPackValidator.validateR2Key("packs/v1/${"A".repeat(32)}/${"0".repeat(64)}.json.gz"))
        assertFalse(ScreenPackValidator.validateR2Key("packs/v2/${"a".repeat(32)}/${"0".repeat(64)}.json.gz"))
        assertNull(ScreenPackValidator.buildPackUrl("https://cdn.example.com", "../secret.json.gz"))
    }

    @Test
    fun `semver and capability checks fail closed`() {
        assertTrue(ScreenPackValidator.isSdkVersionCompatible("0.0.1", "0.1.0"))
        assertTrue(ScreenPackValidator.isSdkVersionCompatible("0.1.0", "0.1.0"))
        assertFalse(ScreenPackValidator.isSdkVersionCompatible("0.1.1", "0.1.0"))
        assertFalse(ScreenPackValidator.isSdkVersionCompatible("1.0", "0.1.0"))
        assertTrue(ScreenPackValidator.areCapabilitiesSupported(listOf("motion@1")))
        assertFalse(ScreenPackValidator.areCapabilitiesSupported(listOf("motion@1", "future@9")))
        assertEquals(com.appactor.android.api.AppActor.sdkVersion, ScreenPackValidator.DEFAULT_SDK_VERSION)
    }
}
