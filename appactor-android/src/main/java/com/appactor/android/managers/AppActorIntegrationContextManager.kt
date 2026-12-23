package com.appactor.android.managers

import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.dto.AppActorIntegrationConsentSnapshotDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextCommandDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextItemResultDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextRequestDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextStateDTO
import com.appactor.android.backend.dto.AppActorIntegrationSessionRequestDTO
import com.appactor.android.backend.dto.AppActorLogoutRequestDTO
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorIntegrationConsentDecision
import com.appactor.android.models.AppActorIntegrationConsentPurpose
import com.appactor.android.models.AppActorIntegrationEnvironment
import com.appactor.android.models.AppActorIntegrationIdentifier
import com.appactor.android.models.AppActorIntegrationIdentifierScope
import com.appactor.android.models.AppActorIntegrationValidation
import com.appactor.android.models.AppActorIso8601
import com.appactor.android.storage.AppActorIntegrationConsentRecord
import com.appactor.android.storage.AppActorIntegrationContextMetadata
import com.appactor.android.storage.AppActorIntegrationContextStore
import com.appactor.android.storage.AppActorIntegrationIdentifierVersionRecord
import com.appactor.android.storage.AppActorIntegrationNarrowingSessionMetadata
import com.appactor.android.storage.AppActorPendingIntegrationCommand
import com.appactor.android.storage.isAnonymousAppUserId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.min
import kotlin.random.Random

internal class AppActorIntegrationContextManager(
    private val backendClient: AppActorBackendClient,
    private val store: AppActorIntegrationContextStore,
    private val environment: AppActorIntegrationEnvironment,
    private val deviceIdentifierCollector: AppActorDeviceIdentifierCollector,
    private val delayMs: suspend (Long) -> Unit = { delay(it) },
    private val jitterMillis: (Long) -> Long = { max -> if (max <= 0L) 0L else Random.nextLong(0L, max) },
    private val nowProvider: () -> Date = { Date() },
    initialFreshlyMintedAnonymousAppUserId: String? = null,
) {
    private val mutex = Mutex()

    @Volatile
    private var wiped: Boolean = false

    @Volatile
    private var freshlyMintedAnonymousAppUserId: String? =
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

    private data class ActiveSession(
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

    private data class ClearTargetKey(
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

    private suspend fun ensureSessionAndSeededLocked(
        appUserId: String,
        isIdentityCurrent: () -> Boolean,
    ): ActiveSession {
        ensureActive(isIdentityCurrent)
        // Drain pending logout revocations before a new session rotates and invalidates the old proof.
        flushNarrowingQueueLocked()
        var meta = store.loadMetadata()
        val installId = store.ensureInstallId()
        val existingProof = store.loadActiveProof()
        if (meta.sessionId != null &&
            meta.sessionAppUserId == appUserId &&
            meta.sessionEnvironment == environment.wireValue &&
            existingProof != null
        ) {
            val active = ActiveSession(
                appUserId = appUserId,
                installId = installId,
                sessionId = meta.sessionId!!,
                environment = meta.sessionEnvironment!!,
                installProof = existingProof,
            )
            if (!meta.contextSeeded) {
                seedContextLocked(active, isIdentityCurrent)
            }
            flushPendingQueueLocked(active, isIdentityCurrent)
            ensureSessionStillActive(active)
            return active
        }

        // Invalidate any stale session belonging to a different user or environment.
        if (meta.sessionId != null || existingProof != null) {
            clearActiveSessionLocked(meta, dropPendingForUser = meta.sessionAppUserId)
            meta = store.loadMetadata()
        }

        val sessionData = createSessionWithRetries(appUserId, installId, meta, isIdentityCurrent)
        ensureActive(isIdentityCurrent)
        meta = store.loadMetadata()
        store.saveActiveProof(sessionData.installProof)
        store.saveMetadata(
            meta.copy(
                sessionId = sessionData.sessionId,
                sessionAppUserId = appUserId,
                sessionEnvironment = sessionData.environment,
                contextSeeded = false,
                sessionedUserIds = meta.sessionedUserIds + appUserId,
                consents = emptyMap(),
                identifierVersions = emptyMap(),
            ),
        )
        val active = ActiveSession(
            appUserId = appUserId,
            installId = installId,
            sessionId = sessionData.sessionId,
            environment = sessionData.environment,
            installProof = sessionData.installProof,
        )
        seedContextLocked(active, isIdentityCurrent)
        flushPendingQueueLocked(active, isIdentityCurrent)
        ensureSessionStillActive(active)
        return active
    }

    private fun ensureSessionStillActive(session: ActiveSession) {
        val currentMeta = store.loadMetadata()
        if (currentMeta.sessionId != session.sessionId ||
            currentMeta.sessionAppUserId != session.appUserId ||
            store.loadActiveProof() == null
        ) {
            throw AppActorError.Server("Integration session is no longer active.")
        }
    }

    private suspend fun flushPendingQueueLocked(
        session: ActiveSession,
        isIdentityCurrent: () -> Boolean,
    ) {
        val initialDeniedPurposes = store.loadMetadata().localDeniedPurposesFor(session.appUserId)
        val rawQueue = store.loadPendingQueue()
        val initialQueue = rawQueue.filterNot { cmd ->
            cmd.key == AppActorIntegrationValidation.GPS_ADID_KEY ||
                isSuppressedByLocalDenial(cmd, session.appUserId, initialDeniedPurposes)
        }
        if (initialQueue.size != rawQueue.size) {
            // Never replay persisted gps_adid values or commands blocked by local denials.
            store.savePendingQueue(initialQueue)
        }
        val matching = initialQueue.filter { cmd ->
            cmd.appUserId == session.appUserId &&
                cmd.installId == session.installId &&
                cmd.environment == session.environment &&
                cmd.sessionId == session.sessionId
        }
        if (matching.isEmpty()) return
        val (_, droppedDuplicateIds) = coalescePendingClears(matching)
        if (droppedDuplicateIds.isNotEmpty()) {
            store.savePendingQueue(initialQueue.filterNot { it.operationId in droppedDuplicateIds })
        }
        val attemptedIds = mutableSetOf<String>()
        while (true) {
            ensureActive(isIdentityCurrent)
            val meta = store.loadMetadata()
            val proof = store.loadActiveProof()
            if (meta.sessionId != session.sessionId || meta.sessionAppUserId != session.appUserId || proof == null) {
                return
            }
            val deniedPurposes = meta.localDeniedPurposesFor(session.appUserId)
            val currentQueue = store.loadPendingQueue()
            val sanitizedQueue = currentQueue.filterNot { cmd ->
                cmd.key == AppActorIntegrationValidation.GPS_ADID_KEY ||
                    isSuppressedByLocalDenial(cmd, session.appUserId, deniedPurposes)
            }
            if (sanitizedQueue.size != currentQueue.size) {
                store.savePendingQueue(sanitizedQueue)
            }
            val nextChunk = sanitizedQueue
                .filter { cmd ->
                    cmd.operationId !in attemptedIds &&
                        cmd.appUserId == session.appUserId &&
                        cmd.installId == session.installId &&
                        cmd.environment == session.environment &&
                        cmd.sessionId == session.sessionId
                }
                .let { coalescePendingClears(it).first }
                .take(AppActorIntegrationValidation.MAX_COMMANDS_PER_BATCH)
            if (nextChunk.isEmpty()) return
            attemptedIds += nextChunk.map { it.operationId }
            sendBatch(
                appUserId = session.appUserId,
                installId = session.installId,
                installProof = proof,
                commands = nextChunk,
                narrowing = false,
                isIdentityCurrent = isIdentityCurrent,
                throwOnItemError = false,
            )
        }
    }

    private fun isSuppressedByLocalDenial(
        cmd: AppActorPendingIntegrationCommand,
        appUserId: String,
        deniedPurposes: Set<String>,
    ): Boolean {
        if (deniedPurposes.isEmpty() || cmd.appUserId != appUserId) return false
        return (cmd.kind == KIND_SET_IDENTIFIER &&
            identifierPurposeForKey(cmd.key)?.wireValue?.let { it in deniedPurposes } == true) ||
            (cmd.kind == KIND_SET_CONSENT &&
                cmd.decision == DECISION_GRANTED &&
                cmd.purpose != null &&
                cmd.purpose in deniedPurposes)
    }

    private suspend fun flushNarrowingQueueLocked() {
        if (wiped) return
        val meta = store.loadMetadata()
        val narrowing = meta.narrowingSession ?: return
        val proof = try {
            store.loadNarrowingProof()
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            AppActorLogger.warn("Narrowing proof unreadable; preserving narrowing queue.")
            return
        } ?: return
        val queue = try {
            store.loadNarrowingQueue()
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            AppActorLogger.warn("Narrowing queue unreadable; preserving narrowing proof and queue.")
            return
        }
        if (queue.isEmpty()) {
            // Clear only after a successful read confirms the queue is empty.
            clearNarrowingSessionLocked()
            return
        }
        val matching = queue.filter { cmd ->
            cmd.appUserId == narrowing.appUserId &&
                cmd.installId == narrowing.installId &&
                cmd.sessionId == narrowing.sessionId
        }
        if (matching.isEmpty()) return
        val (coalesced, droppedDuplicateIds) = coalescePendingClears(matching)
        if (droppedDuplicateIds.isNotEmpty()) {
            store.saveNarrowingQueue(queue.filterNot { it.operationId in droppedDuplicateIds })
        }
        for (chunk in coalesced.chunked(AppActorIntegrationValidation.MAX_COMMANDS_PER_BATCH)) {
            if (wiped) return
            try {
                sendBatch(
                    appUserId = narrowing.appUserId,
                    installId = narrowing.installId,
                    installProof = proof,
                    commands = chunk,
                    narrowing = true,
                    isIdentityCurrent = { !wiped },
                    throwOnItemError = false,
                )
            } catch (error: AppActorError) {
                val http = error.cause as? AppActorBackendException.Http
                if (http != null && http.signatureVerified && http.statusCode == 400 && http.error?.code == CODE_VALIDATION_ERROR) {
                    val droppedIds = chunk.mapTo(mutableSetOf()) { it.operationId }
                    val remaining = store.loadNarrowingQueue().filterNot { it.operationId in droppedIds }
                    store.saveNarrowingQueue(remaining)
                    if (remaining.isEmpty()) {
                        clearNarrowingSessionLocked()
                        return
                    }
                    continue
                }
                if (http != null && http.signatureVerified && (http.statusCode == 403 || http.statusCode == 404)) {
                    // postBatchWithRetries already cleared the revoked or erased narrowing session.
                    return
                }
                throw error
            }
        }
    }

    private fun coalescePendingClears(
        commands: List<AppActorPendingIntegrationCommand>,
    ): Pair<List<AppActorPendingIntegrationCommand>, Set<String>> {
        val winningClearIndex = mutableMapOf<ClearTargetKey, Int>()
        commands.forEachIndexed { index, cmd ->
            if (cmd.kind == KIND_CLEAR_IDENTIFIER) {
                val target = ClearTargetKey(cmd.appUserId, cmd.installId, cmd.scopeKind, cmd.key)
                val previousIndex = winningClearIndex[target]
                if (previousIndex == null ||
                    (cmd.clientSeq ?: Long.MIN_VALUE) >= (commands[previousIndex].clientSeq ?: Long.MIN_VALUE)
                ) {
                    winningClearIndex[target] = index
                }
            }
        }
        val kept = mutableListOf<AppActorPendingIntegrationCommand>()
        val droppedIds = mutableSetOf<String>()
        commands.forEachIndexed { index, cmd ->
            if (cmd.kind == KIND_CLEAR_IDENTIFIER) {
                val target = ClearTargetKey(cmd.appUserId, cmd.installId, cmd.scopeKind, cmd.key)
                if (winningClearIndex[target] == index) {
                    kept += cmd
                } else {
                    droppedIds += cmd.operationId
                }
            } else {
                kept += cmd
            }
        }
        return kept to droppedIds
    }

    private suspend fun createSessionWithRetries(
        appUserId: String,
        installId: String,
        initialMetadata: AppActorIntegrationContextMetadata,
        isIdentityCurrent: () -> Boolean,
    ): com.appactor.android.backend.dto.AppActorIntegrationSessionDataDTO {
        var conflictRetried = false
        var anonymousBootstrapRetried = false
        var busyAttempts = 0

        while (true) {
            ensureActive(isIdentityCurrent)
            try {
                val response = backendClient.createIntegrationSession(
                    appUserId = appUserId,
                    request = AppActorIntegrationSessionRequestDTO(
                        installId = installId,
                        environment = environment.wireValue,
                    ),
                )
                val data = response.body?.data
                    ?: throw AppActorError.Decoding("Empty integration session response.")
                clearFreshlyMintedAnonymousUser(appUserId)
                return data
            } catch (http: AppActorBackendException.Http) {
                when {
                    http.statusCode == 503 && http.error?.code == CODE_BUSY && busyAttempts < MAX_BUSY_RETRIES -> {
                        busyAttempts += 1
                        delayForBusy(http.retryAfterSeconds)
                    }
                    http.signatureVerified && http.statusCode == 409 && http.error?.code == CODE_ALIAS_NOT_CANONICAL -> {
                        clearFreshlyMintedAnonymousUser(appUserId)
                        throw AppActorError.Server(
                            description = "Canonical appUserId is required before using integration context; complete login first.",
                            statusCode = 409,
                            throwable = http,
                        )
                    }
                    http.signatureVerified && http.statusCode == 409 && http.error?.code == CODE_CONFLICT && !conflictRetried -> {
                        conflictRetried = true
                    }
                    http.signatureVerified &&
                        http.statusCode == 404 &&
                        isAnonymousAppUserId(appUserId) &&
                        freshlyMintedAnonymousAppUserId == appUserId &&
                        appUserId !in initialMetadata.sessionedUserIds &&
                        !anonymousBootstrapRetried -> {
                        anonymousBootstrapRetried = true
                        clearFreshlyMintedAnonymousUser(appUserId)
                        ensureActive(isIdentityCurrent)
                        // Single ETag-less GET ensures first-time anonymous user exists without empty attribute PATCH.
                        backendClient.getCustomer(appUserId = appUserId, eTag = null)
                        ensureActive(isIdentityCurrent)
                    }
                    else -> {
                        if (http.signatureVerified && http.statusCode != 503) {
                            clearFreshlyMintedAnonymousUser(appUserId)
                        }
                        throw mapBackendError(http)
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: AppActorError) {
                throw error
            } catch (throwable: Throwable) {
                throw mapBackendError(throwable)
            }
        }
    }

    private suspend fun seedContextLocked(
        session: ActiveSession,
        isIdentityCurrent: () -> Boolean,
    ) {
        val state = fetchContextWithRetries(session, isIdentityCurrent)
        ensureActive(isIdentityCurrent)
        applyContextState(session.appUserId, state)
    }

    private suspend fun fetchContextWithRetries(
        session: ActiveSession,
        isIdentityCurrent: () -> Boolean,
    ): AppActorIntegrationContextStateDTO {
        var busyAttempts = 0
        while (true) {
            ensureActive(isIdentityCurrent)
            try {
                val response = backendClient.getIntegrationContext(
                    appUserId = session.appUserId,
                    installId = session.installId,
                    installProof = session.installProof,
                )
                return response.body?.data
                    ?: throw AppActorError.Decoding("Empty integration context response.")
            } catch (http: AppActorBackendException.Http) {
                if (http.statusCode == 503 && http.error?.code == CODE_BUSY && busyAttempts < MAX_BUSY_RETRIES) {
                    busyAttempts += 1
                    delayForBusy(http.retryAfterSeconds)
                    continue
                }
                if (http.signatureVerified && http.statusCode == 403) {
                    clearActiveSessionLocked(store.loadMetadata(), dropPendingForUser = session.appUserId)
                }
                throw mapBackendError(http)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: AppActorError) {
                throw error
            } catch (throwable: Throwable) {
                throw mapBackendError(throwable)
            }
        }
    }

    private suspend fun sendBatch(
        appUserId: String,
        installId: String,
        installProof: String,
        commands: List<AppActorPendingIntegrationCommand>,
        narrowing: Boolean,
        isIdentityCurrent: () -> Boolean,
        throwOnItemError: Boolean = true,
    ) {
        if (commands.isEmpty()) return
        val request = AppActorIntegrationContextRequestDTO(
            schemaVersion = 1,
            installId = installId,
            commands = commands.map { it.toWireDTO() },
        )
        val responseBody = postBatchWithRetries(
            appUserId = appUserId,
            installProof = installProof,
            request = request,
            narrowing = narrowing,
            isIdentityCurrent = isIdentityCurrent,
        )

        ensureActive(isIdentityCurrent)
        val commandsByOperationId = commands.associateBy { it.operationId }
        val completedIds = mutableSetOf<String>()
        val invalidatedPurposes = mutableSetOf<String>()
        var needsConsentRefresh = false
        var firstError: AppActorError? = null
        var meta = store.loadMetadata()
        var metadataChanged = false

        if (!narrowing && responseBody.sessionMode == SESSION_MODE_NARROWING) {
            val activeSessionId = meta.sessionId
            if (activeSessionId != null && meta.sessionAppUserId == appUserId) {
                store.saveActiveProof(null)
                store.saveNarrowingProof(installProof)
                val currentPending = store.loadPendingQueue()
                val remaining = currentPending.filterNot { it.appUserId == appUserId }
                val moved = currentPending
                    .filter { it.appUserId == appUserId && it.isNarrowingEligible }
                    .map { it.copy(sessionId = it.sessionId ?: activeSessionId) }
                store.savePendingQueue(remaining)
                store.saveNarrowingQueue((store.loadNarrowingQueue() + moved).distinctBy { it.operationId })
                meta = meta.copy(
                    sessionId = null,
                    sessionAppUserId = null,
                    sessionEnvironment = null,
                    contextSeeded = false,
                    narrowingSession = AppActorIntegrationNarrowingSessionMetadata(
                        appUserId = appUserId,
                        installId = installId,
                        sessionId = activeSessionId,
                    ),
                )
                metadataChanged = true
            }
        }

        // Narrowing flushes for an old user must never mutate shared metadata for another/no active user.
        val shouldMutateMetadata = !narrowing || meta.sessionAppUserId == appUserId

        for (item in responseBody.results) {
            when (item.status) {
                STATUS_APPLIED, STATUS_DUPLICATE -> {
                    completedIds += item.operationId
                    if (shouldMutateMetadata) {
                        val attempted = commandsByOperationId[item.operationId]
                        val allowClearLocalDenial = !narrowing &&
                            attempted?.kind == KIND_SET_CONSENT &&
                            attempted.decision == DECISION_GRANTED
                        meta = applySucceededItem(meta, appUserId, item, allowClearLocalDenial)
                        metadataChanged = true
                    }
                }
                STATUS_CONFLICT -> {
                    completedIds += item.operationId
                    when (item.reason) {
                        REASON_CONSENT_VERSION_CONFLICT -> {
                            if (shouldMutateMetadata) {
                                item.currentConsent?.let { snapshot ->
                                    val purpose = item.purpose
                                    if (purpose != null) {
                                        // Never clear localDeniedPurposesByUser on a conflict snapshot;
                                        // only an explicit confirmed setConsent(Granted) clears it.
                                        meta = applyConsentSnapshot(
                                            meta = meta,
                                            appUserId = appUserId,
                                            purpose = purpose,
                                            snapshot = snapshot,
                                            allowClearLocalDenial = false,
                                        )
                                        metadataChanged = true
                                    }
                                }
                            }
                            if (firstError == null) {
                                firstError = AppActorError.Server(
                                    description = "Integration consent conflict for '${item.purpose}'; server state adopted.",
                                )
                            }
                        }
                        REASON_CONSENT_VERSION_MISMATCH -> {
                            needsConsentRefresh = true
                            if (firstError == null) {
                                firstError = AppActorError.Server(
                                    description = "Integration consent version mismatch for '${item.key}'; context refreshed.",
                                )
                            }
                        }
                        REASON_VERSION_CONFLICT -> {
                            if (shouldMutateMetadata) {
                                val currentVersion = item.currentServerVersion ?: item.version
                                val key = item.key
                                if (currentVersion != null && currentVersion > 0 && key != null) {
                                    val vKey = versionKey(item.scopeKind, key)
                                    val existing = meta.identifierVersions[vKey]
                                    meta = meta.copy(
                                        identifierVersions = meta.identifierVersions + (
                                            vKey to AppActorIntegrationIdentifierVersionRecord(
                                                scopeKind = item.scopeKind,
                                                scopeId = item.scopeId,
                                                key = key,
                                                serverVersion = currentVersion,
                                                clientSeq = existing?.clientSeq ?: (item.clientSeq ?: 0L),
                                                state = existing?.state ?: "active",
                                            )
                                        ),
                                    )
                                    metadataChanged = true
                                }
                            }
                            if (firstError == null) {
                                firstError = AppActorError.Server(
                                    description = "Integration identifier version conflict for '${item.key}'.",
                                )
                            }
                        }
                        else -> {
                            if (shouldMutateMetadata) {
                                meta = applyConsentRejection(meta, appUserId, item, invalidatedPurposes)
                                metadataChanged = true
                            }
                            if (firstError == null) {
                                firstError = AppActorError.Server(
                                    description = "Integration context conflict (${item.reason ?: "unknown"}) for '${item.key ?: item.purpose}'.",
                                )
                            }
                        }
                    }
                }
                STATUS_REJECTED -> {
                    completedIds += item.operationId
                    if (shouldMutateMetadata) {
                        meta = applyConsentRejection(meta, appUserId, item, invalidatedPurposes)
                        metadataChanged = true
                    }
                    if (firstError == null) {
                        firstError = AppActorError.Server(
                            description = "Integration command rejected (${item.reason ?: "unknown"}) for '${item.key ?: item.purpose}'.",
                        )
                    }
                }
            }
        }

        if (metadataChanged) {
            store.saveMetadata(meta)
        }
        if (narrowing) {
            val remaining = store.loadNarrowingQueue().filterNot { it.operationId in completedIds }
            store.saveNarrowingQueue(remaining)
            if (remaining.isEmpty()) {
                clearNarrowingSessionLocked()
            }
        } else {
            val remaining = store.loadPendingQueue().filterNot { cmd ->
                cmd.operationId in completedIds ||
                    (invalidatedPurposes.isNotEmpty() &&
                        cmd.kind == KIND_SET_IDENTIFIER &&
                        cmd.appUserId == appUserId &&
                        identifierPurposeForKey(cmd.key)?.wireValue in invalidatedPurposes)
            }
            store.savePendingQueue(remaining)
        }

        if (needsConsentRefresh && !narrowing && responseBody.sessionMode == SESSION_MODE_ACTIVE) {
            val currentMeta = store.loadMetadata()
            val sessionId = currentMeta.sessionId
            val currentProof = store.loadActiveProof()
            if (sessionId != null && currentMeta.sessionAppUserId == appUserId && currentProof != null) {
                runCatching {
                    val active = ActiveSession(
                        appUserId = appUserId,
                        installId = installId,
                        sessionId = sessionId,
                        environment = currentMeta.sessionEnvironment ?: environment.wireValue,
                        installProof = currentProof,
                    )
                    seedContextLocked(active, isIdentityCurrent)
                }.onFailure { throwable ->
                    throwIfCancellation(throwable)
                    AppActorLogger.warn("Failed to refresh integration context after consent version mismatch.")
                }
            }
        }

        if (throwOnItemError) {
            firstError?.let { throw it }
        }
    }

    private suspend fun postBatchWithRetries(
        appUserId: String,
        installProof: String,
        request: AppActorIntegrationContextRequestDTO,
        narrowing: Boolean,
        isIdentityCurrent: () -> Boolean,
    ): com.appactor.android.backend.dto.AppActorIntegrationContextResponseDTO {
        var busyAttempts = 0
        while (true) {
            ensureActive(isIdentityCurrent)
            try {
                val response = backendClient.postIntegrationContext(
                    appUserId = appUserId,
                    installProof = installProof,
                    request = request,
                )
                return response.body?.data
                    ?: throw AppActorError.Decoding("Empty integration context mutation response.")
            } catch (http: AppActorBackendException.Http) {
                if (http.statusCode == 503 && http.error?.code == CODE_BUSY && busyAttempts < MAX_BUSY_RETRIES) {
                    busyAttempts += 1
                    delayForBusy(http.retryAfterSeconds)
                    continue
                }
                if (http.signatureVerified && (http.statusCode == 403 || (narrowing && http.statusCode == 404))) {
                    if (narrowing) {
                        clearNarrowingSessionLocked()
                    } else {
                        clearActiveSessionLocked(store.loadMetadata(), dropPendingForUser = appUserId)
                    }
                }
                throw mapBackendError(http)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: AppActorError) {
                throw error
            } catch (throwable: Throwable) {
                throw mapBackendError(throwable)
            }
        }
    }

    private fun applyContextState(
        appUserId: String,
        state: AppActorIntegrationContextStateDTO,
    ) {
        val current = store.loadMetadata()
        val nextConsents = state.consents.mapValues { (_, dto) ->
            AppActorIntegrationConsentRecord(
                decision = dto.decision,
                policyVersion = dto.policyVersion,
                version = dto.version,
            )
        }
        val serverDenied = nextConsents.entries
            .filter { (_, record) -> record.decision == DECISION_DENIED }
            .mapTo(mutableSetOf()) { (purpose, _) -> purpose }
        // Only add server-denied purposes for this user; stale GET responses must never erase local denials.
        val nextVersions = state.identifiers.associate { item ->
            versionKey(item.scopeKind, item.key) to AppActorIntegrationIdentifierVersionRecord(
                scopeKind = item.scopeKind,
                scopeId = item.scopeId,
                key = item.key,
                serverVersion = item.serverVersion,
                clientSeq = item.clientSeq,
                state = item.state,
            )
        }
        store.saveMetadata(
            current.copy(
                contextSeeded = true,
                consents = nextConsents,
                identifierVersions = nextVersions,
            ).withAddedLocalDeniedPurposes(appUserId, serverDenied),
        )
    }

    private fun applySucceededItem(
        meta: AppActorIntegrationContextMetadata,
        appUserId: String,
        item: AppActorIntegrationContextItemResultDTO,
        allowClearLocalDenial: Boolean = false,
    ): AppActorIntegrationContextMetadata {
        return when (item.kind) {
            KIND_SET_CONSENT -> {
                val purpose = item.purpose ?: return meta
                val snapshot = item.currentConsent ?: return meta
                applyConsentSnapshot(meta, appUserId, purpose, snapshot, allowClearLocalDenial = allowClearLocalDenial)
            }
            KIND_SET_IDENTIFIER, KIND_CLEAR_IDENTIFIER -> {
                val key = item.key ?: return meta
                val version = item.version ?: return meta
                val seq = item.clientSeq ?: 0L
                val vKey = versionKey(item.scopeKind, key)
                val state = if (item.kind == KIND_SET_IDENTIFIER) "active" else "deleted"
                meta.copy(
                    identifierVersions = meta.identifierVersions + (
                        vKey to AppActorIntegrationIdentifierVersionRecord(
                            scopeKind = item.scopeKind,
                            scopeId = item.scopeId,
                            key = key,
                            serverVersion = version,
                            clientSeq = seq,
                            state = state,
                        )
                    ),
                )
            }
            else -> meta
        }
    }

    private fun applyConsentRejection(
        meta: AppActorIntegrationContextMetadata,
        appUserId: String,
        item: AppActorIntegrationContextItemResultDTO,
        invalidatedPurposes: MutableSet<String>,
    ): AppActorIntegrationContextMetadata {
        val purpose = item.purpose ?: identifierPurposeForKey(item.key)?.wireValue ?: return meta
        return when (item.reason) {
            REASON_CONSENT_DENIED -> {
                invalidatedPurposes += purpose
                val snapshot = item.currentConsent
                if (snapshot != null) {
                    applyConsentSnapshot(meta, appUserId, purpose, snapshot)
                        .withAddedLocalDeniedPurposes(appUserId, setOf(purpose))
                } else {
                    val existing = meta.consents[purpose]
                    meta.copy(
                        consents = meta.consents + (
                            purpose to AppActorIntegrationConsentRecord(
                                decision = DECISION_DENIED,
                                policyVersion = existing?.policyVersion,
                                version = item.currentConsentVersion ?: existing?.version ?: 0,
                            )
                        ),
                    ).withAddedLocalDeniedPurposes(appUserId, setOf(purpose))
                }
            }
            REASON_CONSENT_UNKNOWN -> {
                invalidatedPurposes += purpose
                val snapshot = item.currentConsent
                if (snapshot != null && snapshot.decision != DECISION_GRANTED) {
                    applyConsentSnapshot(meta, appUserId, purpose, snapshot)
                } else {
                    meta.copy(consents = meta.consents - purpose)
                }
            }
            else -> meta
        }
    }

    private fun invalidateActiveSessionBestEffort(meta: AppActorIntegrationContextMetadata) {
        runCatching { store.saveActiveProof(null) }
        if (meta.sessionId != null ||
            meta.consents.isNotEmpty() ||
            meta.identifierVersions.isNotEmpty()
        ) {
            runCatching {
                store.saveMetadata(
                    meta.copy(
                        sessionId = null,
                        sessionAppUserId = null,
                        sessionEnvironment = null,
                        contextSeeded = false,
                        consents = emptyMap(),
                        identifierVersions = emptyMap(),
                    ),
                )
            }
        }
    }

    private fun applyConsentSnapshot(
        meta: AppActorIntegrationContextMetadata,
        appUserId: String,
        purpose: String,
        snapshot: AppActorIntegrationConsentSnapshotDTO,
        allowClearLocalDenial: Boolean = false,
    ): AppActorIntegrationContextMetadata {
        val updated = meta.copy(
            consents = meta.consents + (
                purpose to AppActorIntegrationConsentRecord(
                    decision = snapshot.decision,
                    policyVersion = snapshot.policyVersion,
                    version = snapshot.version,
                )
            ),
        )
        return when (snapshot.decision) {
            DECISION_GRANTED -> if (allowClearLocalDenial) {
                updated.withRemovedLocalDeniedPurpose(appUserId, purpose)
            } else {
                updated
            }
            DECISION_DENIED -> updated.withAddedLocalDeniedPurposes(appUserId, setOf(purpose))
            else -> updated
        }
    }

    private fun clearActiveSessionLocked(
        meta: AppActorIntegrationContextMetadata,
        dropPendingForUser: String?,
    ) {
        store.saveActiveProof(null)
        if (dropPendingForUser != null) {
            store.savePendingQueue(store.loadPendingQueue().filterNot { it.appUserId == dropPendingForUser })
        }
        store.saveMetadata(
            meta.copy(
                sessionId = null,
                sessionAppUserId = null,
                sessionEnvironment = null,
                contextSeeded = false,
                consents = emptyMap(),
                identifierVersions = emptyMap(),
            ),
        )
    }

    private fun clearNarrowingSessionLocked() {
        val meta = store.loadMetadata()
        store.saveNarrowingProof(null)
        store.saveNarrowingQueue(emptyList())
        store.saveMetadata(meta.copy(narrowingSession = null))
    }

    private fun requireGrantedConsent(
        meta: AppActorIntegrationContextMetadata,
        appUserId: String,
        purpose: AppActorIntegrationConsentPurpose,
        identifierKey: String,
    ): AppActorIntegrationConsentRecord {
        if (purpose.wireValue in meta.localDeniedPurposesFor(appUserId)) {
            throw AppActorError.InvalidConfiguration(
                "Integration consent for '${purpose.wireValue}' is denied; cannot set '$identifierKey'.",
            )
        }
        val consent = meta.consents[purpose.wireValue]
        if (consent == null || consent.decision != DECISION_GRANTED) {
            val state = consent?.decision ?: DECISION_UNKNOWN
            throw AppActorError.InvalidConfiguration(
                "Integration consent for '${purpose.wireValue}' is '$state'; explicitly grant consent before setting '$identifierKey'.",
            )
        }
        return consent
    }

    private fun hasActiveSessionFor(meta: AppActorIntegrationContextMetadata, appUserId: String): Boolean {
        return meta.sessionId != null &&
            meta.sessionAppUserId == appUserId &&
            meta.sessionEnvironment == environment.wireValue &&
            store.loadActiveProof() != null
    }

    private fun hasVerifiedAdvertisingConsent(
        meta: AppActorIntegrationContextMetadata,
        appUserId: String,
    ): Boolean {
        val advertising = AppActorIntegrationConsentPurpose.Advertising.wireValue
        if (advertising in meta.localDeniedPurposesFor(appUserId)) return false
        if (meta.sessionId == null ||
            meta.sessionAppUserId != appUserId ||
            meta.sessionEnvironment != environment.wireValue ||
            !meta.contextSeeded ||
            store.loadActiveProof() == null
        ) {
            return false
        }
        return meta.consents[advertising]?.decision == DECISION_GRANTED
    }

    private fun removeSupersededForDenial(
        appUserId: String,
        purpose: AppActorIntegrationConsentPurpose,
    ) {
        val filteredQueue = store.loadPendingQueue().filterNot { cmd ->
            cmd.appUserId == appUserId &&
                ((cmd.kind == KIND_SET_IDENTIFIER && identifierPurposeForKey(cmd.key) == purpose) ||
                    (cmd.kind == KIND_SET_CONSENT &&
                        cmd.purpose == purpose.wireValue &&
                        cmd.decision == DECISION_GRANTED))
        }
        store.savePendingQueue(filteredQueue)
    }

    private fun enqueueOfflineDenialIfActive(
        appUserId: String,
        purpose: AppActorIntegrationConsentPurpose,
    ) {
        val currentMeta = store.loadMetadata()
        val sessionId = currentMeta.sessionId
        val installId = store.cachedInstallId
        if (sessionId == null ||
            currentMeta.sessionAppUserId != appUserId ||
            currentMeta.sessionEnvironment != environment.wireValue ||
            installId == null ||
            store.loadActiveProof() == null
        ) {
            return
        }
        val cmd = AppActorPendingIntegrationCommand(
            operationId = newOperationId(),
            kind = KIND_SET_CONSENT,
            appUserId = appUserId,
            installId = installId,
            environment = environment.wireValue,
            sessionId = sessionId,
            purpose = purpose.wireValue,
            decision = DECISION_DENIED,
            policyVersion = AppActorIntegrationValidation.POLICY_VERSION,
            expectedVersion = currentMeta.consents[purpose.wireValue]?.version ?: 0,
        )
        val updated = store.loadPendingQueue().filterNot { existing ->
            existing.appUserId == appUserId &&
                ((existing.kind == KIND_SET_IDENTIFIER && identifierPurposeForKey(existing.key) == purpose) ||
                    (existing.kind == KIND_SET_CONSENT && existing.purpose == purpose.wireValue))
        } + cmd
        store.savePendingQueue(updated)
    }

    private fun removePendingSetIdentifier(
        appUserId: String,
        installId: String?,
        scopeKind: AppActorIntegrationIdentifierScope,
        key: String,
    ) {
        val filtered = store.loadPendingQueue().filterNot { existing ->
            existing.kind == KIND_SET_IDENTIFIER &&
                existing.appUserId == appUserId &&
                (installId == null || existing.installId == installId) &&
                existing.scopeKind == scopeKind.wireValue &&
                existing.key == key
        }
        store.savePendingQueue(filtered)
    }

    private fun enqueueOfflineClearIfActive(
        appUserId: String,
        identifier: AppActorIntegrationIdentifier,
    ) {
        var currentMeta = store.loadMetadata()
        val sessionId = currentMeta.sessionId
        val installId = store.cachedInstallId
        if (sessionId == null ||
            currentMeta.sessionAppUserId != appUserId ||
            currentMeta.sessionEnvironment != environment.wireValue ||
            installId == null ||
            store.loadActiveProof() == null
        ) {
            return
        }
        val seq = nextClientSeq(currentMeta)
        currentMeta = currentMeta.copy(nextClientSeq = seq)
        store.saveMetadata(currentMeta)
        val scopeKind = identifier.scopeKind
        val cmd = AppActorPendingIntegrationCommand(
            operationId = newOperationId(),
            kind = KIND_CLEAR_IDENTIFIER,
            appUserId = appUserId,
            installId = installId,
            environment = environment.wireValue,
            sessionId = sessionId,
            scopeKind = scopeKind.wireValue,
            scopeId = if (scopeKind == AppActorIntegrationIdentifierScope.Install) installId else null,
            key = identifier.wireValue,
            clientSeq = seq,
            observedAt = AppActorIso8601.format(nowProvider()),
        )
        enqueuePendingReplacing(cmd) { existing ->
            existing.appUserId == appUserId &&
                existing.installId == installId &&
                existing.scopeKind == cmd.scopeKind &&
                existing.key == cmd.key
        }
    }

    private fun enqueuePendingReplacing(
        command: AppActorPendingIntegrationCommand,
        shouldReplace: (AppActorPendingIntegrationCommand) -> Boolean,
    ) {
        val updated = store.loadPendingQueue().filterNot(shouldReplace) + command
        store.savePendingQueue(updated)
    }

    private fun enqueueNarrowingCommand(command: AppActorPendingIntegrationCommand) {
        val updated = store.loadNarrowingQueue().filterNot { existing ->
            existing.appUserId == command.appUserId &&
                existing.kind == command.kind &&
                ((command.kind == KIND_SET_CONSENT && existing.purpose == command.purpose) ||
                    (command.kind == KIND_CLEAR_IDENTIFIER && existing.scopeKind == command.scopeKind && existing.key == command.key))
        } + command
        store.saveNarrowingQueue(updated)
    }

    private fun nextClientSeq(meta: AppActorIntegrationContextMetadata): Long {
        if (meta.nextClientSeq >= AppActorIntegrationValidation.MAX_CLIENT_SEQ) {
            throw AppActorError.InvalidConfiguration("Integration identifier sequence limit reached.")
        }
        return meta.nextClientSeq + 1L
    }

    private suspend fun delayForBusy(retryAfterSeconds: Double?) {
        val baseSeconds = retryAfterSeconds?.takeIf { it > 0.0 } ?: DEFAULT_BUSY_RETRY_AFTER_SECONDS
        val baseMs = min((baseSeconds * 1_000.0).toLong(), MAX_BUSY_DELAY_MS)
        val jitter = jitterMillis(baseMs / 4L)
        delayMs(min(baseMs + jitter, MAX_BUSY_DELAY_MS))
    }

    private fun ensureActive(isIdentityCurrent: () -> Boolean) {
        if (wiped) throw AppActorError.NotConfigured
        if (!isIdentityCurrent()) {
            throw AppActorError.Network("State changed while performing the operation. Please retry.")
        }
    }

    private fun identifierPurposeForKey(key: String?): AppActorIntegrationConsentPurpose? {
        if (key == null) return null
        if (key == AppActorIntegrationValidation.GPS_ADID_KEY) return AppActorIntegrationConsentPurpose.Advertising
        return AppActorIntegrationIdentifier.fromWireValue(key)?.purpose
    }

    private fun AppActorPendingIntegrationCommand.toWireDTO(): AppActorIntegrationContextCommandDTO {
        return AppActorIntegrationContextCommandDTO(
            operationId = operationId,
            kind = kind,
            scopeKind = scopeKind,
            scopeId = scopeId,
            key = key,
            value = value,
            clientSeq = clientSeq,
            expectedServerVersion = expectedServerVersion,
            expectedConsentVersion = expectedConsentVersion,
            observedAt = observedAt,
            purpose = purpose,
            decision = decision,
            policyVersion = policyVersion,
            expectedVersion = expectedVersion,
        )
    }

    private fun mapBackendError(throwable: Throwable): AppActorError {
        return when (throwable) {
            is AppActorError -> throwable
            is AppActorBackendException.Network -> AppActorError.Network(throwable.description, throwable.throwable)
            is AppActorBackendException.Decoding -> AppActorError.Decoding(throwable.description, throwable.throwable)
            is AppActorBackendException.CustomerNotFound -> AppActorError.CustomerNotFound(
                appUserId = throwable.appUserId,
                description = throwable.message ?: "Customer not found.",
                requestId = throwable.requestId,
            )
            is AppActorBackendException.Http -> {
                if (throwable.statusCode >= 500 ||
                    throwable.statusCode == 429 ||
                    (throwable.signatureVerified && throwable.statusCode in SERVER_ERROR_STATUS_CODES)
                ) {
                    AppActorError.Server(
                        description = throwable.message ?: "Integration context request failed.",
                        statusCode = throwable.statusCode,
                        scope = throwable.error?.scope,
                        retryAfterSeconds = throwable.retryAfterSeconds,
                        throwable = throwable,
                    )
                } else {
                    AppActorError.Unknown(throwable.message ?: "Integration context request failed.", throwable)
                }
            }
            else -> AppActorError.Unknown(throwable.message ?: "Integration context request failed.", throwable)
        }
    }

    private fun newOperationId(): String = "op_${UUID.randomUUID().toString().lowercase(Locale.ROOT)}"

    private fun versionKey(scopeKind: String, key: String): String = "$scopeKind:$key"

    private companion object {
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
