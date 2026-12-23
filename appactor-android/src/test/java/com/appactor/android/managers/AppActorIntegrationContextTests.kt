package com.appactor.android.managers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorBackendHttpResponse
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.client.AppActorHttpBackendClient
import com.appactor.android.backend.dto.AppActorAttributesPatchRequestDTO
import com.appactor.android.backend.dto.AppActorBackendErrorDTO
import com.appactor.android.backend.dto.AppActorCustomerDTO
import com.appactor.android.backend.dto.AppActorCustomerEnvelopeDTO
import com.appactor.android.backend.dto.AppActorExperimentAssignmentEnvelopeDTO
import com.appactor.android.backend.dto.AppActorGoogleReceiptRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleReceiptResponseDTO
import com.appactor.android.backend.dto.AppActorGoogleRestoreRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleRestoreResponseDTO
import com.appactor.android.backend.dto.AppActorIdentifyRequestDTO
import com.appactor.android.backend.dto.AppActorIntegrationConsentSnapshotDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextItemResultDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextRequestDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextResponseDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextResponseEnvelopeDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextStateDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextStateEnvelopeDTO
import com.appactor.android.backend.dto.AppActorIntegrationSessionDataDTO
import com.appactor.android.backend.dto.AppActorIntegrationSessionEnvelopeDTO
import com.appactor.android.backend.dto.AppActorIntegrationSessionRequestDTO
import com.appactor.android.backend.dto.AppActorLoginRequestDTO
import com.appactor.android.backend.dto.AppActorLoginResponseDTO
import com.appactor.android.backend.dto.AppActorLogoutRequestDTO
import com.appactor.android.backend.dto.AppActorOfferingsEnvelopeDTO
import com.appactor.android.backend.dto.AppActorRemoteConfigsEnvelopeDTO
import com.appactor.android.backend.dto.APPACTOR_INSTALL_PROOF_HEADER
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorEnvironment
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorIntegrationConsentDecision
import com.appactor.android.models.AppActorIntegrationConsentPurpose
import com.appactor.android.models.AppActorIntegrationEnvironment
import com.appactor.android.models.AppActorIntegrationEnvironmentResolver
import com.appactor.android.models.AppActorIntegrationIdentifier
import com.appactor.android.models.AppActorIntegrationValidation
import com.appactor.android.pipeline.AppActorReceiptRequestBuilder
import com.appactor.android.storage.AppActorDevicePreferences
import com.appactor.android.storage.AppActorEncryptedIntegrationContextStore
import com.appactor.android.storage.AppActorPendingIntegrationCommand
import com.appactor.android.storage.AppActorReceiptQueueItem
import com.appactor.android.storage.AppActorSharedPrefsIdentityStore
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.KeysetHandle
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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

@RunWith(RobolectricTestRunner::class)
class AppActorIntegrationContextTests {

    private lateinit var context: Context
    private lateinit var tempDir: File
    private lateinit var testAead: Aead

    @Before
    fun setUp() {
        AeadConfig.register()
        context = ApplicationProvider.getApplicationContext()
        tempDir = File(context.noBackupFilesDir, "integration_test_${System.nanoTime()}").apply { mkdirs() }
        testAead = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
            .getPrimitive(RegistryConfiguration.get(), Aead::class.java)
    }

    private fun newStore(aeadProvider: () -> Aead = { testAead }): AppActorEncryptedIntegrationContextStore =
        AppActorEncryptedIntegrationContextStore(
            context = context,
            apiKey = "pk_test_integration",
            directory = tempDir,
            aeadProvider = aeadProvider,
        )

    private fun newManager(
        backend: AppActorBackendClient,
        store: AppActorEncryptedIntegrationContextStore = newStore(),
        environment: AppActorIntegrationEnvironment = AppActorIntegrationEnvironment.Production,
        advertisingIdReader: (Context) -> AppActorAdvertisingIdInfo? = { null },
        recordedDelays: MutableList<Long>? = null,
    ): AppActorIntegrationContextManager = AppActorIntegrationContextManager(
        backendClient = backend,
        store = store,
        environment = environment,
        deviceIdentifierCollector = AppActorDeviceIdentifierCollector(context, advertisingIdReader),
        delayMs = { ms -> recordedDelays?.add(ms) },
        jitterMillis = { 0L },
    )

    @Test
    fun `registry exposes exactly 16 developer identifiers and enforces validation rules`() {
        assertEquals(16, AppActorIntegrationIdentifier.entries.size)
        listOf("idfa", "idfv", "gps_adid", "meta_external_id", "unknown").forEach { forbidden ->
            assertNull(forbidden, AppActorIntegrationIdentifier.fromWireValue(forbidden))
        }

        // Caps: 128, 200, 256, 512
        assertEquals("a".repeat(128), AppActorIntegrationValidation.validateIdentifierValue(AppActorIntegrationIdentifier.AppsFlyerId, "a".repeat(128)))
        assertThrowsInvalid { AppActorIntegrationValidation.validateIdentifierValue(AppActorIntegrationIdentifier.AppsFlyerId, "a".repeat(129)) }
        assertEquals("a".repeat(256), AppActorIntegrationValidation.validateIdentifierValue(AppActorIntegrationIdentifier.BrazeExternalId, "a".repeat(256)))
        assertThrowsInvalid { AppActorIntegrationValidation.validateIdentifierValue(AppActorIntegrationIdentifier.BrazeExternalId, "a".repeat(257)) }
        assertEquals("a".repeat(512), AppActorIntegrationValidation.validateIdentifierValue(AppActorIntegrationIdentifier.MetaFbc, "a".repeat(512)))
        assertThrowsInvalid { AppActorIntegrationValidation.validateIdentifierValue(AppActorIntegrationIdentifier.MetaFbc, "a".repeat(513)) }

        // PostHog 200 UTF-8 byte cap (67 3-byte chars = 67 UTF-16 chars, 201 UTF-8 bytes)
        assertThrowsInvalid {
            AppActorIntegrationValidation.validateIdentifierValue(
                AppActorIntegrationIdentifier.PostHogDistinctId,
                "\u20AC".repeat(67),
            )
        }
        assertEquals(
            "\u20AC".repeat(66),
            AppActorIntegrationValidation.validateIdentifierValue(
                AppActorIntegrationIdentifier.PostHogDistinctId,
                "\u20AC".repeat(66),
            ),
        )

        // Banned placeholders (case-insensitive)
        assertThrowsInvalid { AppActorIntegrationValidation.validateIdentifierValue(AppActorIntegrationIdentifier.PostHogDistinctId, "[Object Object]") }
        assertThrowsInvalid { AppActorIntegrationValidation.validateIdentifierValue(AppActorIntegrationIdentifier.MixpanelDistinctId, "<NIL>") }
        assertThrowsInvalid { AppActorIntegrationValidation.validateIdentifierValue(AppActorIntegrationIdentifier.AmplitudeDeviceId, "00000000-0000-0000-0000-000000000000") }
        assertThrowsInvalid { AppActorIntegrationValidation.validateIdentifierValue(AppActorIntegrationIdentifier.AmplitudeUserId, "Anonymous") }

        // Control/format/whitespace and empty values
        assertThrowsInvalid { AppActorIntegrationValidation.validateIdentifierValue(AppActorIntegrationIdentifier.AppsFlyerId, "") }
        assertThrowsInvalid { AppActorIntegrationValidation.validateIdentifierValue(AppActorIntegrationIdentifier.AppsFlyerId, "abc\u00A0def") }
        assertThrowsInvalid { AppActorIntegrationValidation.validateIdentifierValue(AppActorIntegrationIdentifier.AppsFlyerId, "abc\u200Bdef") }
        assertThrowsInvalid { AppActorIntegrationValidation.validateIdentifierValue(AppActorIntegrationIdentifier.AppsFlyerId, "abc\ndef") }
        assertThrowsInvalid { AppActorIntegrationValidation.validateIdentifierMap(emptyMap()) }

        // gps_adid validator
        assertEquals(
            "123e4567-e89b-12d3-a456-426614174000",
            AppActorIntegrationValidation.validateGpsAdid("123E4567-E89B-12D3-A456-426614174000"),
        )
        assertNull(AppActorIntegrationValidation.validateGpsAdid("00000000-0000-0000-0000-000000000000"))
        assertNull(AppActorIntegrationValidation.validateGpsAdid("not-a-uuid"))

        // Environment resolution
        assertEquals(
            AppActorIntegrationEnvironment.Sandbox,
            AppActorIntegrationEnvironmentResolver.resolve(AppActorIntegrationEnvironment.Sandbox, AppActorEnvironment.Production),
        )
        assertEquals(
            AppActorIntegrationEnvironment.Production,
            AppActorIntegrationEnvironmentResolver.resolve(null, AppActorEnvironment.Production),
        )
        assertEquals(
            AppActorIntegrationEnvironment.Sandbox,
            AppActorIntegrationEnvironmentResolver.resolve(null, AppActorEnvironment.Sandbox),
        )
    }

    @Test
    fun `tink store encrypts proof and queued values and fails closed when aead fails`() = runBlocking {
        val store = newStore()
        val installId = store.ensureInstallId()
        assertTrue(installId.startsWith("inst_"))
        store.saveActiveProof("super-secret-proof-value-1234567890")
        store.saveNarrowingProof("narrowing-secret-proof-1234567890")
        store.savePendingQueue(
            listOf(
                AppActorPendingIntegrationCommand(
                    operationId = "op_1",
                    kind = "set_identifier",
                    appUserId = "user_1",
                    installId = installId,
                    environment = "production",
                    scopeKind = "install",
                    scopeId = installId,
                    key = "appsflyer_id",
                    value = "sensitive-appsflyer-secret",
                    clientSeq = 1L,
                    expectedConsentVersion = 1,
                ),
            ),
        )

        val prefsFile = AppActorDevicePreferences.location(tempDir, "appactor_integration_context")
        val rawDiskText = prefsFile.readText()
        assertFalse(rawDiskText.contains("super-secret-proof-value"))
        assertFalse(rawDiskText.contains("narrowing-secret-proof"))
        assertFalse(rawDiskText.contains("sensitive-appsflyer-secret"))
        assertEquals("super-secret-proof-value-1234567890", store.loadActiveProof())
        assertEquals("narrowing-secret-proof-1234567890", store.loadNarrowingProof())
        assertEquals("sensitive-appsflyer-secret", store.loadPendingQueue().single().value)

        // Broken AEAD fails closed instead of falling back to plaintext.
        val brokenStore = newStore(aeadProvider = { throw IllegalStateException("Keystore unavailable") })
        val failure = runCatching { brokenStore.saveActiveProof("must-not-write-plaintext") }.exceptionOrNull()
        assertTrue(failure is AppActorError.Unknown)
        assertFalse(prefsFile.readText().contains("must-not-write-plaintext"))

        // Wipe clears integrationInstallId while leaving billing installId untouched.
        val identityStore = AppActorSharedPrefsIdentityStore(context, tempDir)
        val billingInstallId = identityStore.installId
        store.wipe()
        assertNull(store.cachedInstallId)
        assertNull(store.loadActiveProof())
        assertEquals(billingInstallId, identityStore.installId)
    }

    @Test
    fun `first time anonymous 404 bootstraps via ETag-less getCustomer and retries once`() = runBlocking {
        val backend = FakeIntegrationBackend().apply {
            onCreateSession = { _, _ ->
                if (createSessionCalls.size == 1) {
                    throw httpError(404, "NOT_FOUND", "User not found", verified = true)
                }
                sessionEnvelope("sess_1", "proof_anon_12345678901234567890")
            }
        }
        val manager = newManager(backend)
        manager.setConsent(
            appUserId = "appactor-anon-1111",
            purpose = AppActorIntegrationConsentPurpose.Attribution,
            decision = AppActorIntegrationConsentDecision.Granted,
            isIdentityCurrent = { true },
        )

        assertEquals(2, backend.createSessionCalls.size)
        assertEquals(listOf("appactor-anon-1111" to null), backend.getCustomerCalls)
        assertEquals(1, backend.getContextCalls.size)
        assertEquals(1, backend.postContextCalls.size)
    }

    @Test
    fun `previously sessioned anonymous 404 and alias conflict do not recreate user`() = runBlocking {
        val store = newStore()
        store.saveMetadata(store.loadMetadata().copy(sessionedUserIds = setOf("appactor-anon-erased")))
        val backend = FakeIntegrationBackend().apply {
            onCreateSession = { userId, _ ->
                if (userId == "user_alias") {
                    throw httpError(409, "ALIAS_NOT_CANONICAL", "Use canonical id", verified = true)
                }
                throw httpError(404, "NOT_FOUND", "User erased", verified = true)
            }
        }
        val manager = newManager(backend, store)

        assertTrue(
            runCatching {
                manager.setConsent("appactor-anon-erased", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
            }.exceptionOrNull() != null,
        )
        assertEquals(0, backend.getCustomerCalls.size)

        val aliasError = runCatching {
            manager.setConsent("user_alias", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
        }.exceptionOrNull()
        assertTrue(aliasError is AppActorError.InvalidConfiguration)
        assertEquals(0, backend.getCustomerCalls.size)
    }

    @Test
    fun `session creation retries 409 CONFLICT once and 503 BUSY honors Retry-After`() = runBlocking {
        val delays = mutableListOf<Long>()
        val backend = FakeIntegrationBackend().apply {
            onCreateSession = { _, _ ->
                when (createSessionCalls.size) {
                    1 -> throw httpError(503, "INTEGRATION_CONTEXT_BUSY", "Busy", verified = true, retryAfter = 3.0)
                    2 -> throw httpError(409, "CONFLICT", "Raced", verified = true)
                    else -> sessionEnvelope("sess_ok", "proof_retry_ok_123456789012345")
                }
            }
        }
        val manager = newManager(backend, recordedDelays = delays)
        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }

        assertEquals(3, backend.createSessionCalls.size)
        assertEquals(listOf(3_000L), delays)
    }

    @Test
    fun `consent gating local deny drops queued writes and conflicts adopt server state without replay`() = runBlocking {
        val store = newStore()
        val backend = FakeIntegrationBackend()
        val manager = newManager(backend, store)

        // Unknown consent blocks set_identifier (no auto-grant).
        val unknownErr = runCatching {
            manager.setIdentifier("user_1", AppActorIntegrationIdentifier.AppsFlyerId, "af_1") { true }
        }.exceptionOrNull()
        assertTrue(unknownErr is AppActorError.InvalidConfiguration)
        assertEquals(0, backend.postContextCalls.size)

        // Queue a pending set_identifier for attribution, then deny locally -> drops queued write.
        store.savePendingQueue(
            listOf(
                AppActorPendingIntegrationCommand(
                    operationId = "op_stale_af",
                    kind = "set_identifier",
                    appUserId = "user_1",
                    installId = store.ensureInstallId(),
                    environment = "production",
                    scopeKind = "install",
                    scopeId = store.ensureInstallId(),
                    key = "appsflyer_id",
                    value = "af_queued",
                    clientSeq = 1L,
                    expectedConsentVersion = 1,
                ),
            ),
        )
        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Denied) { true }
        assertTrue(store.loadPendingQueue().isEmpty())

        // Consent version conflict adopts server consent without replaying stale grant.
        backend.onPostContext = { _, _, req ->
            val cmd = req.commands.single()
            AppActorBackendHttpResponse(
                body = AppActorIntegrationContextResponseEnvelopeDTO(
                    data = AppActorIntegrationContextResponseDTO(
                        schemaVersion = 1,
                        installId = req.installId,
                        sessionMode = "active",
                        results = listOf(
                            AppActorIntegrationContextItemResultDTO(
                                operationId = cmd.operationId,
                                kind = cmd.kind,
                                scopeKind = "user",
                                scopeId = "uid_1",
                                purpose = cmd.purpose,
                                version = 5,
                                status = "conflict",
                                reason = "consent_version_conflict",
                                currentConsent = AppActorIntegrationConsentSnapshotDTO("denied", "id-p1", 5),
                            ),
                        ),
                    ),
                ),
                statusCode = 200,
                signatureVerified = true,
            )
        }
        val conflictErr = runCatching {
            manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
        }.exceptionOrNull()
        assertTrue(conflictErr is AppActorError.InvalidConfiguration)
        assertEquals(5, store.loadMetadata().consents["attribution"]?.version)
        assertEquals("denied", store.loadMetadata().consents["attribution"]?.decision)
        assertEquals(2, backend.postContextCalls.size) // No blind replay!
    }

    @Test
    fun `clear identifier omits scopeId for user keys and works in offline logout narrowing mode`() = runBlocking {
        val store = newStore()
        val backend = FakeIntegrationBackend()
        val manager = newManager(backend, store)

        // Seed active session for user_1.
        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
        val installId = store.cachedInstallId!!
        // Queue one narrowing-eligible clear and one non-narrowing set.
        store.savePendingQueue(
            listOf(
                AppActorPendingIntegrationCommand(
                    operationId = "op_set_drop",
                    kind = "set_identifier",
                    appUserId = "user_1",
                    installId = installId,
                    environment = "production",
                    scopeKind = "install",
                    scopeId = installId,
                    key = "appsflyer_id",
                    value = "af_drop",
                    clientSeq = 1L,
                    expectedConsentVersion = 1,
                ),
                AppActorPendingIntegrationCommand(
                    operationId = "op_clear_keep",
                    kind = "clear_identifier",
                    appUserId = "user_1",
                    installId = installId,
                    environment = "production",
                    scopeKind = "user",
                    key = "braze_external_id",
                    clientSeq = 2L,
                ),
            ),
        )

        // Logout fails offline yet still returns dispatch and keeps narrowing proof for pending clear.
        backend.onLogout = { _, _ -> throw AppActorBackendException.Network("offline") }
        val dispatch = manager.beginLogOut("user_1")
        assertNotNull(dispatch)
        assertTrue(dispatch!!.keepNarrowingRecord)
        manager.sendLogoutIfNeeded(dispatch) // Must not throw offline.
        assertEquals(1, backend.logoutCalls.size)
        assertEquals(dispatch.installProof, backend.logoutCalls.single().second)
        assertEquals(1, store.loadNarrowingQueue().size)
        assertEquals("op_clear_keep", store.loadNarrowingQueue().single().operationId)
        assertNull(store.loadActiveProof())
        assertNotNull(store.loadNarrowingProof())

        // clear_identifier on user-scoped key uses narrowing proof, omits scopeId, no consent required.
        val postsBefore = backend.postContextCalls.size
        manager.clearIdentifier("user_1", AppActorIntegrationIdentifier.BrazeExternalId) { true }
        val call = backend.postContextCalls.drop(postsBefore).single()
        assertEquals(dispatch.installProof, call.second)
        val wireCmd = call.third.commands.single()
        assertEquals("clear_identifier", wireCmd.kind)
        assertEquals("user", wireCmd.scopeKind)
        assertNull(wireCmd.scopeId)
        assertNull(wireCmd.expectedConsentVersion)
        assertNotNull(wireCmd.clientSeq)
    }

    @Test
    fun `verified 403 drops old proof and queued commands while unsigned 403 preserves them`() = runBlocking {
        val store = newStore()
        val backend = FakeIntegrationBackend()
        val manager = newManager(backend, store)
        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
        val proofBefore = store.loadActiveProof()

        backend.onPostContext = { _, _, _ -> throw httpError(403, "FORBIDDEN", "Unsigned proxy block", verified = false) }
        runCatching {
            manager.setIdentifier("user_1", AppActorIntegrationIdentifier.AppsFlyerId, "af_1") { true }
        }
        assertEquals(proofBefore, store.loadActiveProof())

        backend.onPostContext = { _, _, _ -> throw httpError(403, "FORBIDDEN", "Revoked", verified = true) }
        runCatching {
            manager.setIdentifier("user_1", AppActorIntegrationIdentifier.AppsFlyerId, "af_2") { true }
        }
        assertNull(store.loadActiveProof())
        assertTrue(store.loadPendingQueue().isEmpty())
    }

    @Test
    fun `login invalidates old session and preserves integrationInstallId`() = runBlocking {
        val store = newStore()
        val backend = FakeIntegrationBackend()
        val manager = newManager(backend, store)
        manager.setConsent("appactor-anon-1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
        val installIdBefore = store.cachedInstallId

        manager.onLogInTransition("appactor-anon-1", "user_canonical")
        assertNull(store.loadActiveProof())
        assertNull(store.loadMetadata().sessionId)
        assertEquals(installIdBefore, store.cachedInstallId)
    }

    @Test
    fun `logout without active session sends zero logout requests and with session clears narrowing when empty`() = runBlocking {
        val store = newStore()
        val backend = FakeIntegrationBackend()
        val manager = newManager(backend, store)

        assertNull(manager.beginLogOut("user_no_session"))
        manager.sendLogoutIfNeeded(null)
        assertEquals(0, backend.logoutCalls.size)

        manager.setConsent("user_with_session", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
        val dispatch = manager.beginLogOut("user_with_session")
        assertNotNull(dispatch)
        assertFalse(dispatch!!.keepNarrowingRecord)
        assertNull(store.loadNarrowingProof())
        manager.sendLogoutIfNeeded(dispatch)
        assertEquals(1, backend.logoutCalls.size)
        assertEquals("user_with_session", backend.logoutCalls.single().first.appUserId)
    }

    @Test
    fun `collectDeviceIdentifiers is gated on advertising consent and limit ad tracking`() = runBlocking {
        var readerCalls = 0
        val backend = FakeIntegrationBackend()
        val manager = newManager(
            backend = backend,
            advertisingIdReader = {
                readerCalls += 1
                AppActorAdvertisingIdInfo("123E4567-E89B-12D3-A456-426614174000", isLimitAdTrackingEnabled = false)
            },
        )

        manager.collectDeviceIdentifiers("user_1") { true }
        assertEquals(0, readerCalls)

        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Advertising, AppActorIntegrationConsentDecision.Granted) { true }
        manager.collectDeviceIdentifiers("user_1") { true }
        assertEquals(1, readerCalls)
        val gpsCmd = backend.postContextCalls.last().third.commands.single()
        assertEquals("gps_adid", gpsCmd.key)
        assertEquals("123e4567-e89b-12d3-a456-426614174000", gpsCmd.value)
        assertEquals("install", gpsCmd.scopeKind)

        // Limit ad tracking skips submission.
        val postsBeforeLat = backend.postContextCalls.size
        val latManager = newManager(
            backend = backend,
            store = newStore().also { s ->
                s.saveMetadata(s.loadMetadata().copy(sessionId = "s", sessionAppUserId = "user_1", sessionEnvironment = "production", contextSeeded = true))
            },
            advertisingIdReader = { AppActorAdvertisingIdInfo("123e4567-e89b-12d3-a456-426614174000", isLimitAdTrackingEnabled = true) },
        )
        latManager.collectDeviceIdentifiers("user_1") { true }
        assertEquals(postsBeforeLat, backend.postContextCalls.size)
    }

    @Test
    fun `receipt request builder attaches integrationInstallId from queue item without blocking`() {
        val item = AppActorReceiptQueueItem(
            key = "k",
            appUserId = "u",
            packageName = "com.example",
            environment = "production",
            productId = "p",
            productType = "subscription",
            purchaseToken = "t",
            purchaseTime = "1710000000000",
            purchaseState = "PURCHASED",
            idempotencyKey = "idem",
            createdAtMillis = 1L,
            lastUpdatedAtMillis = 1L,
            integrationInstallId = "inst_abc123",
        )
        val dto = AppActorReceiptRequestBuilder.buildGoogleReceiptRequest(item)
        assertEquals("inst_abc123", dto.integrationInstallId)
    }

    @Test
    fun `http client sends nonce signing headers and proof header on integration routes`() = runBlocking {
        MockWebServer().use { server ->
            val requests = CopyOnWriteArrayList<okhttp3.mockwebserver.RecordedRequest>()
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    requests += request
                    val body = when {
                        request.path!!.endsWith("/integration-context/sessions") ->
                            """{"requestId":"r1","data":{"sessionId":"sess_1","installId":"inst_1","environment":"production","status":"active","installProof":"proof_xyz"}}"""
                        request.method == "GET" ->
                            """{"requestId":"r2","data":{"schemaVersion":1,"installId":"inst_1","consents":{},"identifiers":[]}}"""
                        request.path!!.endsWith("/integration-context") ->
                            """{"requestId":"r3","data":{"schemaVersion":1,"installId":"inst_1","sessionMode":"active","results":[]}}"""
                        else -> """{"requestId":"r4","success":true}"""
                    }
                    return MockResponse().setResponseCode(200).setBody(body)
                }
            }
            server.start()
            val client = AppActorHttpBackendClient(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = "user 1",
                    baseUrl = server.url("/").toString(),
                    options = AppActorConfiguration.Options(verifyResponseSignatures = false, requireResponseSignatures = false),
                ),
            )
            client.createIntegrationSession("user 1", AppActorIntegrationSessionRequestDTO("inst_1", "production"))
            client.getIntegrationContext("user 1", "inst_1", "proof_xyz")
            client.postIntegrationContext(
                "user 1",
                "proof_xyz",
                AppActorIntegrationContextRequestDTO(schemaVersion = 1, installId = "inst_1", commands = emptyList()),
            )
            client.logout(AppActorLogoutRequestDTO("user 1", "inst_1", "sess_1"), "proof_xyz")

            assertEquals(4, requests.size)
            requests.forEach { req ->
                assertNotNull(req.getHeader("X-AppActor-Nonce"))
                assertEquals("request", req.getHeader("X-AppActor-Signature-Binding"))
            }
            assertNull(requests[0].getHeader(APPACTOR_INSTALL_PROOF_HEADER))
            assertEquals("proof_xyz", requests[1].getHeader(APPACTOR_INSTALL_PROOF_HEADER))
            assertEquals("proof_xyz", requests[2].getHeader(APPACTOR_INSTALL_PROOF_HEADER))
            assertEquals("proof_xyz", requests[3].getHeader(APPACTOR_INSTALL_PROOF_HEADER))
            assertTrue(requests[2].body.readUtf8().contains("\"schemaVersion\":1"))
        }
    }

    private fun assertThrowsInvalid(block: () -> Unit) {
        val error = runCatching(block).exceptionOrNull()
        assertTrue("Expected AppActorError.InvalidConfiguration, got $error", error is AppActorError.InvalidConfiguration)
    }

    private fun httpError(
        statusCode: Int,
        code: String,
        message: String,
        verified: Boolean,
        retryAfter: Double? = null,
    ) = AppActorBackendException.Http(
        statusCode = statusCode,
        error = AppActorBackendErrorDTO(code = code, message = message),
        retryAfterSeconds = retryAfter,
        signatureVerified = verified,
    )

    private fun sessionEnvelope(sessionId: String, proof: String) = AppActorBackendHttpResponse(
        body = AppActorIntegrationSessionEnvelopeDTO(
            data = AppActorIntegrationSessionDataDTO(
                sessionId = sessionId,
                installId = "inst_x",
                environment = "production",
                status = "active",
                installProof = proof,
            ),
        ),
        statusCode = 201,
        signatureVerified = true,
    )

    private class FakeIntegrationBackend : AppActorBackendClient {
        val createSessionCalls = mutableListOf<Pair<String, AppActorIntegrationSessionRequestDTO>>()
        val getCustomerCalls = mutableListOf<Pair<String, String?>>()
        val getContextCalls = mutableListOf<Triple<String, String, String>>()
        val postContextCalls = mutableListOf<Triple<String, String, AppActorIntegrationContextRequestDTO>>()
        val logoutCalls = mutableListOf<Pair<AppActorLogoutRequestDTO, String?>>()

        var onCreateSession: ((String, AppActorIntegrationSessionRequestDTO) -> AppActorBackendHttpResponse<AppActorIntegrationSessionEnvelopeDTO>)? = null
        var onPostContext: ((String, String, AppActorIntegrationContextRequestDTO) -> AppActorBackendHttpResponse<AppActorIntegrationContextResponseEnvelopeDTO>)? = null
        var onLogout: ((AppActorLogoutRequestDTO, String?) -> AppActorBackendHttpResponse<Unit>)? = null

        override suspend fun createIntegrationSession(
            appUserId: String,
            request: AppActorIntegrationSessionRequestDTO,
        ): AppActorBackendHttpResponse<AppActorIntegrationSessionEnvelopeDTO> {
            createSessionCalls += appUserId to request
            return onCreateSession?.invoke(appUserId, request)
                ?: AppActorBackendHttpResponse(
                    body = AppActorIntegrationSessionEnvelopeDTO(
                        data = AppActorIntegrationSessionDataDTO(
                            sessionId = "sess_${createSessionCalls.size}",
                            installId = request.installId,
                            environment = request.environment,
                            status = "active",
                            installProof = "proof_${createSessionCalls.size}_12345678901234567890",
                        ),
                    ),
                    statusCode = 201,
                    signatureVerified = true,
                )
        }

        override suspend fun getIntegrationContext(
            appUserId: String,
            installId: String,
            installProof: String,
        ): AppActorBackendHttpResponse<AppActorIntegrationContextStateEnvelopeDTO> {
            getContextCalls += Triple(appUserId, installId, installProof)
            return AppActorBackendHttpResponse(
                body = AppActorIntegrationContextStateEnvelopeDTO(
                    data = AppActorIntegrationContextStateDTO(
                        schemaVersion = 1,
                        installId = installId,
                        consents = emptyMap(),
                        identifiers = emptyList(),
                    ),
                ),
                statusCode = 200,
                signatureVerified = true,
            )
        }

        override suspend fun postIntegrationContext(
            appUserId: String,
            installProof: String,
            request: AppActorIntegrationContextRequestDTO,
        ): AppActorBackendHttpResponse<AppActorIntegrationContextResponseEnvelopeDTO> {
            postContextCalls += Triple(appUserId, installProof, request)
            onPostContext?.let { return it(appUserId, installProof, request) }
            return AppActorBackendHttpResponse(
                body = AppActorIntegrationContextResponseEnvelopeDTO(
                    data = AppActorIntegrationContextResponseDTO(
                        schemaVersion = 1,
                        installId = request.installId,
                        sessionMode = "active",
                        results = request.commands.map { cmd ->
                            if (cmd.kind == "set_consent") {
                                AppActorIntegrationContextItemResultDTO(
                                    operationId = cmd.operationId,
                                    kind = cmd.kind,
                                    scopeKind = "user",
                                    scopeId = "uid_1",
                                    purpose = cmd.purpose,
                                    version = (cmd.expectedVersion ?: 0) + 1,
                                    status = "applied",
                                    currentConsent = AppActorIntegrationConsentSnapshotDTO(
                                        decision = cmd.decision!!,
                                        policyVersion = cmd.policyVersion,
                                        version = (cmd.expectedVersion ?: 0) + 1,
                                    ),
                                )
                            } else {
                                AppActorIntegrationContextItemResultDTO(
                                    operationId = cmd.operationId,
                                    kind = cmd.kind,
                                    scopeKind = cmd.scopeKind ?: "install",
                                    scopeId = cmd.scopeId ?: "uid_1",
                                    key = cmd.key,
                                    clientSeq = cmd.clientSeq,
                                    version = 1,
                                    status = "applied",
                                )
                            }
                        },
                    ),
                ),
                statusCode = 200,
                signatureVerified = true,
            )
        }

        override suspend fun logout(
            request: AppActorLogoutRequestDTO,
            installProof: String?,
        ): AppActorBackendHttpResponse<Unit> {
            logoutCalls += request to installProof
            onLogout?.let { return it(request, installProof) }
            return AppActorBackendHttpResponse(body = Unit, statusCode = 200, signatureVerified = true)
        }

        override suspend fun getCustomer(
            appUserId: String,
            eTag: String?,
        ): AppActorBackendHttpResponse<AppActorCustomerEnvelopeDTO> {
            getCustomerCalls += appUserId to eTag
            return AppActorBackendHttpResponse(
                body = AppActorCustomerEnvelopeDTO(
                    appUserId = appUserId,
                    customer = AppActorCustomerDTO(),
                ),
                statusCode = 200,
                signatureVerified = true,
            )
        }

        override suspend fun identify(request: AppActorIdentifyRequestDTO) = error("unused")
        override suspend fun login(request: AppActorLoginRequestDTO, stickyToken: String?) = error("unused")
        override suspend fun getOfferings(eTag: String?, bodySha256: String?) = error("unused")
        override suspend fun getRemoteConfigs(appUserId: String?, appVersion: String?, country: String?, eTag: String?, bodySha256: String?) = error("unused")
        override suspend fun postExperimentAssignment(experimentKey: String, appUserId: String, appVersion: String?, country: String?, stickyToken: String?) = error("unused")
        override suspend fun patchUserAttributes(appUserId: String, request: AppActorAttributesPatchRequestDTO) = error("unused")
        override suspend fun deleteUserAttribute(appUserId: String, key: String) = error("unused")
        override suspend fun postGoogleReceipt(request: AppActorGoogleReceiptRequestDTO) = error("unused")
        override suspend fun postGoogleRestore(request: AppActorGoogleRestoreRequestDTO) = error("unused")
    }
}
