package com.appactor.android.managers

import java.io.File
import com.appactor.android.storage.AppActorProjectStorage
import com.appactor.android.storage.appActorPreferences
import android.content.Context
import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.client.AppActorExperimentStickyAction
import com.appactor.android.backend.client.AppActorExperimentStickyHeader
import com.appactor.android.backend.client.toAppActorError
import com.appactor.android.backend.dto.AppActorExperimentAssignmentResponseDTO
import com.appactor.android.backend.dto.AppActorExperimentExposureRequestDTO
import com.appactor.android.backend.dto.AppActorExperimentTargetDTO
import com.appactor.android.backend.dto.AppActorExperimentSummaryDTO
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.cache.AppActorExperimentCacheStore
import com.appactor.android.internal.AppActorClock
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.internal.runtime.appActorBackgroundScope
import com.appactor.android.internal.runtime.launchSharedRequest
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.models.AppActorConfigValue
import com.appactor.android.models.AppActorConfigValueType
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorExperimentAssignment
import com.appactor.android.models.AppActorExperimentTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class AppActorExperimentManager(
    private val backendClient: AppActorBackendClient,
    private val cacheStore: AppActorExperimentCacheStore,
    private val appVersionProvider: () -> String?,
    private val countryProvider: () -> String?,
    private val dateProviderMillis: () -> Long = { AppActorClock.currentTimeMillis() },
    private val backgroundScope: CoroutineScope = appActorBackgroundScope(),
    context: Context? = null,
    directory: File? = null,
    private val activeEntitlements: (String) -> Set<String> = { emptySet() },
) {

    private val stateLock = ReentrantLock()
    private val cachedAssignments = linkedMapOf<String, CachedAssignment>()
    private val cachedStickyTokens = linkedMapOf<String, String>()
    // Keyed by user too: a user adopted by restore or sync must not join the previous user's fetch.
    private val inFlight = linkedMapOf<Pair<String, String>, CompletableDeferred<AppActorExperimentAssignment?>>()
    private val batchInFlight = linkedMapOf<String, CompletableDeferred<Map<String, AppActorExperimentAssignment>>>()

    @Serializable
    private data class EvaluationContext(val appVersion: String?, val country: String?, val entitlements: List<String>)

    private fun fingerprint(user: String) =
        EvaluationContext(appVersionProvider(), countryProvider(), activeEntitlements(user).sorted())

    private var evaluatedContext: EvaluationContext? = null
    private var revision: String? = null
    private var catalogRevision: String? = null
    private var hasActive: Boolean? = null
    private var negativeTtlSeconds = 900L
    private var evaluationEpoch = 0L

    private fun invalidateBatchLocked(user: String) {
        evaluationEpoch++
        batchInFlight.remove(user)
        cachedAssignments.clear()
        lastBatchEvaluatedAtMillis = null
        cacheStore.clear(user)
    }

    internal fun observeCatalog(user: String, summary: AppActorExperimentSummaryDTO, verified: Boolean) {
        if (summary.hasActive == null && summary.revision == null) return
        stateLock.withLock {
            useAssignmentsOfLocked(user)
            val previous = revision ?: catalogRevision
            val changed = summary.revision != null && previous != null && summary.revision != previous
            val activated = summary.hasActive == true && hasActive == false
            val inactive = summary.hasActive == false
            if (changed || activated || (inactive && cachedAssignments.values.any { it.assignment != null })) {
                invalidateBatchLocked(user)
            }
            catalogRevision = summary.revision ?: catalogRevision
            if (lastBatchEvaluatedAtMillis == null) revision = null
            hasActive = summary.hasActive ?: hasActive
            if (inactive) {
                if (batchInFlight.containsKey(user)) invalidateBatchLocked(user)
                revision = catalogRevision
                negativeTtlSeconds = summary.negativeTtlSeconds ?: 900L
                lastBatchEvaluatedAtMillis = dateProviderMillis()
                persistCache(user, lastBatchEvaluatedAtMillis, verified)
            } else if (summary.hasActive == true && lastBatchEvaluatedAtMillis?.let(::isFresh) != true) {
                if (batchInFlight[user] == null) startBatchEvaluateLocked(user)
            } else if (lastBatchEvaluatedAtMillis != null && revision == catalogRevision && verified) {
                persistCache(user, lastBatchEvaluatedAtMillis, verified)
            }
        }
    }

    private val exposureLock = Any()
    private val inFlightExposures = hashSetOf<String>()
    private val reportedExposures = hashSetOf<String>()
    private val suppressedExposures = hashSetOf<String>()
    private val queuedExposures = linkedMapOf<String, PendingExposure>()
    private val draining = hashSetOf<String>()

    private enum class ExposureSource { Automatic, Manual, Queue }

    @Serializable
    private data class PendingExposure(
        val user: String,
        val dedupKey: String,
        val request: AppActorExperimentExposureRequestDTO,
        val createdMillis: Long,
        val exposureToken: String? = null,
    )

    private val exposurePrefs = context?.let {
        it.appActorPreferences(EXPOSURE_PREFS_NAME, directory ?: AppActorProjectStorage.root(it))
    }

    @Volatile
    private var lastRequestId: String? = null

    @Volatile
    private var cacheGeneration: Long = 0

    @Volatile
    private var lastCacheUserId: String? = null

    @Volatile
    private var lastBatchEvaluatedAtMillis: Long? = null

    init {
        exposurePrefs?.getStringSet("suppressed", null)?.let(suppressedExposures::addAll)
        exposurePrefs?.getString("pending", null)?.let { encoded ->
            runCatching {
                AppActorBackendJson.instance.decodeFromString<List<PendingExposure>>(encoded)
            }.getOrNull()?.forEach { queuedExposures[it.dedupKey] = it }
        }
        exposurePrefs?.getStringSet(EXPOSURE_KEYS_PREF, null)?.let { saved ->
            synchronized(exposureLock) {
                reportedExposures.addAll(saved)
            }
        }
    }

    suspend fun refresh(appUserId: String): Map<String, AppActorExperimentAssignment> {
        val deferred = stateLock.withLock {
            useAssignmentsOfLocked(appUserId)
            batchInFlight[appUserId] ?: startBatchEvaluateLocked(appUserId)
        }
        return deferred.await()
    }

    suspend fun getAssignment(
        experimentKey: String,
        appUserId: String,
    ): AppActorExperimentAssignment? {
        if (experimentKey.isBlank()) {
            throw AppActorError.InvalidConfiguration("experimentKey must not be blank.")
        }
        val cachedHit = stateLock.withLock {
            useAssignmentsOfLocked(appUserId)
            val entry = cachedAssignments[experimentKey]
            val batchFresh = lastBatchEvaluatedAtMillis?.let(::isFresh) == true
            when {
                entry != null && isFresh(entry.cachedAtMillis) -> true to entry.assignment?.toPublic()
                batchFresh -> true to null
                else -> false to null
            }
        }
        if (cachedHit.first) {
            cachedHit.second?.let { assignment ->
                maybeAutoReportExposure(appUserId, assignment)
            }
            return cachedHit.second
        }

        val resolved = try {
            val evaluated = refresh(appUserId)
            evaluated[experimentKey]
        } catch (unsupported: UnsupportedOperationException) {
            // Only fallback if a backend client test stub omitted postExperimentsEvaluate.
            fetchSingleLegacyFallback(experimentKey, appUserId)
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            if (!shouldFallbackToCache(throwable)) {
                throw throwable.toAppActorError("Failed to evaluate experiments.")
            }
            cachedAssignment(experimentKey, appUserId) ?: throw throwable.toAppActorError("Failed to evaluate experiments.")
        }

        if (resolved != null) {
            maybeAutoReportExposure(appUserId, resolved)
        }
        return resolved
    }

    fun cachedAssignment(experimentKey: String, appUserId: String): AppActorExperimentAssignment? =
        stateLock.withLock {
            useAssignmentsOfLocked(appUserId)
            cachedAssignments[experimentKey]?.takeIf { withinOfflineLimit(it.cachedAtMillis) }?.assignment?.toPublic()
        }

    fun activeOfferingOverride(appUserId: String?): AppActorExperimentAssignment? {
        if (appUserId.isNullOrBlank()) return null
        return stateLock.withLock { activeOfferingOverrideAssignmentLocked(appUserId) }
    }

    suspend fun refreshIfNeededForOfferingOverride(
        appUserId: String?,
        forceRefresh: Boolean = false,
    ) {
        if (appUserId.isNullOrBlank()) return
        try {
            val request = stateLock.withLock {
                useAssignmentsOfLocked(appUserId)
                if (!forceRefresh && lastBatchEvaluatedAtMillis?.let(::isFresh) == true) return
                batchInFlight[appUserId] ?: startBatchEvaluateLocked(appUserId)
            }
            request.await()
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            AppActorLogger.debug("Offering override experiment refresh skipped: ${throwable.message}")
        }
    }

    fun reportOfferingOverrideExposureIfNeeded(
        appUserId: String?,
        offeringId: String,
    ) {
        if (appUserId.isNullOrBlank() || offeringId.isBlank()) return
        val assignment = activeOfferingOverride(appUserId) ?: return
        if ((assignment.target as? AppActorExperimentTarget.Offering)?.offeringId == offeringId) {
            maybeAutoReportExposure(appUserId, assignment)
        }
    }

    private fun activeOfferingOverrideAssignmentLocked(appUserId: String): AppActorExperimentAssignment? {
        useAssignmentsOfLocked(appUserId)
        // A holdout wins over every offering, regardless of its key or target.
        var winner: CachedPublicAssignment? = null
        for (key in cachedAssignments.keys.sorted()) {
            val entry = cachedAssignments.getValue(key)
            if (!withinOfflineLimit(entry.cachedAtMillis)) continue
            val assignment = entry.assignment ?: continue
            if (assignment.isHoldout) return assignment.toPublic()
            if (winner == null && assignment.target?.type == "offering" && assignment.target.offeringId != null) {
                winner = assignment
            }
        }
        return winner?.toPublic()
    }

    fun requestId(): String? = lastRequestId

    fun stickyTokenFor(appUserId: String): String? {
        if (appUserId.isBlank()) return null
        return stateLock.withLock {
            stickyTokenLocked(appUserId)
        }
    }

    fun adoptStickyToken(
        appUserId: String,
        token: String?,
        verified: Boolean,
        action: AppActorExperimentStickyAction? = null,
    ) {
        if (appUserId.isBlank()) return
        stateLock.withLock { applyStickyActionLocked(appUserId, token, verified, action) }
    }

    internal fun invalidateIdentity() {
        stateLock.withLock {
            cacheGeneration++
            evaluationEpoch++
            batchInFlight.clear()
            inFlight.clear()
            lastCacheUserId = null
            cachedAssignments.clear()
            lastBatchEvaluatedAtMillis = null
            cacheStore.clearAssignments()
        }
    }

    fun clearCache(
        appUserId: String? = null,
        clearStickyToken: Boolean = true,
    ) {
        val (cancelledSingle, cancelledBatch) = stateLock.withLock {
            cacheGeneration += 1
            val currentSingle = inFlight.values.toList()
            val currentBatch = batchInFlight.values.toList()
            cachedAssignments.clear()
            if (clearStickyToken) {
                if (appUserId != null) {
                    cachedStickyTokens.remove(appUserId)
                } else {
                    cachedStickyTokens.clear()
                }
            }
            inFlight.clear()
            batchInFlight.clear()
            lastRequestId = null
            lastCacheUserId = null
            evaluatedContext = null
            revision = null
            catalogRevision = null
            hasActive = null
            evaluationEpoch++
            lastBatchEvaluatedAtMillis = null
            currentSingle to currentBatch
        }
        cancelledSingle.forEach { it.cancel(CancellationException("Experiment cache cleared.")) }
        cancelledBatch.forEach { it.cancel(CancellationException("Experiment cache cleared.")) }
        appUserId?.let { userId ->
            cacheStore.clear(userId)
            if (clearStickyToken) {
                cacheStore.clearStickyToken(userId)
                synchronized(exposureLock) {
                    queuedExposures.values.removeAll { it.user == userId }
                    reportedExposures.removeAll { it.startsWith("$userId|") }
                    inFlightExposures.removeAll { it.startsWith("$userId|") }
                    persistReportedExposuresLocked()
                }
            }
        } ?: run {
            cacheStore.clearAssignments()
            if (clearStickyToken) {
                cacheStore.clearAllStickyTokens()
                synchronized(exposureLock) {
                    queuedExposures.clear()
                    suppressedExposures.clear()
                    reportedExposures.clear()
                    inFlightExposures.clear()
                    exposurePrefs?.edit()?.clear()?.apply()
                }
            }
        }
    }

    private fun startBatchEvaluateLocked(
        appUserId: String,
    ): CompletableDeferred<Map<String, AppActorExperimentAssignment>> {
        val generation = cacheGeneration
        val epoch = evaluationEpoch
        val context = fingerprint(appUserId)
        return CompletableDeferred<Map<String, AppActorExperimentAssignment>>().also { request ->
            batchInFlight[appUserId] = request
            backgroundScope.launchSharedRequest(
                request = request,
                cleanup = {
                    stateLock.withLock {
                        if (batchInFlight[appUserId] === request) batchInFlight.remove(appUserId)
                    }
                },
                block = { fetchBatchEvaluate(appUserId, generation, epoch, context) },
            )
        }
    }

    private suspend fun fetchBatchEvaluate(
        appUserId: String,
        requestGeneration: Long,
        epoch: Long,
        context: EvaluationContext,
    ): Map<String, AppActorExperimentAssignment> {
        return try {
            val outgoingStickyToken = stateLock.withLock {
                ensureGenerationLocked(requestGeneration)
                stickyTokenLocked(appUserId)
            }
            val response = backendClient.postExperimentsEvaluate(
                appUserId = appUserId,
                appVersion = context.appVersion,
                country = context.country,
                stickyToken = outgoingStickyToken,
            )
            val body = requireNotNull(response.body) { "Experiments evaluate response body was null." }
            val now = dateProviderMillis()
            val active = body.data.hasActiveExperiments ?: response.experiments?.hasActive
            val assignments = if (active == false) emptyMap() else body.data.assignments
            val mappedEntries = assignments.mapValues { (_, dto) ->
                CachedAssignment(
                    assignment = dto.toCached(),
                    cachedAtMillis = now,
                )
            }
            persistBatchAssignments(
                entries = mappedEntries,
                epoch = epoch,
                context = context,
                summary = AppActorExperimentSummaryDTO(
                    active, body.data.revision ?: response.experiments?.revision,
                    body.data.negativeTtlSeconds ?: response.experiments?.negativeTtlSeconds,
                ),
                evaluatedAtMillis = now,
                requestId = response.requestId ?: body.requestId,
                requestGeneration = requestGeneration,
                appUserId = appUserId,
                verified = response.signatureVerified,
                stickyToken = response.experimentStickyToken ?: body.data.stickyToken,
                stickyAction = response.experimentStickyAction,
            )
        } catch (unsupported: UnsupportedOperationException) {
            throw unsupported
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            if (!shouldFallbackToCache(throwable)) {
                throw throwable.toAppActorError("Failed to evaluate experiments.")
            }
            val fallback = stateLock.withLock {
                ensureGenerationLocked(requestGeneration)
                useAssignmentsOfLocked(appUserId)
                val evaluatedAt = lastBatchEvaluatedAtMillis
                if (evaluatedAt != null && !withinOfflineLimit(evaluatedAt)) return@withLock null
                cachedAssignments.filterValues { withinOfflineLimit(it.cachedAtMillis) }
                    .takeIf { it.isNotEmpty() || evaluatedAt != null }
                    ?.mapValuesNotNull { it.assignment?.toPublic() }
            } ?: throw throwable.toAppActorError("Failed to evaluate experiments.")
            ensureGeneration(requestGeneration)
            fallback
        }
    }

    private suspend fun fetchSingleLegacyFallback(
        experimentKey: String,
        appUserId: String,
    ): AppActorExperimentAssignment? {
        val request = stateLock.withLock {
            inFlight[appUserId to experimentKey] ?: startSingleFetchLocked(experimentKey, appUserId)
        }
        return request.await()
    }

    private fun startSingleFetchLocked(
        experimentKey: String,
        appUserId: String,
    ): CompletableDeferred<AppActorExperimentAssignment?> {
        val generation = cacheGeneration
        val key = appUserId to experimentKey
        return CompletableDeferred<AppActorExperimentAssignment?>().also { request ->
            inFlight[key] = request
            backgroundScope.launchSharedRequest(
                request = request,
                cleanup = {
                    stateLock.withLock {
                        if (inFlight[key] === request) inFlight.remove(key)
                    }
                },
                block = {
                    try {
                        val outgoingStickyToken = stateLock.withLock {
                            ensureGenerationLocked(generation)
                            stickyTokenLocked(appUserId)
                        }
                        val response = backendClient.postExperimentAssignment(
                            experimentKey = experimentKey,
                            appUserId = appUserId,
                            appVersion = appVersionProvider(),
                            country = countryProvider(),
                            stickyToken = outgoingStickyToken,
                        )
                        val body = requireNotNull(response.body) { "Experiment response body was null." }
                        val cached = CachedAssignment(
                            assignment = body.data.toCached(),
                            cachedAtMillis = dateProviderMillis(),
                        )
                        persistSingleAssignment(
                            experimentKey = experimentKey,
                            cached = cached,
                            requestId = response.requestId ?: body.requestId,
                            requestGeneration = generation,
                            appUserId = appUserId,
                            verified = response.signatureVerified,
                            stickyToken = response.experimentStickyToken ?: body.data.stickyToken,
                            stickyAction = response.experimentStickyAction,
                        )
                    } catch (throwable: Throwable) {
                        throwIfCancellation(throwable)
                        if (!shouldFallbackToCache(throwable)) {
                            throw throwable.toAppActorError("Failed to fetch experiment assignment.")
                        }
                        val fallback = stateLock.withLock {
                            ensureGenerationLocked(generation)
                            useAssignmentsOfLocked(appUserId)
                            cachedAssignments[experimentKey]?.takeIf { withinOfflineLimit(it.cachedAtMillis) }
                        } ?: throw throwable.toAppActorError("Failed to fetch experiment assignment.")
                        ensureGeneration(generation)
                        fallback.assignment?.toPublic()
                    }
                },
            )
        }
    }

    private fun pendingExposure(
        appUserId: String,
        assignment: AppActorExperimentAssignment,
    ): PendingExposure? {
        if (assignment.isHoldout || assignment.exposureMode != "explicit" || !assignment.shouldReportExposure) return null
        return PendingExposure(
            user = appUserId,
            dedupKey = "$appUserId|${assignment.experimentId}|${assignment.variantId}|${assignment.assignedAt}",
            request = AppActorExperimentExposureRequestDTO(assignment.experimentId, assignment.variantId),
            createdMillis = dateProviderMillis(),
            exposureToken = assignment.exposureToken,
        )
    }

    private fun maybeAutoReportExposure(appUserId: String, assignment: AppActorExperimentAssignment) {
        val generation = cacheGeneration
        val pending = pendingExposure(appUserId, assignment) ?: return
        backgroundScope.launch { sendExposureOnce(pending, generation, ExposureSource.Automatic) }
    }

    suspend fun reportExposureIfNeeded(appUserId: String, assignment: AppActorExperimentAssignment): Boolean {
        val generation = cacheGeneration
        val pending = pendingExposure(appUserId, assignment) ?: return false
        return sendExposureOnce(pending, generation, ExposureSource.Manual)
    }

    private fun pruneExpiredLocked() {
        val now = dateProviderMillis()
        queuedExposures.values.removeAll { now - it.createdMillis >= 7L * 86_400_000 }
    }

    internal suspend fun drainExposures(user: String) {
        val generation = cacheGeneration
        val pending = synchronized(exposureLock) {
            if (!draining.add(user)) return
            pruneExpiredLocked()
            persistReportedExposuresLocked()
            queuedExposures.values.filter { it.user == user }
        }
        try {
            for (item in pending) sendExposureOnce(item, generation, ExposureSource.Queue)
        } finally {
            synchronized(exposureLock) { draining.remove(user) }
        }
    }

    private suspend fun sendExposureOnce(item: PendingExposure, generation: Long, source: ExposureSource): Boolean {
        val key = item.dedupKey
        synchronized(exposureLock) {
            pruneExpiredLocked()
            if (cacheGeneration != generation || key in reportedExposures || key in suppressedExposures ||
                (source == ExposureSource.Automatic && key in queuedExposures) ||
                (source == ExposureSource.Queue && key !in queuedExposures) ||
                !inFlightExposures.add(key)
            ) return false
        }
        try {
            val token = stateLock.withLock {
                ensureGenerationLocked(generation)
                stickyTokenLocked(item.user)
            }
            val request = item.request.copy(exposureToken = item.exposureToken)
            val response = backendClient.postExperimentExposure(item.user, request, token)
            stateLock.withLock {
                ensureGenerationLocked(generation)
                applyStickyActionLocked(
                    item.user, response.experimentStickyToken, response.signatureVerified, response.experimentStickyAction,
                )
            }
            synchronized(exposureLock) {
                if (cacheGeneration != generation) return false
                val accepted = response.body?.accepted != false && response.body?.data?.accepted != false
                if (accepted) {
                    reportedExposures.add(key)
                    queuedExposures.remove(key)
                } else {
                    enqueueLocked(item)
                }
                persistReportedExposuresLocked()
                return accepted
            }
        } catch (failure: Throwable) {
            throwIfCancellation(failure)
            synchronized(exposureLock) {
                if (cacheGeneration != generation) return false
                val http = failure as? AppActorBackendException.Http
                when {
                    http?.statusCode == 404 && http.signatureVerified -> {
                        suppressedExposures.add(key)
                        queuedExposures.remove(key)
                    }
                    http == null || http.statusCode in listOf(408, 429) || http.statusCode >= 500 ||
                        !http.signatureVerified -> enqueueLocked(item)
                    else -> queuedExposures.remove(key)
                }
                persistReportedExposuresLocked()
            }
            return false
        } finally {
            synchronized(exposureLock) { inFlightExposures.remove(key) }
        }
    }

    private fun enqueueLocked(item: PendingExposure) {
        queuedExposures.putIfAbsent(item.dedupKey, item)
        val owned = queuedExposures.values.filter { it.user == item.user }
        if (owned.size > 50) queuedExposures.remove(owned.first().dedupKey)
    }

    private fun persistReportedExposuresLocked() {
        runCatching {
            exposurePrefs?.edit()
                ?.putString("pending", AppActorBackendJson.instance.encodeToString(queuedExposures.values.toList()))
                ?.putStringSet("suppressed", HashSet(suppressedExposures))
                ?.putStringSet(EXPOSURE_KEYS_PREF, HashSet(reportedExposures))
                ?.apply()
        }.onFailure { error ->
            AppActorLogger.warn("[Experiments] Failed to persist reported exposures: ${error.message}")
        }
    }

    private fun useAssignmentsOfLocked(appUserId: String) {
        val context = fingerprint(appUserId)
        if (lastCacheUserId == appUserId) {
            if (evaluatedContext != context) {
                invalidateBatchLocked(appUserId)
                evaluatedContext = context
            }
            return
        }
        cachedAssignments.clear()
        val disk = diskAssignments(appUserId)
        val loaded = disk?.takeIf { it.appUserId == appUserId && it.context == context }
        if (disk != null && loaded == null) cacheStore.clear(appUserId)
        if (loaded != null) cachedAssignments.putAll(loaded.entries)
        lastBatchEvaluatedAtMillis = loaded?.evaluatedAtMillis
        evaluatedContext = context
        revision = loaded?.revision
        catalogRevision = loaded?.catalogRevision
        negativeTtlSeconds = loaded?.negativeTtlSeconds ?: 900L
        hasActive = loaded?.hasActive
        lastCacheUserId = appUserId
    }

    private fun diskAssignments(appUserId: String): CachedAssignmentMap? {
        val cachedValue = cacheStore.load(appUserId) ?: return null
        return runCatching {
            AppActorBackendJson.instance.decodeFromString(
                CachedAssignmentMap.serializer(),
                cachedValue.payload,
            )
        }.getOrNull()
    }

    private fun persistCache(
        appUserId: String,
        evaluatedAtMillis: Long?,
        verified: Boolean,
    ) {
        val encoded = AppActorBackendJson.instance.encodeToString(
            CachedAssignmentMap.serializer(),
            CachedAssignmentMap(
                entries = cachedAssignments,
                appUserId = appUserId,
                context = evaluatedContext,
                revision = revision,
                catalogRevision = catalogRevision,
                negativeTtlSeconds = negativeTtlSeconds,
                hasActive = hasActive,
                evaluatedAtMillis = evaluatedAtMillis,
            ),
        )
        cacheStore.save(
            appUserId = appUserId,
            payload = encoded,
            verified = verified,
        )
    }

    private fun stickyTokenLocked(appUserId: String): String? {
        cachedStickyTokens[appUserId]?.let { cached ->
            val sanitized = AppActorExperimentStickyHeader.sanitize(cached)
            if (sanitized != null) return sanitized
            clearStickyTokenLocked(appUserId)
        }
        val loaded = cacheStore.loadStickyToken(appUserId)
        if (loaded != null) {
            cachedStickyTokens[appUserId] = loaded
        }
        return loaded
    }

    private fun clearStickyTokenLocked(appUserId: String) {
        cachedStickyTokens.remove(appUserId)
        cacheStore.clearStickyToken(appUserId)
    }

    private fun applyStickyActionLocked(
        appUserId: String,
        token: String?,
        verified: Boolean,
        action: AppActorExperimentStickyAction?,
    ) {
        when (action) {
            AppActorExperimentStickyAction.Clear -> if (verified) clearStickyTokenLocked(appUserId)
            AppActorExperimentStickyAction.Keep -> Unit
            AppActorExperimentStickyAction.Replace, null -> {
                val sanitized = AppActorExperimentStickyHeader.sanitize(token) ?: return
                cachedStickyTokens[appUserId] = sanitized
                cacheStore.saveStickyToken(appUserId, sanitized, verified)
            }
        }
    }

    private fun persistBatchAssignments(
        entries: Map<String, CachedAssignment>,
        epoch: Long,
        context: EvaluationContext,
        summary: AppActorExperimentSummaryDTO,
        evaluatedAtMillis: Long,
        requestId: String?,
        requestGeneration: Long,
        appUserId: String,
        verified: Boolean,
        stickyToken: String?,
        stickyAction: AppActorExperimentStickyAction?,
    ): Map<String, AppActorExperimentAssignment> {
        return stateLock.withLock {
            ensureGenerationLocked(requestGeneration)
            useAssignmentsOfLocked(appUserId)
            if (epoch != evaluationEpoch || evaluatedContext != context) {
                throw CancellationException("Experiment context changed during evaluation.")
            }
            lastRequestId = requestId
            revision = summary.revision ?: catalogRevision
            hasActive = summary.hasActive ?: hasActive
            negativeTtlSeconds = summary.negativeTtlSeconds ?: 900L
            lastBatchEvaluatedAtMillis = evaluatedAtMillis
            cachedAssignments.clear()
            cachedAssignments.putAll(entries)
            persistCache(appUserId, evaluatedAtMillis, verified)
            applyStickyActionLocked(appUserId, stickyToken, verified, stickyAction)
            ensureGenerationLocked(requestGeneration)
            entries.mapValuesNotNull { it.assignment?.toPublic() }
        }
    }

    private fun persistSingleAssignment(
        experimentKey: String,
        cached: CachedAssignment,
        requestId: String?,
        requestGeneration: Long,
        appUserId: String,
        verified: Boolean,
        stickyToken: String?,
        stickyAction: AppActorExperimentStickyAction?,
    ): AppActorExperimentAssignment? {
        return stateLock.withLock {
            ensureGenerationLocked(requestGeneration)
            useAssignmentsOfLocked(appUserId)
            lastRequestId = requestId
            cachedAssignments[experimentKey] = cached
            persistCache(appUserId, lastBatchEvaluatedAtMillis, verified)
            applyStickyActionLocked(appUserId, stickyToken, verified, stickyAction)
            ensureGenerationLocked(requestGeneration)
            cached.assignment?.toPublic()
        }
    }

    private fun withinOfflineLimit(cachedAtMillis: Long): Boolean =
        dateProviderMillis() - cachedAtMillis in -MAX_CLOCK_BACKWARD_DRIFT_MILLIS..MAX_OFFLINE_STALE_AGE_MILLIS

    private fun isFresh(cachedAtMillis: Long): Boolean {
        val age = dateProviderMillis() - cachedAtMillis
        val ttl = when {
            lastBatchEvaluatedAtMillis == null -> CACHE_TTL_MILLIS
            cachedAssignments.values.none { it.assignment != null } ->
                negativeTtlSeconds.coerceIn(0L, Long.MAX_VALUE / 1000L) * 1000L
            revision != null && revision == catalogRevision -> 86_400_000L
            else -> CACHE_TTL_MILLIS
        }
        return age in -MAX_CLOCK_BACKWARD_DRIFT_MILLIS until ttl && age <= MAX_OFFLINE_STALE_AGE_MILLIS
    }

    private fun ensureGeneration(expected: Long) {
        stateLock.withLock {
            ensureGenerationLocked(expected)
        }
    }

    private fun ensureGenerationLocked(expected: Long) {
        if (cacheGeneration != expected) {
            throw CancellationException("Experiment request invalidated by cache clear.")
        }
    }

    private inline fun <K, V, R : Any> Map<K, V>.mapValuesNotNull(transform: (V) -> R?): Map<K, R> {
        val out = linkedMapOf<K, R>()
        forEach { (k, v) -> transform(v)?.let { out[k] = it } }
        return out
    }

    @Serializable
    private data class CachedAssignmentMap(
        val entries: Map<String, CachedAssignment> = emptyMap(),
        val evaluatedAtMillis: Long? = null,
        val appUserId: String? = null,
        val context: EvaluationContext? = null,
        val revision: String? = null,
        val catalogRevision: String? = null,
        val hasActive: Boolean? = null,
        val negativeTtlSeconds: Long = 900L,
    )

    @Serializable
    private data class CachedAssignment(
        val assignment: CachedPublicAssignment? = null,
        val cachedAtMillis: Long,
    )

    @Serializable
    private data class CachedPublicAssignment(
        val experimentId: String,
        val experimentKey: String,
        val variantId: String,
        val variantKey: String,
        val payload: kotlinx.serialization.json.JsonElement,
        val valueType: String? = null,
        val assignedAt: String,
        val exposureMode: String? = null,
        val shouldReportExposure: Boolean = false,
        val isHoldout: Boolean = false,
        val target: CachedTarget? = null,
        val exposureToken: String? = null,
    ) {
        fun toPublic(): AppActorExperimentAssignment {
            return AppActorExperimentAssignment(
                experimentId = experimentId,
                experimentKey = experimentKey,
                variantId = variantId,
                variantKey = variantKey,
                payload = AppActorConfigValue(payload),
                valueType = AppActorConfigValueType.fromWireValue(valueType),
                assignedAt = assignedAt,
                exposureMode = exposureMode,
                shouldReportExposure = shouldReportExposure,
                isHoldout = isHoldout,
                target = target?.toPublic(),
                exposureToken = exposureToken,
            )
        }
    }

    @Serializable
    private data class CachedTarget(
        val type: String,
        val offeringId: String? = null,
        val screenRevisionId: String? = null,
        val remoteConfigValueId: String? = null,
    ) {
        fun toPublic(): AppActorExperimentTarget {
            return when (type) {
                "offering" -> offeringId?.let(AppActorExperimentTarget::Offering)
                    ?: AppActorExperimentTarget.Unknown(type)
                "screen" -> screenRevisionId?.let(AppActorExperimentTarget::Screen)
                    ?: AppActorExperimentTarget.Unknown(type)
                "remote_config" -> remoteConfigValueId?.let(AppActorExperimentTarget::RemoteConfig)
                    ?: AppActorExperimentTarget.Unknown(type)
                else -> AppActorExperimentTarget.Unknown(type)
            }
        }
    }

    private fun AppActorExperimentAssignmentResponseDTO.toCached(): CachedPublicAssignment? {
        if (!inExperiment) return null
        val experimentValue = experiment ?: return null
        val variantValue = variant ?: return null
        val assignedAtValue = assignedAt ?: return null
        return CachedPublicAssignment(
            experimentId = experimentValue.id,
            experimentKey = experimentValue.key,
            variantId = variantValue.id,
            variantKey = variantValue.key,
            payload = variantValue.payload,
            valueType = variantValue.valueType,
            assignedAt = assignedAtValue,
            exposureMode = experimentValue.exposureMode,
            shouldReportExposure = experimentValue.shouldReportExposure ?: false,
            isHoldout = variantValue.isHoldout ?: false,
            target = variantValue.target?.toCachedTarget(),
            exposureToken = exposureToken,
        )
    }

    private fun AppActorExperimentTargetDTO.toCachedTarget(): CachedTarget {
        return CachedTarget(
            type = type,
            offeringId = offeringId,
            screenRevisionId = screenRevisionId,
            remoteConfigValueId = remoteConfigValueId,
        )
    }

    private companion object {
        private const val MAX_OFFLINE_STALE_AGE_MILLIS: Long = 7L * 86_400_000L
        const val CACHE_TTL_MILLIS: Long = 5 * 60 * 1_000L
        const val MAX_CLOCK_BACKWARD_DRIFT_MILLIS: Long = 5 * 60 * 1_000L
        const val EXPOSURE_PREFS_NAME = "appactor_experiment_exposures"
        const val EXPOSURE_KEYS_PREF = "reported_keys"
    }
}
