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
        initialFreshlyMintedAnonymousAppUserId: String? = null,
    ): AppActorIntegrationContextManager = AppActorIntegrationContextManager(
        backendClient = backend,
        store = store,
        environment = environment,
        deviceIdentifierCollector = AppActorDeviceIdentifierCollector(context, advertisingIdReader),
        delayMs = { ms -> recordedDelays?.add(ms) },
        jitterMillis = { 0L },
        initialFreshlyMintedAnonymousAppUserId = initialFreshlyMintedAnonymousAppUserId,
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

        // Default Keystore AEAD fails closed when Android Keystore is unavailable (no plaintext fallback).
        val defaultStore = AppActorEncryptedIntegrationContextStore(
            context = context,
            apiKey = "pk_default_keystore_fail_closed",
            directory = File(tempDir, "default_ks").apply { mkdirs() },
        )
        val defaultFailure = runCatching { defaultStore.saveActiveProof("must-never-be-plaintext") }.exceptionOrNull()
        assertTrue(defaultFailure is AppActorError.Unknown)
        val defaultPrefs = AppActorDevicePreferences.location(File(tempDir, "default_ks"), "appactor_integration_context")
        assertFalse(defaultPrefs.exists() && defaultPrefs.readText().contains("must-never-be-plaintext"))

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
        val manager = newManager(
            backend = backend,
            initialFreshlyMintedAnonymousAppUserId = "appactor-anon-1111",
        )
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
    fun `pre-existing anonymous 404 does not bootstrap and identity flip aborts bootstrap`() = runBlocking {
        // Pre-5B upgrade: existing anonymous ID loaded from disk has initialFreshlyMintedAnonymousAppUserId = null.
        val backend = FakeIntegrationBackend().apply {
            onCreateSession = { _, _ -> throw httpError(404, "NOT_FOUND", "User not found", verified = true) }
        }
        val preExistingManager = newManager(backend, initialFreshlyMintedAnonymousAppUserId = null)
        runCatching {
            preExistingManager.setConsent(
                appUserId = "appactor-anon-pre5b",
                purpose = AppActorIntegrationConsentPurpose.Attribution,
                decision = AppActorIntegrationConsentDecision.Granted,
                isIdentityCurrent = { true },
            )
        }
        assertEquals(0, backend.getCustomerCalls.size)

        // Freshly minted anonymous ID whose identity changes during getCustomer aborts without retrying POST /sessions.
        var current = true
        val raceBackend = FakeIntegrationBackend().apply {
            onCreateSession = { _, _ -> throw httpError(404, "NOT_FOUND", "User not found", verified = true) }
            onGetCustomer = { _, _ ->
                current = false
                AppActorBackendHttpResponse(
                    body = AppActorCustomerEnvelopeDTO(appUserId = "appactor-anon-race", customer = AppActorCustomerDTO()),
                    statusCode = 200,
                    signatureVerified = true,
                )
            }
        }
        val raceManager = newManager(raceBackend, initialFreshlyMintedAnonymousAppUserId = "appactor-anon-race")
        val raceErr = runCatching {
            raceManager.setConsent(
                appUserId = "appactor-anon-race",
                purpose = AppActorIntegrationConsentPurpose.Attribution,
                decision = AppActorIntegrationConsentDecision.Granted,
                isIdentityCurrent = { current },
            )
        }.exceptionOrNull()
        assertTrue(raceErr is AppActorError.Network)
        assertEquals(1, raceBackend.createSessionCalls.size)
        assertEquals(1, raceBackend.getCustomerCalls.size)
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
        assertTrue(aliasError is AppActorError.Server)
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
        assertTrue(conflictErr is AppActorError.Server)
        assertEquals(5, store.loadMetadata().consents["attribution"]?.version)
        assertEquals("denied", store.loadMetadata().consents["attribution"]?.decision)
        assertEquals(2, backend.postContextCalls.size) // No blind replay!
    }

    @Test
    fun `consent_denied and consent_unknown rejections invalidate local grant and block collector`() = runBlocking {
        var readerCalls = 0
        val store = newStore()
        val backend = FakeIntegrationBackend()
        val manager = newManager(
            backend = backend,
            store = store,
            advertisingIdReader = {
                readerCalls += 1
                AppActorAdvertisingIdInfo("123E4567-E89B-12D3-A456-426614174000", isLimitAdTrackingEnabled = false)
            },
        )
        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Advertising, AppActorIntegrationConsentDecision.Granted) { true }
        val installId = store.cachedInstallId!!
        val sessionId = store.loadMetadata().sessionId!!
        // Seed one queued set_identifier and one clear_identifier for advertising.
        store.savePendingQueue(
            listOf(
                AppActorPendingIntegrationCommand(
                    operationId = "op_set_meta",
                    kind = "set_identifier",
                    appUserId = "user_1",
                    installId = installId,
                    environment = "production",
                    sessionId = sessionId,
                    scopeKind = "user",
                    key = "meta_fbp",
                    value = "fb.1.2",
                    clientSeq = 10L,
                    expectedConsentVersion = 1,
                ),
                AppActorPendingIntegrationCommand(
                    operationId = "op_clear_meta",
                    kind = "clear_identifier",
                    appUserId = "user_1",
                    installId = installId,
                    environment = "production",
                    sessionId = sessionId,
                    scopeKind = "user",
                    key = "meta_fbc",
                    clientSeq = 11L,
                ),
            ),
        )
        // Return consent_denied for op_set_meta and applied for op_clear_meta.
        backend.onPostContext = { _, _, req ->
            AppActorBackendHttpResponse(
                body = AppActorIntegrationContextResponseEnvelopeDTO(
                    data = AppActorIntegrationContextResponseDTO(
                        schemaVersion = 1,
                        installId = req.installId,
                        sessionMode = "active",
                        results = req.commands.map { cmd ->
                            if (cmd.operationId == "op_set_meta") {
                                AppActorIntegrationContextItemResultDTO(
                                    operationId = cmd.operationId,
                                    kind = cmd.kind,
                                    scopeKind = "user",
                                    scopeId = "uid_1",
                                    key = cmd.key,
                                    status = "rejected",
                                    reason = "consent_denied",
                                )
                            } else {
                                AppActorIntegrationContextItemResultDTO(
                                    operationId = cmd.operationId,
                                    kind = cmd.kind,
                                    scopeKind = cmd.scopeKind ?: "user",
                                    scopeId = cmd.scopeId ?: "uid_1",
                                    key = cmd.key,
                                    version = 2,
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
        // Trigger flush by queuing another advertising set_identifier alongside a second pending set_identifier.
        store.savePendingQueue(
            store.loadPendingQueue() + AppActorPendingIntegrationCommand(
                operationId = "op_set_meta_2",
                kind = "set_identifier",
                appUserId = "user_1",
                installId = installId,
                environment = "production",
                sessionId = sessionId,
                scopeKind = "user",
                key = "meta_fbc",
                value = "fb.1.3",
                clientSeq = 12L,
                expectedConsentVersion = 1,
            ),
        )
        val blockedErr = runCatching {
            manager.setIdentifier("user_1", AppActorIntegrationIdentifier.MetaFbp, "fb.1.9") { true }
        }.exceptionOrNull()
        assertTrue(blockedErr is AppActorError.InvalidConfiguration)
        assertEquals("denied", store.loadMetadata().consents["advertising"]?.decision)
        assertTrue("advertising" in store.loadMetadata().localDeniedPurposesFor("user_1"))
        assertTrue(store.loadPendingQueue().none { it.kind == "set_identifier" })
        manager.collectDeviceIdentifiers("user_1") { true }
        assertEquals(0, readerCalls)

        // Test consent_unknown removes local granted state and blocks collector too.
        backend.onPostContext = null
        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Advertising, AppActorIntegrationConsentDecision.Granted) { true }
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
                                key = cmd.key,
                                status = "rejected",
                                reason = "consent_unknown",
                            ),
                        ),
                    ),
                ),
                statusCode = 200,
                signatureVerified = true,
            )
        }
        val unknownErr = runCatching {
            manager.setIdentifier("user_1", AppActorIntegrationIdentifier.MetaFbp, "fb.1.10") { true }
        }.exceptionOrNull()
        assertTrue(unknownErr is AppActorError.Server)
        assertNull(store.loadMetadata().consents["advertising"])
        manager.collectDeviceIdentifiers("user_1") { true }
        assertEquals(0, readerCalls)
    }

    @Test
    fun `active pending queue flushes with original operationId and coalesces duplicate clears`() = runBlocking {
        val store = newStore()
        val backend = FakeIntegrationBackend()
        val manager = newManager(backend, store)
        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
        val installId = store.cachedInstallId!!
        val sessionId = store.loadMetadata().sessionId!!

        // Seed 52 commands including duplicate clear_identifier for appsflyer_id plus 1 command from another session.
        val queued = mutableListOf<AppActorPendingIntegrationCommand>()
        queued += AppActorPendingIntegrationCommand(
            operationId = "op_wrong_session",
            kind = "set_identifier",
            appUserId = "user_1",
            installId = installId,
            environment = "production",
            sessionId = "sess_old",
            scopeKind = "install",
            scopeId = installId,
            key = "appsflyer_id",
            value = "must_not_send",
            clientSeq = 1L,
            expectedConsentVersion = 1,
        )
        queued += AppActorPendingIntegrationCommand(
            operationId = "op_clear_old",
            kind = "clear_identifier",
            appUserId = "user_1",
            installId = installId,
            environment = "production",
            sessionId = sessionId,
            scopeKind = "install",
            scopeId = installId,
            key = "appsflyer_id",
            clientSeq = 2L,
        )
        queued += AppActorPendingIntegrationCommand(
            operationId = "op_clear_new",
            kind = "clear_identifier",
            appUserId = "user_1",
            installId = installId,
            environment = "production",
            sessionId = sessionId,
            scopeKind = "install",
            scopeId = installId,
            key = "appsflyer_id",
            clientSeq = 3L,
        )
        for (i in 1..51) {
            queued += AppActorPendingIntegrationCommand(
                operationId = "op_set_$i",
                kind = "set_identifier",
                appUserId = "user_1",
                installId = installId,
                environment = "production",
                sessionId = sessionId,
                scopeKind = "user",
                key = "braze_external_id",
                value = "br_$i",
                clientSeq = 10L + i,
                expectedServerVersion = i,
                expectedConsentVersion = 1,
            )
        }
        store.savePendingQueue(queued)
        val postsBefore = backend.postContextCalls.size
        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }

        val flushBatches = backend.postContextCalls.drop(postsBefore).dropLast(1)
        assertEquals(2, flushBatches.size)
        assertEquals(50, flushBatches[0].third.commands.size)
        assertEquals(2, flushBatches[1].third.commands.size)
        val sentIds = flushBatches.flatMap { batch -> batch.third.commands.map { it.operationId } }
        assertFalse("op_wrong_session" in sentIds)
        assertFalse("op_clear_old" in sentIds)
        assertTrue("op_clear_new" in sentIds)
        assertEquals(3L, flushBatches[0].third.commands.first().clientSeq)
        assertEquals(1, flushBatches[0].third.commands[1].expectedServerVersion)
        // Only the unmatched old-session command remains untouched.
        assertEquals(listOf("op_wrong_session"), store.loadPendingQueue().map { it.operationId })
    }

    @Test
    fun `flushNarrowingQueueIfNeeded drains before session creation and drops permanent 400`() = runBlocking {
        val store = newStore()
        val backend = FakeIntegrationBackend()
        val manager = newManager(backend, store)
        val installId = store.ensureInstallId()
        store.saveMetadata(
            store.loadMetadata().copy(
                narrowingSession = com.appactor.android.storage.AppActorIntegrationNarrowingSessionMetadata(
                    appUserId = "user_old",
                    installId = installId,
                    sessionId = "sess_old",
                ),
            ),
        )
        store.saveNarrowingProof("narrowing_proof_1234567890")
        store.saveNarrowingQueue(
            listOf(
                AppActorPendingIntegrationCommand(
                    operationId = "op_nar_clear_old",
                    kind = "clear_identifier",
                    appUserId = "user_old",
                    installId = installId,
                    environment = "production",
                    sessionId = "sess_old",
                    scopeKind = "user",
                    key = "braze_external_id",
                    clientSeq = 1L,
                ),
                AppActorPendingIntegrationCommand(
                    operationId = "op_nar_clear_new",
                    kind = "clear_identifier",
                    appUserId = "user_old",
                    installId = installId,
                    environment = "production",
                    sessionId = "sess_old",
                    scopeKind = "user",
                    key = "braze_external_id",
                    clientSeq = 2L,
                ),
            ),
        )

        val order = mutableListOf<String>()
        backend.onPostContext = { userId, proof, req ->
            order += "post:$userId:$proof:${req.commands.map { it.operationId }}"
            val mode = if (proof == "narrowing_proof_1234567890") "revoked_logout_narrowing_only" else "active"
            AppActorBackendHttpResponse(
                body = AppActorIntegrationContextResponseEnvelopeDTO(
                    data = AppActorIntegrationContextResponseDTO(
                        schemaVersion = 1,
                        installId = req.installId,
                        sessionMode = mode,
                        results = req.commands.map { cmd ->
                            AppActorIntegrationContextItemResultDTO(
                                operationId = cmd.operationId,
                                kind = cmd.kind,
                                scopeKind = cmd.scopeKind ?: "user",
                                scopeId = "uid_old",
                                key = cmd.key,
                                version = 2,
                                status = "applied",
                            )
                        },
                    ),
                ),
                statusCode = 200,
                signatureVerified = true,
            )
        }
        backend.onCreateSession = { userId, req ->
            order += "session:$userId"
            sessionEnvelope("sess_new", "proof_new_12345678901234567890")
        }

        // Calling setConsent triggers flushNarrowingQueueLocked BEFORE createIntegrationSession.
        manager.setConsent("user_old", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
        assertEquals("post:user_old:narrowing_proof_1234567890:[op_nar_clear_new]", order[0])
        assertEquals("session:user_old", order[1])
        assertNull(store.loadNarrowingProof())
        assertNull(store.loadMetadata().narrowingSession)

        // Permanent 400 VALIDATION_ERROR drops chunk instead of retrying forever.
        store.saveMetadata(
            store.loadMetadata().copy(
                narrowingSession = com.appactor.android.storage.AppActorIntegrationNarrowingSessionMetadata(
                    appUserId = "user_bad",
                    installId = installId,
                    sessionId = "sess_bad",
                ),
            ),
        )
        store.saveNarrowingProof("narrowing_proof_bad")
        store.saveNarrowingQueue(
            listOf(
                AppActorPendingIntegrationCommand(
                    operationId = "op_nar_bad",
                    kind = "clear_identifier",
                    appUserId = "user_bad",
                    installId = installId,
                    environment = "production",
                    sessionId = "sess_bad",
                    scopeKind = "user",
                    key = "braze_external_id",
                    clientSeq = 1L,
                ),
            ),
        )
        backend.onPostContext = { _, _, _ ->
            throw httpError(400, "VALIDATION_ERROR", "Malformed command", verified = true)
        }
        manager.flushNarrowingQueueIfNeeded()
        assertTrue(store.loadNarrowingQueue().isEmpty())
        assertNull(store.loadNarrowingProof())

        // Transient network error preserves narrowing proof and queue.
        store.saveMetadata(
            store.loadMetadata().copy(
                narrowingSession = com.appactor.android.storage.AppActorIntegrationNarrowingSessionMetadata(
                    appUserId = "user_net",
                    installId = installId,
                    sessionId = "sess_net",
                ),
            ),
        )
        store.saveNarrowingProof("narrowing_proof_net")
        store.saveNarrowingQueue(
            listOf(
                AppActorPendingIntegrationCommand(
                    operationId = "op_nar_net",
                    kind = "clear_identifier",
                    appUserId = "user_net",
                    installId = installId,
                    environment = "production",
                    sessionId = "sess_net",
                    scopeKind = "user",
                    key = "braze_external_id",
                    clientSeq = 1L,
                ),
            ),
        )
        backend.onPostContext = { _, _, _ -> throw AppActorBackendException.Network("offline") }
        assertTrue(runCatching { manager.flushNarrowingQueueIfNeeded() }.exceptionOrNull() is AppActorError.Network)
        assertEquals("narrowing_proof_net", store.loadNarrowingProof())
        assertEquals(listOf("op_nar_net"), store.loadNarrowingQueue().map { it.operationId })
    }

    @Test
    fun `applyContextState preserves localDeniedPurposes when stale GET returns granted`() = runBlocking {
        val store = newStore()
        val backend = FakeIntegrationBackend()
        val manager = newManager(backend, store)
        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Denied) { true }
        assertTrue("attribution" in store.loadMetadata().localDeniedPurposesFor("user_1"))

        // Force a re-seed with a stale GET returning granted.
        store.saveMetadata(store.loadMetadata().copy(contextSeeded = false))
        backend.onGetContext = { _, installId, _ ->
            AppActorBackendHttpResponse(
                body = AppActorIntegrationContextStateEnvelopeDTO(
                    data = AppActorIntegrationContextStateDTO(
                        schemaVersion = 1,
                        installId = installId,
                        consents = mapOf(
                            "attribution" to AppActorIntegrationConsentSnapshotDTO("granted", "id-p1", 1),
                        ),
                        identifiers = emptyList(),
                    ),
                ),
                statusCode = 200,
                signatureVerified = true,
            )
        }
        val err = runCatching {
            manager.setIdentifier("user_1", AppActorIntegrationIdentifier.AppsFlyerId, "af_1") { true }
        }.exceptionOrNull()
        assertTrue(err is AppActorError.InvalidConfiguration)
        assertTrue("attribution" in store.loadMetadata().localDeniedPurposesFor("user_1"))

        // Explicit set_consent(Granted) removes local denial.
        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
        assertFalse("attribution" in store.loadMetadata().localDeniedPurposesFor("user_1"))
    }

    @Test
    fun `beginLogOut isolates storage errors and LogoutDispatch redacts installProof`() = runBlocking {
        val normalDispatch = AppActorIntegrationContextManager.LogoutDispatch(
            appUserId = "user_1",
            installId = "inst_1",
            sessionId = "sess_1",
            installProof = "super-sensitive-logout-proof",
            keepNarrowingRecord = false,
        )
        assertFalse(normalDispatch.toString().contains("super-sensitive-logout-proof"))
        assertTrue(normalDispatch.toString().contains("<redacted>"))

        // Corrupt AEAD during beginLogOut invalidates active session metadata and returns null without throwing.
        val goodStore = newStore()
        val backend = FakeIntegrationBackend()
        val setupManager = newManager(backend, goodStore)
        setupManager.setConsent("user_1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
        assertNotNull(goodStore.loadMetadata().sessionId)

        val brokenStore = newStore(aeadProvider = { throw IllegalStateException("Keystore dead") })
        val brokenManager = newManager(backend, brokenStore)
        val result = brokenManager.beginLogOut("user_1")
        assertNull(result)
        assertNull(goodStore.loadMetadata().sessionId)
    }

    @Test
    fun `bridge contract executes integration sequence cleanly with attribution purpose`() = runBlocking {
        val json = kotlinx.serialization.json.Json.parseToJsonElement(
            File("../contract/bridge.json").readText(),
        ) as kotlinx.serialization.json.JsonObject
        val backend = FakeIntegrationBackend()
        val manager = newManager(backend)
        val calls = json.getValue("calls") as kotlinx.serialization.json.JsonArray
        for (entry in calls) {
            val obj = entry as kotlinx.serialization.json.JsonObject
            val method = (obj.getValue("method") as kotlinx.serialization.json.JsonPrimitive).content
            val payload = obj.getValue("payload") as kotlinx.serialization.json.JsonObject
            when (method) {
                "set_integration_consent" -> manager.setConsent(
                    "user_bridge",
                    AppActorIntegrationConsentPurpose.fromWireValue((payload.getValue("purpose") as kotlinx.serialization.json.JsonPrimitive).content)!!,
                    AppActorIntegrationConsentDecision.fromWireValue((payload.getValue("decision") as kotlinx.serialization.json.JsonPrimitive).content)!!,
                ) { true }
                "set_integration_identifier" -> manager.setIdentifier(
                    "user_bridge",
                    AppActorIntegrationIdentifier.fromWireValue((payload.getValue("identifier") as kotlinx.serialization.json.JsonPrimitive).content)!!,
                    (payload.getValue("value") as kotlinx.serialization.json.JsonPrimitive).content,
                ) { true }
                "set_integration_identifiers" -> {
                    val map = (payload.getValue("identifiers") as kotlinx.serialization.json.JsonObject).entries.associate { (k, v) ->
                        AppActorIntegrationIdentifier.fromWireValue(k)!! to (v as kotlinx.serialization.json.JsonPrimitive).content
                    }
                    manager.setIdentifiers("user_bridge", map) { true }
                }
                "clear_integration_identifier" -> manager.clearIdentifier(
                    "user_bridge",
                    AppActorIntegrationIdentifier.fromWireValue((payload.getValue("identifier") as kotlinx.serialization.json.JsonPrimitive).content)!!,
                ) { true }
                "collect_device_identifiers" -> manager.collectDeviceIdentifiers("user_bridge") { true }
            }
        }
        assertEquals(4, backend.postContextCalls.size)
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

    @Test
    fun `offline setConsent Denied supersedes queued Granted and preserves local denial on conflict`() = runBlocking {
        val store = newStore()
        val backend = FakeIntegrationBackend()
        val manager = newManager(backend, store)
        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
        val installId = store.cachedInstallId!!
        val sessionId = store.loadMetadata().sessionId!!

        // Queue an offline grant that fails with a network error.
        backend.onPostContext = { _, _, _ -> throw AppActorBackendException.Network("offline") }
        assertTrue(
            runCatching {
                manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
            }.exceptionOrNull() is AppActorError.Network,
        )
        assertTrue(store.loadPendingQueue().any { it.kind == "set_consent" && it.decision == "granted" })

        // Add a queued set_identifier for attribution and an unrelated clear so flush throws offline.
        store.savePendingQueue(
            store.loadPendingQueue() + listOf(
                AppActorPendingIntegrationCommand(
                    operationId = "op_af_stale",
                    kind = "set_identifier",
                    appUserId = "user_1",
                    installId = installId,
                    environment = "production",
                    sessionId = sessionId,
                    scopeKind = "install",
                    scopeId = installId,
                    key = "appsflyer_id",
                    value = "af_stale",
                    clientSeq = 5L,
                    expectedConsentVersion = 1,
                ),
                AppActorPendingIntegrationCommand(
                    operationId = "op_other_clear",
                    kind = "clear_identifier",
                    appUserId = "user_1",
                    installId = installId,
                    environment = "production",
                    sessionId = sessionId,
                    scopeKind = "user",
                    key = "braze_external_id",
                    clientSeq = 6L,
                ),
            ),
        )

        val postsBeforeDeny = backend.postContextCalls.size
        assertTrue(
            runCatching {
                manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Denied) { true }
            }.exceptionOrNull() is AppActorError.Network,
        )
        val denyAttemptCmds = backend.postContextCalls.drop(postsBeforeDeny).flatMap { it.third.commands }
        assertTrue(denyAttemptCmds.none { it.kind == "set_consent" && it.decision == "granted" })
        assertTrue(denyAttemptCmds.none { it.key == "appsflyer_id" })
        val queueAfterDeny = store.loadPendingQueue()
        assertTrue(queueAfterDeny.none { it.kind == "set_consent" && it.decision == "granted" })
        assertTrue(queueAfterDeny.none { it.key == "appsflyer_id" })
        assertTrue(queueAfterDeny.any { it.kind == "set_consent" && it.purpose == "attribution" && it.decision == "denied" })
        assertTrue("attribution" in store.loadMetadata().localDeniedPurposesFor("user_1"))

        // When set_consent(Denied) receives consent_version_conflict returning granted, keep local denial.
        backend.onPostContext = { _, _, req ->
            AppActorBackendHttpResponse(
                body = AppActorIntegrationContextResponseEnvelopeDTO(
                    data = AppActorIntegrationContextResponseDTO(
                        schemaVersion = 1,
                        installId = req.installId,
                        sessionMode = "active",
                        results = req.commands.map { cmd ->
                            if (cmd.kind == "set_consent" && cmd.purpose == "attribution") {
                                AppActorIntegrationContextItemResultDTO(
                                    operationId = cmd.operationId,
                                    kind = cmd.kind,
                                    scopeKind = "user",
                                    scopeId = "uid_1",
                                    purpose = cmd.purpose,
                                    version = 5,
                                    status = "conflict",
                                    reason = "consent_version_conflict",
                                    currentConsent = AppActorIntegrationConsentSnapshotDTO("granted", "id-p1", 5),
                                )
                            } else {
                                AppActorIntegrationContextItemResultDTO(
                                    operationId = cmd.operationId,
                                    kind = cmd.kind,
                                    scopeKind = cmd.scopeKind ?: "user",
                                    scopeId = cmd.scopeId ?: "uid_1",
                                    key = cmd.key,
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
        val conflictErr = runCatching {
            manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Denied) { true }
        }.exceptionOrNull()
        assertTrue(conflictErr is AppActorError.Server)
        assertEquals(5, store.loadMetadata().consents["attribution"]?.version)
        assertEquals("granted", store.loadMetadata().consents["attribution"]?.decision)
        assertTrue("attribution" in store.loadMetadata().localDeniedPurposesFor("user_1"))
        val blockedErr = runCatching {
            manager.setIdentifier("user_1", AppActorIntegrationIdentifier.AppsFlyerId, "af_blocked") { true }
        }.exceptionOrNull()
        assertTrue(blockedErr is AppActorError.InvalidConfiguration)
    }

    @Test
    fun `offline clearIdentifier supersedes queued set_identifier even when prior flush fails`() = runBlocking {
        val store = newStore()
        val backend = FakeIntegrationBackend()
        val manager = newManager(backend, store)
        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
        val installId = store.cachedInstallId!!
        val sessionId = store.loadMetadata().sessionId!!

        backend.onPostContext = { _, _, _ -> throw AppActorBackendException.Network("offline") }
        assertTrue(
            runCatching {
                manager.setIdentifier("user_1", AppActorIntegrationIdentifier.AppsFlyerId, "af_old") { true }
            }.exceptionOrNull() is AppActorError.Network,
        )
        store.savePendingQueue(
            store.loadPendingQueue() + AppActorPendingIntegrationCommand(
                operationId = "op_other_pending",
                kind = "clear_identifier",
                appUserId = "user_1",
                installId = installId,
                environment = "production",
                sessionId = sessionId,
                scopeKind = "user",
                key = "braze_external_id",
                clientSeq = 9L,
            ),
        )

        val postsBeforeClear = backend.postContextCalls.size
        assertTrue(
            runCatching {
                manager.clearIdentifier("user_1", AppActorIntegrationIdentifier.AppsFlyerId) { true }
            }.exceptionOrNull() is AppActorError.Network,
        )
        val sentDuringClear = backend.postContextCalls.drop(postsBeforeClear).flatMap { it.third.commands }
        assertTrue(sentDuringClear.none { it.kind == "set_identifier" && it.key == "appsflyer_id" })
        val queueAfterClear = store.loadPendingQueue()
        assertTrue(queueAfterClear.none { it.kind == "set_identifier" && it.key == "appsflyer_id" })
        assertTrue(queueAfterClear.any { it.kind == "clear_identifier" && it.key == "appsflyer_id" })
    }

    @Test
    fun `collectDeviceIdentifiers never persists gps_adid on failure and drops stale queued gps_adid`() = runBlocking {
        val store = newStore()
        val backend = FakeIntegrationBackend()
        val manager = newManager(
            backend = backend,
            store = store,
            advertisingIdReader = {
                AppActorAdvertisingIdInfo("123E4567-E89B-12D3-A456-426614174000", isLimitAdTrackingEnabled = false)
            },
        )
        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Advertising, AppActorIntegrationConsentDecision.Granted) { true }
        val installId = store.cachedInstallId!!
        val sessionId = store.loadMetadata().sessionId!!

        backend.onPostContext = { _, _, _ -> throw AppActorBackendException.Network("offline") }
        assertTrue(runCatching { manager.collectDeviceIdentifiers("user_1") { true } }.exceptionOrNull() is AppActorError.Network)
        assertTrue(store.loadPendingQueue().none { it.key == "gps_adid" })

        // Pre-existing gps_adid in storage must be dropped during flush without sending.
        backend.onPostContext = null
        store.savePendingQueue(
            listOf(
                AppActorPendingIntegrationCommand(
                    operationId = "op_stale_gps",
                    kind = "set_identifier",
                    appUserId = "user_1",
                    installId = installId,
                    environment = "production",
                    sessionId = sessionId,
                    scopeKind = "install",
                    scopeId = installId,
                    key = "gps_adid",
                    value = "123e4567-e89b-12d3-a456-426614174000",
                    clientSeq = 4L,
                    expectedConsentVersion = 1,
                ),
            ),
        )
        val postsBefore = backend.postContextCalls.size
        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Advertising, AppActorIntegrationConsentDecision.Granted) { true }
        assertTrue(store.loadPendingQueue().isEmpty())
        val flushedCmds = backend.postContextCalls.drop(postsBefore).flatMap { it.third.commands }
        assertTrue(flushedCmds.none { it.key == "gps_adid" })
    }

    @Test
    fun `narrowing flush for old user does not pollute new user metadata or localDeniedPurposes`() = runBlocking {
        val store = newStore()
        val backend = FakeIntegrationBackend()
        val manager = newManager(backend, store)
        val installId = store.ensureInstallId()

        // User B already has an active session with granted attribution; User A has a pending narrowing denial.
        manager.setConsent("user_b", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
        store.saveMetadata(
            store.loadMetadata().copy(
                narrowingSession = com.appactor.android.storage.AppActorIntegrationNarrowingSessionMetadata(
                    appUserId = "user_a",
                    installId = installId,
                    sessionId = "sess_a",
                ),
            ),
        )
        store.saveNarrowingProof("proof_user_a")
        store.saveNarrowingQueue(
            listOf(
                AppActorPendingIntegrationCommand(
                    operationId = "op_nar_a_deny",
                    kind = "set_consent",
                    appUserId = "user_a",
                    installId = installId,
                    environment = "production",
                    sessionId = "sess_a",
                    purpose = "attribution",
                    decision = "denied",
                    policyVersion = AppActorIntegrationValidation.POLICY_VERSION,
                    expectedVersion = 1,
                ),
            ),
        )
        manager.flushNarrowingQueueIfNeeded()
        assertNull(store.loadNarrowingProof())
        assertTrue(store.loadNarrowingQueue().isEmpty())
        assertFalse("attribution" in store.loadMetadata().localDeniedPurposesFor("user_b"))
        assertEquals("granted", store.loadMetadata().consents["attribution"]?.decision)
        assertEquals(1, store.loadMetadata().consents["attribution"]?.version)
        manager.setIdentifier("user_b", AppActorIntegrationIdentifier.AppsFlyerId, "af_user_b") { true }

        // Pre-session localDeniedPurposes for user_a does not leak to user_c on logIn transition.
        store.saveMetadata(
            store.loadMetadata().copy(
                sessionId = null,
                sessionAppUserId = null,
                consents = emptyMap(),
                localDeniedPurposesByUser = mapOf("user_a" to setOf("attribution")),
            ),
        )
        store.saveActiveProof(null)
        manager.onLogInTransition("user_a", "user_c")
        assertTrue(store.loadMetadata().localDeniedPurposesFor("user_c").isEmpty())
        assertEquals(setOf("attribution"), store.loadMetadata().localDeniedPurposesFor("user_a"))
    }

    @Test
    fun `verified 404 on old user narrowing flush clears narrowing state so new user succeeds`() = runBlocking {
        val store = newStore()
        val backend = FakeIntegrationBackend()
        val manager = newManager(backend, store)
        val installId = store.ensureInstallId()
        store.saveMetadata(
            store.loadMetadata().copy(
                narrowingSession = com.appactor.android.storage.AppActorIntegrationNarrowingSessionMetadata(
                    appUserId = "user_deleted",
                    installId = installId,
                    sessionId = "sess_deleted",
                ),
            ),
        )
        store.saveNarrowingProof("proof_deleted")
        store.saveNarrowingQueue(
            listOf(
                AppActorPendingIntegrationCommand(
                    operationId = "op_nar_deleted",
                    kind = "clear_identifier",
                    appUserId = "user_deleted",
                    installId = installId,
                    environment = "production",
                    sessionId = "sess_deleted",
                    scopeKind = "user",
                    key = "braze_external_id",
                    clientSeq = 1L,
                ),
            ),
        )

        // Unsigned 404 preserves narrowing state.
        backend.onPostContext = { userId, _, _ ->
            if (userId == "user_deleted") {
                throw httpError(404, "NOT_FOUND", "Unsigned proxy 404", verified = false)
            }
            error("unexpected")
        }
        assertTrue(runCatching { manager.flushNarrowingQueueIfNeeded() }.exceptionOrNull() is AppActorError.Unknown)
        assertNotNull(store.loadNarrowingProof())
        assertEquals(listOf("op_nar_deleted"), store.loadNarrowingQueue().map { it.operationId })

        // Verified 404 drops narrowing state and allows new user B to succeed immediately.
        backend.onPostContext = { userId, _, req ->
            if (userId == "user_deleted") {
                throw httpError(404, "NOT_FOUND", "User erased", verified = true)
            }
            AppActorBackendHttpResponse(
                body = AppActorIntegrationContextResponseEnvelopeDTO(
                    data = AppActorIntegrationContextResponseDTO(
                        schemaVersion = 1,
                        installId = req.installId,
                        sessionMode = "active",
                        results = req.commands.map { cmd ->
                            AppActorIntegrationContextItemResultDTO(
                                operationId = cmd.operationId,
                                kind = cmd.kind,
                                scopeKind = "user",
                                scopeId = "uid_b",
                                purpose = cmd.purpose,
                                version = 1,
                                status = "applied",
                                currentConsent = AppActorIntegrationConsentSnapshotDTO(cmd.decision!!, cmd.policyVersion, 1),
                            )
                        },
                    ),
                ),
                statusCode = 200,
                signatureVerified = true,
            )
        }
        manager.setConsent("user_b", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
        assertNull(store.loadNarrowingProof())
        assertTrue(store.loadNarrowingQueue().isEmpty())
        assertNull(store.loadMetadata().narrowingSession)
        assertEquals("granted", store.loadMetadata().consents["attribution"]?.decision)
    }

    @Test
    fun `verified 400 403 404 and post-retry 409 map to AppActorError Server`() = runBlocking {
        val statuses = listOf(400 to "VALIDATION_ERROR", 403 to "FORBIDDEN", 404 to "NOT_FOUND", 409 to "CONFLICT")
        for ((status, code) in statuses) {
            val backend = FakeIntegrationBackend().apply {
                onCreateSession = { _, _ -> throw httpError(status, code, "Server error $status", verified = true) }
            }
            val manager = newManager(backend)
            val err = runCatching {
                manager.setConsent("user_err_$status", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
            }.exceptionOrNull()
            assertTrue("Expected AppActorError.Server for HTTP $status, got $err", err is AppActorError.Server)
            assertEquals(status, (err as AppActorError.Server).statusCode)
        }
    }

    @Test
    fun `collectDeviceIdentifiers flushes pending active queue items alongside live gps_adid`() = runBlocking {
        val store = newStore()
        val backend = FakeIntegrationBackend()
        val manager = newManager(
            backend = backend,
            store = store,
            advertisingIdReader = {
                AppActorAdvertisingIdInfo("123E4567-E89B-12D3-A456-426614174000", isLimitAdTrackingEnabled = false)
            },
        )
        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Advertising, AppActorIntegrationConsentDecision.Granted) { true }
        val installId = store.cachedInstallId!!
        val sessionId = store.loadMetadata().sessionId!!
        store.savePendingQueue(
            listOf(
                AppActorPendingIntegrationCommand(
                    operationId = "op_stale_gps",
                    kind = "set_identifier",
                    appUserId = "user_1",
                    installId = installId,
                    environment = "production",
                    sessionId = sessionId,
                    scopeKind = "install",
                    scopeId = installId,
                    key = "gps_adid",
                    value = "999e4567-e89b-12d3-a456-426614174000",
                    clientSeq = 3L,
                    expectedConsentVersion = 1,
                ),
                AppActorPendingIntegrationCommand(
                    operationId = "op_pending_clear",
                    kind = "clear_identifier",
                    appUserId = "user_1",
                    installId = installId,
                    environment = "production",
                    sessionId = sessionId,
                    scopeKind = "user",
                    key = "meta_fbc",
                    clientSeq = 4L,
                ),
            ),
        )
        val postsBefore = backend.postContextCalls.size
        manager.collectDeviceIdentifiers("user_1") { true }
        val calls = backend.postContextCalls.drop(postsBefore)
        assertEquals(2, calls.size)
        assertEquals(listOf("op_pending_clear"), calls[0].third.commands.map { it.operationId })
        assertEquals("gps_adid", calls[1].third.commands.single().key)
        assertEquals("123e4567-e89b-12d3-a456-426614174000", calls[1].third.commands.single().value)
        assertTrue(store.loadPendingQueue().isEmpty())
    }

    @Test
    fun `verified 403 invalidating active session preserves per-user localDeniedPurposes on re-seed`() = runBlocking {
        val store = newStore()
        val backend = FakeIntegrationBackend()
        val manager = newManager(backend, store)

        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Denied) { true }
        assertTrue("attribution" in store.loadMetadata().localDeniedPurposesFor("user_1"))

        backend.onPostContext = { _, _, _ -> throw httpError(403, "FORBIDDEN", "Session revoked", verified = true) }
        assertTrue(
            runCatching {
                manager.clearIdentifier("user_1", AppActorIntegrationIdentifier.AppsFlyerId) { true }
            }.exceptionOrNull() is AppActorError.Server,
        )
        assertNull(store.loadActiveProof())
        assertNull(store.loadMetadata().sessionId)
        assertTrue("attribution" in store.loadMetadata().localDeniedPurposesFor("user_1"))

        // New session seeded with stale server granted still respects preserved local denial.
        backend.onPostContext = null
        backend.onGetContext = { _, installId, _ ->
            AppActorBackendHttpResponse(
                body = AppActorIntegrationContextStateEnvelopeDTO(
                    data = AppActorIntegrationContextStateDTO(
                        schemaVersion = 1,
                        installId = installId,
                        consents = mapOf(
                            "attribution" to AppActorIntegrationConsentSnapshotDTO("granted", "id-p1", 2),
                        ),
                        identifiers = emptyList(),
                    ),
                ),
                statusCode = 200,
                signatureVerified = true,
            )
        }
        val err = runCatching {
            manager.setIdentifier("user_1", AppActorIntegrationIdentifier.AppsFlyerId, "af_1") { true }
        }.exceptionOrNull()
        assertTrue(err is AppActorError.InvalidConfiguration)
        assertTrue("attribution" in store.loadMetadata().localDeniedPurposesFor("user_1"))

        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
        assertFalse("attribution" in store.loadMetadata().localDeniedPurposesFor("user_1"))
        manager.setIdentifier("user_1", AppActorIntegrationIdentifier.AppsFlyerId, "af_1") { true }
    }

    @Test
    fun `offline setConsent Denied for user B clears stale user A session and keeps B denied until Granted`() = runBlocking {
        var readerCalls = 0
        val store = newStore()
        val backend = FakeIntegrationBackend()
        val initialManager = newManager(backend, store)
        initialManager.setConsent("user_a", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
        assertEquals("user_a", store.loadMetadata().sessionAppUserId)
        assertNotNull(store.loadActiveProof())

        // Simulate restart with user A's saved session and offline backend for user B.
        backend.onCreateSession = { _, _ -> throw AppActorBackendException.Network("offline") }
        val restartedManager = newManager(
            backend = backend,
            store = store,
            advertisingIdReader = {
                readerCalls += 1
                AppActorAdvertisingIdInfo("123E4567-E89B-12D3-A456-426614174000", isLimitAdTrackingEnabled = false)
            },
        )
        assertTrue(
            runCatching {
                restartedManager.setConsent("user_b", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Denied) { true }
            }.exceptionOrNull() is AppActorError.Network,
        )
        assertTrue(
            runCatching {
                restartedManager.setConsent("user_b", AppActorIntegrationConsentPurpose.Advertising, AppActorIntegrationConsentDecision.Denied) { true }
            }.exceptionOrNull() is AppActorError.Network,
        )
        assertNull(store.loadActiveProof())
        assertNull(store.loadMetadata().sessionId)
        assertEquals(setOf("attribution", "advertising"), store.loadMetadata().localDeniedPurposesFor("user_b"))

        // Back online with server returning granted: B stays blocked until explicit Granted.
        backend.onCreateSession = null
        backend.onGetContext = { _, installId, _ ->
            AppActorBackendHttpResponse(
                body = AppActorIntegrationContextStateEnvelopeDTO(
                    data = AppActorIntegrationContextStateDTO(
                        schemaVersion = 1,
                        installId = installId,
                        consents = mapOf(
                            "attribution" to AppActorIntegrationConsentSnapshotDTO("granted", "id-p1", 1),
                            "advertising" to AppActorIntegrationConsentSnapshotDTO("granted", "id-p1", 1),
                        ),
                        identifiers = emptyList(),
                    ),
                ),
                statusCode = 200,
                signatureVerified = true,
            )
        }
        val err = runCatching {
            restartedManager.setIdentifier("user_b", AppActorIntegrationIdentifier.AppsFlyerId, "af_b") { true }
        }.exceptionOrNull()
        assertTrue(err is AppActorError.InvalidConfiguration)
        restartedManager.collectDeviceIdentifiers("user_b") { true }
        assertEquals(0, readerCalls)
        assertEquals(setOf("attribution", "advertising"), store.loadMetadata().localDeniedPurposesFor("user_b"))

        restartedManager.setConsent("user_b", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
        restartedManager.setConsent("user_b", AppActorIntegrationConsentPurpose.Advertising, AppActorIntegrationConsentDecision.Granted) { true }
        assertTrue(store.loadMetadata().localDeniedPurposesFor("user_b").isEmpty())
        restartedManager.setIdentifier("user_b", AppActorIntegrationIdentifier.AppsFlyerId, "af_b") { true }
        restartedManager.collectDeviceIdentifiers("user_b") { true }
        assertEquals(1, readerCalls)
    }

    @Test
    fun `flushPendingQueueLocked drops queued set_identifier and grant commands for locally denied purposes`() = runBlocking {
        val store = newStore()
        val backend = FakeIntegrationBackend()
        val manager = newManager(backend, store)

        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Attribution, AppActorIntegrationConsentDecision.Granted) { true }
        val meta = store.loadMetadata()
        val installId = store.cachedInstallId!!
        val sessionId = meta.sessionId!!
        store.saveMetadata(meta.withAddedLocalDeniedPurposes("user_1", setOf("attribution")))
        store.savePendingQueue(
            listOf(
                AppActorPendingIntegrationCommand(
                    operationId = "op_denied_set_id",
                    kind = "set_identifier",
                    appUserId = "user_1",
                    installId = installId,
                    environment = "production",
                    sessionId = sessionId,
                    scopeKind = "user",
                    key = "appsflyer_id",
                    value = "af_stale",
                    clientSeq = 1L,
                    expectedConsentVersion = 1,
                ),
                AppActorPendingIntegrationCommand(
                    operationId = "op_denied_grant",
                    kind = "set_consent",
                    appUserId = "user_1",
                    installId = installId,
                    environment = "production",
                    sessionId = sessionId,
                    purpose = "attribution",
                    decision = "granted",
                    policyVersion = AppActorIntegrationValidation.POLICY_VERSION,
                    expectedVersion = 1,
                ),
                AppActorPendingIntegrationCommand(
                    operationId = "op_allowed_clear",
                    kind = "clear_identifier",
                    appUserId = "user_1",
                    installId = installId,
                    environment = "production",
                    sessionId = sessionId,
                    scopeKind = "user",
                    key = "meta_fbc",
                    clientSeq = 2L,
                ),
            ),
        )

        val postsBefore = backend.postContextCalls.size
        manager.setConsent("user_1", AppActorIntegrationConsentPurpose.Advertising, AppActorIntegrationConsentDecision.Granted) { true }
        val calls = backend.postContextCalls.drop(postsBefore)
        assertEquals(2, calls.size)
        assertEquals(listOf("op_allowed_clear"), calls[0].third.commands.map { it.operationId })
        val sentOperationIds = calls.flatMap { call -> call.third.commands.map { it.operationId } }
        assertFalse("op_denied_set_id" in sentOperationIds)
        assertFalse("op_denied_grant" in sentOperationIds)
        assertTrue(store.loadPendingQueue().isEmpty())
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
        var onGetCustomer: ((String, String?) -> AppActorBackendHttpResponse<AppActorCustomerEnvelopeDTO>)? = null
        var onGetContext: ((String, String, String) -> AppActorBackendHttpResponse<AppActorIntegrationContextStateEnvelopeDTO>)? = null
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
            onGetContext?.let { return it(appUserId, installId, installProof) }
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
            onGetCustomer?.let { return it(appUserId, eTag) }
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
