package com.appactor.android.storage

import android.content.Context
import android.util.AtomicFile
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.cache.AppActorCacheResource
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class AppActorAttributeQueueStoreTests {

    private lateinit var context: Context
    private lateinit var store: AppActorSharedPrefsAttributeQueueStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        store = AppActorSharedPrefsAttributeQueueStore(context, "pk_test_123")
        store.clearAll()
    }

    private fun scopedPreferences(apiKey: String = "pk_test_123") =
        context.appActorPreferences("appactor_attribute_queue_${AppActorCacheResource.apiKeyScopeHash(apiKey)}")

    @Test
    fun coldLaunchIsolatesProjectsAndDiscardsOwnerlessQueues() {
        val legacy = context.getSharedPreferences("appactor_attribute_queue", Context.MODE_PRIVATE)
        legacy.edit().putString("pending:unknown", """{"integrationIdentifiers":{"gaid":"legacy-secret"}}""").apply()
        val pending = AppActorQueuedAttributeMutation(
            attributes = mapOf("tier" to JsonPrimitive("gold")),
            unsetAttributes = listOf("old_plan"),
        )
        store.save("user", pending)
        store.saveProfileContextFingerprint("user", "fp")

        val other = AppActorSharedPrefsAttributeQueueStore(context, "pk_other")
        assertTrue(legacy.all.isEmpty())
        assertTrue(other.pendingAppUserIds().isEmpty())
        assertNull(other.load("user"))
        assertNull(other.loadProfileContextFingerprint("user"))
        other.clearAll()

        val same = AppActorSharedPrefsAttributeQueueStore(context, "pk_test_123")
        assertEquals(listOf("user"), same.pendingAppUserIds())
        assertEquals(pending, same.load("user"))
        assertEquals("fp", same.loadProfileContextFingerprint("user"))
    }

    @Test
    fun firstLaunchPurgesAllLegacyQueueDataAcrossUsersAndScopesIdempotentlyWhilePreservingNormalAttributes() {
        val primaryKey = "pk_test_123"
        val primaryScope = AppActorCacheResource.apiKeyScopeHash(primaryKey)
        val primaryDir = AppActorProjectStorage.open(context, primaryKey)
        val primaryPrefs = context.appActorPreferences("appactor_attribute_queue_$primaryScope", primaryDir)
        primaryPrefs.edit()
            .putString(
                "pending:user_mixed",
                """
                {
                  "attributes": {
                    "tier": "gold",
                    "${'$'}email": "keep@appactor.com",
                    "${'$'}platform": "android",
                    "${'$'}fcmToken": "secret_fcm",
                    "${'$'}apnsToken": "secret_apns",
                    "${'$'}idfa": "secret_idfa",
                    "${'$'}idfv": "secret_idfv",
                    "${'$'}attConsentStatus": "authorized",
                    "${'$'}limitAdTracking": "true",
                    "${'$'}limit_ad_tracking": "true",
                    "${'$'}tcString": "CO.secret",
                    "${'$'}adUserData": false,
                    "${'$'}adPersonalization": false,
                    "${'$'}clientIp": "1.2.3.4",
                    "${'$'}clientUserAgent": "ua",
                    "${'$'}appsflyerId": "af_1",
                    "${'$'}mediaSource": "meta",
                    "integration.custom": "secret_int",
                    "attConsentStatus": "authorized",
                    "gaid": "secret_gaid",
                    "AMID": "secret_amid"
                  },
                  "unsetAttributes": [
                    "old_custom",
                    "${'$'}displayName",
                    "${'$'}fcmToken",
                    "${'$'}tcString",
                    "${'$'}limitAdTracking",
                    "integration.legacy",
                    "gps_adid"
                  ],
                  "integrationIdentifiers": {"gclid": "secret_gclid", "appactor_install_id": "install_1"},
                  "unsetIntegrationIdentifiers": ["gps_adid", "fire_adid", "fbp"],
                  "attribution": {
                    "provider": "adjust",
                    "campaign": "secret_campaign",
                    "identifiers": {"adjust_adid": "secret_adj", "gaid": "secret_nested"},
                    "metadata": {"fbclid": "secret_fb"}
                  }
                }
                """.trimIndent(),
            )
            .putString(
                "pending:user_legacy_only",
                """
                {
                  "attributes": {"${'$'}tcString": "CO.only", "${'$'}fcmToken": "tok"},
                  "unsetAttributes": ["${'$'}adUserData"],
                  "integrationIdentifiers": {"appsflyer_id": "af_only"},
                  "unsetIntegrationIdentifiers": ["gps_adid"],
                  "attribution": {"provider": "custom", "campaign": "drop_all"}
                }
                """.trimIndent(),
            )
            .putLong("updated:user_legacy_only", 12345L)
            .putString("profile_fp:user_mixed", "fp_keep")
            .putString("delivered_attribution_users", """["user_mixed"]""")
            .putString("advertising_users", """["user_mixed"]""")
            .putStringSet("pending_ad_revocations", setOf("user_mixed", "user_legacy_only"))
            .putString("attribution_snapshot:user_mixed", """{"provider":"custom"}""")
            .apply()

        // Also seed a sibling project scope with legacy integration/attribution state + normal attribute.
        val siblingKey = "pk_sibling_scope"
        val siblingScope = AppActorCacheResource.apiKeyScopeHash(siblingKey)
        val siblingDir = File(AppActorProjectStorage.root(context), "projects/$siblingScope")
        val siblingPrefs = context.appActorPreferences("appactor_attribute_queue_$siblingScope", siblingDir)
        siblingPrefs.edit()
            .putString(
                "pending:sibling_user",
                """{"attributes":{"plan":"pro","${'$'}fcmToken":"drop_sibling"},"integrationIdentifiers":{"gclid":"drop_gclid"},"attribution":{"provider":"custom"}}""",
            )
            .putString("advertising_users", """["sibling_user"]""")
            .putStringSet("pending_ad_revocations", setOf("sibling_user"))
            .putString("attribution_snapshot:sibling_user", """{"provider":"custom"}""")
            .apply()

        // Opening the primary store must clean BOTH primary and sibling scopes synchronously before any network call.
        val upgraded = AppActorSharedPrefsAttributeQueueStore(context, primaryKey, primaryDir)

        // Primary: legacy top-level keys and legacy-only user are completely gone.
        assertFalse(primaryPrefs.contains("delivered_attribution_users"))
        assertFalse(primaryPrefs.contains("advertising_users"))
        assertFalse(primaryPrefs.contains("pending_ad_revocations"))
        assertFalse(primaryPrefs.contains("attribution_snapshot:user_mixed"))
        assertFalse(primaryPrefs.contains("updated:user_legacy_only"))
        assertNull(upgraded.load("user_legacy_only"))
        assertEquals(listOf("user_mixed"), upgraded.pendingAppUserIds())
        assertEquals("fp_keep", upgraded.loadProfileContextFingerprint("user_mixed"))

        // Primary: mixed user retains ONLY normal custom & kept reserved attributes.
        val cleanedMixed = requireNotNull(upgraded.load("user_mixed"))
        assertEquals(
            mapOf(
                "tier" to JsonPrimitive("gold"),
                "\$email" to JsonPrimitive("keep@appactor.com"),
                "\$platform" to JsonPrimitive("android"),
            ),
            cleanedMixed.attributes,
        )
        assertEquals(listOf("old_custom", "\$displayName"), cleanedMixed.unsetAttributes)
        val primaryDiskText = primaryPrefs.all.toString()
        assertFalse("secret" in primaryDiskText)
        assertFalse("integrationIdentifiers" in primaryDiskText)
        assertFalse("attribution" in primaryDiskText)

        // Sibling project scope was also scrubbed while preserving its normal custom attribute.
        assertFalse(siblingPrefs.contains("advertising_users"))
        assertFalse(siblingPrefs.contains("pending_ad_revocations"))
        assertFalse(siblingPrefs.contains("attribution_snapshot:sibling_user"))
        val siblingPendingRaw = requireNotNull(siblingPrefs.getString("pending:sibling_user", null))
        assertTrue("\"plan\":\"pro\"" in siblingPendingRaw)
        assertFalse("drop_sibling" in siblingPendingRaw)
        assertFalse("drop_gclid" in siblingPendingRaw)
        assertFalse("attribution" in siblingPendingRaw)

        // Idempotency: reopening performs zero writes on already-clean files.
        val primaryFile = AppActorDevicePreferences.location(primaryDir, "appactor_attribute_queue_$primaryScope")
        val siblingFile = AppActorDevicePreferences.location(siblingDir, "appactor_attribute_queue_$siblingScope")
        val pastMillis = 1_700_000_000_000L
        assertTrue(primaryFile.setLastModified(pastMillis))
        assertTrue(siblingFile.setLastModified(pastMillis))

        AppActorSharedPrefsAttributeQueueStore(context, primaryKey, primaryDir)

        assertEquals(pastMillis, primaryFile.lastModified())
        assertEquals(pastMillis, siblingFile.lastModified())

        // Clean up sibling scope after test.
        siblingPrefs.edit().clear().apply()
    }

    @Test
    fun legacySharedPreferencesMigrationDropsRemovedKeysBeforeWritingDevicePreferences() {
        val migrationKey = "pk_legacy_sp_mig"
        val scope = AppActorCacheResource.apiKeyScopeHash(migrationKey)
        val prefsName = "appactor_attribute_queue_$scope"
        val dir = AppActorProjectStorage.open(context, migrationKey)
        // Ensure target JSON file does not exist yet so legacy SharedPreferences migration runs.
        AppActorDevicePreferences.location(dir, prefsName).delete()
        val legacySp = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        legacySp.edit()
            .putString(
                "pending:u1",
                """{"attributes":{"tier":"silver","${'$'}fcmToken":"drop_me","gaid":"drop_ad"},"integrationIdentifiers":{"gclid":"drop_click"}}""",
            )
            .putString("delivered_attribution_users", """["u1"]""")
            .putString("advertising_users", """["u1"]""")
            .putStringSet("pending_ad_revocations", setOf("u1"))
            .putString("attribution_snapshot:u1", """{"provider":"custom"}""")
            .commit()

        val migratedStore = AppActorSharedPrefsAttributeQueueStore(context, migrationKey, dir)

        assertTrue(legacySp.all.isEmpty())
        assertEquals(
            AppActorQueuedAttributeMutation(attributes = mapOf("tier" to JsonPrimitive("silver"))),
            migratedStore.load("u1"),
        )
        val migratedFile = AppActorDevicePreferences.location(dir, prefsName)
        val contents = migratedFile.readText()
        assertFalse("drop_me" in contents)
        assertFalse("drop_ad" in contents)
        assertFalse("drop_click" in contents)
        assertFalse("pending_ad_revocations" in contents)
        assertFalse("delivered_attribution_users" in contents)
        assertFalse("advertising_users" in contents)
        assertFalse("attribution_snapshot" in contents)
        migratedStore.clearAll()
    }

    @Test
    fun legacyKeysInjectedIntoStoreAreScrubbedOnReadAndCannotBeWrittenBack() {
        val prefs = scopedPreferences()
        prefs.edit().putString(
            "pending:legacy",
            """{"attributes":{"tier":"gold","gaid":"secret-a","${'$'}fcmToken":"secret-b"},"unsetAttributes":["old","${'$'}tcString"],"integrationIdentifiers":{"gclid":"secret-c"}}""",
        ).apply()
        assertTrue("secret" in prefs.all.toString())

        val clean = requireNotNull(store.load("legacy"))
        assertEquals(mapOf("tier" to JsonPrimitive("gold")), clean.attributes)
        assertEquals(listOf("old"), clean.unsetAttributes)
        assertTrue("secret" !in prefs.all.toString())

        store.save(
            "new",
            AppActorQueuedAttributeMutation(
                attributes = mapOf("tier" to JsonPrimitive("gold"), "gaid" to JsonPrimitive("secret-d"), "\$fcmToken" to JsonPrimitive("secret-e")),
                unsetAttributes = listOf("old", "\$tcString", "integration.foo"),
            ),
        )
        assertTrue("secret" !in prefs.all.toString())
        assertEquals(
            AppActorQueuedAttributeMutation(
                attributes = mapOf("tier" to JsonPrimitive("gold")),
                unsetAttributes = listOf("old"),
            ),
            store.load("new"),
        )
    }

    @Test
    fun `pending mutations and profile fingerprints are trimmed at the max user limit`() {
        repeat(9) { index ->
            store.save(
                appUserId = "user_%02d".format(index),
                mutation = AppActorQueuedAttributeMutation(
                    attributes = mapOf("tier" to JsonPrimitive("tier_$index")),
                ),
            )
        }

        assertNull(store.load("user_00"))
        (1..8).forEach { index ->
            assertNotNull(store.load("user_%02d".format(index)))
        }

        store.clearAll()

        repeat(9) { index ->
            store.saveProfileContextFingerprint(
                appUserId = "fp_%02d".format(index),
                fingerprint = "hash_$index",
            )
        }

        assertNull(store.loadProfileContextFingerprint("fp_00"))
        (1..8).forEach { index ->
            assertEquals("hash_$index", store.loadProfileContextFingerprint("fp_%02d".format(index)))
        }
    }

    @Test
    fun `trimming evicts fingerprint-only users before users with pending mutations`() {
        (1..7).forEach { index ->
            store.save(
                appUserId = "pending_%02d".format(index),
                mutation = AppActorQueuedAttributeMutation(
                    attributes = mapOf("tier" to JsonPrimitive("gold_$index")),
                ),
            )
        }
        // Alphabetically after "pending_01", so eviction proves priority over lexicographic order.
        store.saveProfileContextFingerprint("zzz_fp_only", "fp_only_hash")

        store.save(
            appUserId = "new_user",
            mutation = AppActorQueuedAttributeMutation(
                attributes = mapOf("tier" to JsonPrimitive("platinum")),
            ),
        )

        assertNull(store.loadProfileContextFingerprint("zzz_fp_only"))
        (1..7).forEach { index ->
            assertNotNull(store.load("pending_%02d".format(index)))
        }
        assertNotNull(store.load("new_user"))
    }

    @Test
    fun corruptQueueFilesArePurgedAcrossActiveAndSiblingScopesWithoutTouchingUnrelatedOrReceiptFiles() {
        val primaryKey = "pk_test_123"
        val primaryScope = AppActorCacheResource.apiKeyScopeHash(primaryKey)
        val primaryDir = AppActorProjectStorage.open(context, primaryKey)
        val primaryPrefsDir = File(primaryDir, "preferences").apply { mkdirs() }

        val siblingKey = "pk_corrupt_sibling"
        val siblingScope = AppActorCacheResource.apiKeyScopeHash(siblingKey)
        val siblingPrefsDir = File(AppActorProjectStorage.root(context), "projects/$siblingScope/preferences").apply { mkdirs() }

        // Target SDK-owned corrupt files that MUST be removed.
        val activeCorrupt = File(primaryPrefsDir, "appactor_attribute_queue_$primaryScope.json.corrupt")
            .apply { writeText("""{"pending:u":"{\"integrationIdentifiers\":{\"gclid\":\"bad\"}}"""") }
        val unscopedCorrupt = File(primaryPrefsDir, "appactor_attribute_queue.json.corrupt")
            .apply { writeText("{corrupt_unscoped") }
        val siblingCorrupt = File(siblingPrefsDir, "appactor_attribute_queue_$siblingScope.json.corrupt")
            .apply { writeText("""{"advertising_users":"[\"u\"]"""") }
        val siblingMalformedJson = File(siblingPrefsDir, "appactor_attribute_queue_$siblingScope.json")
            .apply { writeText("""{malformed_legacy_gclid""") }

        // Unrelated host / non-target SDK files that MUST survive untouched.
        val hostFile = File(primaryPrefsDir, "host_notes.json").apply { writeText("""{"ok":"1"}""") }
        val hostCorrupt = File(primaryPrefsDir, "host_notes.json.corrupt").apply { writeText("{host") }
        val nonHexQueueCorrupt = File(primaryPrefsDir, "appactor_attribute_queue_nothex.json.corrupt")
            .apply { writeText("{keep_non_hex") }
        val snapshotCorrupt = File(primaryPrefsDir, "appactor_play_snapshots.json.corrupt")
            .apply { writeText("{keep_snapshot") }
        val exposureCorrupt = File(primaryPrefsDir, "appactor_experiment_exposures.json.corrupt")
            .apply { writeText("{keep_exposure") }
        val receiptQueue = File(primaryDir, "receipt_queue.json").apply { writeText("""{"items":[]}""") }
        val receiptCorrupt = File(primaryDir, "receipt_queue.json.corrupt").apply { writeText("{keep_receipt") }
        val postedLedger = File(primaryDir, "posted_ledger.json").apply { writeText("""{"entries":{}}""") }
        val nonHexProjectDir = File(AppActorProjectStorage.root(context), "projects/custom-host-dir/preferences").apply { mkdirs() }
        val nonHexProjectFile = File(nonHexProjectDir, "appactor_attribute_queue_$siblingScope.json.corrupt")
            .apply { writeText("{keep_non_hex_dir") }

        try {
            AppActorSharedPrefsAttributeQueueStore(context, primaryKey, primaryDir)

            assertFalse(activeCorrupt.exists())
            assertFalse(unscopedCorrupt.exists())
            assertFalse(siblingCorrupt.exists())
            assertFalse(siblingMalformedJson.exists())
            assertFalse(File(siblingPrefsDir, "appactor_attribute_queue_$siblingScope.json.corrupt").exists())

            assertEquals("""{"ok":"1"}""", hostFile.readText())
            assertEquals("{host", hostCorrupt.readText())
            assertEquals("{keep_non_hex", nonHexQueueCorrupt.readText())
            assertEquals("{keep_snapshot", snapshotCorrupt.readText())
            assertEquals("{keep_exposure", exposureCorrupt.readText())
            assertEquals("""{"items":[]}""", receiptQueue.readText())
            assertEquals("{keep_receipt", receiptCorrupt.readText())
            assertEquals("""{"entries":{}}""", postedLedger.readText())
            assertEquals("{keep_non_hex_dir", nonHexProjectFile.readText())
        } finally {
            listOf(
                hostFile, hostCorrupt, nonHexQueueCorrupt, snapshotCorrupt, exposureCorrupt,
                receiptQueue, receiptCorrupt, postedLedger, nonHexProjectFile,
            ).forEach { it.delete() }
        }
    }

    @Test
    fun orphanedAtomicWriteNewTempFilesArePurgedAcrossActiveAndSiblingScopesWithoutTouchingProtectedFiles() {
        val primaryKey = "pk_test_123"
        val primaryScope = AppActorCacheResource.apiKeyScopeHash(primaryKey)
        val primaryDir = AppActorProjectStorage.open(context, primaryKey)
        val primaryPrefsDir = File(primaryDir, "preferences").apply { mkdirs() }

        val siblingKey = "pk_interrupted_sibling"
        val siblingScope = AppActorCacheResource.apiKeyScopeHash(siblingKey)
        val siblingPrefsDir = File(AppActorProjectStorage.root(context), "projects/$siblingScope/preferences").apply { mkdirs() }

        // Simulate interrupted first AtomicFile writes (startWrite() without finishWrite()) leaving *.json.new behind.
        val siblingQueueFile = File(siblingPrefsDir, "appactor_attribute_queue_$siblingScope.json")
        AtomicFile(siblingQueueFile).startWrite().use { stream ->
            stream.write(
                """{"pending:u1":"{\"attributes\":{\"${'$'}idfa\":\"old-idfa\"},\"integrationIdentifiers\":{\"gclid\":\"legacy\"}}"}"""
                    .encodeToByteArray(),
            )
        }
        val siblingQueueNew = File(siblingPrefsDir, "appactor_attribute_queue_$siblingScope.json.new")
        assertTrue("Expected AtomicFile.startWrite() to create sibling .json.new", siblingQueueNew.exists())
        assertFalse(siblingQueueFile.exists())

        val primaryQueueFile = File(primaryPrefsDir, "appactor_attribute_queue_$primaryScope.json")
        AtomicFile(primaryQueueFile).startWrite().use { stream ->
            stream.write("""{"pending:u0":"{\"attributes\":{\"${'$'}appsflyerId\":\"af-1\"}}"}""".encodeToByteArray())
        }
        val primaryQueueNew = File(primaryPrefsDir, "appactor_attribute_queue_$primaryScope.json.new")
        assertTrue("Expected AtomicFile.startWrite() to create primary .json.new", primaryQueueNew.exists())

        val unscopedQueueNew = File(primaryPrefsDir, "appactor_attribute_queue.json.new")
            .apply { writeText("""{"pending:legacy":"{}"}""") }

        val siblingIdentityFile = File(siblingPrefsDir, "appactor_identity.json")
        AtomicFile(siblingIdentityFile).startWrite().use { stream ->
            stream.write("""{"appactor_billing_install_referrer":"utm_source=legacy"}""".encodeToByteArray())
        }
        val siblingIdentityNew = File(siblingPrefsDir, "appactor_identity.json.new")
        assertTrue("Expected AtomicFile.startWrite() to create sibling identity .json.new", siblingIdentityNew.exists())

        val primaryIdentityNew = File(primaryPrefsDir, "appactor_identity.json.new")
            .apply { writeText("""{"appactor_billing_install_referrer":"gclid=123"}""") }

        // Unrelated host / protected SDK / non-16-hex .json.new files that MUST survive untouched.
        val hostOtherNew = File(primaryPrefsDir, "host_other.json.new").apply { writeText("""{"host":"keep"}""") }
        val siblingHostNew = File(siblingPrefsDir, "host_other.json.new").apply { writeText("""{"sibling_host":"keep"}""") }
        val receiptQueueNew = File(primaryDir, "receipt_queue.json.new").apply { writeText("""{"receipt":"keep"}""") }
        val receiptPrefsNew = File(primaryPrefsDir, "receipt_queue.json.new").apply { writeText("""{"receipt_pref":"keep"}""") }
        val postedLedgerNew = File(primaryDir, "posted_ledger.json.new").apply { writeText("""{"ledger":"keep"}""") }
        val playSnapshotsNew = File(primaryPrefsDir, "appactor_play_snapshots.json.new").apply { writeText("""{"snap":"keep"}""") }
        val nonHexQueueNew = File(primaryPrefsDir, "appactor_attribute_queue_nothex.json.new").apply { writeText("""{"nonhex":"keep"}""") }
        val upperHexQueueNew = File(primaryPrefsDir, "appactor_attribute_queue_0123456789ABCDEF.json.new")
            .apply { writeText("""{"upperhex":"keep"}""") }
        val nonHexProjectDir = File(AppActorProjectStorage.root(context), "projects/not_a_16_hex_dir/preferences").apply { mkdirs() }
        val nonHexDirQueueNew = File(nonHexProjectDir, "appactor_attribute_queue_$siblingScope.json.new")
            .apply { writeText("""{"nonhex_dir_queue":"keep"}""") }
        val nonHexDirIdentityNew = File(nonHexProjectDir, "appactor_identity.json.new")
            .apply { writeText("""{"nonhex_dir_identity":"keep"}""") }

        try {
            AppActorSharedPrefsIdentityStore(context, primaryDir)
            val reopenedStore = AppActorSharedPrefsAttributeQueueStore(context, primaryKey, primaryDir)

            assertFalse(siblingQueueNew.exists())
            assertFalse(primaryQueueNew.exists())
            assertFalse(unscopedQueueNew.exists())
            assertFalse(siblingIdentityNew.exists())
            assertFalse(primaryIdentityNew.exists())

            assertEquals("""{"host":"keep"}""", hostOtherNew.readText())
            assertEquals("""{"sibling_host":"keep"}""", siblingHostNew.readText())
            assertEquals("""{"receipt":"keep"}""", receiptQueueNew.readText())
            assertEquals("""{"receipt_pref":"keep"}""", receiptPrefsNew.readText())
            assertEquals("""{"ledger":"keep"}""", postedLedgerNew.readText())
            assertEquals("""{"snap":"keep"}""", playSnapshotsNew.readText())
            assertEquals("""{"nonhex":"keep"}""", nonHexQueueNew.readText())
            assertEquals("""{"upperhex":"keep"}""", upperHexQueueNew.readText())
            assertEquals("""{"nonhex_dir_queue":"keep"}""", nonHexDirQueueNew.readText())
            assertEquals("""{"nonhex_dir_identity":"keep"}""", nonHexDirIdentityNew.readText())

            // Active store remains fully writable after purging its own orphaned .json.new temp file.
            reopenedStore.save(
                appUserId = "user_after_purge",
                mutation = AppActorQueuedAttributeMutation(attributes = mapOf("plan" to JsonPrimitive("pro"))),
            )
            assertEquals(
                AppActorQueuedAttributeMutation(attributes = mapOf("plan" to JsonPrimitive("pro"))),
                reopenedStore.load("user_after_purge"),
            )
        } finally {
            listOf(
                hostOtherNew, siblingHostNew, receiptQueueNew, receiptPrefsNew, postedLedgerNew,
                playSnapshotsNew, nonHexQueueNew, upperHexQueueNew, nonHexDirQueueNew, nonHexDirIdentityNew,
            ).forEach { it.delete() }
        }
    }

    @Test
    fun readOnlyPreferencesSanitizesInMemoryAndCompletesDeferredDiskPurgeOnceWritable() {
        val apiKey = "pk_test_123"
        val scope = AppActorCacheResource.apiKeyScopeHash(apiKey)
        val primaryDir = AppActorProjectStorage.open(context, apiKey)
        val prefsDir = File(primaryDir, "preferences").apply { mkdirs() }
        val queueName = "appactor_attribute_queue_$scope"
        val queueFile = File(prefsDir, "$queueName.json")

        context.appActorPreferences(queueName, primaryDir).edit()
            .putString(
                "pending:user_mixed",
                """{"attributes":{"${'$'}idfa":"bad","color":"green"},"integrationIdentifiers":{"gclid":"bad"}}""",
            )
            .putString(
                "pending:user_retired_only",
                """{"attributes":{"${'$'}appsflyerId":"af-bad"},"attribution":{"provider":"adjust"}}""",
            )
            .putString("advertising_users", """["user_mixed"]""")
            .apply()
        val corruptFile = File(prefsDir, "$queueName.json.corrupt").apply { writeText("{bad") }

        assertTrue(prefsDir.setWritable(false))
        try {
            val readOnlyStore = AppActorSharedPrefsAttributeQueueStore(context, apiKey, primaryDir)
            assertTrue(readOnlyStore.legacyDiskPurgePending)

            // In-memory reads strip retired keys and hide retired-only users without crashing.
            assertEquals(listOf("user_mixed"), readOnlyStore.pendingAppUserIds())
            assertEquals(
                AppActorQueuedAttributeMutation(attributes = mapOf("color" to JsonPrimitive("green"))),
                readOnlyStore.load("user_mixed"),
            )
            assertNull(readOnlyStore.load("user_retired_only"))

            // Real custom attribute writes still throw when storage is read-only.
            val writeFailure = runCatching {
                readOnlyStore.save("user_mixed", AppActorQueuedAttributeMutation(attributes = mapOf("tier" to JsonPrimitive("pro"))))
            }.exceptionOrNull()
            assertTrue(writeFailure is com.appactor.android.models.AppActorError.Unknown)

            // Restoring write permission allows the next read/write on the same store to erase legacy bytes on disk.
            assertTrue(prefsDir.setWritable(true))
            assertEquals(
                AppActorQueuedAttributeMutation(attributes = mapOf("color" to JsonPrimitive("green"))),
                readOnlyStore.load("user_mixed"),
            )
            assertFalse(readOnlyStore.legacyDiskPurgePending)
            assertFalse(corruptFile.exists())

            val diskText = queueFile.readText()
            assertTrue(diskText.contains("color") && diskText.contains("green"))
            assertFalse(diskText.contains("idfa") || diskText.contains("gclid") ||
                diskText.contains("appsflyer") || diskText.contains("advertising_users") ||
                diskText.contains("user_retired_only"))
        } finally {
            prefsDir.setWritable(true)
            corruptFile.delete()
        }
    }

    @Test
    fun knownAttributesPersistPerProjectScrubRetiredKeysAndEvictOldestUsers() {
        store.saveKnownAttributes(
            "user_0",
            mapOf(
                "tier" to JsonPrimitive("gold"),
                "\$fcmToken" to JsonPrimitive("drop-me"),
            ),
        )
        assertTrue(store.pendingAppUserIds().isEmpty())

        val reopened = AppActorSharedPrefsAttributeQueueStore(context, "pk_test_123")
        assertEquals(mapOf("tier" to JsonPrimitive("gold")), reopened.loadKnownAttributes("user_0"))

        val other = AppActorSharedPrefsAttributeQueueStore(context, "pk_other")
        assertTrue(other.loadKnownAttributes("user_0").isEmpty())
        other.clearAll()

        for (index in 1..8) {
            reopened.saveKnownAttributes("user_$index", mapOf("idx" to JsonPrimitive(index)))
        }
        assertTrue(reopened.loadKnownAttributes("user_0").isEmpty())
        assertEquals(mapOf("idx" to JsonPrimitive(8)), reopened.loadKnownAttributes("user_8"))

        reopened.clearAll()
        assertTrue(reopened.loadKnownAttributes("user_8").isEmpty())
    }
}
