package com.appactor.android.internal

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.api.AppActor
import com.appactor.android.api.FakeStoreAdapter
import com.appactor.android.api.TestBackendServer
import com.appactor.android.api.customerEnvelope
import com.appactor.android.api.jsonResponse
import com.appactor.android.api.loginEnvelope
import com.appactor.android.api.resetApiTestState
import com.appactor.android.api.testOptionsForLocalBackend
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorScreenContext
import com.appactor.android.pipeline.AppActorReceiptRequestBuilder
import com.appactor.android.storage.AppActorAtomicJsonReceiptQueueStore
import com.appactor.android.storage.AppActorReceiptQueueItem
import com.appactor.android.storage.AppActorReceiptQueuePhase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class AppActorCoreFoundationsTests {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        resetApiTestState()
    }

    @Test
    fun `installId is stored under noBackupFilesDir and survives logIn logOut and reset`() = runBlocking {
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path == "/v1/payment/login" -> jsonResponse(loginEnvelope("req_login", "user_known"))
                path.startsWith("/v1/customers/") -> jsonResponse(customerEnvelope("req_cust", path.removePrefix("/v1/customers/")))
                path.endsWith("/offerings") -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                else -> MockResponse().setResponseCode(204)
            }
        }.use { backend ->
            val config = AppActorConfiguration(
                context = context,
                apiKey = "pk_test_install_id",
                baseUrl = backend.baseUrl,
                options = testOptionsForLocalBackend(),
            )
            AppActor.configure(config)
            AppActor.awaitBootstrapForTests()

            val initialInstallId = requireNotNull(AppActor.installId)
            assertTrue(initialInstallId.isNotBlank())
            val identityFile = File(context.noBackupFilesDir, "appactor/preferences/appactor_identity.json")
            assertTrue(identityFile.isFile)
            assertTrue(identityFile.readText().contains(initialInstallId))
            assertFalse(File(context.filesDir, "appactor/preferences/appactor_identity.json").exists())

            AppActor.logIn("user_known")
            assertEquals(initialInstallId, AppActor.installId)

            AppActor.logOut()
            assertEquals(initialInstallId, AppActor.installId)

            AppActor.reset()
            AppActor.configure(config)
            AppActor.awaitBootstrapForTests()
            assertEquals(initialInstallId, AppActor.installId)
        }
    }

    @Test
    fun `receipt queue and payload handle missing 0_0_3 screenContext and round-trip exact camelCase fields`() {
        val dir = File(context.filesDir, "tests/screen-ctx-${UUID.randomUUID()}").apply { mkdirs() }
        File(dir, "receipt_queue.json").writeText(
            """
            {"items":[{"key":"google:pro:m1:tok_old","appUserId":"u1","packageName":"com.appactor.test","environment":"production","productId":"pro","productType":"subscription","purchaseToken":"tok_old","purchaseTime":"1710000000000","purchaseState":"PURCHASED","basePlanId":"m1","placement":"legacy_paywall","idempotencyKey":"google:pro:m1:tok_old","createdAtMillis":1710000000000,"lastUpdatedAtMillis":1710000000000,"phase":"NeedsPost"}],"rateLimitCooldownMillis":null}
            """.trimIndent(),
        )

        val store = AppActorAtomicJsonReceiptQueueStore(context, dir)
        val decodedOld = store.snapshot().single()
        assertNull(decodedOld.screenContext)
        assertEquals("legacy_paywall", decodedOld.placement)

        val oldDto = AppActorReceiptRequestBuilder.buildGoogleReceiptRequest(decodedOld)
        assertNull(oldDto.screenContext)
        assertFalse(AppActorBackendJson.instance.encodeToString(oldDto).contains("screenContext"))

        val screenContext = AppActorScreenContext(
            placementId = "onboarding_paywall",
            campaignId = "11111111-1111-4111-8111-111111111111",
            variantId = "22222222-2222-4222-8222-222222222222",
            splitVersion = 3,
            presentationId = "pres_abc",
            screenId = "screen_paywall_v1",
            revisionId = "33333333-3333-4333-8333-333333333333",
        )
        val withContext = AppActorReceiptQueueItem(
            key = "google:pro:m1:tok_new",
            appUserId = "u1",
            packageName = "com.appactor.test",
            environment = "production",
            productId = "pro",
            productType = "subscription",
            purchaseToken = "tok_new",
            purchaseTime = "1710000000000",
            purchaseState = "PURCHASED",
            basePlanId = "m1",
            idempotencyKey = "google:pro:m1:tok_new",
            createdAtMillis = 1710000000000,
            lastUpdatedAtMillis = 1710000000000,
            phase = AppActorReceiptQueuePhase.NeedsPost,
            screenContext = screenContext,
        )
        store.upsert(withContext)
        // Re-sighting without screenContext must preserve original attribution.
        store.upsert(withContext.copy(screenContext = null, lastUpdatedAtMillis = 1710000005000))

        val reloaded = AppActorAtomicJsonReceiptQueueStore(context, dir).get(withContext.key)
        assertNotNull(reloaded)
        assertEquals(screenContext, reloaded?.screenContext)

        val dtoJson = AppActorBackendJson.instance.encodeToString(
            AppActorReceiptRequestBuilder.buildGoogleReceiptRequest(reloaded!!),
        )
        val ctxObj = AppActorBackendJson.instance.parseToJsonElement(dtoJson)
            .jsonObject.getValue("screenContext").jsonObject
        assertEquals(
            setOf("placementId", "campaignId", "variantId", "splitVersion", "presentationId", "screenId", "revisionId"),
            ctxObj.keys,
        )
        assertEquals("onboarding_paywall", ctxObj.getValue("placementId").jsonPrimitive.content)
        assertEquals("11111111-1111-4111-8111-111111111111", ctxObj.getValue("campaignId").jsonPrimitive.content)
        assertEquals("22222222-2222-4222-8222-222222222222", ctxObj.getValue("variantId").jsonPrimitive.content)
        assertEquals(3, ctxObj.getValue("splitVersion").jsonPrimitive.int)
        assertEquals("pres_abc", ctxObj.getValue("presentationId").jsonPrimitive.content)
        assertEquals("screen_paywall_v1", ctxObj.getValue("screenId").jsonPrimitive.content)
        assertEquals("33333333-3333-4333-8333-333333333333", ctxObj.getValue("revisionId").jsonPrimitive.content)
    }

    @Test
    fun `screenContext JSON round-trip preserves buildId environment packageKey and omits nulls`() {
        val defaultJson = kotlinx.serialization.json.Json
        val minimal = AppActorScreenContext(placementId = "onboarding")
        val minimalEncoded = defaultJson.encodeToString(AppActorScreenContext.serializer(), minimal)
        assertFalse(minimalEncoded.contains("buildId"))
        assertFalse(minimalEncoded.contains("environment"))
        assertFalse(minimalEncoded.contains("packageKey"))

        val full = AppActorScreenContext(
            placementId = "onboarding",
            buildId = "44444444-4444-4444-8444-444444444444",
            environment = "production",
            packageKey = "pro_annual",
        )
        val fullEncoded = defaultJson.encodeToString(AppActorScreenContext.serializer(), full)
        val decoded = defaultJson.decodeFromString(AppActorScreenContext.serializer(), fullEncoded)
        assertEquals(full, decoded)
    }

    @Test
    fun `murmurhash3 matches all 24 cross-platform bucketing vectors`() {
        val fixtureFile = File("../contract/bucketing-vectors.json")
        assertTrue("Expected fixture at ${fixtureFile.absolutePath}", fixtureFile.isFile)
        val fixture = AppActorBackendJson.instance.decodeFromString<BucketingFixture>(fixtureFile.readText())
        assertEquals("murmurhash3_x86_32", fixture.algorithm)
        assertEquals(24, fixture.vectors.size)

        for (vector in fixture.vectors) {
            val hash = AppActorMurmurHash3.hash32("${vector.installId}:${vector.salt}", fixture.seed)
            assertEquals("hash mismatch for ${vector.id}", vector.expectedHash.toUInt(), hash)

            val bucket = AppActorMurmurHash3.bucket(vector.installId, vector.salt, fixture.seed)
            assertEquals("bucket mismatch for ${vector.id}", vector.expectedBucket, bucket)

            val selected = AppActorMurmurHash3.selectVariantId(
                installId = vector.installId,
                salt = vector.salt,
                variants = vector.variants.map { AppActorBucketVariant(it.id, it.weightBp, it.position) },
                seed = fixture.seed,
            )
            assertEquals("variant mismatch for ${vector.id}", vector.expectedVariantId, selected)
        }
    }

    @Serializable
    private data class BucketingFixture(
        val algorithm: String,
        val seed: Int,
        val vectors: List<BucketingVector>,
    )

    @Serializable
    private data class BucketingVector(
        val id: String,
        val installId: String,
        val salt: String,
        val expectedHash: Long,
        val expectedBucket: Int,
        val variants: List<BucketingVariantFixture>,
        val expectedVariantId: String,
    )

    @Serializable
    private data class BucketingVariantFixture(
        val id: String,
        val weightBp: Int,
        val position: Int,
    )
}
