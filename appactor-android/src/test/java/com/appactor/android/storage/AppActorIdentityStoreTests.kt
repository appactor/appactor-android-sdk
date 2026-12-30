package com.appactor.android.storage

import android.content.Context
import android.util.AtomicFile
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AppActorIdentityStoreTests {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.appActorPreferences("appactor_identity")
            .edit()
            .clear()
            .apply()
    }

    @Test
    fun `identity store persists install and user ids`() {
        val firstStore = AppActorSharedPrefsIdentityStore(context)
        val installId = firstStore.installId
        val appUserId = firstStore.ensureAppUserId()
        firstStore.setLastRequestId("req_123")

        val secondStore = AppActorSharedPrefsIdentityStore(context)

        assertEquals(installId, secondStore.installId)
        assertEquals(appUserId, secondStore.currentAppUserId)
        assertEquals("req_123", secondStore.lastRequestId)
    }

    @Test
    fun `ensure app user id is stable once generated`() {
        val store = AppActorSharedPrefsIdentityStore(context)

        val first = store.ensureAppUserId()
        val second = store.ensureAppUserId()

        assertEquals(first, second)
        assertTrue(first.startsWith("appactor-anon-"))
    }

    @Test
    fun `resolve app user id preserves explicit non empty formatting`() {
        val store = AppActorSharedPrefsIdentityStore(context)

        val resolved = store.resolveAppUserId(" user_android_123 ")

        assertEquals(" user_android_123 ", resolved)
        assertEquals(" user_android_123 ", store.currentAppUserId)
    }

    @Test
    fun `blank appUserId is rejected while null remains anonymous`() {
        listOf("", "   ", "\t\n").forEach { blank ->
            val configError = runCatching {
                AppActorConfiguration(context = context, apiKey = "pk_test_123", appUserId = blank)
            }.exceptionOrNull()
            assertTrue("expected InvalidConfiguration for blank='$blank'", configError is AppActorError.InvalidConfiguration)

            val store = AppActorSharedPrefsIdentityStore(context)
            val storeError = runCatching { store.resolveAppUserId(blank) }.exceptionOrNull()
            assertTrue("expected InvalidConfiguration in store for blank='$blank'", storeError is AppActorError.InvalidConfiguration)
        }

        val anonConfig = AppActorConfiguration(context = context, apiKey = "pk_test_123", appUserId = null)
        assertNull(anonConfig.appUserId)
        val anonId = AppActorSharedPrefsIdentityStore(context).resolveAppUserId(anonConfig.appUserId)
        assertTrue(anonId.startsWith("appactor-anon-"))
    }

    @Test
    fun `a configured placeholder id resolves to an anonymous user`() {
        val store = AppActorSharedPrefsIdentityStore(context)
        val configuration = AppActorConfiguration(context = context, apiKey = "pk_test_123", appUserId = "null")

        val resolved = store.resolveAppUserId(configuration.appUserId)

        assertTrue(resolved.startsWith("appactor-anon-"))
        assertEquals(resolved, store.currentAppUserId)
    }

    @Test
    fun `a placeholder id after a signed in session resolves to an anonymous user`() {
        val store = AppActorSharedPrefsIdentityStore(context)
        store.resolveAppUserId("alice")

        val resolved = store.resolveAppUserId("null")

        assertTrue(resolved.startsWith("appactor-anon-"))
        assertEquals(resolved, store.currentAppUserId)
        assertEquals(resolved, store.resolveAppUserId("undefined"))
    }

    @Test
    fun `resolve app user id rejects a malformed id`() {
        val store = AppActorSharedPrefsIdentityStore(context)

        val error = runCatching { store.resolveAppUserId("tenant/user_1") }.exceptionOrNull()

        assertTrue(error is AppActorError.InvalidConfiguration)
        assertNull(store.currentAppUserId)
    }

    @Test
    fun `ensure app user id replaces a stored id the backend rejects`() {
        val store = AppActorSharedPrefsIdentityStore(context)
        store.setAppUserId("undefined")

        val resolved = store.ensureAppUserId()

        assertTrue(resolved.startsWith("appactor-anon-"))
        assertEquals(resolved, store.currentAppUserId)
    }

    @Test
    fun `clear identity preserves install id`() {
        val store = AppActorSharedPrefsIdentityStore(context)
        val installId = store.installId
        store.ensureAppUserId()

        store.clearIdentity()

        val reloaded = AppActorSharedPrefsIdentityStore(context)
        assertEquals(installId, reloaded.installId)
        assertEquals(null, reloaded.currentAppUserId)
        assertNotEquals("", installId)
    }

    @Test
    fun `purchases under the folded anonymous id are the current user's until clear identity`() {
        val store = AppActorSharedPrefsIdentityStore(context)
        store.setAppUserId("user_folded")
        store.setFoldedAppUser(AppActorFoldedAppUser(anonymousId = "appactor-anon-1", into = "user_folded"))

        assertTrue(store.isCurrentUsersPurchase("appactor-anon-1"))
        assertTrue(store.isCurrentUsersPurchase("user_folded"))
        assertFalse(store.isCurrentUsersPurchase("appactor-anon-2"))

        store.setAppUserId("user_other")
        assertFalse(store.isCurrentUsersPurchase("appactor-anon-1"))

        store.clearIdentity()
        assertNull(store.foldedAppUser)
    }

    @Test
    fun `legacy install referrer is purged on init while install id and user id survive`() {
        val rootPrefs = context.appActorPreferences("appactor_identity")
        rootPrefs.edit()
            .putString("appactor_billing_app_user_id", "user_keep")
            .putString("appactor_billing_install_id", "install_keep")
            .putString("appactor_billing_install_referrer", "sha256:legacy_ref")
            .apply()
        val siblingDir = java.io.File(AppActorProjectStorage.root(context), "projects/0123456789abcdef")
        val siblingPrefs = context.appActorPreferences("appactor_identity", siblingDir)
        siblingPrefs.edit()
            .putString("appactor_billing_app_user_id", "sibling_user")
            .putString("appactor_billing_install_id", "sibling_install")
            .putString("appactor_billing_install_referrer", "utm_source=legacy")
            .apply()

        val store = AppActorSharedPrefsIdentityStore(context)

        assertEquals("user_keep", store.currentAppUserId)
        assertEquals("install_keep", store.installId)
        assertFalse(rootPrefs.contains("appactor_billing_install_referrer"))
        assertFalse(siblingPrefs.contains("appactor_billing_install_referrer"))
        assertEquals("sibling_install", siblingPrefs.getString("appactor_billing_install_id", null))
        assertEquals("sibling_user", siblingPrefs.getString("appactor_billing_app_user_id", null))

        // Idempotent second open: already clean, performs zero rewrites.
        val rootFile = AppActorDevicePreferences.location(AppActorProjectStorage.root(context), "appactor_identity")
        val pastMillis = 1_700_000_000_000L
        assertTrue(rootFile.setLastModified(pastMillis))
        AppActorSharedPrefsIdentityStore(context)
        assertEquals(pastMillis, rootFile.lastModified())
    }

    @Test
    fun `corrupt identity files are purged across active and sibling scopes without touching unrelated or receipt files`() {
        val rootDir = AppActorProjectStorage.root(context)
        val rootPrefsDir = java.io.File(rootDir, "preferences").apply { mkdirs() }
        val siblingDir = java.io.File(rootDir, "projects/fedcba9876543210")
        val siblingPrefsDir = java.io.File(siblingDir, "preferences").apply { mkdirs() }

        val validStore = AppActorSharedPrefsIdentityStore(context)
        validStore.setAppUserId("user_survives")
        val keptInstallId = validStore.installId

        // Target corrupt identity files that MUST be removed (and malformed sibling JSON deleted, not quarantined).
        val activeCorrupt = java.io.File(rootPrefsDir, "appactor_identity.json.corrupt")
            .apply { writeText("""{"appactor_billing_install_referrer":"sha256:bad"""") }
        val siblingCorrupt = java.io.File(siblingPrefsDir, "appactor_identity.json.corrupt")
            .apply { writeText("""{"appactor_billing_install_referrer":"utm_source=bad"""") }
        val siblingMalformed = java.io.File(siblingPrefsDir, "appactor_identity.json")
            .apply { writeText("""{malformed_referrer_bytes""") }

        // Unrelated / non-target files that MUST survive untouched.
        val hostCorrupt = java.io.File(rootPrefsDir, "host_identity.json.corrupt").apply { writeText("{host") }
        val extraIdentityCorrupt = java.io.File(rootPrefsDir, "appactor_identity_extra.json.corrupt").apply { writeText("{extra") }
        val snapshotCorrupt = java.io.File(rootPrefsDir, "appactor_play_snapshots.json.corrupt").apply { writeText("{snap") }
        val receiptCorrupt = java.io.File(rootDir, "receipt_queue.json.corrupt").apply { writeText("{receipt") }

        try {
            val reloaded = AppActorSharedPrefsIdentityStore(context)

            assertEquals("user_survives", reloaded.currentAppUserId)
            assertEquals(keptInstallId, reloaded.installId)
            assertFalse(activeCorrupt.exists())
            assertFalse(siblingCorrupt.exists())
            assertFalse(siblingMalformed.exists())
            assertFalse(java.io.File(siblingPrefsDir, "appactor_identity.json.corrupt").exists())

            assertEquals("{host", hostCorrupt.readText())
            assertEquals("{extra", extraIdentityCorrupt.readText())
            assertEquals("{snap", snapshotCorrupt.readText())
            assertEquals("{receipt", receiptCorrupt.readText())
        } finally {
            listOf(hostCorrupt, extraIdentityCorrupt, snapshotCorrupt, receiptCorrupt).forEach { it.delete() }
        }
    }

    @Test
    fun `orphaned identity atomic write temp files are purged across active and sibling scopes without touching unrelated files`() {
        val rootDir = AppActorProjectStorage.root(context)
        val rootPrefsDir = java.io.File(rootDir, "preferences").apply { mkdirs() }
        val siblingDir = java.io.File(rootDir, "projects/0123456789abcdef")
        val siblingPrefsDir = java.io.File(siblingDir, "preferences").apply { mkdirs() }

        val validStore = AppActorSharedPrefsIdentityStore(context)
        validStore.setAppUserId("user_keeps_identity")
        val keptInstallId = validStore.installId

        // Simulate interrupted AtomicFile writes leaving appactor_identity.json.new in root and sibling scopes.
        val rootIdentityFile = java.io.File(rootPrefsDir, "appactor_identity.json")
        AtomicFile(rootIdentityFile).startWrite().use { stream ->
            stream.write("""{"appactor_billing_install_referrer":"utm_source=interrupted_root"}""".encodeToByteArray())
        }
        val rootIdentityNew = java.io.File(rootPrefsDir, "appactor_identity.json.new")
        assertTrue(rootIdentityNew.exists())

        val siblingIdentityFile = java.io.File(siblingPrefsDir, "appactor_identity.json")
        AtomicFile(siblingIdentityFile).startWrite().use { stream ->
            stream.write("""{"appactor_billing_install_referrer":"utm_source=interrupted_sibling"}""".encodeToByteArray())
        }
        val siblingIdentityNew = java.io.File(siblingPrefsDir, "appactor_identity.json.new")
        assertTrue(siblingIdentityNew.exists())
        assertFalse(siblingIdentityFile.exists())

        // Protected files that MUST survive untouched.
        val hostOtherNew = java.io.File(rootPrefsDir, "host_other.json.new").apply { writeText("{host") }
        val extraIdentityNew = java.io.File(rootPrefsDir, "appactor_identity_extra.json.new").apply { writeText("{extra") }
        val snapshotNew = java.io.File(rootPrefsDir, "appactor_play_snapshots.json.new").apply { writeText("{snap") }
        val receiptNew = java.io.File(rootDir, "receipt_queue.json.new").apply { writeText("{receipt") }
        val ledgerNew = java.io.File(rootDir, "posted_ledger.json.new").apply { writeText("{ledger") }

        try {
            val reloaded = AppActorSharedPrefsIdentityStore(context)

            assertEquals("user_keeps_identity", reloaded.currentAppUserId)
            assertEquals(keptInstallId, reloaded.installId)
            assertFalse(rootIdentityNew.exists())
            assertFalse(siblingIdentityNew.exists())

            assertEquals("{host", hostOtherNew.readText())
            assertEquals("{extra", extraIdentityNew.readText())
            assertEquals("{snap", snapshotNew.readText())
            assertEquals("{receipt", receiptNew.readText())
            assertEquals("{ledger", ledgerNew.readText())
        } finally {
            listOf(hostOtherNew, extraIdentityNew, snapshotNew, receiptNew, ledgerNew).forEach { it.delete() }
        }
    }

    @Test
    fun `read-only preferences defers legacy referrer purge without blocking reads and completes once writable`() {
        val rootDir = AppActorProjectStorage.root(context)
        val rootPrefsDir = java.io.File(rootDir, "preferences").apply { mkdirs() }
        val identityFile = java.io.File(rootPrefsDir, "appactor_identity.json")

        context.appActorPreferences("appactor_identity", rootDir).edit()
            .putString("appactor_billing_app_user_id", "user_ro")
            .putString("appactor_billing_install_id", "install_ro")
            .putString("appactor_billing_install_referrer", "gclid=legacy_ro")
            .apply()
        val corruptFile = java.io.File(rootPrefsDir, "appactor_identity.json.corrupt").apply { writeText("{bad") }

        assertTrue(rootPrefsDir.setWritable(false))
        try {
            val store = AppActorSharedPrefsIdentityStore(context, rootDir)
            assertTrue(store.legacyDiskPurgePending)
            assertEquals("user_ro", store.currentAppUserId)
            assertEquals("install_ro", store.installId)

            // No-op resolve for same user and clearLegacyIdentityState do not crash on read-only preferences.
            assertEquals("user_ro", store.resolveAppUserId("user_ro"))
            store.clearLegacyIdentityState()
            assertTrue(store.legacyDiskPurgePending)

            // Real account switch write error is NOT swallowed.
            val writeFailure = runCatching { store.setAppUserId("user_new") }.exceptionOrNull()
            assertTrue(writeFailure is AppActorError.Unknown)

            assertTrue(rootPrefsDir.setWritable(true))
            assertTrue(store.retryPendingLegacyPurge())
            assertFalse(store.legacyDiskPurgePending)
            assertFalse(corruptFile.exists())
            assertFalse(identityFile.readText().contains("install_referrer"))
            assertEquals("install_ro", store.installId)
            assertEquals("user_ro", store.currentAppUserId)
        } finally {
            rootPrefsDir.setWritable(true)
            corruptFile.delete()
        }
    }
}
