package com.appactor.android.managers

import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.DECISION_DENIED
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.DECISION_GRANTED
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.DECISION_UNKNOWN
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.DEFAULT_BUSY_RETRY_AFTER_SECONDS
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.KIND_CLEAR_IDENTIFIER
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.KIND_SET_CONSENT
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.KIND_SET_IDENTIFIER
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.MAX_BUSY_DELAY_MS
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.REASON_CONSENT_DENIED
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.REASON_CONSENT_UNKNOWN
import com.appactor.android.managers.AppActorIntegrationContextManager.Companion.SERVER_ERROR_STATUS_CODES
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.dto.AppActorIntegrationConsentSnapshotDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextCommandDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextItemResultDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextStateDTO
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorIntegrationConsentPurpose
import com.appactor.android.models.AppActorIntegrationIdentifier
import com.appactor.android.models.AppActorIntegrationIdentifierScope
import com.appactor.android.models.AppActorIntegrationValidation
import com.appactor.android.models.AppActorIso8601
import com.appactor.android.storage.AppActorIntegrationConsentRecord
import com.appactor.android.storage.AppActorIntegrationContextMetadata
import com.appactor.android.storage.AppActorIntegrationIdentifierVersionRecord
import com.appactor.android.storage.AppActorPendingIntegrationCommand
import java.util.Locale
import java.util.UUID
import kotlin.math.min

internal fun AppActorIntegrationContextManager.applyContextState(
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

internal fun AppActorIntegrationContextManager.applySucceededItem(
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

internal fun AppActorIntegrationContextManager.applyConsentRejection(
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

internal fun AppActorIntegrationContextManager.invalidateActiveSessionBestEffort(meta: AppActorIntegrationContextMetadata) {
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

internal fun AppActorIntegrationContextManager.applyConsentSnapshot(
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

internal fun AppActorIntegrationContextManager.clearActiveSessionLocked(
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

internal fun AppActorIntegrationContextManager.clearNarrowingSessionLocked() {
    val meta = store.loadMetadata()
    store.saveNarrowingProof(null)
    store.saveNarrowingQueue(emptyList())
    store.saveMetadata(meta.copy(narrowingSession = null))
}

internal fun AppActorIntegrationContextManager.requireGrantedConsent(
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

internal fun AppActorIntegrationContextManager.hasActiveSessionFor(meta: AppActorIntegrationContextMetadata, appUserId: String): Boolean {
    return meta.sessionId != null &&
        meta.sessionAppUserId == appUserId &&
        meta.sessionEnvironment == environment.wireValue &&
        store.loadActiveProof() != null
}

internal fun AppActorIntegrationContextManager.hasVerifiedAdvertisingConsent(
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

internal fun AppActorIntegrationContextManager.removeSupersededForDenial(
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

internal fun AppActorIntegrationContextManager.enqueueOfflineDenialIfActive(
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

internal fun AppActorIntegrationContextManager.removePendingSetIdentifier(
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

internal fun AppActorIntegrationContextManager.enqueueOfflineClearIfActive(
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

internal fun AppActorIntegrationContextManager.enqueuePendingReplacing(
    command: AppActorPendingIntegrationCommand,
    shouldReplace: (AppActorPendingIntegrationCommand) -> Boolean,
) {
    val updated = store.loadPendingQueue().filterNot(shouldReplace) + command
    store.savePendingQueue(updated)
}

internal fun AppActorIntegrationContextManager.enqueueNarrowingCommand(command: AppActorPendingIntegrationCommand) {
    val updated = store.loadNarrowingQueue().filterNot { existing ->
        existing.appUserId == command.appUserId &&
            existing.kind == command.kind &&
            ((command.kind == KIND_SET_CONSENT && existing.purpose == command.purpose) ||
                (command.kind == KIND_CLEAR_IDENTIFIER && existing.scopeKind == command.scopeKind && existing.key == command.key))
    } + command
    store.saveNarrowingQueue(updated)
}

internal fun AppActorIntegrationContextManager.nextClientSeq(meta: AppActorIntegrationContextMetadata): Long {
    if (meta.nextClientSeq >= AppActorIntegrationValidation.MAX_CLIENT_SEQ) {
        throw AppActorError.InvalidConfiguration("Integration identifier sequence limit reached.")
    }
    return meta.nextClientSeq + 1L
}

internal suspend fun AppActorIntegrationContextManager.delayForBusy(retryAfterSeconds: Double?) {
    val baseSeconds = retryAfterSeconds?.takeIf { it > 0.0 } ?: DEFAULT_BUSY_RETRY_AFTER_SECONDS
    val baseMs = min((baseSeconds * 1_000.0).toLong(), MAX_BUSY_DELAY_MS)
    val jitter = jitterMillis(baseMs / 4L)
    delayMs(min(baseMs + jitter, MAX_BUSY_DELAY_MS))
}

internal fun AppActorIntegrationContextManager.ensureActive(isIdentityCurrent: () -> Boolean) {
    if (wiped) throw AppActorError.NotConfigured
    if (!isIdentityCurrent()) {
        throw AppActorError.Network("State changed while performing the operation. Please retry.")
    }
}

internal fun AppActorIntegrationContextManager.identifierPurposeForKey(key: String?): AppActorIntegrationConsentPurpose? {
    if (key == null) return null
    if (key == AppActorIntegrationValidation.GPS_ADID_KEY) return AppActorIntegrationConsentPurpose.Advertising
    return AppActorIntegrationIdentifier.fromWireValue(key)?.purpose
}

internal fun AppActorPendingIntegrationCommand.toWireDTO(): AppActorIntegrationContextCommandDTO {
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

internal fun AppActorIntegrationContextManager.mapBackendError(throwable: Throwable): AppActorError {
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

internal fun AppActorIntegrationContextManager.newOperationId(): String = "op_${UUID.randomUUID().toString().lowercase(Locale.ROOT)}"

internal fun AppActorIntegrationContextManager.versionKey(scopeKind: String, key: String): String = "$scopeKind:$key"
