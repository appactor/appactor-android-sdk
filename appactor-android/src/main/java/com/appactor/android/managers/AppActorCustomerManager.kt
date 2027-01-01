package com.appactor.android.managers

import android.os.Build
import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorBackendHttpResponse
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.dto.AppActorCustomerEnvelopeDTO
import com.appactor.android.backend.dto.AppActorIdentifyRequestDTO
import com.appactor.android.backend.dto.AppActorLoginRequestDTO
import com.appactor.android.backend.dto.AppActorLoginResponseDTO
import com.appactor.android.backend.mappers.toModel
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.cache.AppActorCustomerCacheStore
import com.appactor.android.cache.AppActorOfflineProductCatalogStore
import com.appactor.android.internal.AppActorClock
import com.appactor.android.internal.AppActorSDK
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.isSnapshotOlderThan
import com.appactor.android.models.AppActorDiagnosticsDataSource
import com.appactor.android.models.AppActorVerificationResult
import com.appactor.android.storage.AppActorFoldedAppUser
import com.appactor.android.storage.AppActorReceiptQueueStore
import com.appactor.android.storage.isAnonymousAppUserId
import com.appactor.android.internal.runtime.appActorBackgroundScope
import com.appactor.android.internal.runtime.launchSharedRequest
import com.appactor.android.internal.runtime.throwIfCancellation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import java.util.Locale

internal class AppActorCustomerManager(
    private val configuration: AppActorConfiguration,
    private val backendClient: AppActorBackendClient,
    private val cacheStore: AppActorCustomerCacheStore,
    private val identityStore: com.appactor.android.storage.AppActorIdentityStore,
    private val offeringsManager: AppActorOfferingsManager,
    private val offlineProductCatalogStore: AppActorOfflineProductCatalogStore,
    private val storeAdapter: AppActorStoreAdapter,
    private val dateProviderMillis: () -> Long = { AppActorClock.currentTimeMillis() },
    private val backgroundScope: CoroutineScope = appActorBackgroundScope(),
    private val receiptQueueStore: AppActorReceiptQueueStore? = null,
) {

    private val cacheLock = Any()
    private val clearGeneration = mutableMapOf<String, Long>()
    private val forcedGets = mutableMapOf<Job, String>()
    private val inFlight = linkedMapOf<String, CompletableDeferred<AppActorCustomerInfo>>()
    @Volatile
    private var lastLoadSource: AppActorDiagnosticsDataSource? = null
    private val offlineEntitlementManager = AppActorOfflineEntitlementManager(
        customerCacheStore = cacheStore,
        offlineProductCatalogStore = offlineProductCatalogStore,
        offeringsManager = offeringsManager,
        storeAdapter = storeAdapter,
        dateProviderMillis = dateProviderMillis,
        identityStore = identityStore,
        receiptQueueStore = receiptQueueStore,
    )

    suspend fun identify(): AppActorCustomerInfo {
        val resolvedAppUserId = identityStore.currentAppUserId
            ?: identityStore.ensureAppUserId()

        identityStore.setAppUserId(resolvedAppUserId)
        val response = backendClient.identify(
            AppActorIdentifyRequestDTO(
                appUserId = resolvedAppUserId,
                appVersion = appVersion(),
                sdkVersion = AppActorSDK.version,
                deviceLocale = Locale.getDefault().toLanguageTag(),
                deviceModel = Build.MODEL,
                osVersion = Build.VERSION.RELEASE,
                platformFlavor = configuration.options.platformInfo?.flavor?.trim()?.takeIf { it.isNotEmpty() },
                platformVersion = configuration.options.platformInfo?.version?.trim()?.takeIf { it.isNotEmpty() },
            )
        )
        val body = requireNotNull(response.body) { "Identify response body was null." }
        val mapped = body.toModel(productEntitlements = offeringsManager.currentProductEntitlements())
        val finalAppUserId = body.appUserId ?: resolvedAppUserId
        identityStore.setAppUserId(finalAppUserId)
        identityStore.setLastRequestId(response.requestId)
        val newer = saveEnvelope(
            appUserId = finalAppUserId,
            info = mapped,
            envelope = body.copy(appUserId = finalAppUserId),
            eTag = response.eTag,
            verified = response.signatureVerified,
            pollTtl = response.customerPollTtl,
        )
        return newer ?: mapped.copy(
            appUserId = finalAppUserId,
            verification = AppActorVerificationResult.from(response.signatureVerified),
        )
    }

    suspend fun logIn(
        currentAppUserId: String,
        newAppUserId: String? = null,
        prefetchedIdentityToken: String? = null,
    ): AppActorCustomerInfo {
        val request = AppActorLoginRequestDTO(
            currentAppUserId = currentAppUserId,
            newAppUserId = newAppUserId,
        )
        val response = if (prefetchedIdentityToken != null) {
            backendClient.login(
                request = request,
                prefetchedIdentityToken = prefetchedIdentityToken,
            )
        } else {
            backendClient.login(request = request)
        }
        val body = requireNotNull(response.body) { "Login response body was null." }
        val finalAppUserId = body.appUserId.ifBlank {
            newAppUserId ?: throw IllegalStateException("Login response did not include appUserId.")
        }
        val mapped = body.toCustomerEnvelope(finalAppUserId).toModel(
            productEntitlements = offeringsManager.currentProductEntitlements(),
        )
        // Commit the new identity and its purchase ownership together.
        val fold = if (isAnonymousAppUserId(currentAppUserId) && finalAppUserId != currentAppUserId) {
            AppActorFoldedAppUser(anonymousId = currentAppUserId, into = finalAppUserId)
        } else null
        identityStore.setAppUserId(finalAppUserId, fold)
        identityStore.setLastRequestId(response.requestId ?: body.requestId)
        val newer = saveEnvelope(
            appUserId = finalAppUserId,
            info = mapped,
            envelope = body.toCustomerEnvelope(finalAppUserId),
            eTag = response.eTag,
            verified = response.signatureVerified,
            pollTtl = response.customerPollTtl,
        )
        return newer ?: mapped.copy(
            appUserId = finalAppUserId,
            requestId = response.requestId ?: mapped.requestId,
            verification = AppActorVerificationResult.from(response.signatureVerified),
        )
    }

    suspend fun getCustomerInfo(
        appUserId: String,
        forceRefresh: Boolean = false,
        launch: LaunchProfile? = null,
    ): AppActorCustomerInfo {
        // No cache guard — always goes to network (ETag/304 handles bandwidth).
        // forceRefresh only controls: skip ETag (guarantee fresh 200) + skip in-flight dedup.
        // Never writes the identity: a fetch can outlive the session it was made for (a reset or
        // logout while it is in flight), and would then restore the previous user.
        if (forceRefresh) {
            // Cancel only this operation on clear, never the caller's own job.
            return coroutineScope {
                val job = coroutineContext.job
                val generation = synchronized(cacheLock) {
                    forcedGets[job] = appUserId
                    clearGeneration[appUserId]
                }
                try {
                    fetchCustomerInfo(appUserId, forceRefresh = true, generation)
                } finally {
                    synchronized(cacheLock) { forcedGets.remove(job) }
                }
            }
        }
        val task = synchronized(cacheLock) {
            inFlight[appUserId] ?: CompletableDeferred<AppActorCustomerInfo>().also { task ->
                inFlight[appUserId] = task
                val generation = clearGeneration[appUserId]
                val job = backgroundScope.launchSharedRequest(
                    request = task,
                    cleanup = {
                        synchronized(cacheLock) {
                            if (inFlight[appUserId] === task) inFlight.remove(appUserId)
                        }
                    },
                    block = { fetchCustomerInfo(appUserId, forceRefresh = false, generation, launch) },
                )
                task.invokeOnCompletion { if (task.isCancelled) job.cancel() }
            }
        }
        return task.await()
    }

    private suspend fun identifyLaunch(launch: LaunchProfile): AppActorBackendHttpResponse<AppActorCustomerEnvelopeDTO>? {
        val response = try {
            backendClient.identify(AppActorIdentifyRequestDTO(appUserId = launch.user, profile = launch.fields))
        } catch (error: AppActorBackendException) {
            // A separately verified GET is safe for legacy deployments and untrusted responses.
            if (error is AppActorBackendException.Decoding || error is AppActorBackendException.Signature ||
                (error is AppActorBackendException.Http && error.statusCode in setOf(400, 404, 405, 422))
            ) return null
            throw error
        }
        return response.takeIf {
            it.statusCode == 200 && it.signatureVerified && it.body?.appUserId == launch.user
        }
    }

    private suspend fun fetchCustomerInfo(
        appUserId: String,
        forceRefresh: Boolean,
        generation: Long?,
        launch: LaunchProfile? = null,
    ): AppActorCustomerInfo {
        fun checkGeneration() {
            if (clearGeneration[appUserId] != generation) throw CancellationException("Customer cache cleared")
        }
        return try {
            val eTag = cacheStore.eTag(appUserId, forceRefresh)
            val first = launch?.takeIf {
                it.user == appUserId && eTag == null && !forceRefresh && identityStore.currentAppUserId == appUserId
            }?.let { identifyLaunch(it) }
            val response = first ?: backendClient.getCustomer(appUserId, eTag)
            synchronized(cacheLock) {
                checkGeneration()
                if (!response.isNotModified) {
                    val info = processFreshResponse(appUserId, response)
                    if (first?.body?.profileQueued == true) launch?.queued = true
                    return info
                }
                // A 304 only validates the representation sent with this request.
                val current = cacheStore.load(appUserId)
                val cached = if (eTag != null && current?.eTag == eTag) {
                    cacheStore.handleNotModified(appUserId, response.eTag, response.customerPollTtl?.coerceIn(300L, 86400L))
                } else current
                if (cached != null) {
                    val decoded = decodeCachedCustomer(appUserId, cached.payload)
                    lastLoadSource = AppActorDiagnosticsDataSource.Cache
                    return decoded.copy(
                        requestId = response.requestId ?: decoded.requestId,
                        verification = cached.verification,
                    )
                }
                cacheStore.clear(appUserId)
            }
            val retry = backendClient.getCustomer(appUserId, eTag = null)
            synchronized(cacheLock) {
                checkGeneration()
                processFreshResponse(appUserId, retry)
            }
        } catch (throwable: Throwable) {
            // A cancelled fetch is not answered from the cache.
            throwIfCancellation(throwable)
            synchronized(cacheLock) { checkGeneration() }
            val fallback = if (!forceRefresh) {
                cacheStore.load(appUserId)
                    ?.takeIf {
                        (shouldFallbackToCache(throwable) || throwable is IllegalStateException) &&
                            it.payload.isNotBlank() &&
                            isWithinOfflineGrace(it.cachedAtMillis)
                    }
                    ?.let {
                        val decoded = decodeCachedCustomer(appUserId, it.payload)
                        decoded.copy(verification = it.verification)
                    }
            } else {
                null
            }
            if (fallback != null) {
                lastLoadSource = AppActorDiagnosticsDataSource.Cache
                return fallback
            }
            throw throwable
        }
    }

    fun cachedInfo(appUserId: String): AppActorCustomerInfo? {
        val cached = cacheStore.load(appUserId)
            ?.takeIf { it.payload.isNotBlank() && isWithinOfflineGrace(it.cachedAtMillis) }
            ?: return null
        return runCatching {
            decodeCachedCustomer(appUserId, cached.payload).copy(verification = cached.verification)
        }.getOrNull()
    }

    fun lastLoadSource(): AppActorDiagnosticsDataSource? = lastLoadSource

    fun seedEnvelope(
        appUserId: String,
        envelope: AppActorCustomerEnvelopeDTO,
        eTag: String?,
        verified: Boolean,
        productEntitlements: Map<String, List<String>>,
    ): AppActorCustomerInfo {
        // The response is authoritative even if the cache is full or unavailable.
        val info = envelope.toModel(productEntitlements).copy(verification = AppActorVerificationResult.from(verified))
        try {
            saveEnvelope(appUserId, envelope, eTag, verified, info)?.let { return it }
        } catch (failure: Exception) {
            throwIfCancellation(failure)
            com.appactor.android.internal.logging.AppActorLogger.warn("Could not cache the accepted purchase response")
        }
        return info
    }

    fun resetFreshness(appUserId: String) {
        cacheStore.resetFreshness(appUserId)
    }

    internal fun recordMutation(appUserId: String) {
        synchronized(cacheLock) {
            cancelInFlightAndBumpGenerationLocked(appUserId)
            cacheStore.resetFreshness(appUserId)
        }
    }

    internal fun currentGeneration(appUserId: String): Long =
        synchronized(cacheLock) { clearGeneration[appUserId] ?: 0L }

    internal fun isGenerationCurrent(appUserId: String, generation: Long): Boolean =
        synchronized(cacheLock) { (clearGeneration[appUserId] ?: 0L) == generation }

    internal fun replaceCacheWithFallback(
        appUserId: String,
        envelope: AppActorCustomerEnvelopeDTO,
        verified: Boolean,
    ) {
        synchronized(cacheLock) {
            cancelInFlightAndBumpGenerationLocked(appUserId)
            cacheStore.clear(appUserId)
            val info = envelope.toModel(productEntitlements = offeringsManager.currentProductEntitlements())
                .copy(verification = AppActorVerificationResult.from(verified))
            cacheStore.save(
                appUserId = appUserId,
                payload = AppActorBackendJson.instance.encodeToString(envelope.copy(appUserId = appUserId)),
                eTag = null,
                verified = verified,
                customerPollTtl = (envelope.recommendedRefreshSeconds ?: defaultPollSeconds(appUserId, info))
                    .coerceIn(300L, 86400L),
            )
            cacheStore.resetFreshness(appUserId)
            lastLoadSource = AppActorDiagnosticsDataSource.Network
        }
    }

    fun clearCache(appUserId: String) = invalidateCustomerInfoCache(appUserId)

    internal fun invalidateCustomerInfoCache(appUserId: String) {
        synchronized(cacheLock) {
            cancelInFlightAndBumpGenerationLocked(appUserId)
            cacheStore.clear(appUserId)
            lastLoadSource = null
        }
    }

    private fun cancelInFlightAndBumpGenerationLocked(appUserId: String) {
        clearGeneration[appUserId] = (clearGeneration[appUserId] ?: 0L) + 1
        inFlight.remove(appUserId)?.cancel()
        forcedGets.filterValues { it == appUserId }.keys.forEach { it.cancel() }
    }

    fun isCustomerCacheFresh(appUserId: String): Boolean {
        val cached = cacheStore.load(appUserId) ?: return false
        if (cached.freshnessReset || cached.verification != AppActorVerificationResult.Verified) return false
        val info = runCatching { decodeCachedCustomer(appUserId, cached.payload) }.getOrNull() ?: return false
        if (info.appUserId != appUserId) return false
        val ttl = cached.customerPollTtl ?: defaultPollSeconds(appUserId, info)
        val age = dateProviderMillis() - cached.cachedAtMillis
        return age in -AppActorOfflineEntitlementManager.MAX_CLOCK_BACKWARD_DRIFT_MILLIS until ttl.coerceIn(300L, 86400L) * 1000L
    }

    suspend fun activeEntitlementKeysOffline(appUserId: String): Set<String> {
        return offlineEntitlementManager.activeEntitlementKeysOffline(appUserId)
    }

    internal suspend fun offlineEntitlementSnapshot(
        appUserId: String,
        preloadedActivePurchases: List<AppActorStorePurchase>? = null,
    ): AppActorOfflineEntitlementSnapshot =
        offlineEntitlementManager.offlineEntitlementSnapshot(appUserId, preloadedActivePurchases)

    private fun decodeCachedCustomer(
        appUserId: String,
        payload: String,
    ): AppActorCustomerInfo {
        val envelope = AppActorBackendJson.instance.decodeFromString<AppActorCustomerEnvelopeDTO>(payload)
        return envelope.toModel(productEntitlements = offeringsManager.currentProductEntitlements())
            .copy(
                appUserId = envelope.appUserId ?: appUserId,
            )
    }

    private fun saveEnvelope(
        appUserId: String,
        envelope: AppActorCustomerEnvelopeDTO,
        eTag: String?,
        verified: Boolean,
        info: AppActorCustomerInfo,
        pollTtl: Long? = null,
    ): AppActorCustomerInfo? = synchronized(cacheLock) {
        val current = cacheStore.load(appUserId)?.let { cached ->
            runCatching { decodeCachedCustomer(appUserId, cached.payload).copy(verification = cached.verification) }
                .getOrNull()
        }
        if (current != null && info.copy(appUserId = appUserId).isSnapshotOlderThan(current)) {
            lastLoadSource = AppActorDiagnosticsDataSource.Cache
            return@synchronized current
        }
        cacheStore.save(
            appUserId = appUserId,
            payload = AppActorBackendJson.instance.encodeToString(envelope),
            eTag = eTag,
            verified = verified,
            customerPollTtl = (pollTtl ?: envelope.recommendedRefreshSeconds ?: defaultPollSeconds(appUserId, info))
                .coerceIn(300L, 86400L),
        )
        lastLoadSource = AppActorDiagnosticsDataSource.Network
        null
    }

    private fun processFreshResponse(
        appUserId: String,
        response: AppActorBackendHttpResponse<AppActorCustomerEnvelopeDTO>,
    ): AppActorCustomerInfo {
        val body = requireNotNull(response.body) { "Customer response body was null." }
        val info = body.toModel(productEntitlements = offeringsManager.currentProductEntitlements())
            .copy(
                appUserId = body.appUserId ?: appUserId,
                requestId = response.requestId ?: body.requestId,
                verification = AppActorVerificationResult.from(response.signatureVerified),
            )
        return saveEnvelope(
            appUserId = appUserId,
            envelope = body.copy(appUserId = info.appUserId),
            eTag = response.eTag,
            verified = response.signatureVerified,
            pollTtl = response.customerPollTtl,
            info = info,
        ) ?: info
    }

    private fun appVersion(): String? {
        return runCatching {
            val packageManager = configuration.applicationContext.packageManager
            val packageName = configuration.applicationContext.packageName
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull()
    }

    private fun defaultPollSeconds(appUserId: String, info: AppActorCustomerInfo): Long {
        val frequent = !isAnonymousAppUserId(appUserId) || info.activeEntitlements.isNotEmpty() ||
            info.subscriptions.values.any { it.status in setOf("grace", "grace_period", "billing_retry") }
        return if (frequent) 300L else 21600L
    }

    private fun isWithinOfflineGrace(cachedAtMillis: Long): Boolean {
        val ageMillis = dateProviderMillis() - cachedAtMillis
        return ageMillis in -AppActorOfflineEntitlementManager.MAX_CLOCK_BACKWARD_DRIFT_MILLIS..
            AppActorOfflineEntitlementManager.CUSTOMER_CACHE_TTL_MILLIS
    }

}

private fun AppActorLoginResponseDTO.toCustomerEnvelope(appUserId: String): AppActorCustomerEnvelopeDTO {
    return AppActorCustomerEnvelopeDTO(
        requestDate = requestDate,
        requestDateMs = requestDateMs,
        requestId = requestId,
        appUserId = appUserId,
        customer = customer,
    )
}
