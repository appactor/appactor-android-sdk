package com.appactor.android.api

import com.appactor.android.storage.appActorPreferences
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.cache.AppActorCacheDiskStore
import com.appactor.android.cache.AppActorCacheEntry
import com.appactor.android.cache.AppActorCacheResource
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorOptions
import com.appactor.android.models.AppActorOffering
import com.appactor.android.models.AppActorOfferings
import com.appactor.android.models.AppActorPackage
import com.appactor.android.models.AppActorPackageType
import com.appactor.android.models.AppActorPlatformInfo
import com.appactor.android.storage.AppActorAtomicJsonPostedLedgerStore
import com.appactor.android.storage.AppActorAtomicJsonReceiptQueueStore
import com.appactor.android.models.toLegacyOptions
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.pipeline.AppActorRetryConfiguration
import com.appactor.android.storage.AppActorReceiptQueuePhase
import com.appactor.android.storage.AppActorSharedPrefsIdentityStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
class AppActorConfigureTests {
    @Test
    fun resetWipesIdentityAndReceiptsEvenIfAttributeStorageIsBlocked() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        stubBackend().use { backend ->
            val config = AppActorConfiguration(context, "pk_test", "alice", backend.baseUrl, options = testOptionsForLocalBackend())
            AppActor.configure(config)
            AppActor.awaitBootstrapForTests()
            val prefs = File(config.storageDirectory, "preferences")
            val queue = "appactor_attribute_queue_" + AppActorCacheResource.apiKeyScopeHash(config.apiKey)
            context.appActorPreferences(queue).edit().putString("pending", "offline").apply()
            AppActorAtomicJsonPostedLedgerStore(context).markPosted("paid")
            val file = File(prefs, "$queue.json")
            file.delete()
            file.mkdirs()
            File(file, "block").writeText("blocked")
            File(prefs, "$queue.json.new").mkdirs()
            val failure = runCatching { AppActor.reset() }.exceptionOrNull()
            assertTrue(failure is com.appactor.android.models.AppActorError)
            assertNull(AppActorSharedPrefsIdentityStore(context).currentAppUserId)
            assertTrue(AppActorAtomicJsonPostedLedgerStore(context).snapshot().isEmpty())
        }
    }

    @Test
    fun temporaryReadFailureIsNotTreatedAsAMissingRetryConfiguration() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.noBackupFilesDir, "appactor/receipt-retry.properties")
        assertNull(AppActorRetryConfiguration.load(context))
        file.mkdirs()
        try {
            assertTrue(runCatching { AppActorRetryConfiguration.load(context) }.exceptionOrNull() is java.io.IOException)
        } finally {
            file.delete()
        }
    }

    @Test
    fun configurationOpensDeviceStorageOffMainAndResetClearsForegroundRetry() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val mainAccesses = CopyOnWriteArrayList<String>()
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File {
                if (Looper.myLooper() == Looper.getMainLooper()) mainAccesses += "noBackupFilesDir"
                return super.getNoBackupFilesDir()
            }
        }
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        val retry = File(app.noBackupFilesDir, "appactor/receipt-retry.properties")
        stubBackend().use { backend ->
            val config = AppActorConfiguration(context, "pk_test", baseUrl = backend.baseUrl, options = testOptionsForLocalBackend())
            AppActor.configure(config)
            assertTrue(retry.exists())
            AppActor.reset()
            assertFalse(retry.exists())
            assertTrue(mainAccesses.toString(), mainAccesses.isEmpty())
        }
    }

    @Test
    fun coldRetryMustSelectProjectBeforeOpeningReceiptFile() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        val posts = CopyOnWriteArrayList<String>()
        TestBackendServer { request ->
            posts += request.path.orEmpty()
            jsonResponse(googleReceiptEnvelope("retry", "user_android_123"))
        }.use { backend ->
            val factory = com.appactor.android.internal.runtime.AppActorRuntimeFactory(
                storeAdapterFactory = { FakeStoreAdapter() }, appVersionProvider = { "1" }, countryProvider = { "TR" },
            )
            fun config(key: String) = AppActorConfiguration(context, key, baseUrl = backend.baseUrl, options = testOptionsForLocalBackend())
            val runtime = factory.create(config("pk_A"), 1, onPipelineEvent = {})
            runtime.receiptQueueStore.upsert(queueItem())
            runtime.scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            AppActorRetryConfiguration.save(config("pk_B"))
            assertFalse(AppActor.drainAfterProcessDeath(context))
            assertTrue(posts.isEmpty())
            val again = factory.create(config("pk_A"), 2, onPipelineEvent = {})
            assertEquals(1, again.receiptQueueStore.snapshot().size)
            again.scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            Unit
        }
    }


    @Test
    fun `cold retry drains without installing a runtime and reset clears configuration`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        com.appactor.android.storage.AppActorSharedPrefsAttributeQueueStore(context, "pk_test").save(
            "user_android_123",
            com.appactor.android.storage.AppActorQueuedAttributeMutation(
                attributes = mapOf("tier" to kotlinx.serialization.json.JsonPrimitive("gold")),
            ),
        )
        TestBackendServer { request ->
            when {
                request.path.orEmpty().endsWith("/attributes") -> {
                    calls += "attribute"
                    okhttp3.mockwebserver.MockResponse().setResponseCode(204)
                }
                else -> {
                    if (request.path.orEmpty().endsWith("/receipts/google")) calls += "receipt"
                    jsonResponse(googleReceiptEnvelope("retry", "user_android_123"))
                }
            }
        }.use { backend ->
            val config = AppActorConfiguration(context, "pk_test", baseUrl = backend.baseUrl, options = testOptionsForLocalBackend())
            com.appactor.android.pipeline.AppActorRetryConfiguration.save(config)
            com.appactor.android.storage.AppActorSharedPrefsIdentityStore(context).setAppUserId("user_android_123")
            AppActorAtomicJsonReceiptQueueStore(context).upsert(queueItem())
            assertNull(AppActor.captureOsRetryJobProcessor())
            assertFalse(AppActor.drainAfterProcessDeath(context))
            assertEquals(listOf("attribute", "receipt"), calls.toList())
            assertTrue(AppActorAtomicJsonReceiptQueueStore(context).snapshot().isEmpty())
            assertFalse(AppActor.isConfigured())
            assertNotNull(com.appactor.android.pipeline.AppActorRetryConfiguration.load(context))
            AppActor.configure(config)
            AppActor.reset()
            assertNull(com.appactor.android.pipeline.AppActorRetryConfiguration.load(context))
        }
    }

    @Test
    fun `cold headless drain purges legacy integration and referrer data before network flush while preserving normal attributes and receipts`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        val apiKey = "pk_test_headless_legacy"
        val scope = com.appactor.android.cache.AppActorCacheResource.apiKeyScopeHash(apiKey)
        val storageDir = com.appactor.android.storage.AppActorProjectStorage.open(context, apiKey)
        val identityPrefs = context.appActorPreferences("appactor_identity", storageDir)
        identityPrefs.edit()
            .putString("appactor_billing_app_user_id", "user_android_123")
            .putString("appactor_billing_install_id", "install_keep_headless")
            .putString("appactor_billing_install_referrer", "sha256:legacy_referrer")
            .apply()
        val queuePrefs = context.appActorPreferences("appactor_attribute_queue_$scope", storageDir)
        queuePrefs.edit()
            .putString(
                "pending:user_android_123",
                """
                {
                  "attributes": {
                    "tier": "gold",
                    "${'$'}fcmToken": "legacy_push",
                    "${'$'}tcString": "CO.legacy",
                    "${'$'}limitAdTracking": "true",
                    "${'$'}appsflyerId": "af_legacy",
                    "integration.custom": "drop_me",
                    "gaid": "12345678-1234-1234-1234-123456789abc"
                  },
                  "unsetAttributes": ["old_custom", "${'$'}adUserData", "${'$'}fcmToken"],
                  "integrationIdentifiers": {"gclid": "legacy_click", "appactor_install_id": "install_keep_headless"},
                  "unsetIntegrationIdentifiers": ["gps_adid", "fire_adid"],
                  "attribution": {"provider": "adjust", "campaign": "legacy_campaign", "identifiers": {"adjust_adid": "adj_1"}}
                }
                """.trimIndent(),
            )
            .putString("delivered_attribution_users", """["user_android_123"]""")
            .putString("advertising_users", """["user_android_123"]""")
            .putStringSet("pending_ad_revocations", setOf("user_android_123"))
            .putString("attribution_snapshot:user_android_123", """{"provider":"custom"}""")
            .apply()

        val requestPaths = java.util.concurrent.CopyOnWriteArrayList<String>()
        val patchedBodies = java.util.concurrent.CopyOnWriteArrayList<String>()
        val deletedKeys = java.util.concurrent.CopyOnWriteArrayList<String>()
        TestBackendServer { request ->
            val path = request.path.orEmpty()
            requestPaths += "${request.method} $path"
            when {
                request.method == "PATCH" && path.endsWith("/attributes") -> {
                    patchedBodies += request.body.readUtf8()
                    okhttp3.mockwebserver.MockResponse().setResponseCode(204)
                }
                request.method == "DELETE" && path.contains("/attributes/") -> {
                    deletedKeys += path.substringAfterLast("/attributes/")
                    okhttp3.mockwebserver.MockResponse().setResponseCode(204)
                }
                path.endsWith("/receipts/google") -> {
                    jsonResponse(googleReceiptEnvelope("retry_clean", "user_android_123"))
                }
                else -> okhttp3.mockwebserver.MockResponse().setResponseCode(500)
            }
        }.use { backend ->
            val config = AppActorConfiguration(context, apiKey, baseUrl = backend.baseUrl, options = testOptionsForLocalBackend())
            com.appactor.android.pipeline.AppActorRetryConfiguration.save(config)
            AppActorAtomicJsonReceiptQueueStore(context, storageDir).upsert(queueItem())
            assertFalse(AppActor.drainAfterProcessDeath(context))

            assertTrue("Unexpected integration/attribution request: $requestPaths", requestPaths.none {
                "integration-identifiers" in it || "/attribution" in it
            })
            assertEquals(1, patchedBodies.size)
            val patched = patchedBodies.single()
            assertTrue(patched.contains("\"tier\":\"gold\""))
            assertFalse(patched.contains("fcmToken"))
            assertFalse(patched.contains("tcString"))
            assertFalse(patched.contains("limitAdTracking"))
            assertFalse(patched.contains("appsflyerId"))
            assertFalse(patched.contains("integration.custom"))
            assertFalse(patched.contains("gaid"))
            assertEquals(listOf("old_custom"), deletedKeys.toList())
            assertTrue(AppActorAtomicJsonReceiptQueueStore(context, storageDir).snapshot().isEmpty())
            assertFalse(identityPrefs.contains("appactor_billing_install_referrer"))
            assertEquals("install_keep_headless", identityPrefs.getString("appactor_billing_install_id", null))
            assertFalse(queuePrefs.contains("delivered_attribution_users"))
            assertFalse(queuePrefs.contains("advertising_users"))
            assertFalse(queuePrefs.contains("pending_ad_revocations"))
            assertFalse(queuePrefs.contains("attribution_snapshot:user_android_123"))
        }
    }

    @Test
    fun `configure purges legacy queue and referrer state before any network flush while flushing normal custom attributes`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        val apiKey = "pk_test_configure_legacy"
        val scope = AppActorCacheResource.apiKeyScopeHash(apiKey)
        val storageDir = com.appactor.android.storage.AppActorProjectStorage.open(context, apiKey)
        val identityPrefs = context.appActorPreferences("appactor_identity", storageDir)
        identityPrefs.edit()
            .putString("appactor_billing_app_user_id", "user_upgrade")
            .putString("appactor_billing_install_id", "install_keep_configure")
            .putString("appactor_billing_install_referrer", "utm_source=legacy_ref")
            .apply()
        val queuePrefs = context.appActorPreferences("appactor_attribute_queue_$scope", storageDir)
        queuePrefs.edit()
            .putString(
                "pending:user_upgrade",
                """
                {
                  "attributes": {
                    "favorite_plan": "annual",
                    "${'$'}fcmToken": "drop_fcm",
                    "${'$'}adPersonalization": true,
                    "${'$'}appsflyerId": "drop_af"
                  },
                  "unsetAttributes": ["${'$'}tcString", "legacy_custom_unset"],
                  "integrationIdentifiers": {"adjust_adid": "drop_adj"},
                  "unsetIntegrationIdentifiers": ["gps_adid"],
                  "attribution": {"provider": "custom", "campaign": "drop_camp"}
                }
                """.trimIndent(),
            )
            .putString("delivered_attribution_users", """["user_upgrade"]""")
            .putString("advertising_users", """["user_upgrade"]""")
            .putStringSet("pending_ad_revocations", setOf("user_upgrade"))
            .putString("attribution_snapshot:user_upgrade", """{"provider":"custom"}""")
            .apply()

        val requestPaths = java.util.concurrent.CopyOnWriteArrayList<String>()
        val patchedBodies = java.util.concurrent.CopyOnWriteArrayList<String>()
        val deletedKeys = java.util.concurrent.CopyOnWriteArrayList<String>()
        TestBackendServer { request ->
            val path = request.path.orEmpty()
            requestPaths += "${request.method} $path"
            when {
                request.method == "PATCH" && path.endsWith("/v1/payment/users/user_upgrade/attributes") -> {
                    patchedBodies += request.body.readUtf8()
                    MockResponse().setResponseCode(204)
                }
                request.method == "DELETE" && path.contains("/v1/payment/users/user_upgrade/attributes/") -> {
                    deletedKeys += path.substringAfterLast("/attributes/")
                    MockResponse().setResponseCode(204)
                }
                path.startsWith("/v1/customers/user_upgrade") -> jsonResponse(customerEnvelope("req_cust", "user_upgrade"))
                path.startsWith("/v1/payment/offerings") -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                else -> MockResponse().setResponseCode(204)
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = apiKey,
                    appUserId = "user_upgrade",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                ),
            )
            AppActor.awaitBootstrapForTests()
            assertTrue("Unexpected legacy route call: $requestPaths", requestPaths.none {
                "integration-identifiers" in it || "/attribution" in it
            })
            assertTrue("Expected normal attribute flush: $patchedBodies", patchedBodies.any {
                it.contains("\"favorite_plan\":\"annual\"")
            })
            assertTrue(patchedBodies.none {
                it.contains("fcmToken") || it.contains("adPersonalization") || it.contains("appsflyerId")
            })
            assertEquals(listOf("legacy_custom_unset"), deletedKeys.toList())
            assertFalse(identityPrefs.contains("appactor_billing_install_referrer"))
            assertEquals("install_keep_configure", identityPrefs.getString("appactor_billing_install_id", null))
            assertFalse(queuePrefs.contains("delivered_attribution_users"))
            assertFalse(queuePrefs.contains("advertising_users"))
            assertFalse(queuePrefs.contains("pending_ad_revocations"))
            assertFalse(queuePrefs.contains("attribution_snapshot:user_upgrade"))
        }
    }

    @Test
    fun `early-return headless drain followed by normal configure purges legacy queue, referrer, and corrupt files before any network call`() = runBlocking {
        assertEquals("0.1.15", AppActor.sdkVersion)
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }

        // Test all three early-return headless paths:
        // 1) no saved retry config, 2) saved retry config with empty receipt queue, 3) pending receipt with missing identity.
        for (scenario in listOf("no_retry_config", "empty_receipt_queue", "missing_identity")) {
            resetApiTestState()
            AppActor.storeAdapterFactory = { FakeStoreAdapter() }
            val apiKey = "pk_test_early_$scenario"
            val scope = AppActorCacheResource.apiKeyScopeHash(apiKey)
            val storageDir = com.appactor.android.storage.AppActorProjectStorage.open(context, apiKey)
            val prefsDir = File(storageDir, "preferences").apply { mkdirs() }

            val identityPrefs = context.appActorPreferences("appactor_identity", storageDir)
            identityPrefs.edit().apply {
                if (scenario != "missing_identity") {
                    putString("appactor_billing_app_user_id", "user_$scenario")
                } else {
                    remove("appactor_billing_app_user_id")
                }
                putString("appactor_billing_install_id", "install_$scenario")
                putString("appactor_billing_install_referrer", "sha256:legacy_$scenario")
            }.apply()
            val identityCorrupt = File(prefsDir, "appactor_identity.json.corrupt")
                .apply { writeText("""{"appactor_billing_install_referrer":"bad"""") }

            val queuePrefs = context.appActorPreferences("appactor_attribute_queue_$scope", storageDir)
            queuePrefs.edit()
                .putString(
                    "pending:user_$scenario",
                    """{"attributes":{"plan":"pro","${'$'}fcmToken":"drop_fcm"},"integrationIdentifiers":{"gclid":"drop_click"},"attribution":{"provider":"adjust"}}""",
                )
                .putString("advertising_users", """["user_$scenario"]""")
                .putStringSet("pending_ad_revocations", setOf("user_$scenario"))
                .putString("attribution_snapshot:user_$scenario", """{"provider":"custom"}""")
                .apply()
            val queueCorrupt = File(prefsDir, "appactor_attribute_queue_$scope.json.corrupt")
                .apply { writeText("""{"integrationIdentifiers":{"gaid":"corrupt"""") }

            val requestPaths = java.util.concurrent.CopyOnWriteArrayList<String>()
            val patchedBodies = java.util.concurrent.CopyOnWriteArrayList<String>()
            TestBackendServer { request ->
                val path = request.path.orEmpty()
                requestPaths += "${request.method} $path"
                when {
                    request.method == "PATCH" && path.endsWith("/attributes") -> {
                        patchedBodies += request.body.readUtf8()
                        MockResponse().setResponseCode(204)
                    }
                    path.startsWith("/v1/customers/") -> jsonResponse(customerEnvelope("req_$scenario", "user_$scenario"))
                    path.startsWith("/v1/payment/offerings") -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                    path.endsWith("/receipts/google") -> jsonResponse(googleReceiptEnvelope("req_rcpt_$scenario", "user_$scenario"))
                    else -> MockResponse().setResponseCode(204)
                }
            }.use { backend ->
                val config = AppActorConfiguration(
                    context = context,
                    apiKey = apiKey,
                    appUserId = "user_$scenario",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
                if (scenario != "no_retry_config") {
                    AppActorRetryConfiguration.save(config)
                } else {
                    AppActorRetryConfiguration.clear(context)
                }
                if (scenario == "missing_identity") {
                    AppActorAtomicJsonReceiptQueueStore(context, storageDir).upsert(queueItem())
                }

                val drainResult = AppActor.drainAfterProcessDeath(context)
                assertEquals(scenario, scenario == "missing_identity", drainResult)
                assertTrue("$scenario headless early-return made unexpected network calls: $requestPaths", requestPaths.isEmpty())

                if (scenario != "no_retry_config") {
                    // When retry config existed, headless wake already purged legacy & corrupt state before returning.
                    assertFalse("$scenario identity corrupt", identityCorrupt.exists())
                    assertFalse("$scenario queue corrupt", queueCorrupt.exists())
                    assertFalse("$scenario referrer", identityPrefs.contains("appactor_billing_install_referrer"))
                    assertFalse("$scenario advertising_users", queuePrefs.contains("advertising_users"))
                    assertFalse("$scenario pending_ad_revocations", queuePrefs.contains("pending_ad_revocations"))
                }

                // Subsequent normal configure() purges any remaining legacy/corrupt state before any network call.
                AppActor.configure(config)
                AppActor.awaitBootstrapForTests()

                assertTrue("$scenario unexpected legacy route: $requestPaths", requestPaths.none {
                    "integration-identifiers" in it || "/attribution" in it
                })
                assertTrue("$scenario expected normal attribute flush: $patchedBodies", patchedBodies.any {
                    it.contains("\"plan\":\"pro\"")
                })
                assertTrue("$scenario leaked removed key: $patchedBodies", patchedBodies.none {
                    it.contains("fcmToken") || it.contains("gclid")
                })
                assertFalse("$scenario identity corrupt after configure", identityCorrupt.exists())
                assertFalse("$scenario queue corrupt after configure", queueCorrupt.exists())
                assertFalse("$scenario referrer after configure", identityPrefs.contains("appactor_billing_install_referrer"))
                assertEquals("install_$scenario", identityPrefs.getString("appactor_billing_install_id", null))
                assertFalse("$scenario advertising_users after configure", queuePrefs.contains("advertising_users"))
                assertFalse("$scenario pending_ad_revocations after configure", queuePrefs.contains("pending_ad_revocations"))
                assertFalse("$scenario attribution_snapshot after configure", queuePrefs.contains("attribution_snapshot:user_$scenario"))
            }
        }
    }

    private data class SeededReadOnlyUpgradeFixture(
        val apiKey: String,
        val userId: String,
        val installId: String,
        val storageDir: File,
        val prefsDir: File,
        val identityFile: File,
        val identityCorrupt: File,
        val identityNew: File,
        val queueFile: File,
        val queueCorrupt: File,
        val queueNew: File,
    )

    private fun seedReadOnlyUpgradeFixture(
        context: Context,
        apiKey: String,
        userId: String = "user_android_123",
        installId: String,
    ): SeededReadOnlyUpgradeFixture {
        val scope = AppActorCacheResource.apiKeyScopeHash(apiKey)
        val storageDir = com.appactor.android.storage.AppActorProjectStorage.open(context, apiKey)
        val prefsDir = File(storageDir, "preferences").apply { mkdirs() }

        val identityFile = File(prefsDir, "appactor_identity.json")
        context.appActorPreferences("appactor_identity", storageDir).edit()
            .putString("appactor_billing_app_user_id", userId)
            .putString("appactor_billing_install_id", installId)
            .putString("appactor_billing_install_referrer", "sha256:legacy_readonly_ref")
            .apply()
        val identityCorrupt = File(prefsDir, "appactor_identity.json.corrupt")
            .apply { writeText("""{"appactor_billing_install_referrer":"bad_corrupt"""") }
        val identityNew = File(prefsDir, "appactor_identity.json.new")
            .apply { writeText("""{"appactor_billing_install_referrer":"bad_new"""") }

        val queueName = "appactor_attribute_queue_$scope"
        val queueFile = File(prefsDir, "$queueName.json")
        context.appActorPreferences(queueName, storageDir).edit()
            .putString(
                "pending:$userId",
                """{"attributes":{"${'$'}idfa":"bad-idfa","color":"blue"},"integrationIdentifiers":{"gclid":"bad-gclid"},"attribution":{"provider":"adjust","campaign":"spring"}}""",
            )
            .putString(
                "pending:retired_only_user",
                """{"attributes":{"${'$'}appsflyerId":"af-only"},"integrationIdentifiers":{"fbp":"fb.1"}}""",
            )
            .putString("advertising_users", """["$userId"]""")
            .putStringSet("pending_ad_revocations", setOf(userId))
            .putString("attribution_snapshot:$userId", """{"provider":"adjust"}""")
            .apply()
        val queueCorrupt = File(prefsDir, "$queueName.json.corrupt")
            .apply { writeText("""{"integrationIdentifiers":{"gaid":"bad_corrupt"""") }
        val queueNew = File(prefsDir, "$queueName.json.new")
            .apply { writeText("""{"integrationIdentifiers":{"gaid":"bad_new"""") }

        val customerCacheStore = com.appactor.android.cache.AppActorCustomerCacheStore(
            com.appactor.android.cache.AppActorETagManager(
                diskStore = AppActorCacheDiskStore(context, File(storageDir, "http-cache")),
                responseVerificationEnabled = false,
            ),
        )
        customerCacheStore.save(
            appUserId = userId,
            payload = """
                {
                  "requestId": "req_cached_premium",
                  "appUserId": "$userId",
                  "customer": {
                    "entitlements": {
                      "premium": {
                        "isActive": true,
                        "productId": "com.appactor.pro.monthly",
                        "expiresAt": "2099-01-01T00:00:00Z"
                      }
                    },
                    "subscriptions": {},
                    "nonSubscriptions": {}
                  }
                }
            """.trimIndent(),
            eTag = "\"etag_cached_premium\"",
            verified = true,
        )

        val receiptQueue = AppActorAtomicJsonReceiptQueueStore(context, storageDir)
        receiptQueue.upsert(queueItem())

        return SeededReadOnlyUpgradeFixture(
            apiKey = apiKey,
            userId = userId,
            installId = installId,
            storageDir = storageDir,
            prefsDir = prefsDir,
            identityFile = identityFile,
            identityCorrupt = identityCorrupt,
            identityNew = identityNew,
            queueFile = queueFile,
            queueCorrupt = queueCorrupt,
            queueNew = queueNew,
        )
    }

    private fun premiumGoogleReceiptResponse(requestId: String): String = """
        {
          "status": "ok",
          "requestId": "$requestId",
          "customer": {
            "entitlements": {
              "premium": {
                "isActive": true,
                "productId": "com.appactor.pro.monthly",
                "expiresAt": "2099-01-01T00:00:00Z"
              }
            },
            "subscriptions": {},
            "nonSubscriptions": {}
          },
          "acknowledgePurchase": true,
          "consumePurchase": false
        }
    """.trimIndent()

    private fun assertNoRetiredRequestsOrKeys(
        phase: String,
        requestPaths: List<String>,
        patchedBodies: List<String>,
    ) {
        assertTrue("Unexpected legacy route during $phase: $requestPaths", requestPaths.none {
            "integration-identifiers" in it || "/attribution" in it
        })
        assertTrue("Leaked retired key during $phase: $patchedBodies", patchedBodies.none {
            it.contains("idfa") || it.contains("gclid") || it.contains("adjust") ||
                it.contains("appsflyer") || it.contains("integrationIdentifiers") || it.contains("attribution")
        })
    }

    @Test
    fun `read-only preferences directory preserves offline premium, headless drain, and sanitized queued attribute on disk when PATCH fails transiently`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        val fixture = seedReadOnlyUpgradeFixture(
            context = context,
            apiKey = "pk_test_readonly_persisted",
            installId = "install_readonly_persisted",
        )

        val requestPaths = CopyOnWriteArrayList<String>()
        val patchedBodies = CopyOnWriteArrayList<String>()
        val postedReceipts = CopyOnWriteArrayList<String>()

        TestBackendServer { request ->
            val path = request.path.orEmpty()
            requestPaths += "${request.method} $path"
            when {
                // Return temporary 503 for attribute PATCH so normal color=blue stays deterministically queued.
                request.method == "PATCH" && path.endsWith("/attributes") -> {
                    patchedBodies += request.body.readUtf8()
                    MockResponse().setResponseCode(503)
                }
                path.endsWith("/receipts/google") -> {
                    postedReceipts += request.body.readUtf8()
                    jsonResponse(premiumGoogleReceiptResponse("req_rcpt_ro_persisted"))
                }
                path.startsWith("/v1/payment/offerings") -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                else -> MockResponse().setResponseCode(503)
            }
        }.use { backend ->
            val config = AppActorConfiguration(
                context = context,
                apiKey = fixture.apiKey,
                appUserId = fixture.userId,
                baseUrl = backend.baseUrl,
                options = testOptionsForLocalBackend(),
            )
            AppActorRetryConfiguration.save(config)

            assertTrue("Test requires setting preferences dir read-only", fixture.prefsDir.setWritable(false))
            try {
                // 1) Headless receipt drain succeeds and reaches receipt_queue.json despite read-only preferences/.
                val headlessPending = AppActor.drainAfterProcessDeath(context)
                assertFalse("Expected headless receipt drain to finish queued receipt cleanly", headlessPending)
                assertEquals(1, postedReceipts.size)
                assertTrue(
                    "Receipt queue should be drained after post",
                    AppActorAtomicJsonReceiptQueueStore(context, fixture.storageDir).snapshot().isEmpty(),
                )
                assertTrue("Expected sanitized attribute attempt before receipt: $patchedBodies", patchedBodies.any {
                    it.contains("\"color\":\"blue\"")
                })
                assertNoRetiredRequestsOrKeys("headless drain (503)", requestPaths, patchedBodies)

                // 2) AppActor.configure() succeeds, offline premium entitlement is immediately readable,
                //    and startup attempts only normal attributes (zero retired keys).
                patchedBodies.clear()
                AppActor.configure(config)
                assertEquals(true, AppActor.shared.customerInfo.entitlements["premium"]?.isActive)
                AppActor.awaitBootstrapForTests()
                assertEquals(true, AppActor.shared.customerInfo.entitlements["premium"]?.isActive)
                assertTrue("Expected sanitized custom attribute attempt during configure: $patchedBodies", patchedBodies.any {
                    it.contains("\"color\":\"blue\"")
                })
                assertNoRetiredRequestsOrKeys("configure (503)", requestPaths, patchedBodies)

                // 3) Real user attribute / account switch write errors are STILL NOT swallowed on read-only preferences/.
                val attrWriteFailure = runCatching {
                    AppActor.shared.setAttribute("tier", com.appactor.android.models.AppActorAttributeValue.string("gold"))
                }.exceptionOrNull()
                assertTrue("Real attribute write failure must propagate: $attrWriteFailure", attrWriteFailure is com.appactor.android.models.AppActorError.Unknown)
                assertTrue("Expected IOException cause on attribute write failure: ${attrWriteFailure?.cause}", attrWriteFailure?.cause is java.io.IOException)

                val identityWriteFailure = runCatching {
                    AppActorSharedPrefsIdentityStore(context, fixture.storageDir).setAppUserId("another_user")
                }.exceptionOrNull()
                assertTrue("Real identity write failure must propagate: $identityWriteFailure", identityWriteFailure is com.appactor.android.models.AppActorError.Unknown)
                assertTrue("Expected IOException cause on identity write failure: ${identityWriteFailure?.cause}", identityWriteFailure?.cause is java.io.IOException)
            } finally {
                assertTrue(fixture.prefsDir.setWritable(true))
            }

            // 4) Once write permission returns, deferred disk purge strips retired keys while color=blue stays queued on disk.
            val healedIdentity = AppActorSharedPrefsIdentityStore(context, fixture.storageDir)
            val healedQueue = com.appactor.android.storage.AppActorSharedPrefsAttributeQueueStore(context, fixture.apiKey, fixture.storageDir)
            assertFalse(healedIdentity.legacyDiskPurgePending)
            assertFalse(healedQueue.legacyDiskPurgePending)
            assertEquals(fixture.installId, healedIdentity.installId)
            assertEquals(fixture.userId, healedIdentity.currentAppUserId)
            assertFalse(fixture.identityCorrupt.exists())
            assertFalse(fixture.identityNew.exists())
            assertFalse(fixture.queueCorrupt.exists())
            assertFalse(fixture.queueNew.exists())

            val identityDiskText = fixture.identityFile.readText()
            assertFalse("Referrer should be erased from disk: $identityDiskText", identityDiskText.contains("install_referrer"))
            assertTrue("Persisted queue file must exist while PATCH fails with 503", fixture.queueFile.exists())
            val queueDiskText = fixture.queueFile.readText()
            assertTrue("Normal attribute color=blue should remain queued on disk: $queueDiskText", queueDiskText.contains("color") && queueDiskText.contains("blue"))
            assertFalse("Retired bytes should be erased from disk: $queueDiskText", queueDiskText.contains("idfa") ||
                queueDiskText.contains("gclid") || queueDiskText.contains("adjust") ||
                queueDiskText.contains("appsflyer") || queueDiskText.contains("advertising_users") ||
                queueDiskText.contains("pending_ad_revocations") || queueDiskText.contains("attribution_snapshot"))
            assertEquals(listOf(fixture.userId), healedQueue.pendingAppUserIds())
            assertEquals(
                mapOf("color" to kotlinx.serialization.json.JsonPrimitive("blue")),
                healedQueue.load(fixture.userId)?.attributes,
            )
            assertNoRetiredRequestsOrKeys("post-recovery (503)", requestPaths, patchedBodies)
        }
    }

    @Test
    fun `read-only preferences directory delivers sanitized queued attribute on 200 OK and empties queue once writable`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        val fixture = seedReadOnlyUpgradeFixture(
            context = context,
            apiKey = "pk_test_readonly_delivered",
            installId = "install_readonly_delivered",
        )

        val requestPaths = CopyOnWriteArrayList<String>()
        val patchedBodies = CopyOnWriteArrayList<String>()
        val postedReceipts = CopyOnWriteArrayList<String>()
        val patchCount = java.util.concurrent.atomic.AtomicInteger(0)
        // Gate the post-bootstrap attribute flush (attempt #3) until preferences/ is writable again
        // so delivery and queue-file cleanup happen deterministically without racing setWritable(true).
        val postRecoveryGate = java.util.concurrent.CountDownLatch(1)

        TestBackendServer { request ->
            val path = request.path.orEmpty()
            requestPaths += "${request.method} $path"
            when {
                request.method == "PATCH" && path.endsWith("/attributes") -> {
                    val attempt = patchCount.incrementAndGet()
                    patchedBodies += request.body.readUtf8()
                    if (attempt >= 3) {
                        postRecoveryGate.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    jsonResponse("""{"requestId":"req_attr_ok_$attempt"}""")
                }
                path.endsWith("/receipts/google") -> {
                    postedReceipts += request.body.readUtf8()
                    jsonResponse(premiumGoogleReceiptResponse("req_rcpt_ro_delivered"))
                }
                path.startsWith("/v1/payment/offerings") -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                else -> MockResponse().setResponseCode(503)
            }
        }.use { backend ->
            val config = AppActorConfiguration(
                context = context,
                apiKey = fixture.apiKey,
                appUserId = fixture.userId,
                baseUrl = backend.baseUrl,
                options = testOptionsForLocalBackend(),
            )
            AppActorRetryConfiguration.save(config)

            assertTrue("Test requires setting preferences dir read-only", fixture.prefsDir.setWritable(false))
            try {
                // 1) Headless drain succeeds, posts receipt, and sends color=blue (attempt #1) with zero retired keys.
                val headlessPending = AppActor.drainAfterProcessDeath(context)
                assertFalse("Expected headless receipt drain to finish queued receipt cleanly", headlessPending)
                assertEquals(1, postedReceipts.size)
                assertTrue(
                    "Receipt queue should be drained after post",
                    AppActorAtomicJsonReceiptQueueStore(context, fixture.storageDir).snapshot().isEmpty(),
                )
                assertEquals(1, patchCount.get())
                assertTrue("Expected sanitized attribute delivery before receipt: $patchedBodies", patchedBodies.any {
                    it.contains("\"color\":\"blue\"")
                })
                assertNoRetiredRequestsOrKeys("headless drain (200)", requestPaths, patchedBodies)

                // 2) AppActor.configure() succeeds, offline premium entitlement is immediately readable,
                //    and startup delivers color=blue (attempt #2) with zero retired keys.
                AppActor.configure(config)
                assertEquals(true, AppActor.shared.customerInfo.entitlements["premium"]?.isActive)
                AppActor.awaitBootstrapForTests()
                assertEquals(true, AppActor.shared.customerInfo.entitlements["premium"]?.isActive)
                assertTrue("Expected at least 2 PATCH deliveries after configure bootstrap", patchCount.get() >= 2)
                assertNoRetiredRequestsOrKeys("configure (200)", requestPaths, patchedBodies)

                // 3) Real user attribute / account switch write errors are STILL NOT swallowed on read-only preferences/.
                val attrWriteFailure = runCatching {
                    AppActor.shared.setAttribute("tier", com.appactor.android.models.AppActorAttributeValue.string("gold"))
                }.exceptionOrNull()
                assertTrue("Real attribute write failure must propagate: $attrWriteFailure", attrWriteFailure is com.appactor.android.models.AppActorError.Unknown)
                assertTrue("Expected IOException cause on attribute write failure: ${attrWriteFailure?.cause}", attrWriteFailure?.cause is java.io.IOException)

                val identityWriteFailure = runCatching {
                    AppActorSharedPrefsIdentityStore(context, fixture.storageDir).setAppUserId("another_user")
                }.exceptionOrNull()
                assertTrue("Real identity write failure must propagate: $identityWriteFailure", identityWriteFailure is com.appactor.android.models.AppActorError.Unknown)
                assertTrue("Expected IOException cause on identity write failure: ${identityWriteFailure?.cause}", identityWriteFailure?.cause is java.io.IOException)
            } finally {
                assertTrue(fixture.prefsDir.setWritable(true))
                postRecoveryGate.countDown()
            }

            // 4) Await deterministic completion of post-recovery 200 OK delivery and full queue drain.
            withTimeout(5_000L) {
                while (
                    patchCount.get() < 3 ||
                    fixture.queueFile.exists() ||
                    fixture.queueCorrupt.exists() ||
                    fixture.queueNew.exists()
                ) {
                    kotlinx.coroutines.delay(25)
                }
            }

            val healedIdentity = AppActorSharedPrefsIdentityStore(context, fixture.storageDir)
            val healedQueue = com.appactor.android.storage.AppActorSharedPrefsAttributeQueueStore(context, fixture.apiKey, fixture.storageDir)
            assertFalse(healedIdentity.legacyDiskPurgePending)
            assertFalse(healedQueue.legacyDiskPurgePending)
            assertEquals(fixture.installId, healedIdentity.installId)
            assertEquals(fixture.userId, healedIdentity.currentAppUserId)
            assertFalse(fixture.identityCorrupt.exists())
            assertFalse(fixture.identityNew.exists())
            assertFalse("Referrer should be erased from disk", fixture.identityFile.readText().contains("install_referrer"))

            assertFalse("Delivered queue file should be cleaned up", fixture.queueFile.exists())
            assertFalse(fixture.queueCorrupt.exists())
            assertFalse(fixture.queueNew.exists())
            assertTrue("Pending user queue should be empty after 200 OK delivery", healedQueue.pendingAppUserIds().isEmpty())
            assertNull(healedQueue.load(fixture.userId))
            assertTrue("Expected color=blue delivered on wire across attempts: $patchedBodies", patchedBodies.count {
                it.contains("\"color\":\"blue\"")
            } >= 3)
            assertNoRetiredRequestsOrKeys("post-recovery delivery (200)", requestPaths, patchedBodies)
        }
    }

    private class StalledBilling : AppActorStoreAdapter by FakeStoreAdapter() {
        val started = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()

        override suspend fun acknowledgePurchase(purchaseToken: String) {
            started.complete(Unit)
            awaitCancellation()
        }

        override fun shutdown() {
            closed.complete(Unit)
        }
    }

    private fun prepareColdRetry(config: AppActorConfiguration): StalledBilling {
        val context = config.applicationContext
        AppActorRetryConfiguration.save(config)
        AppActorSharedPrefsIdentityStore(context).setAppUserId("user_android_123")
        AppActorAtomicJsonReceiptQueueStore(context).upsert(
            queueItem(phase = AppActorReceiptQueuePhase.NeedsFinish).copy(shouldAcknowledge = true)
        )
        return StalledBilling().also { adapter -> AppActor.storeAdapterFactory = { adapter } }
    }

    @Test
    fun `configure takes the queue only after stalled cold billing shuts down and does not reschedule`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        stubBackend().use { backend ->
            val config = AppActorConfiguration(context, "pk_test", baseUrl = backend.baseUrl, options = testOptionsForLocalBackend())
            val adapter = prepareColdRetry(config)
            val job = async { AppActor.drainAfterProcessDeath(context) }
            withTimeout(5000) { adapter.started.await() }
            AppActor.storeAdapterFactory = {
                assertTrue(adapter.closed.isCompleted)
                FakeStoreAdapter()
            }
            withTimeout(3000) { AppActor.configure(config) }
            assertFalse(job.await())
            assertTrue(AppActor.isConfigured())
            assertFalse(AppActor.drainAfterProcessDeath(context))
            AppActor.reset()
        }
    }

    @Test
    fun `reset stops cold billing even without a configured runtime`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val adapter = prepareColdRetry(AppActorConfiguration(context, "pk_test"))
        val job = async { AppActor.drainAfterProcessDeath(context) }
        withTimeout(5000) { adapter.started.await() }
        withTimeout(3000) { AppActor.reset() }
        assertTrue(adapter.closed.isCompleted)
        assertFalse(job.await())
        assertNull(AppActorRetryConfiguration.load(context))
    }

    @Test
    fun `cold billing timeout keeps unfinished receipt and requests retry`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val adapter = prepareColdRetry(AppActorConfiguration(context, "pk_test"))
        assertTrue(withTimeout(5000) { AppActor.drainAfterProcessDeath(context, timeoutMillis = 1000) })
        assertTrue(adapter.started.isCompleted)
        assertTrue(adapter.closed.isCompleted)
        val item = AppActorAtomicJsonReceiptQueueStore(context).snapshot().single()
        assertEquals(AppActorReceiptQueuePhase.NeedsFinish, item.phase)
        assertEquals(0, item.retryCount)
    }

    @Test
    fun `unsigned 404 never becomes customer not found`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        TestBackendServer { jsonResponse("{}", 404) }.use { backend ->
            val config = AppActorConfiguration(context, "pk_test", baseUrl = backend.baseUrl)
            val client = com.appactor.android.backend.client.AppActorHttpBackendClient(config)
            val failure = runCatching { client.getCustomer("user_a", null) }.exceptionOrNull()
            assertTrue(failure is com.appactor.android.backend.client.AppActorBackendException.Http && failure.statusCode == 404)
        }
    }

    @Before
    fun setUp() {
        resetApiTestState()
    }

    @Test
    fun `configure sync works outside coroutine and validates apiKey`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val invalid = runCatching { AppActor.configure(context, "   ") }.exceptionOrNull()
        assertTrue(invalid is com.appactor.android.models.AppActorError.InvalidConfiguration)
        assertFalse(AppActor.isConfigured())

        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        AppActor.configure(context, "pk_test_sync", "user_sync_1")
        assertTrue(AppActor.isConfigured())
        assertEquals("user_sync_1", AppActor.appUserId)

        // Calling inside a coroutine continues to compile and behaves as a no-op when configured.
        runBlocking {
            AppActor.configure(context, "pk_test_sync_2", "user_sync_2")
            assertEquals("user_sync_1", AppActor.appUserId)
            AppActor.reset()
        }
    }

    @Test
    fun `configure sync cancels stalled cold billing without blocking caller`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        stubBackend().use { backend ->
            val adapter = prepareColdRetry(
                AppActorConfiguration(context, "pk_test", baseUrl = backend.baseUrl, options = testOptionsForLocalBackend()),
            )
            val drainJob = async { AppActor.drainAfterProcessDeath(context) }
            withTimeout(5000) { adapter.started.await() }
            AppActor.storeAdapterFactory = { FakeStoreAdapter() }
            AppActor.configure(context, "pk_test", "user_after_drain")
            assertTrue(AppActor.isConfigured())
            assertEquals("user_after_drain", AppActor.appUserId)
            withTimeout(3000) {
                assertFalse(drainJob.await())
                assertTrue(adapter.closed.isCompleted)
            }
            AppActor.reset()
        }
    }

    @Test
    fun `configure ignores repeated calls until reset`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        stubBackend().use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = "user_a",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )

            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_456",
                    appUserId = "user_b",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )

            assertEquals("user_a", AppActor.appUserId)
        }
    }

    @Test
    fun `shared exposes singleton style api surface`() {
        assertTrue(AppActor.shared === AppActor)
    }

    @Test
    fun `is anonymous defaults true before configure`() {
        assertTrue(AppActor.isAnonymous)
        assertNull(AppActor.appUserId)
    }

    @Test
    fun `offerings lookup key helper finds offering`() {
        val mainOffering = AppActorOffering(
            id = "off_main_android",
            displayName = "Main",
            isCurrent = true,
            lookupKey = "main",
        )
        val offerings = AppActorOfferings(
            current = mainOffering,
            all = mapOf(mainOffering.id to mainOffering),
        )

        assertEquals(mainOffering, offerings.offering("off_main_android"))
        assertEquals(mainOffering, offerings.offering("main"))
    }

    @Test
    fun `offering convenience helpers expose package lookups`() {
        val monthlyPackage = AppActorPackage(
            id = "monthly",
            packageType = AppActorPackageType.Monthly,
            store = com.appactor.android.models.AppActorStore.PlayStore,
            productId = "monthly_sku",
        )
        val offering = AppActorOffering(
            id = "off_main_android",
            packages = listOf(monthlyPackage),
        )

        assertEquals("off_main_android", offering.displayName)
        assertEquals(monthlyPackage, offering.monthly)
        assertEquals(monthlyPackage, offering.packageFor(AppActorPackageType.Monthly))
        assertNull(offering.annual)
    }

    @Test
    fun `configuration stores application context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val configuration = AppActorConfiguration(
            context = context,
            apiKey = "pk_test_123",
        )

        assertEquals(context.applicationContext, configuration.applicationContext)
    }

    @Test
    fun `app actor options configure seeds anonymous identity with parity defaults`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        stubBackend().use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_options",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )

            assertTrue(AppActor.shared.isAnonymous)
            assertTrue(AppActor.shared.appUserId?.startsWith("appactor-anon-") == true)
        }
    }

    @Test
    fun `configure automatically sends privacy safe profile context`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousLocale = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        val attributeBodies = CopyOnWriteArrayList<String>()
        val requestPaths = CopyOnWriteArrayList<String>()
        try {
            TestBackendServer { request ->
                requestPaths += request.path.orEmpty()
                if (request.path?.contains("/v1/payment/users/user_auto_context/attributes") == true) {
                    attributeBodies += request.body.readUtf8()
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"requestId":"req_attributes"}""")
                } else {
                    MockResponse()
                        .setResponseCode(401)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"error":{"code":"AUTH_ERROR","message":"Invalid API key"}}""")
                }
            }.use { backend ->
                AppActor.configure(
                    AppActorConfiguration(
                        context = context,
                        apiKey = "pk_test_auto_context",
                        appUserId = "user_auto_context",
                        baseUrl = backend.baseUrl,
                        options = AppActorConfiguration.Options(
                            verifyResponseSignatures = false,
                            requireResponseSignatures = false,
                            platformInfo = AppActorPlatformInfo("flutter", "0.0.8"),
                        ),
                    )
                )
                AppActor.awaitBootstrapForTests()
            }
        } finally {
            Locale.setDefault(previousLocale)
        }

        assertEquals("Expected one automatic profile context request. Requests: $requestPaths", 1, attributeBodies.size)
        val body = attributeBodies.single()
        assertTrue(body.contains("\"\$sdkVersion\""))
        assertTrue(body.contains("\"\$platform\":\"android\""))
        assertTrue(body.contains("\"\$platformFlavor\":\"flutter\""))
        assertTrue(body.contains("\"\$locale\""))
        assertTrue(body.contains("\"\$timezone\""))
        assertTrue(body.contains("\"\$deviceModel\""))
        assertTrue(body.contains("\"\$localeCountry\":\"TR\""))
        assertFalse(body.contains("appactor_install_id"))
        assertFalse(body.contains("\"\$idfv\""))
        assertFalse(body.contains("\"\$idfa\""))
    }

    @Test
    fun `configure drops numeric locale country from automatic profile context`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousLocale = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("es-419"))
        val attributeBodies = CopyOnWriteArrayList<String>()
        val requestPaths = CopyOnWriteArrayList<String>()
        try {
            TestBackendServer { request ->
                requestPaths += request.path.orEmpty()
                if (request.path?.contains("/v1/payment/users/user_numeric_locale/attributes") == true) {
                    attributeBodies += request.body.readUtf8()
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"requestId":"req_attributes"}""")
                } else {
                    MockResponse()
                        .setResponseCode(401)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"error":{"code":"AUTH_ERROR","message":"Invalid API key"}}""")
                }
            }.use { backend ->
                AppActor.configure(
                    AppActorConfiguration(
                        context = context,
                        apiKey = "pk_test_numeric_locale",
                        appUserId = "user_numeric_locale",
                        baseUrl = backend.baseUrl,
                        options = testOptionsForLocalBackend(),
                    )
                )
                AppActor.awaitBootstrapForTests()
            }
        } finally {
            Locale.setDefault(previousLocale)
        }

        assertEquals("Expected one automatic profile context request. Requests: $requestPaths", 1, attributeBodies.size)
        val body = attributeBodies.single()
        assertTrue(body.contains("\"\$locale\":\"es-419\""))
        assertFalse(body.contains("\"\$localeCountry\""))
    }

    @Test
    fun `app actor options expose wrapper safe startup knobs while preserving defaults`() {
        val defaults = AppActorOptions().toLegacyOptions()
        assertNull(defaults.platformInfo)

        val customized = AppActorOptions(
            platformInfo = AppActorPlatformInfo("flutter", "0.1.1"),
        ).toLegacyOptions()

        assertEquals(AppActorPlatformInfo("flutter", "0.1.1"), customized.platformInfo)
    }

    @Test
    fun `configure debug event is emitted through log handler`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val logs = CopyOnWriteArrayList<Triple<String, String, String>>()
        AppActor.setLogHandler { level, message, category, _ ->
            logs += Triple(level, message, category)
        }
        try {
            stubBackend().use { backend ->
                AppActor.configure(
                    AppActorConfiguration(
                        context = context,
                        apiKey = "pk_test_log_handler",
                        appUserId = "user_log_handler",
                        baseUrl = backend.baseUrl,
                        options = testOptionsForLocalBackend(),
                    )
                )
            }
        } finally {
            AppActor.setLogHandler(null)
        }

        assertTrue(
            logs.any { (level, message, category) ->
                level == "info" &&
                    category == "Lifecycle" &&
                    message.contains("configured") &&
                    message.contains("AppActor configured.")
            }
        )
        assertFalse(logs.any { (_, message, _) -> message.contains("user_log_handler") })
    }

    @Test
    fun `configure logs masked api key suffix and startup timing summary`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val apiKey = "pk_test_secret_8937"
        val logs = CopyOnWriteArrayList<Pair<String, String>>()
        AppActor.setLogHandler { level, message, _, _ ->
            logs += level to message
        }
        try {
            stubBackend().use { backend ->
                AppActor.configure(
                    AppActorConfiguration(
                        context = context,
                        apiKey = apiKey,
                        appUserId = "user_startup_summary",
                        baseUrl = backend.baseUrl,
                        options = testOptionsForLocalBackend(),
                    )
                )
                AppActor.awaitBootstrapForTests()
            }
        } finally {
            AppActor.setLogHandler(null)
        }

        val infoMessages = logs.filter { (level, _) -> level == "info" }.map { (_, message) -> message }
        assertTrue(
            "Expected masked configure log in $infoMessages",
            infoMessages.contains("AppActor v${AppActor.sdkVersion} configured (key: ...8937)"),
        )
        assertFalse(
            "Full API key must never be logged: $logs",
            logs.any { (_, message) -> message.contains(apiKey) },
        )
        val readyPattern = Regex("""^Ready in \d+ ms \(configure: \d+ ms · api: \d+ ms · billing: \d+ ms\)$""")
        assertTrue(
            "Expected startup timing summary in $infoMessages",
            infoMessages.any { readyPattern.matches(it) },
        )
    }

    @Test
    fun `configure seeds explicit app user id into identity storage`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.appActorPreferences("appactor_identity")
        preferences.edit().clear().apply()

        stubBackend().use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = "user_android_123",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )

            assertEquals("user_android_123", preferences.getString("appactor_billing_app_user_id", null))
            assertNotNull(preferences.getString("appactor_billing_install_id", null))
        }
    }

    @Test
    fun `configure preserves explicit non empty app user id formatting`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.appActorPreferences("appactor_identity")
        val explicitAppUserId = " user_android_123 "
        preferences.edit().clear().apply()

        stubBackend().use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = explicitAppUserId,
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )

            assertEquals(explicitAppUserId, AppActor.appUserId)
            assertEquals(explicitAppUserId, preferences.getString("appactor_billing_app_user_id", null))
        }
    }

    @Test
    fun `configure clears stale unverified cache when verification is enabled`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val diskStore = AppActorCacheDiskStore(context)
        diskStore.save(
            entry = AppActorCacheEntry(
                payload = """{"offerings":[]}""",
                eTag = "\"etag_123\"",
                cachedAtMillis = System.currentTimeMillis(),
                responseVerified = false,
            ),
            resource = AppActorCacheResource.Offerings,
        )

        stubBackend().use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    baseUrl = backend.baseUrl,
                    options = AppActorConfiguration.Options(
                        verifyResponseSignatures = true,
                        requireResponseSignatures = false,
                    ),
                )
            )

            assertNull(AppActorCacheDiskStore(context).load(AppActorCacheResource.Offerings))
        }
    }

    @Test
    fun `reset clears persisted identity cache queue and ledger state`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.appActorPreferences("appactor_identity")

        stubBackend().use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = "user_android_123",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )
        }

        preferences.edit()
            .putString("appactor_billing_server_user_id", "server_user_123")
            .putString("appactor_billing_last_request_id", "req_123")
            .apply()

        AppActorCacheDiskStore(context).save(
            entry = AppActorCacheEntry(
                payload = """{"customer":{}}""",
                eTag = "\"etag_customer\"",
                cachedAtMillis = System.currentTimeMillis(),
                responseVerified = true,
            ),
            resource = AppActorCacheResource.Customer("user_android_123"),
        )
        AppActorAtomicJsonReceiptQueueStore(context).upsert(queueItem())
        AppActorAtomicJsonPostedLedgerStore(context).markPosted("google:purchase:token_123")

        AppActor.reset()

        assertNull(preferences.getString("appactor_billing_app_user_id", null))
        assertNull(preferences.getString("appactor_billing_server_user_id", null))
        assertNull(preferences.getString("appactor_billing_last_request_id", null))
        assertNotNull(preferences.getString("appactor_billing_install_id", null))
        assertTrue(AppActorAtomicJsonReceiptQueueStore(context).snapshot().isEmpty())
        assertTrue(AppActorAtomicJsonPostedLedgerStore(context).snapshot().isEmpty())
        assertFalse(File(context.cacheDir, "appactor/http-cache").exists())
        assertFalse(File(context.noBackupFilesDir, "appactor/http-cache").exists())
    }

    @Test
    fun `configure clears legacy server user id state`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.appActorPreferences("appactor_identity")
        preferences.edit()
            .putString("appactor_billing_server_user_id", "legacy_server_user_123")
            .apply()

        stubBackend().use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = "user_android_123",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )
        }

        assertNull(preferences.getString("appactor_billing_server_user_id", null))
    }

    @Test
    fun `logIn joins priorHeadlessDrainJob before sending login request`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        val loginRequests = java.util.concurrent.atomic.AtomicInteger(0)
        val drainGate = CompletableDeferred<Unit>()
        val drainJob = async { drainGate.await() }

        TestBackendServer { request ->
            val path = request.path.orEmpty()
            when {
                path.endsWith("/v1/payment/login") -> {
                    loginRequests.incrementAndGet()
                    jsonResponse(loginEnvelope(requestId = "req_login_join", appUserId = "user_after_drain"))
                }
                path.startsWith("/v1/customers/") -> jsonResponse(customerEnvelope("req_cust_join", "user_before_drain"))
                path.startsWith("/v1/payment/offerings") -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                else -> MockResponse().setResponseCode(204)
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_login_join_drain",
                    appUserId = "user_before_drain",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                ),
            )
            AppActor.awaitBootstrapForTests()
            val installed = requireNotNull(AppActor.currentRuntimeSnapshot())
            AppActor.installRuntimeLocked(installed.copy(priorHeadlessDrainJob = drainJob))

            val loginJob = async { AppActor.logIn("user_after_drain") }
            kotlinx.coroutines.delay(100)
            assertEquals(0, loginRequests.get())
            assertFalse(loginJob.isCompleted)

            drainGate.complete(Unit)
            val info = withTimeout(5_000) { loginJob.await() }
            assertEquals("user_after_drain", info.appUserId)
            assertEquals(1, loginRequests.get())
        }
    }

}
