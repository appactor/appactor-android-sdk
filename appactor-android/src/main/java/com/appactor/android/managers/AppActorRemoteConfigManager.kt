package com.appactor.android.managers

import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.dto.AppActorExperimentSummaryDTO
import com.appactor.android.internal.AppActorClock
import kotlinx.coroutines.launch
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.client.toAppActorError
import com.appactor.android.backend.dto.AppActorRemoteConfigsEnvelopeDTO
import com.appactor.android.cache.AppActorRemoteConfigsCacheStore
import com.appactor.android.models.AppActorConfigValue
import com.appactor.android.models.AppActorConfigValueType
import com.appactor.android.models.AppActorDiagnosticsDataSource
import com.appactor.android.models.AppActorRemoteConfigItem
import com.appactor.android.models.AppActorRemoteConfigs
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import com.appactor.android.internal.runtime.appActorBackgroundScope
import com.appactor.android.internal.runtime.launchSharedRequest
import com.appactor.android.internal.runtime.throwIfCancellation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope

internal class AppActorRemoteConfigManager(
    private val backendClient: AppActorBackendClient,
    private val cacheStore: AppActorRemoteConfigsCacheStore,
    private val appVersionProvider: () -> String?,
    private val countryProvider: () -> String?,
    private val dateProviderMillis: () -> Long = { AppActorClock.currentTimeMillis() },
    private val backgroundScope: CoroutineScope = appActorBackgroundScope(),
    private val onExperiments: (AppActorExperimentSummaryDTO, Boolean) -> Unit = { _, _ -> },
) {

    private val stateLock = ReentrantLock()
    private val cachedConfigs = mutableMapOf<RemoteConfigContext, AppActorRemoteConfigs>()
    private val cachedAtMillis = mutableMapOf<RemoteConfigContext, Long>()
    private val inFlight = mutableMapOf<RemoteConfigContext, CompletableDeferred<AppActorRemoteConfigs>>()
    private val inFlightGenerations = mutableMapOf<RemoteConfigContext, Long>()
    private val requiresUserContextByContext = mutableMapOf<RemoteConfigContext, Boolean>()
    private val modeDecisions = mutableMapOf<ModeContext, ModeDecision>()

    @Volatile
    private var lastRequestId: String? = null
    private var nextInFlightGeneration: Long = 0
    // Bumped by clearCache(), under stateLock.
    private var clearGeneration: Long = 0
    @Volatile
    private var lastLoadSource: AppActorDiagnosticsDataSource? = null
    @Volatile
    private var lastCacheContext: RemoteConfigContext? = null

    suspend fun getRemoteConfigs(appUserId: String, forceRefresh: Boolean = false): AppActorRemoteConfigs {
        val appVersion = normalizeOptional(appVersionProvider())
        val country = countryProvider()?.takeIf { it.matches(Regex("[a-zA-Z]{2}")) }?.uppercase(Locale.ROOT)
        val userContext = RemoteConfigContext(
            appUserId = contextAppUserId(appUserId),
            appVersion = appVersion,
            country = country,
        )
        val publicContext = userContext.copy(appUserId = null)
        val modeContext = ModeContext(appVersion = appVersion, country = country)

        val (preferredContext, clearGenerationAtStart) = stateLock.withLock {
            if (modeDecisions[modeContext] == null) {
                // Only a response with an explicit mode (or a private response) can seed a cold read.
                for (candidate in listOf(publicContext, userContext).distinct()) {
                    val entry = cacheStore.load(candidate.appUserId, appVersion, country) ?: continue
                    val requires = entry.requiresUserContext ?: continue
                    if (requires != (candidate.appUserId != null)) continue
                    requiresUserContextByContext[candidate] = requires
                    modeDecisions[modeContext] = ModeDecision(
                        if (requires) FetchMode.RequiresUser else FetchMode.PublicOnly, entry.cachedAtMillis,
                    )
                    break
                }
            }
            if (!forceRefresh) {
                val selected = if (modeDecisions[modeContext]?.mode == FetchMode.RequiresUser) userContext else publicContext
                val cached = cachedConfigs[selected] ?: if (requiresUserContextByContext[selected] != null) {
                    storedConfigs(selected, clearGeneration)
                } else null
                if (cached != null && (selected.appUserId != null || userContext.appUserId == null ||
                        requiresUserContextByContext[selected] == false)
                ) {
                    lastLoadSource = AppActorDiagnosticsDataSource.Cache
                    lastCacheContext = selected
                    if (!isMemoryCacheFreshLocked(selected) && inFlight[publicContext] == null && inFlight[selected] == null) {
                        refreshInBackgroundLocked(publicContext, userContext)
                    }
                    return cached
                }
            }
            preferredContextLocked(
                userContext = userContext,
                publicContext = publicContext,
                modeContext = modeContext,
            ) to clearGeneration
        }
        if (preferredContext.appUserId != null) {
            val configs = resolveContext(preferredContext, forceRefresh)
            val requiresUserContext = stateLock.withLock {
                requiresUserContextByContext[preferredContext]
            }
            updateModeDecision(modeContext, requiresUserContext)
            return configs
        }

        val probe = runCatching { resolveContext(preferredContext, forceRefresh) }.onFailure(::throwIfCancellation)
        val requiresUserContext = stateLock.withLock {
            requiresUserContextByContext[preferredContext]
        }
        return when {
            userContext.appUserId == null || requiresUserContext == false -> {
                updateModeDecision(modeContext, requiresUserContext)
                probe.getOrThrow()
            }

            requiresUserContext == true -> refetchWithUserContext(
                userContext = userContext,
                publicContext = preferredContext,
                forceRefresh = forceRefresh,
                modeContext = modeContext,
            )

            // The probe never reached the server, so which context the app uses is unknown. A
            // public app's probe has fallen back to its stored public entry. A user-scoped app
            // keeps only the user's entry, since each online probe discards the public one.
            else -> probe.getOrElse { error ->
                if (!shouldFallbackToCache(error)) throw error
                storedConfigs(userContext, clearGenerationAtStart) ?: throw error
            }
        }
    }

    private fun refreshInBackgroundLocked(publicContext: RemoteConfigContext, userContext: RemoteConfigContext) {
        val generation = clearGeneration
        val probe = startFetchLocked(publicContext)
        backgroundScope.launch {
            runCatching {
                probe.await()
                val privateRequest = stateLock.withLock {
                    if (generation != clearGeneration || userContext.appUserId == null ||
                        requiresUserContextByContext[publicContext] != true
                    ) return@withLock null
                    discardPublicProbeCache(publicContext)
                    inFlight[userContext] ?: startFetchLocked(userContext)
                }
                privateRequest?.await()
            }.onFailure(::throwIfCancellation)
        }
    }

    fun cached(): AppActorRemoteConfigs? = stateLock.withLock {
        lastCacheContext?.let(cachedConfigs::get)
    }

    fun requestId(): String? = lastRequestId

    fun lastLoadSource(): AppActorDiagnosticsDataSource? = lastLoadSource

    fun clearCache(appUserId: String? = null) {
        val normalized = contextAppUserId(appUserId)
        val appUserIdsToClear = appUserIdsToClear(normalized)
        val shouldClearAllRemoteConfigs = normalized == null
        val cancelled = stateLock.withLock {
            clearGeneration += 1
            val matching = inFlight
                .filterKeys { context -> shouldClearAllRemoteConfigs || context.appUserId in appUserIdsToClear }
                .values
                .toList()
            inFlight.keys.removeIf { context -> shouldClearAllRemoteConfigs || context.appUserId in appUserIdsToClear }
            inFlightGenerations.keys.removeIf { context -> shouldClearAllRemoteConfigs || context.appUserId in appUserIdsToClear }
            cachedConfigs.keys.removeIf { context -> shouldClearAllRemoteConfigs || context.appUserId in appUserIdsToClear }
            cachedAtMillis.keys.removeIf { context -> shouldClearAllRemoteConfigs || context.appUserId in appUserIdsToClear }
            requiresUserContextByContext.keys.removeIf { context -> shouldClearAllRemoteConfigs || context.appUserId in appUserIdsToClear }
            lastRequestId = null
            lastLoadSource = null
            if (shouldClearAllRemoteConfigs || lastCacheContext?.appUserId in appUserIdsToClear) {
                lastCacheContext = null
            }
            if (shouldClearAllRemoteConfigs) {
                modeDecisions.clear()
            }
            matching
        }
        cancelled.forEach { deferred ->
            deferred.cancel(CancellationException("Remote config cache cleared."))
        }
        if (shouldClearAllRemoteConfigs) {
            cacheStore.clearAll()
        } else {
            appUserIdsToClear.forEach(cacheStore::clear)
        }
    }

    private suspend fun resolveContext(context: RemoteConfigContext, forceRefresh: Boolean): AppActorRemoteConfigs {
        val request = stateLock.withLock {
            val cached = cachedConfigs[context]
            if (!forceRefresh && cached != null && isMemoryCacheFreshLocked(context)) {
                lastLoadSource = AppActorDiagnosticsDataSource.Cache
                lastCacheContext = context
                return cached
            }
            inFlight[context] ?: startFetchLocked(context)
        }
        return request.await()
    }

    /** Starts a fetch every caller of [context] shares, as its inFlight request. Under stateLock. */
    private fun startFetchLocked(context: RemoteConfigContext): CompletableDeferred<AppActorRemoteConfigs> {
        nextInFlightGeneration += 1
        val generation = nextInFlightGeneration
        return CompletableDeferred<AppActorRemoteConfigs>().also { request ->
            inFlight[context] = request
            inFlightGenerations[context] = generation
            backgroundScope.launchSharedRequest(
                request = request,
                cleanup = {
                    stateLock.withLock {
                        if (inFlight[context] === request) {
                            inFlight.remove(context)
                            inFlightGenerations.remove(context)
                        }
                    }
                },
                block = { fetchRemoteConfigs(context = context, requestGeneration = generation) },
            )
        }
    }

    private suspend fun fetchRemoteConfigs(
        context: RemoteConfigContext,
        requestGeneration: Long,
    ): AppActorRemoteConfigs {
        return try {
            val validator = cacheStore.load(context.appUserId, context.appVersion, context.country)
            suspend fun request(eTag: String?) = backendClient.getRemoteConfigs(
                context.appUserId, context.appVersion, context.country, eTag, validator?.bodySha256,
            ).also { response ->
                ensureGeneration(context, requestGeneration)
                response.experiments?.let { onExperiments(it, response.signatureVerified) }
                val requires = response.remoteConfigRequiresUserContext ?: true
                stateLock.withLock {
                    ensureGenerationLocked(context, requestGeneration)
                    requiresUserContextByContext[context] = requires
                    updateModeDecision(ModeContext(context.appVersion, context.country), requires)
                }
            }
            var response = request(validator?.eTag)
            if (response.isNotModified) {
                val entry = stateLock.withLock {
                    ensureGenerationLocked(context, requestGeneration)
                    cacheStore.handleNotModified(
                        context.appUserId, context.appVersion, context.country, response.eTag,
                        response.remoteConfigRequiresUserContext ?: true,
                    )
                }
                if (entry != null) {
                    return decodeCached(entry.payload, entry.cachedAtMillis, response.requestId, requestGeneration, context)
                }
                response = request(null)
            }
            val body = requireNotNull(response.body) { "Remote config response body was null." }
            persistDecoded(
                payload = AppActorBackendJson.instance.encodeToString(body),
                cachedAtMillis = dateProviderMillis(),
                requestId = response.requestId ?: body.requestId,
                requestGeneration = requestGeneration,
                context = context,
                eTag = response.eTag,
                verified = response.signatureVerified,
                bodySha256 = response.bodySha256,
            )
        } catch (throwable: Throwable) {
            ensureGeneration(context, requestGeneration)
            // A cancelled fetch is not answered from the cache.
            throwIfCancellation(throwable)
            val cachedValue = cacheStore.load(
                appUserId = context.appUserId,
                appVersion = context.appVersion,
                country = context.country,
            )
            if (cachedValue != null && (shouldFallbackToCache(throwable) || throwable is IllegalStateException)) {
                lastLoadSource = AppActorDiagnosticsDataSource.Cache
                decodeCached(
                    payload = cachedValue.payload,
                    cachedAtMillis = cachedValue.cachedAtMillis,
                    requestId = null,
                    requestGeneration = requestGeneration,
                    context = context,
                )
            } else {
                throw throwable.toAppActorError("Failed to fetch remote configs.")
            }
        }
    }

    private suspend fun decodeCached(
        payload: String,
        cachedAtMillis: Long,
        requestId: String?,
        requestGeneration: Long,
        context: RemoteConfigContext,
    ): AppActorRemoteConfigs {
        val decoded = AppActorBackendJson.instance.decodeFromString<AppActorRemoteConfigsEnvelopeDTO>(payload)
        val configs = decoded.toModel()
        return stateLock.withLock {
            ensureGenerationLocked(context, requestGeneration)
            rememberLocked(context, configs, cachedAtMillis, requestId ?: decoded.requestId, AppActorDiagnosticsDataSource.Cache)
        }
    }

    private suspend fun persistDecoded(
        payload: String,
        cachedAtMillis: Long,
        requestId: String?,
        requestGeneration: Long,
        context: RemoteConfigContext,
        eTag: String?,
        verified: Boolean,
        bodySha256: String?,
    ): AppActorRemoteConfigs {
        val decoded = AppActorBackendJson.instance.decodeFromString<AppActorRemoteConfigsEnvelopeDTO>(payload)
        val configs = decoded.toModel()
        return stateLock.withLock {
            ensureGenerationLocked(context, requestGeneration)
            cacheStore.save(
                appUserId = context.appUserId,
                appVersion = context.appVersion,
                country = context.country,
                payload = payload,
                eTag = eTag,
                verified = verified,
                bodySha256 = bodySha256,
                requiresUserContext = requiresUserContextByContext[context],
            )
            ensureGenerationLocked(context, requestGeneration)
            rememberLocked(context, configs, cachedAtMillis, requestId ?: decoded.requestId, AppActorDiagnosticsDataSource.Network)
        }
    }

    /** Makes [configs] the context's in-memory entry and the current one. Under stateLock. */
    private fun rememberLocked(
        context: RemoteConfigContext,
        configs: AppActorRemoteConfigs,
        cachedAtMillis: Long,
        requestId: String?,
        source: AppActorDiagnosticsDataSource,
    ): AppActorRemoteConfigs {
        cachedConfigs[context] = configs
        this.cachedAtMillis[context] = cachedAtMillis
        lastRequestId = requestId
        lastLoadSource = source
        lastCacheContext = context
        return configs
    }

    private fun preferredContextLocked(
        userContext: RemoteConfigContext,
        publicContext: RemoteConfigContext,
        modeContext: ModeContext,
    ): RemoteConfigContext {
        val decision = freshModeDecisionLocked(modeContext)
        return if (userContext.appUserId != null && decision == FetchMode.RequiresUser) {
            userContext
        } else {
            publicContext
        }
    }

    private fun freshModeDecisionLocked(context: ModeContext): FetchMode? {
        val decision = modeDecisions[context] ?: return null
        if (dateProviderMillis() - decision.decidedAtMillis >= CACHE_TTL_MILLIS) {
            modeDecisions.remove(context)
            return null
        }
        return decision.mode
    }

    private fun updateModeDecision(
        context: ModeContext,
        requiresUserContext: Boolean?,
    ) {
        if (requiresUserContext == null) return
        stateLock.withLock {
            modeDecisions[context] = ModeDecision(
                mode = if (requiresUserContext) FetchMode.RequiresUser else FetchMode.PublicOnly,
                decidedAtMillis = dateProviderMillis(),
            )
        }
    }

    /**
     * The context's disk entry, made the current one; null when there is none, or when a
     * clearCache() since [clearGenerationAtStart] may have deleted it.
     */
    private fun storedConfigs(
        context: RemoteConfigContext,
        clearGenerationAtStart: Long,
    ): AppActorRemoteConfigs? {
        val cachedValue = cacheStore.load(
            appUserId = context.appUserId,
            appVersion = context.appVersion,
            country = context.country,
        ) ?: return null
        val decoded = runCatching {
            AppActorBackendJson.instance.decodeFromString<AppActorRemoteConfigsEnvelopeDTO>(cachedValue.payload)
        }.getOrNull() ?: return null
        val configs = decoded.toModel()
        return stateLock.withLock {
            if (clearGeneration != clearGenerationAtStart) return@withLock null
            rememberLocked(context, configs, cachedValue.cachedAtMillis, decoded.requestId, AppActorDiagnosticsDataSource.Cache)
        }
    }

    private suspend fun refetchWithUserContext(
        userContext: RemoteConfigContext,
        publicContext: RemoteConfigContext,
        forceRefresh: Boolean,
        modeContext: ModeContext,
    ): AppActorRemoteConfigs {
        updateModeDecision(modeContext, true)
        discardPublicProbeCache(publicContext)
        return resolveContext(userContext, forceRefresh)
    }

    private fun discardPublicProbeCache(context: RemoteConfigContext) {
        stateLock.withLock {
            cachedConfigs.remove(context)
            cachedAtMillis.remove(context)
            if (lastCacheContext == context) {
                lastCacheContext = null
            }
        }
        cacheStore.clearContext(
            appUserId = context.appUserId,
            appVersion = context.appVersion,
            country = context.country,
        )
    }

    private fun isMemoryCacheFreshLocked(context: RemoteConfigContext): Boolean {
        val cachedAt = cachedAtMillis[context] ?: return false
        return dateProviderMillis() - cachedAt in -CACHE_TTL_MILLIS until CACHE_TTL_MILLIS
    }

    private fun ensureGeneration(
        context: RemoteConfigContext,
        expected: Long,
    ) {
        stateLock.withLock {
            ensureGenerationLocked(context, expected)
        }
    }

    private fun ensureGenerationLocked(
        context: RemoteConfigContext,
        expected: Long,
    ) {
        if (inFlightGenerations[context] != expected) {
            throw CancellationException("Remote config request invalidated by cache clear.")
        }
    }

    private fun normalizeOptional(value: String?): String? {
        return value?.trim()?.takeIf { it.isNotEmpty() }
    }

    // Not trimmed: the backend looks the id up verbatim, as the identity store keeps it.
    private fun contextAppUserId(value: String?): String? = value?.takeIf { it.isNotBlank() }

    private fun appUserIdsToClear(appUserId: String?): Set<String?> {
        return if (appUserId == null) {
            setOf(null)
        } else {
            setOf(appUserId, null)
        }
    }

    private fun AppActorRemoteConfigsEnvelopeDTO.toModel(): AppActorRemoteConfigs {
        return AppActorRemoteConfigs(
            items = data.map { item ->
                AppActorRemoteConfigItem(
                    key = item.key,
                    value = AppActorConfigValue(item.value),
                    valueType = AppActorConfigValueType.fromWireValue(item.valueType),
                )
            },
        )
    }

    private companion object {
        const val CACHE_TTL_MILLIS: Long = 5 * 60 * 1_000
    }

    private data class RemoteConfigContext(
        val appUserId: String?,
        val appVersion: String?,
        val country: String?,
    )

    private data class ModeContext(
        val appVersion: String?,
        val country: String?,
    )

    private enum class FetchMode {
        PublicOnly,
        RequiresUser,
    }

    private data class ModeDecision(
        val mode: FetchMode,
        val decidedAtMillis: Long,
    )
}
