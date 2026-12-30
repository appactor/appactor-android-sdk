package com.appactor.android.managers

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ConsumerRulesTests {
    @Test
    fun noRawNulInAttributeFingerprintSource() {
        val source = File("src/main/java/com/appactor/android/managers/AppActorAttributesManager.kt").readText()
        assertFalse(source.contains('\u0000'))
        assertTrue(source.contains("\\u0000"))
    }

    @Test
    fun noGlobalMetadataRetentionInEitherArtifact() {
        for (rules in listOf(File("consumer-rules.pro"), File("../appactor-plugin/consumer-rules.pro"))) {
            assertFalse(rules.path, rules.readLines().any { it.trimStart().startsWith("-keepattributes") })
        }
    }

    @Test
    fun onlyNarrowAdvertisingIdClientKeepRulesArePresent() {
        val rules = File("consumer-rules.pro").readLines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        assertFalse(rules.any { "PlayDeviceIdentifiers" in it })
        assertFalse(rules.any { "com.google.android.gms.**" in it })
        assertTrue(rules.any { it == "-keep class com.google.android.gms.ads.identifier.AdvertisingIdClient {" })
        assertTrue(rules.any { it == "public static *** getAdvertisingIdInfo(android.content.Context);" })
        assertTrue(rules.any { it == "-keep class com.google.android.gms.ads.identifier.AdvertisingIdClient\$Info {" })
        assertTrue(rules.any { it == "public java.lang.String getId();" })
        assertTrue(rules.any { it == "public boolean isLimitAdTrackingEnabled();" })
    }

    @Test
    fun tinkMissingReferenceWarningsAreSuppressed() {
        val rules = File("consumer-rules.pro").readLines().map { it.trim() }.toSet()
        assertTrue("-dontwarn com.google.errorprone.annotations.**" in rules)
        assertTrue("-dontwarn javax.annotation.**" in rules)
        assertTrue("-dontwarn sun.misc.Unsafe" in rules)
    }
}
