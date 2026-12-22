package com.appactor.android.internal.runtime

import android.content.Context
import com.appactor.android.api.queueItem
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.billing.AppActorStorePurchaseState
import com.appactor.android.cache.AppActorCacheResource
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorProductType
import com.appactor.android.storage.AppActorSharedPrefsIdentityStore
import com.appactor.android.storage.AppActorAtomicJsonPostedLedgerStore
import com.appactor.android.storage.AppActorAtomicJsonReceiptQueueStore
import com.appactor.android.storage.AppActorFoldedAppUser
import com.appactor.android.storage.AppActorPlaySnapshotStore
import com.appactor.android.storage.AppActorSharedPrefsAttributeQueueStore
import com.appactor.android.storage.appActorPreferences
import java.security.MessageDigest
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class AppActorProjectStorageTests {
    private val context get() = runtimeTestContext()
    private val runtimes = mutableListOf<AppActorRuntimeState>()

    @Before fun prepare() = clearRuntimeTestStorage()
    @After fun close() = runtimes.forEach { it.scope.cancel() }

    private fun open(key: String) = AppActorRuntimeFactory(
        storeAdapterFactory = { createMockStoreAdapter() },
        appVersionProvider = { "1" }, countryProvider = { "TR" },
    ).create(
        AppActorConfiguration(context, key, baseUrl = "https://example.com", options = runtimeTestOptions()),
        runtimes.size.toLong(), onPipelineEvent = {},
    ).also { runtimes += it }

    @Test
    fun interruptedReceiptMoveDoesNotReviveAWipedQueue() {
        val dir = File(context.filesDir, "appactor")
        AppActorAtomicJsonReceiptQueueStore(context, dir).upsert(queueItem().copy(appUserId = "alice"))
        val source = File(dir, "receipt_queue.json")
        source.copyTo(File(context.noBackupFilesDir, "appactor/receipt_queue.json"))
        val runtime = open("pk_A")
        assertEquals("alice", runtime.receiptQueueStore.snapshot().single().appUserId)
        runtime.receiptQueueStore.wipe()
        assertTrue(open("pk_A").receiptQueueStore.snapshot().isEmpty())
        assertFalse(source.exists())
    }

    @Test
    fun diagnosticWriteFailureCannotFailAnOtherwiseSuccessfulRequest() {
        val identity = AppActorSharedPrefsIdentityStore(context)
        val blocked = File(context.noBackupFilesDir, "appactor/preferences")
        blocked.parentFile!!.mkdirs()
        blocked.writeText("blocked")
        identity.setLastRequestId("req_123")
        assertNull(identity.lastRequestId)
    }

    @Test
    fun playSnapshotWriteAndCorruptClearFailuresDoNotThrow() {
        val warnings = mutableListOf<String>()
        val previousHandler = AppActorLogger.logHandler
        AppActorLogger.logHandler = { level, message, _, _ ->
            if (level == "warn") warnings += message
        }
        try {
            val purchase = AppActorStorePurchase(
                productId = "pro_monthly",
                productType = AppActorProductType.Subscription,
                purchaseToken = "tok_snapshot_1",
                orderId = "GPA.1234",
                purchaseTimeMillis = 1_700_000_000_000L,
                purchaseState = AppActorStorePurchaseState.Purchased,
                isAcknowledged = true,
            )

            val writeDir = File(context.noBackupFilesDir, "snapshot-write-blocked").apply { mkdirs() }
            File(writeDir, "preferences").writeText("blocked")
            val writeStore = AppActorPlaySnapshotStore(context, writeDir)
            writeStore.saveSnapshot("alice", listOf(purchase))
            writeStore.mergePurchases("alice", listOf(purchase))
            assertTrue(warnings.any { "Failed to persist Play snapshot" in it })

            val corruptDir = File(context.noBackupFilesDir, "snapshot-corrupt-clear-blocked")
            val corruptPrefs = File(corruptDir, "preferences").apply { mkdirs() }
            val digest = MessageDigest.getInstance("SHA-256").digest("alice".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            val snapshotFile = File(corruptPrefs, "appactor_play_snapshots.json")
            snapshotFile.writeText("""{"snapshot_$digest":"{not-valid-snapshot"}""")
            val corruptStore = AppActorPlaySnapshotStore(context, corruptDir)
            assertTrue(snapshotFile.delete())
            assertTrue(snapshotFile.mkdirs())
            File(snapshotFile, "block").writeText("blocked")

            assertNull(corruptStore.loadSnapshot("alice"))
            assertTrue(warnings.any { "Failed to clear corrupt Play snapshot" in it })
        } finally {
            AppActorLogger.logHandler = previousHandler
        }
    }

    @Test
    fun corruptPreferencesDoNotBlockStartupOrEraseOtherStores() {
        val prefs = File(context.noBackupFilesDir, "appactor/preferences").apply { mkdirs() }
        val bad = File(prefs, "appactor_experiment_exposures.json")
        bad.writeText("{")
        val invalid = File(prefs, "appactor_play_snapshots.json")
        invalid.writeText("""{"invalid":{"unexpected":"nested"}}""")
        context.getSharedPreferences("appactor_identity", Context.MODE_PRIVATE).edit()
            .putString("appactor_billing_app_user_id", "alice").commit()
        val oldDir = File(context.filesDir, "appactor")
        AppActorAtomicJsonReceiptQueueStore(context, oldDir).upsert(queueItem().copy(appUserId = "alice"))

        repeat(2) {
            val runtime = open("pk_A")
            assertEquals("alice", runtime.identityStore.currentAppUserId)
            assertEquals("alice", runtime.receiptQueueStore.snapshot().single().appUserId)
        }
        assertEquals("{", File(prefs, bad.name + ".corrupt").readText())
        assertTrue(File(prefs, invalid.name + ".corrupt").exists())
    }

    @Test
    fun invalidOwnerNeverClaimsOrOverwritesTheLegacyQueue() {
        val marker = File(context.noBackupFilesDir, "appactor/legacy_scope")
        marker.parentFile!!.mkdirs()
        val legacy = File(context.filesDir, "appactor/receipt_queue.json")
        legacy.parentFile!!.mkdirs()
        legacy.writeText("original")
        for (bad in listOf("", "bad-hash")) {
            marker.writeText(bad)
            val b = open("pk_B")
            assertTrue(b.receiptQueueStore.snapshot().isEmpty())
            assertEquals(bad, marker.readText())
            assertEquals("original", legacy.readText())
        }
    }

    @Test
    fun failedIdentityWriteDoesNotPublishAnUnpersistedUser() {
        val identity = AppActorSharedPrefsIdentityStore(context)
        val blocked = File(context.noBackupFilesDir, "appactor/preferences")
        blocked.parentFile!!.mkdirs()
        blocked.writeText("blocked")
        val error = runCatching { identity.setAppUserId("alice") }.exceptionOrNull()
        assertTrue(error is AppActorError)
        assertNull(identity.currentAppUserId)
        assertTrue(blocked.delete())
        identity.setAppUserId("alice")
        assertEquals("alice", identity.currentAppUserId)
    }

    @Test
    fun failedMigrationLeavesTheSourceForRetry() {
        val old = context.getSharedPreferences("appactor_identity", Context.MODE_PRIVATE)
        old.edit().putString("appactor_billing_app_user_id", "alice").commit()
        val blocked = File(context.noBackupFilesDir, "appactor/preferences")
        blocked.parentFile!!.mkdirs()
        blocked.writeText("blocked")
        assertTrue(runCatching { open("pk_A") }.isFailure)
        assertEquals("alice", old.getString("appactor_billing_app_user_id", null))
        assertTrue(blocked.delete())
        assertEquals("alice", open("pk_A").identityStore.currentAppUserId)
        assertTrue(old.all.isEmpty())
    }

    @Test
    fun upgradeClaimsLegacyDataOnceAndMovesSensitiveFilesOutOfBackup() {
        val oldDir = File(context.filesDir, "appactor")
        val id = "appactor-anon-legacy"
        val legacy = context.getSharedPreferences("appactor_identity", Context.MODE_PRIVATE)
        legacy.edit().putString("appactor_billing_app_user_id", id)
            .putString("appactor_billing_install_id", "install-legacy")
            .putString("appactor_billing_install_referrer", "ref-legacy")
            .putString("appactor_billing_folded_app_user", """{"anonymousId":"$id","into":"alice-A"}""").commit()
        val attrName = "appactor_attribute_queue_" + AppActorCacheResource.apiKeyScopeHash("pk_A")
        val names = listOf("appactor_play_snapshots", "appactor_token_plans", "com.appactor.android.pending_purchases",
            "appactor_experiment_exposures", attrName)
        names.forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit()
                .putString("sentinel", "legacy-$name").commit()
        }
        context.getSharedPreferences(attrName, Context.MODE_PRIVATE).edit()
            .putString("advertising_users", """["$id"]""").commit()
        AppActorAtomicJsonReceiptQueueStore(context, oldDir).upsert(queueItem().copy(appUserId = id))
        AppActorAtomicJsonPostedLedgerStore(context, oldDir).markPosted("posted")
        val first = open("pk_A")
        assertEquals(id, first.identityStore.currentAppUserId)
        assertEquals(AppActorFoldedAppUser(id, "alice-A"), first.identityStore.foldedAppUser)
        assertEquals("install-legacy", first.identityStore.installId)
        assertEquals(id, first.receiptQueueStore.snapshot().single().appUserId)
        assertTrue(first.postedLedgerStore.isPosted("posted"))
        val migratedQueue = AppActorSharedPrefsAttributeQueueStore(context, "pk_A")
        assertTrue(migratedQueue.pendingAppUserIds().isEmpty())
        val migratedIdentityPrefs = context.appActorPreferences("appactor_identity")
        assertFalse(migratedIdentityPrefs.contains("appactor_billing_install_referrer"))
        val migratedAttrPrefs = context.appActorPreferences(attrName)
        assertFalse(migratedAttrPrefs.contains("advertising_users"))
        assertTrue(legacy.all.isEmpty())
        assertFalse(File(oldDir, "receipt_queue.json").exists())
        assertFalse(File(oldDir, "posted_ledger.json").exists())
        val files = context.noBackupFilesDir.walkTopDown().filter { it.isFile }.toList()
        assertTrue(files.any { it.name == "receipt_queue.json" })
        assertTrue(files.any { it.name == "posted_ledger.json" })
        names.forEach { name ->
            assertTrue(name, context.getSharedPreferences(name, Context.MODE_PRIVATE).all.isEmpty())
            assertTrue(name, files.any { "legacy-$name" in it.readText() })
        }
        val again = open("pk_A")
        assertEquals(id, again.identityStore.currentAppUserId)
        assertEquals(id, again.receiptQueueStore.snapshot().single().appUserId)
    }

    @Test
    fun coldSwitchDoesNotPublishOrDrainAnotherProjectsData() {
        val a = open("pk_A")
        val install = a.identityStore.installId
        a.identityStore.setAppUserId("alice-A")
        a.identityStore.setFoldedAppUser(AppActorFoldedAppUser("appactor-anon-a", "alice-A"))
        a.receiptQueueStore.upsert(queueItem().copy(appUserId = "alice-A"))
        a.postedLedgerStore.markPosted("paid-A")
        val resources = listOf(AppActorCacheResource.Offerings, AppActorCacheResource.OfflineProductCatalog,
            AppActorCacheResource.Customer("alice-A"), AppActorCacheResource.RemoteConfigs(null),
            AppActorCacheResource.Experiments("alice-A"))
        resources.forEach { a.eTagManager.storeFresh(it, "cached-A", "etag-A", true) }
        val b = open("pk_B")
        assertTrue(b.identityStore.currentAppUserId!!.startsWith("appactor-anon-"))
        assertNotEquals(install, b.identityStore.installId)
        assertNull(b.identityStore.foldedAppUser)
        assertTrue(b.receiptQueueStore.snapshot().isEmpty())
        assertFalse(b.postedLedgerStore.isPosted("paid-A"))
        resources.forEach { assertNull(b.eTagManager.cached(it)) }
        b.receiptQueueStore.wipe()
        b.eTagManager.wipe()
        val again = open("pk_A")
        assertEquals("alice-A", again.identityStore.currentAppUserId)
        assertEquals("alice-A", again.receiptQueueStore.snapshot().single().appUserId)
        assertTrue(again.postedLedgerStore.isPosted("paid-A"))
        resources.forEach { assertEquals("cached-A", again.eTagManager.cached(it)?.payload) }
    }
}
