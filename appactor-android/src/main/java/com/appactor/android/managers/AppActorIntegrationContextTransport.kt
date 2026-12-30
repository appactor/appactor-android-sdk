package com.appactor.android.managers

import com.appactor.android.managers.AppActorIntegrationContextManager.ActiveSession
import com.appactor.android.managers.AppActorIntegrationContextManager.ClearTargetKey
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.CODE_ALIAS_NOT_CANONICAL
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.CODE_BUSY
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.CODE_CONFLICT
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.CODE_VALIDATION_ERROR
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.DECISION_GRANTED
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.KIND_CLEAR_IDENTIFIER
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.KIND_SET_CONSENT
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.KIND_SET_IDENTIFIER
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.MAX_BUSY_RETRIES
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.REASON_CONSENT_VERSION_CONFLICT
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.REASON_CONSENT_VERSION_MISMATCH
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.REASON_VERSION_CONFLICT
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.SESSION_MODE_ACTIVE
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.SESSION_MODE_NARROWING
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.STATUS_APPLIED
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.STATUS_CONFLICT
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.STATUS_DUPLICATE
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.STATUS_REJECTED
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.dto.AppActorIntegrationContextRequestDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextStateDTO
import com.appactor.android.backend.dto.AppActorIntegrationSessionRequestDTO
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorIntegrationValidation
import com.appactor.android.storage.AppActorIntegrationContextMetadata
import com.appactor.android.storage.AppActorIntegrationIdentifierVersionRecord
import com.appactor.android.storage.AppActorIntegrationNarrowingSessionMetadata
import com.appactor.android.storage.AppActorPendingIntegrationCommand
import com.appactor.android.storage.isAnonymousAppUserId
import kotlinx.coroutines.CancellationException

internal suspend fun AppActorIntegrationContextManager.ensureSessionAndSeededLocked(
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

internal fun AppActorIntegrationContextManager.ensureSessionStillActive(session: ActiveSession) {
    val currentMeta = store.loadMetadata()
    if (currentMeta.sessionId != session.sessionId ||
        currentMeta.sessionAppUserId != session.appUserId ||
        store.loadActiveProof() == null
    ) {
        throw AppActorError.Server("Integration session is no longer active.")
    }
}

internal suspend fun AppActorIntegrationContextManager.flushPendingQueueLocked(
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

internal fun AppActorIntegrationContextManager.isSuppressedByLocalDenial(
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

internal suspend fun AppActorIntegrationContextManager.flushNarrowingQueueLocked() {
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

internal fun AppActorIntegrationContextManager.coalescePendingClears(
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

internal suspend fun AppActorIntegrationContextManager.createSessionWithRetries(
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

internal suspend fun AppActorIntegrationContextManager.seedContextLocked(
    session: ActiveSession,
    isIdentityCurrent: () -> Boolean,
) {
    val state = fetchContextWithRetries(session, isIdentityCurrent)
    ensureActive(isIdentityCurrent)
    applyContextState(session.appUserId, state)
}

internal suspend fun AppActorIntegrationContextManager.fetchContextWithRetries(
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

internal suspend fun AppActorIntegrationContextManager.sendBatch(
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

internal suspend fun AppActorIntegrationContextManager.postBatchWithRetries(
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
