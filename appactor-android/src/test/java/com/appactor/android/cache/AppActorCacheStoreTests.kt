package com.appactor.android.cache

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.models.AppActorVerificationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.Locale
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class AppActorCacheStoreTests {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `cache store saves and loads offerings payload`() {
        val diskStore = AppActorCacheDiskStore(context, tempDirectory("cache-save-load"))
        val manager = AppActorETagManager(diskStore = diskStore, responseVerificationEnabled = false)
        val store = AppActorOfferingsCacheStore(manager)

        store.save(
            payload = """{"hello":"world"}""",
            eTag = "\"etag_123\"",
            verified = true,
        )

        val cached = store.load()

        assertNotNull(cached)
        assertEquals("""{"hello":"world"}""", cached?.payload)
        assertEquals("\"etag_123\"", cached?.eTag)
    }

    @Test
    fun `offerings cache locale safe lookups reject mismatched locales`() {
        val diskStore = AppActorCacheDiskStore(context, tempDirectory("cache-locale-safe"))
        val manager = AppActorETagManager(diskStore = diskStore, responseVerificationEnabled = false)
        val store = AppActorOfferingsCacheStore(manager)

        store.save(
            payload = """{"hello":"world"}""",
            eTag = "\"etag_123\"",
            verified = true,
            preferredLocales = listOf("en-US"),
        )

        assertNotNull(store.loadLocaleCompatible(listOf("en-US")))
        assertNotNull(store.eTag(currentLocales = listOf("en-US")))
        assertNull(store.loadLocaleCompatible(listOf("tr-TR")))
        assertNull(store.eTag(currentLocales = listOf("tr-TR")))
    }

    @Test
    fun `legacy pre-locale raw offerings cache payload is invalidated and cleared`() {
        val directory = tempDirectory("cache-locale-legacy-raw")
        val diskStore = AppActorCacheDiskStore(context, directory)
        val manager = AppActorETagManager(diskStore = diskStore, responseVerificationEnabled = false)
        val store = AppActorOfferingsCacheStore(manager)

        manager.storeFresh(
            resource = AppActorCacheResource.Offerings,
            payload = """{"data":{"offerings":[]}}""",
            eTag = "\"etag_legacy_raw\"",
            verified = true,
        )

        val locale = listOf(Locale.getDefault().toLanguageTag())
        assertNull(store.loadLocaleCompatible(locale))
        assertNull(store.load())
        assertNull(store.eTag(currentLocales = locale))
        assertNull(store.handleNotModified(rotatedETag = "\"etag_rotated\"", currentLocales = locale))
        assertFalse(File(directory, "${AppActorCacheResource.Offerings.cacheKey}.json").exists())
    }

    @Test
    fun `legacy pre-bump v1 wrapped offerings cache payload without schemaVersion is invalidated and cleared`() {
        val directory = tempDirectory("cache-legacy-v1-wrapped")
        val diskStore = AppActorCacheDiskStore(context, directory)
        val manager = AppActorETagManager(diskStore = diskStore, responseVerificationEnabled = false)
        val store = AppActorOfferingsCacheStore(manager)
        val locale = listOf("en-US")

        // Exact shape written by SDK versions prior to cache schemaVersion bump (keyless DTO inside wrapper).
        val legacyWrappedPayload = """{"payload":"{\"data\":{\"offerings\":[]}}","preferredLocales":["en-US"]}"""
        manager.storeFresh(
            resource = AppActorCacheResource.Offerings,
            payload = legacyWrappedPayload,
            eTag = "\"etag_v1\"",
            verified = true,
        )

        assertNull(store.eTag(currentLocales = locale))
        assertFalse(File(directory, "${AppActorCacheResource.Offerings.cacheKey}.json").exists())

        // Re-seed and verify load(), loadLocaleCompatible(), and handleNotModified() also reject and clear it.
        manager.storeFresh(
            resource = AppActorCacheResource.Offerings,
            payload = legacyWrappedPayload,
            eTag = "\"etag_v1\"",
            verified = true,
        )
        assertNull(store.load())
        assertFalse(File(directory, "${AppActorCacheResource.Offerings.cacheKey}.json").exists())

        manager.storeFresh(
            resource = AppActorCacheResource.Offerings,
            payload = legacyWrappedPayload,
            eTag = "\"etag_v1\"",
            verified = true,
        )
        assertNull(store.handleNotModified(rotatedETag = "\"etag_v1_new\"", currentLocales = locale))
        assertFalse(File(directory, "${AppActorCacheResource.Offerings.cacheKey}.json").exists())
    }

    @Test
    fun `offerings cache payload with mismatched schemaVersion is invalidated and cleared`() {
        val directory = tempDirectory("cache-wrong-schema-version")
        val diskStore = AppActorCacheDiskStore(context, directory)
        val manager = AppActorETagManager(diskStore = diskStore, responseVerificationEnabled = false)
        val store = AppActorOfferingsCacheStore(manager)

        val wrongVersionWrapped = """{"payload":"{\"data\":{\"offerings\":[]}}","preferredLocales":["en-US"],"schemaVersion":1}"""
        manager.storeFresh(
            resource = AppActorCacheResource.Offerings,
            payload = wrongVersionWrapped,
            eTag = "\"etag_wrong_version\"",
            verified = true,
        )

        assertNull(store.loadLocaleCompatible(listOf("en-US")))
        assertNull(store.eTag(currentLocales = listOf("en-US")))
        assertFalse(File(directory, "${AppActorCacheResource.Offerings.cacheKey}.json").exists())
    }

    @Test
    fun `offerings cache round-trip persists schemaVersion and preserves package lookupKey`() {
        val directory = tempDirectory("cache-v2-roundtrip")
        val diskStore = AppActorCacheDiskStore(context, directory)
        val manager = AppActorETagManager(diskStore = diskStore, responseVerificationEnabled = false)
        val store = AppActorOfferingsCacheStore(manager)

        val offeringsPayload = """{"data":{"offerings":[{"id":"off_1","lookupKey":"main","isCurrent":true,"packages":[{"id":"pkg_1","packageType":"monthly","lookupKey":"pro_monthly","products":[]}]}]}}"""
        store.save(
            payload = offeringsPayload,
            eTag = "\"etag_v2\"",
            verified = true,
            preferredLocales = listOf("en-US"),
        )

        val rawEntry = requireNotNull(diskStore.load(AppActorCacheResource.Offerings))
        assertTrue(rawEntry.payload.contains("\"schemaVersion\":${AppActorOfferingsCacheStore.CURRENT_SCHEMA_VERSION}"))

        val loaded = store.loadLocaleCompatible(listOf("en-US"))
        assertNotNull(loaded)
        assertEquals(offeringsPayload, loaded?.payload)
        assertEquals("\"etag_v2\"", store.eTag(currentLocales = listOf("en-US")))
    }

    @Test
    fun `not requested entries are served when verification is enabled`() {
        val diskStore = AppActorCacheDiskStore(context, tempDirectory("cache-not-requested"))
        val manager = AppActorETagManager(diskStore = diskStore, responseVerificationEnabled = true)

        manager.storeFresh(
            resource = AppActorCacheResource.Offerings,
            payload = """{"hello":"world"}""",
            eTag = "\"etag_123\"",
            verified = false,
        )

        assertNotNull(
            "NotRequested entries should be served (transitional)",
            manager.eTag(AppActorCacheResource.Offerings),
        )
        assertNotNull(
            "NotRequested entries should be served (transitional)",
            manager.cached(AppActorCacheResource.Offerings),
        )
    }

    @Test
    fun `failed entries are rejected when verification is enabled`() {
        val directory = tempDirectory("cache-failed")
        val diskStore = AppActorCacheDiskStore(context, directory)
        val manager = AppActorETagManager(diskStore = diskStore, responseVerificationEnabled = true)

        diskStore.save(
            entry = AppActorCacheEntry(
                payload = """{"hello":"world"}""",
                eTag = "\"etag_123\"",
                cachedAtMillis = System.currentTimeMillis(),
                responseVerified = false,
                verificationStatus = AppActorVerificationResult.Failed,
            ),
            resource = AppActorCacheResource.Offerings,
        )

        assertNull("Failed entries should be rejected", manager.eTag(AppActorCacheResource.Offerings))
        assertNull("Failed entries should be rejected", manager.cached(AppActorCacheResource.Offerings))
    }

    @Test
    fun `cache disk store deletes corrupt files`() {
        val directory = tempDirectory("cache-corrupt")
        val diskStore = AppActorCacheDiskStore(context, directory)
        val resource = AppActorCacheResource.Offerings
        File(directory, "${resource.cacheKey}.json").writeText("{not-json")

        val loaded = diskStore.load(resource)

        assertNull(loaded)
        assertFalse(File(directory, "${resource.cacheKey}.json").exists())
    }

    @Test
    fun `handle not modified rotates etag and updates freshness`() {
        val diskStore = AppActorCacheDiskStore(context, tempDirectory("cache-304"))
        val manager = AppActorETagManager(diskStore = diskStore, responseVerificationEnabled = false)

        manager.storeFresh(
            resource = AppActorCacheResource.Offerings,
            payload = """{"hello":"world"}""",
            eTag = "\"etag_old\"",
            verified = true,
        )

        Thread.sleep(5)
        val updated = manager.handleNotModified(
            resource = AppActorCacheResource.Offerings,
            rotatedETag = "\"etag_new\"",
        )

        assertEquals("\"etag_new\"", updated?.eTag)
        assertTrue(manager.isFresh(AppActorCacheResource.Offerings, ttlMillis = 1_000))
    }

    @Test
    fun `customer cache resource uses collision resistant hash key`() {
        val first = AppActorCacheResource.Customer("foo/bar").cacheKey
        val second = AppActorCacheResource.Customer("foo?bar").cacheKey

        assertNotEquals(first, second)
        assertTrue(first.startsWith("customer_"))
        assertTrue(second.startsWith("customer_"))
    }

    @Test
    fun `legacy unsigned v1 cache entry is rejected and deleted`() {
        val directory = tempDirectory("cache-legacy")
        val diskStore = AppActorCacheDiskStore(context, directory)
        val resource = AppActorCacheResource.Offerings

        val legacyJson = """{"payload":"{\"data\":{}}","eTag":"\"etag_legacy\"","cachedAtMillis":${System.currentTimeMillis()},"responseVerified":true}"""
        directory.mkdirs()
        File(directory, "${resource.cacheKey}.json").writeText(legacyJson)

        val entry = diskStore.load(resource)

        assertNull(entry)
        assertFalse(File(directory, "${resource.cacheKey}.json").exists())
    }

    @Test
    fun `tampered cache entry hmac or timestamp is rejected and never yields Verified`() {
        val directory = tempDirectory("cache-tampered-hmac")
        val diskStore = AppActorCacheDiskStore(context, directory)
        val resource = AppActorCacheResource.Customer("user_tamper")

        diskStore.save(
            entry = AppActorCacheEntry(
                payload = """{"customer":{}}""",
                eTag = "\"etag_valid\"",
                cachedAtMillis = System.currentTimeMillis(),
                responseVerified = true,
                verificationStatus = AppActorVerificationResult.Verified,
            ),
            resource = resource,
        )
        val file = File(directory, "${resource.cacheKey}.json")
        val raw = file.readText()
        file.writeText(raw.replace("etag_valid", "etag_evil"))

        assertNull(diskStore.load(resource))
        assertFalse(file.exists())
    }

    @Test
    fun `default disk cache stores entries under noBackupFilesDir`() {
        val diskStore = AppActorCacheDiskStore(context)
        val resource = AppActorCacheResource.Offerings
        diskStore.save(
            entry = AppActorCacheEntry(
                payload = """{"hello":"world"}""",
                cachedAtMillis = System.currentTimeMillis(),
                responseVerified = true,
            ),
            resource = resource,
        )

        assertTrue(File(context.noBackupFilesDir, "appactor/http-cache/${resource.cacheKey}.json").exists())
        diskStore.wipe()
    }

    @Test
    fun `clearAllUnverified removes failed and unverified entries`() {
        val directory = tempDirectory("cache-clear-unverified")
        val diskStore = AppActorCacheDiskStore(context, directory)
        val manager = AppActorETagManager(diskStore = diskStore, responseVerificationEnabled = true)

        manager.storeFresh(
            resource = AppActorCacheResource.Offerings,
            payload = """{"verified":"true"}""",
            eTag = "\"etag_v\"",
            verified = true,
        )

        manager.storeFresh(
            resource = AppActorCacheResource.RemoteConfigs("user1"),
            payload = """{"not_requested":"true"}""",
            eTag = "\"etag_nr\"",
            verified = false,
        )

        diskStore.save(
            entry = AppActorCacheEntry(
                payload = """{"failed":"true"}""",
                eTag = "\"etag_f\"",
                cachedAtMillis = System.currentTimeMillis(),
                responseVerified = false,
                verificationStatus = AppActorVerificationResult.Failed,
            ),
            resource = AppActorCacheResource.Customer("failed_user"),
        )

        manager.clearUnverifiedIfNeeded()

        assertNotNull("Verified entry should survive", diskStore.load(AppActorCacheResource.Offerings))
        // Older versions stored unsigned salt-route responses as NotRequested.
        assertNull("NotRequested entry should be deleted", diskStore.load(AppActorCacheResource.RemoteConfigs("user1")))
        assertNull("Failed entry should be deleted", diskStore.load(AppActorCacheResource.Customer("failed_user")))
    }

    @Test
    fun `clearAllUnverified drops the offline catalog with unverified offerings`() {
        val directory = tempDirectory("cache-clear-unverified-offerings")
        val diskStore = AppActorCacheDiskStore(context, directory)
        val manager = AppActorETagManager(diskStore = diskStore, responseVerificationEnabled = true)
        manager.storeFresh(
            resource = AppActorCacheResource.Offerings,
            payload = """{"not_requested":"true"}""",
            eTag = "\"etag_nr\"",
            verified = false,
        )
        AppActorOfflineProductCatalogStore(manager).save(AppActorOfflineProductCatalog())

        manager.clearUnverifiedIfNeeded()

        assertNull(diskStore.load(AppActorCacheResource.Offerings))
        assertNull(diskStore.load(AppActorCacheResource.OfflineProductCatalog))
    }

    private fun tempDirectory(name: String): File {
        val directory = File(context.cacheDir, "tests/$name-${UUID.randomUUID()}")
        directory.mkdirs()
        return directory
    }
}
