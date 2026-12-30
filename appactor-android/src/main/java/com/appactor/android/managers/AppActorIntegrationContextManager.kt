package com.appactor.android.managers

import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.dto.AppActorLogoutRequestDTO
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.models.AppActorIntegrationConsentDecision
import com.appactor.android.models.AppActorIntegrationConsentPurpose
import com.appactor.android.models.AppActorIntegrationEnvironment
import com.appactor.android.models.AppActorIntegrationIdentifier
import com.appactor.android.models.AppActorIntegrationIdentifierScope
import com.appactor.android.models.AppActorIntegrationValidation
import com.appactor.android.models.AppActorIso8601
import com.appactor.android.storage.AppActorIntegrationContextStore
import com.appactor.android.storage.AppActorIntegrationNarrowingSessionMetadata
import com.appactor.android.storage.AppActorPendingIntegrationCommand
import com.appactor.android.storage.isAnonymousAppUserId
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Date
import kotlin.random.Random

internal class AppActorIntegrationContextManager(
    internal val backendClient: AppActorBackendClient,
    internal val store: AppActorIntegrationContextStore,
    internal val environment: AppActorIntegrationEnvironment,
    internal val deviceIdentifierCollector: AppActorDeviceIdentifierCollector,
    internal val delayMs: suspend (Long) -> Unit = { delay(it) },
    internal val jitterMillis: (Long) -> Long = { max -> if (max <= 0L) 0L else Random.nextLong(0L, max) },
    internal val nowProvider: () -> Date = { Date() },
    initialFreshlyMintedAnonymousAppUserId: String? = null,
) {
    internal val mutex = Mutex()

    @Volatile
    internal var wiped: Boolean = false

    @Volatile
    internal var freshlyMintedAnonymousAppUserId: String? =
        initialFreshlyMintedAnonymousAppUserId?.takeIf(::isAnonymousAppUserId)

    val cachedInstallId: String?
        get() = if (wiped) null else store.cachedInstallId

    internal fun markFreshlyMintedAnonymousUser(appUserId: String) {
        if (!wiped && isAnonymousAppUserId(appUserId)) {
            freshlyMintedAnonymousAppUserId = appUserId
        }
    }

    internal fun clearFreshlyMintedAnonymousUser(appUserId: String?) {
        if (appUserId == null || freshlyMintedAnonymousAppUserId == appUserId) {
            freshlyMintedAnonymousAppUserId = null
        }
    }

    internal data class LogoutDispatch(
        val appUserId: String,
        val installId: String,
        val sessionId: String,
        val installProof: String,
        val keepNarrowingRecord: Boolean,
    ) {
        override fun toString(): String {
            return "LogoutDispatch(appUserId=$appUserId, installId=$installId, sessionId=$sessionId, installProof=<redacted>, keepNarrowingRecord=$keepNarrowingRecord)"
        }
    }

    internal data class ActiveSession(
        val appUserId: String,
        val installId: String,
        val sessionId: String,
        val environment: String,
        val installProof: String,
    ) {
        override fun toString(): String {
            return "ActiveSession(appUserId=$appUserId, installId=$installId, sessionId=$sessionId, environment=$environment, installProof=<redacted>)"
        }
    }

    internal data class ClearTargetKey(
        val appUserId: String,
        val installId: String,
        val scopeKind: String?,
        val key: String?,
    )

    suspend fun setConsent(
        appUserId: String,
        purpose: AppActorIntegrationConsentPurpose,
        decision: AppActorIntegrationConsentDecision,
        isIdentityCurrent: () -> Boolean,
    ) = mutex.withLock {
        ensureActive(isIdentityCurrent)
        var meta = store.loadMetadata()

        // Local denial takes effect immediately so queued/future writes for this purpose are blocked.
        if (decision == AppActorIntegrationConsentDecision.Denied) {
            meta = meta.withAddedLocalDeniedPurposes(appUserId, setOf(purpose.wireValue))
            store.saveMetadata(meta)
            removeSupersededForDenial(appUserId, purpose)
        }

        // Narrowing path: reuse logout-revoked proof only for denied consent on that exact user.
        if (decision == AppActorIntegrationConsentDecision.Denied &&
            !hasActiveSessionFor(meta, appUserId) &&
            meta.narrowingSession?.appUserId == appUserId
        ) {
            val narrowing = meta.narrowingSession!!
            val proof = store.loadNarrowingProof()
            if (proof != null) {
                val cmd = AppActorPendingIntegrationCommand(
                    operationId = newOperationId(),
                    kind = KIND_SET_CONSENT,
                    appUserId = appUserId,
                    installId = narrowing.installId,
                    environment = environment.wireValue,
                    sessionId = narrowing.sessionId,
                    purpose = purpose.wireValue,
                    decision = decision.wireValue,
                    policyVersion = AppActorIntegrationValidation.POLICY_VERSION,
                    expectedVersion = meta.consents[purpose.wireValue]?.version ?: 0,
                )
                enqueueNarrowingCommand(cmd)
                sendBatch(
                    appUserId = appUserId,
                    installId = narrowing.installId,
                    installProof = proof,
                    commands = listOf(cmd),
                    narrowing = true,
                    isIdentityCurrent = isIdentityCurrent,
                )
                return@withLock
            }
        }

        val session = try {
            ensureSessionAndSeededLocked(appUserId, isIdentityCurrent)
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            if (decision == AppActorIntegrationConsentDecision.Denied && !wiped && isIdentityCurrent()) {
                enqueueOfflineDenialIfActive(appUserId, purpose)
            }
            throw throwable
        }
        meta = store.loadMetadata()
        val expectedVersion = meta.consents[purpose.wireValue]?.version ?: 0
        val cmd = AppActorPendingIntegrationCommand(
            operationId = newOperationId(),
            kind = KIND_SET_CONSENT,
            appUserId = appUserId,
            installId = session.installId,
            environment = session.environment,
            sessionId = session.sessionId,
            purpose = purpose.wireValue,
            decision = decision.wireValue,
            policyVersion = AppActorIntegrationValidation.POLICY_VERSION,
            expectedVersion = expectedVersion,
        )
        enqueuePendingReplacing(cmd) { existing ->
            existing.appUserId == appUserId &&
                existing.kind == KIND_SET_CONSENT &&
                existing.purpose == purpose.wireValue
        }
        sendBatch(
            appUserId = appUserId,
            installId = session.installId,
            installProof = session.installProof,
            commands = listOf(cmd),
            narrowing = false,
            isIdentityCurrent = isIdentityCurrent,
        )
    }

    suspend fun setIdentifier(
        appUserId: String,
        identifier: AppActorIntegrationIdentifier,
        value: String,
        isIdentityCurrent: () -> Boolean,
    ) {
        setIdentifiers(
            appUserId = appUserId,
            identifiers = mapOf(identifier to value),
            isIdentityCurrent = isIdentityCurrent,
        )
    }

    suspend fun setIdentifiers(
        appUserId: String,
        identifiers: Map<AppActorIntegrationIdentifier, String>,
        isIdentityCurrent: () -> Boolean,
    ) {
        // Validate everything upfront before touching storage, sessions, or network.
        val validated = AppActorIntegrationValidation.validateIdentifierMap(identifiers)
        mutex.withLock {
            ensureActive(isIdentityCurrent)
            val session = ensureSessionAndSeededLocked(appUserId, isIdentityCurrent)
            var meta = store.loadMetadata()

            val commands = mutableListOf<AppActorPendingIntegrationCommand>()
            for ((identifier, value) in validated) {
                val consent = requireGrantedConsent(meta, appUserId, identifier.purpose, identifier.wireValue)
                val seq = nextClientSeq(meta)
                meta = meta.copy(nextClientSeq = seq)
                val scopeKind = identifier.scopeKind
                val scopeId = if (scopeKind == AppActorIntegrationIdentifierScope.Install) session.installId else null
                val expectedServerVersion = if (scopeKind == AppActorIntegrationIdentifierScope.User) {
                    meta.identifierVersions[versionKey(scopeKind.wireValue, identifier.wireValue)]
                        ?.serverVersion
                        ?.takeIf { it > 0 }
                } else {
                    null
                }
                commands += AppActorPendingIntegrationCommand(
                    operationId = newOperationId(),
                    kind = KIND_SET_IDENTIFIER,
                    appUserId = appUserId,
                    installId = session.installId,
                    environment = session.environment,
                    sessionId = session.sessionId,
                    scopeKind = scopeKind.wireValue,
                    scopeId = scopeId,
                    key = identifier.wireValue,
                    value = value,
                    clientSeq = seq,
                    expectedServerVersion = expectedServerVersion,
                    expectedConsentVersion = consent.version,
                    observedAt = AppActorIso8601.format(nowProvider()),
                )
            }
            store.saveMetadata(meta)
            val pending = store.loadPendingQueue().filterNot { existing ->
                commands.any { incoming ->
                    existing.appUserId == incoming.appUserId &&
                        existing.scopeKind == incoming.scopeKind &&
                        existing.key == incoming.key &&
                        existing.kind == KIND_SET_IDENTIFIER
                }
            } + commands
            store.savePendingQueue(pending)

            for (chunk in commands.chunked(AppActorIntegrationValidation.MAX_COMMANDS_PER_BATCH)) {
                sendBatch(
                    appUserId = appUserId,
                    installId = session.installId,
                    installProof = session.installProof,
                    commands = chunk,
                    narrowing = false,
                    isIdentityCurrent = isIdentityCurrent,
                )
            }
        }
    }

    suspend fun clearIdentifier(
        appUserId: String,
        identifier: AppActorIntegrationIdentifier,
        isIdentityCurrent: () -> Boolean,
    ) = mutex.withLock {
        ensureActive(isIdentityCurrent)
        var meta = store.loadMetadata()

        // Use narrowing proof directly when the user has a logout-revoked narrowing session and no active session.
        if (!hasActiveSessionFor(meta, appUserId) && meta.narrowingSession?.appUserId == appUserId) {
            val narrowing = meta.narrowingSession!!
            val proof = store.loadNarrowingProof()
            if (proof != null) {
                val seq = nextClientSeq(meta)
                meta = meta.copy(nextClientSeq = seq)
                store.saveMetadata(meta)
                val scopeKind = identifier.scopeKind
                val cmd = AppActorPendingIntegrationCommand(
                    operationId = newOperationId(),
                    kind = KIND_CLEAR_IDENTIFIER,
                    appUserId = appUserId,
                    installId = narrowing.installId,
                    environment = environment.wireValue,
                    sessionId = narrowing.sessionId,
                    scopeKind = scopeKind.wireValue,
                    scopeId = if (scopeKind == AppActorIntegrationIdentifierScope.Install) narrowing.installId else null,
                    key = identifier.wireValue,
                    clientSeq = seq,
                    observedAt = AppActorIso8601.format(nowProvider()),
                )
                removePendingSetIdentifier(appUserId, narrowing.installId, scopeKind, identifier.wireValue)
                enqueueNarrowingCommand(cmd)
                sendBatch(
                    appUserId = appUserId,
                    installId = narrowing.installId,
                    installProof = proof,
                    commands = listOf(cmd),
                    narrowing = true,
                    isIdentityCurrent = isIdentityCurrent,
                )
                return@withLock
            }
        }

        // Remove any queued set_identifier before ensureSessionAndSeededLocked flushes older items.
        removePendingSetIdentifier(appUserId, store.cachedInstallId, identifier.scopeKind, identifier.wireValue)
        val session = try {
            ensureSessionAndSeededLocked(appUserId, isIdentityCurrent)
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            if (!wiped && isIdentityCurrent()) {
                enqueueOfflineClearIfActive(appUserId, identifier)
            }
            throw throwable
        }
        meta = store.loadMetadata()
        val seq = nextClientSeq(meta)
        meta = meta.copy(nextClientSeq = seq)
        store.saveMetadata(meta)

        val scopeKind = identifier.scopeKind
        val cmd = AppActorPendingIntegrationCommand(
            operationId = newOperationId(),
            kind = KIND_CLEAR_IDENTIFIER,
            appUserId = appUserId,
            installId = session.installId,
            environment = session.environment,
            sessionId = session.sessionId,
            scopeKind = scopeKind.wireValue,
            scopeId = if (scopeKind == AppActorIntegrationIdentifierScope.Install) session.installId else null,
            key = identifier.wireValue,
            clientSeq = seq,
            observedAt = AppActorIso8601.format(nowProvider()),
        )
        enqueuePendingReplacing(cmd) { existing ->
            existing.appUserId == appUserId &&
                existing.installId == cmd.installId &&
                existing.scopeKind == cmd.scopeKind &&
                existing.key == cmd.key
        }
        sendBatch(
            appUserId = appUserId,
            installId = session.installId,
            installProof = session.installProof,
            commands = listOf(cmd),
            narrowing = false,
            isIdentityCurrent = isIdentityCurrent,
        )
    }

    suspend fun collectDeviceIdentifiers(
        appUserId: String,
        isIdentityCurrent: () -> Boolean,
    ) {
        val hasConsent = mutex.withLock {
            if (wiped || !isIdentityCurrent()) return
            val meta = store.loadMetadata()
            if (!hasVerifiedAdvertisingConsent(meta, appUserId)) return@withLock false
            val proof = store.loadActiveProof() ?: return@withLock false
            val sessionId = meta.sessionId ?: return@withLock false
            val installId = store.cachedInstallId ?: return@withLock false
            val active = ActiveSession(
                appUserId = appUserId,
                installId = installId,
                sessionId = sessionId,
                environment = meta.sessionEnvironment ?: environment.wireValue,
                installProof = proof,
            )
            flushPendingQueueLocked(active, isIdentityCurrent)
            hasVerifiedAdvertisingConsent(store.loadMetadata(), appUserId)
        }
        if (!hasConsent) {
            return
        }
        deviceIdentifierCollector.collectAndSubmit(
            hasGrantedAdvertisingConsent = { true },
            submitGpsAdid = { adid ->
                mutex.withLock {
                    if (wiped || !isIdentityCurrent()) return@withLock
                    var meta = store.loadMetadata()
                    if (!hasVerifiedAdvertisingConsent(meta, appUserId)) return@withLock
                    val proof = store.loadActiveProof() ?: return@withLock
                    val sessionId = meta.sessionId ?: return@withLock
                    val installId = store.cachedInstallId ?: return@withLock
                    if (meta.sessionAppUserId != appUserId || meta.sessionEnvironment != environment.wireValue) {
                        return@withLock
                    }
                    val consent = meta.consents[AppActorIntegrationConsentPurpose.Advertising.wireValue]
                        ?.takeIf { it.decision == DECISION_GRANTED }
                        ?: return@withLock
                    val seq = nextClientSeq(meta)
                    meta = meta.copy(nextClientSeq = seq)
                    store.saveMetadata(meta)
                    val cmd = AppActorPendingIntegrationCommand(
                        operationId = newOperationId(),
                        kind = KIND_SET_IDENTIFIER,
                        appUserId = appUserId,
                        installId = installId,
                        environment = environment.wireValue,
                        sessionId = sessionId,
                        scopeKind = AppActorIntegrationIdentifierScope.Install.wireValue,
                        scopeId = installId,
                        key = AppActorIntegrationValidation.GPS_ADID_KEY,
                        value = adid,
                        clientSeq = seq,
                        expectedConsentVersion = consent.version,
                        observedAt = AppActorIso8601.format(nowProvider()),
                    )
                    // gps_adid is live-send only and must never be persisted in the offline queue.
                    check(sessionId.isNotEmpty())
                    sendBatch(
                        appUserId = appUserId,
                        installId = installId,
                        installProof = proof,
                        commands = listOf(cmd),
                        narrowing = false,
                        isIdentityCurrent = isIdentityCurrent,
                    )
                }
            },
        )
    }

    suspend fun onLogInTransition(
        previousAppUserId: String,
        newAppUserId: String,
    ) = mutex.withLock {
        if (wiped) return@withLock
        val meta = store.loadMetadata()
        val isPromotion = isAnonymousAppUserId(previousAppUserId)
        val userChanged = previousAppUserId != newAppUserId
        if (!isPromotion && !userChanged) return@withLock
        clearFreshlyMintedAnonymousUser(previousAppUserId)
        if (userChanged) {
            clearFreshlyMintedAnonymousUser(newAppUserId)
        }
        if (meta.sessionId != null ||
            meta.consents.isNotEmpty() ||
            meta.identifierVersions.isNotEmpty() ||
            store.loadActiveProof() != null
        ) {
            clearActiveSessionLocked(meta, dropPendingForUser = previousAppUserId)
        }
    }

    suspend fun beginLogOut(appUserId: String): LogoutDispatch? = mutex.withLock {
        if (wiped) return@withLock null
        clearFreshlyMintedAnonymousUser(appUserId)
        val meta = try {
            store.loadMetadata()
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            runCatching { store.saveActiveProof(null) }
            AppActorLogger.warn("Integration metadata unreadable during logOut; continuing local logout.")
            return@withLock null
        }
        val sessionId = meta.sessionId
        val sessionUser = meta.sessionAppUserId
        val installId = store.cachedInstallId
        val proof = try {
            store.loadActiveProof()
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            invalidateActiveSessionBestEffort(meta)
            AppActorLogger.warn("Integration proof unreadable during logOut; continuing local logout.")
            return@withLock null
        }
        if (sessionId == null || sessionUser != appUserId || installId == null || proof == null) {
            return@withLock null
        }

        try {
            val pendingQueue = store.loadPendingQueue()
            val narrowingCommands = pendingQueue
                .filter { it.appUserId == appUserId && it.isNarrowingEligible }
                .map { it.copy(sessionId = it.sessionId ?: sessionId) }
            val remainingQueue = pendingQueue.filterNot { it.appUserId == appUserId }
            store.savePendingQueue(remainingQueue)

            val keepNarrowing = narrowingCommands.isNotEmpty()
            val nextMetadata = meta.copy(
                sessionId = null,
                sessionAppUserId = null,
                sessionEnvironment = null,
                contextSeeded = false,
                consents = emptyMap(),
                identifierVersions = emptyMap(),
                narrowingSession = if (keepNarrowing) {
                    AppActorIntegrationNarrowingSessionMetadata(
                        appUserId = appUserId,
                        installId = installId,
                        sessionId = sessionId,
                    )
                } else {
                    null
                },
            )
            store.saveActiveProof(null)
            if (keepNarrowing) {
                store.saveNarrowingProof(proof)
                store.saveNarrowingQueue(narrowingCommands)
            } else {
                store.saveNarrowingProof(null)
                store.saveNarrowingQueue(emptyList())
            }
            store.saveMetadata(nextMetadata)

            LogoutDispatch(
                appUserId = appUserId,
                installId = installId,
                sessionId = sessionId,
                installProof = proof,
                keepNarrowingRecord = keepNarrowing,
            )
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            invalidateActiveSessionBestEffort(meta)
            AppActorLogger.warn("Integration queue cleanup failed during logOut; continuing local logout.")
            null
        }
    }

    suspend fun sendLogoutIfNeeded(dispatch: LogoutDispatch?) {
        if (dispatch == null || wiped) return
        try {
            backendClient.logout(
                request = AppActorLogoutRequestDTO(
                    appUserId = dispatch.appUserId,
                    installId = dispatch.installId,
                    sessionId = dispatch.sessionId,
                ),
                installProof = dispatch.installProof,
            )
            if (dispatch.keepNarrowingRecord && !wiped) {
                flushNarrowingQueueIfNeeded()
            }
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            AppActorLogger.warn("Integration session logout request failed; local logout continues.")
        }
    }

    suspend fun flushNarrowingQueueIfNeeded() = mutex.withLock {
        flushNarrowingQueueLocked()
    }

    suspend fun wipe() = mutex.withLock {
        wiped = true
        freshlyMintedAnonymousAppUserId = null
        store.wipe()
    }

    internal companion object {
        const val KIND_SET_CONSENT = "set_consent"
        const val KIND_SET_IDENTIFIER = "set_identifier"
        const val KIND_CLEAR_IDENTIFIER = "clear_identifier"

        const val DECISION_GRANTED = "granted"
        const val DECISION_DENIED = "denied"
        const val DECISION_UNKNOWN = "unknown"

        const val SESSION_MODE_ACTIVE = "active"
        const val SESSION_MODE_NARROWING = "revoked_logout_narrowing_only"

        const val STATUS_APPLIED = "applied"
        const val STATUS_DUPLICATE = "duplicate"
        const val STATUS_CONFLICT = "conflict"
        const val STATUS_REJECTED = "rejected"

        const val REASON_CONSENT_VERSION_CONFLICT = "consent_version_conflict"
        const val REASON_CONSENT_VERSION_MISMATCH = "consent_version_mismatch"
        const val REASON_VERSION_CONFLICT = "version_conflict"
        const val REASON_CONSENT_DENIED = "consent_denied"
        const val REASON_CONSENT_UNKNOWN = "consent_unknown"

        const val CODE_BUSY = "INTEGRATION_CONTEXT_BUSY"
        const val CODE_CONFLICT = "CONFLICT"
        const val CODE_ALIAS_NOT_CANONICAL = "ALIAS_NOT_CANONICAL"
        const val CODE_VALIDATION_ERROR = "VALIDATION_ERROR"

        const val MAX_BUSY_RETRIES = 2
        const val DEFAULT_BUSY_RETRY_AFTER_SECONDS = 2.0
        const val MAX_BUSY_DELAY_MS = 10_000L

        val SERVER_ERROR_STATUS_CODES = setOf(400, 403, 404, 409)
    }
}
