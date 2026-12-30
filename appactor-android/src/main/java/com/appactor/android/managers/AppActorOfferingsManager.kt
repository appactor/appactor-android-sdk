package com.appactor.android.managers

import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.internal.AppActorClock
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.client.toAppActorError
import com.appactor.android.backend.dto.AppActorOfferingDTO
import com.appactor.android.backend.dto.AppActorOfferingsEnvelopeDTO
import com.appactor.android.backend.dto.AppActorPackageDTO
import com.appactor.android.backend.dto.AppActorProductReferenceDTO
import com.appactor.android.backend.dto.normalizedPackageLookupKey
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.billing.AppActorStoreProduct
import com.appactor.android.billing.AppActorStoreProductRequest
import com.appactor.android.cache.AppActorCachedValue
import com.appactor.android.cache.AppActorOfflineProductCatalog
import com.appactor.android.cache.AppActorOfflineProductCatalogStore
import com.appactor.android.cache.AppActorOfferingsCacheStore
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.internal.runtime.appActorBackgroundScope
import com.appactor.android.internal.runtime.forSharedAwaiters
import com.appactor.android.internal.runtime.launchSharedRequest
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.models.AppActorDiagnosticsDataSource
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorVerificationResult
import com.appactor.android.models.AppActorMetadata
import com.appactor.android.models.AppActorOffering
import com.appactor.android.models.AppActorOfferings
import com.appactor.android.models.AppActorPackage
import com.appactor.android.models.AppActorPackageType
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.isOneTime
import com.appactor.android.models.AppActorStore
import com.appactor.android.models.appActorStoreLookupProductId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.util.Locale

internal data class AppActorPlayPricesMetrics(
    val durationMs: Long,
    val requestedCount: Int,
    val resolvedCount: Int,
    val source: AppActorDiagnosticsDataSource,
)

internal class AppActorOfferingsManager(
    private val backendClient: AppActorBackendClient,
    private val cacheStore: AppActorOfferingsCacheStore,
    private val offlineProductCatalogStore: AppActorOfflineProductCatalogStore,
    private val storeAdapter: AppActorStoreAdapter,
    private val backgroundScope: CoroutineScope = appActorBackgroundScope(),
    private val dateProviderMillis: () -> Long = { AppActorClock.currentTimeMillis() },
    private val elapsedRealtimeProviderMillis: () -> Long = { AppActorClock.elapsedRealtimeMillis() },
) {

    private val stateMutex = Mutex()
    @Volatile
    private var cachedOfferings: AppActorOfferings? = null
    private var cachedAtMillis: Long? = null
    private var cachedAtElapsedMillis: Long? = null
    // The ETag of the entry cachedOfferings was built from; null for the bundled fallback.
    private var cachedETag: String? = null
    private var cachedLocales: List<String> = emptyList()
    @Volatile
    private var isBackground: Boolean = false
    private var inFlight: CompletableDeferred<AppActorOfferings>? = null
    private var forcedInFlight: CompletableDeferred<AppActorOfferings>? = null
    private var diskEnrichment: CompletableDeferred<AppActorOfferings>? = null
    private var cacheGeneration: Long = 0
    @Volatile
    private var lastLoadSource: AppActorDiagnosticsDataSource? = null
    @Volatile
    private var fallbackDTO: AppActorOfferingsEnvelopeDTO? = null
    @Volatile
    internal var onPlayPricesEnriched: ((AppActorPlayPricesMetrics) -> Unit)? = null

    suspend fun getOfferings(
        forceRefresh: Boolean = false,
    ): AppActorOfferings {
        val request = stateMutex.withLock {
            if (forceRefresh) {
                // Never coalesce a forced checkout refresh onto a non-forced/304/disk request.
                forcedInFlight?.let { return@withLock it }
                return@withLock startFetchLocked(forceRefresh = true)
            }
            suitableInMemoryCacheLocked()?.let { cached ->
                lastLoadSource = AppActorDiagnosticsDataSource.Cache
                if (!isMemoryCacheFreshLocked() && inFlight == null) startFetchLocked(false)
                return cached
            }
            inFlight?.let { return@withLock it }
            val (disk, seed) = withContext(Dispatchers.IO) {
                val loaded = loadCachedPayloadForImmediateReturnLocked() ?: return@withContext null to null
                loaded to runCatching { seedOf(loaded) }.getOrNull()
            }
            if (disk != null) {
                if (seed != null) return@withLock startDiskEnrichmentLocked(seed, disk)
                withContext(Dispatchers.IO) { cacheStore.clear() }
            }
            startFetchLocked(false)
        }
        return request.await()
    }

    private fun startDiskEnrichmentLocked(
        seed: OfferingsSeed,
        disk: AppActorCachedValue,
    ): CompletableDeferred<AppActorOfferings> {
        val generation = cacheGeneration
        val request = CompletableDeferred<AppActorOfferings>()
        inFlight = request
        diskEnrichment = request
        launchRequest(request) {
            try {
                enrichAndCache(seed, generation, request)
            } finally {
                stateMutex.withLock {
                    if (inFlight === request && !disk.isFresh()) startFetchLocked(false)
                }
            }
        }
        return request
    }

    suspend fun prefetchForBootstrap(): AppActorDiagnosticsDataSource? {
        val action = stateMutex.withLock {
            val (disk, seed) = withContext(Dispatchers.IO) {
                val loaded = loadCachedPayloadForImmediateReturnLocked() ?: return@withContext null to null
                loaded to runCatching { seedOf(loaded) }.getOrNull()
            }
            if (disk != null && seed != null) {
                withContext(Dispatchers.IO) {
                    offlineProductCatalogStore.save(seed.dto.toOfflineProductCatalog())
                }
                lastLoadSource = AppActorDiagnosticsDataSource.Cache
                if (inFlight == null && (!disk.isFresh() || suitableInMemoryCacheLocked() == null)) {
                    startDiskEnrichmentLocked(seed, disk)
                }
                return@withLock BootstrapPrefetchAction.Skip(AppActorDiagnosticsDataSource.Cache)
            }
            if (isMemoryCacheFreshLocked() && cachedOfferings?.all?.isNotEmpty() == true) {
                return@withLock BootstrapPrefetchAction.Skip(
                    lastLoadSource ?: AppActorDiagnosticsDataSource.Cache
                )
            }

            inFlight?.let { existing ->
                return@withLock BootstrapPrefetchAction.Await(existing, lastLoadSource)
            }

            val request = CompletableDeferred<AppActorOfferings>()
            inFlight = request
            BootstrapPrefetchAction.Execute(request, cacheGeneration)
        }

        return when (action) {
            is BootstrapPrefetchAction.Skip -> action.source
            is BootstrapPrefetchAction.Await -> {
                runCatching { action.deferred.await() }
                action.source ?: lastLoadSource
            }

            is BootstrapPrefetchAction.Execute -> {
                try {
                    val seed = fetchBootstrapSeed()
                    stateMutex.withLock {
                        if (cacheGeneration == action.generation) {
                            offlineProductCatalogStore.save(seed.dto.toOfflineProductCatalog())
                            lastLoadSource = seed.source
                        }
                    }
                    launchBootstrapEnrichment(
                        request = action.request,
                        seed = seed,
                        generation = action.generation,
                    )
                    seed.source
                } catch (throwable: Throwable) {
                    // Cleared first, so a call made once the request fails starts its own fetch.
                    withContext(NonCancellable) { clearInFlight(action.request) }
                    action.request.completeExceptionally(throwable.forSharedAwaiters())
                    throwIfCancellation(throwable)
                    AppActorLogger.debug("Bootstrap offerings prefetch failed: ${throwable.message}")
                    null
                }
            }
        }
    }

    /** Starts a fetch every caller shares, as the inFlight request. Under stateMutex. */
    private fun startFetchLocked(forceRefresh: Boolean): CompletableDeferred<AppActorOfferings> {
        val generation = cacheGeneration
        return CompletableDeferred<AppActorOfferings>().also { request ->
            inFlight = request
            if (forceRefresh) forcedInFlight = request
            launchRequest(request) { fetchOfferings(forceRefresh, generation) }
        }
    }

    private fun loadCachedPayloadForImmediateReturnLocked(): AppActorCachedValue? {
        val cachedValue = cacheStore.loadLocaleCompatible(currentLocales()) ?: return null
        if (cachedValue.cachedAtMillis <= 0L) return null
        return cachedValue
    }

    private fun AppActorCachedValue.isFresh(): Boolean {
        if (freshnessReset) return false
        val wallAge = dateProviderMillis() - cachedAtMillis
        return wallAge in 0L until FOREGROUND_TTL_MILLIS
    }

    fun cached(): AppActorOfferings? = cachedOfferings

    fun lastLoadSource(): AppActorDiagnosticsDataSource? = lastLoadSource

    internal suspend fun awaitInFlightForTests() {
        val current = stateMutex.withLock { inFlight } ?: return
        runCatching { current.await() }
    }

    fun setBackground(isBackground: Boolean) {
        this.isBackground = isBackground
    }

    suspend fun clearCache() {
        stateMutex.withLock {
            cacheGeneration += 1
            inFlight?.cancel()
            inFlight = null
            forcedInFlight?.cancel()
            forcedInFlight = null
            diskEnrichment = null
            cachedOfferings = null
            cachedAtMillis = null
            cachedAtElapsedMillis = null
            cachedETag = null
            cachedLocales = emptyList()
            lastLoadSource = null
        }
        withContext(Dispatchers.IO) {
            cacheStore.clear()
            offlineProductCatalogStore.clear()
        }
    }

    fun setFallbackOfferings(dto: AppActorOfferingsEnvelopeDTO) {
        this.fallbackDTO = dto
    }

    fun currentProductEntitlements(): Map<String, List<String>> {
        cachedOfferings?.productEntitlements?.takeIf { it.isNotEmpty() }?.let { return it }
        cachedPayloadOfflineProductCatalog()
            ?.productEntitlements
            ?.takeIf { it.isNotEmpty() }
            ?.let { return it }
        offlineProductCatalogStore.load()
            ?.productEntitlements
            ?.takeIf { it.isNotEmpty() }
            ?.let { return it }
        return emptyMap()
    }

    fun currentOneTimeProductType(productId: String): AppActorProductType? {
        if (productId.isBlank()) return null
        cachedOfferings
            ?.toOfflineProductCatalog()
            ?.oneTimeProductType(productId)
            ?.let { return it }
        cachedPayloadOfflineProductCatalog()
            ?.oneTimeProductType(productId)
            ?.let { return it }
        offlineProductCatalogStore.load()
            ?.oneTimeProductType(productId)
            ?.let { return it }
        return null
    }

    private fun cachedPayloadOfflineProductCatalog(): AppActorOfflineProductCatalog? {
        val payload = cacheStore.load()?.payload ?: return null
        return runCatching {
            AppActorBackendJson.instance
                .decodeFromString<AppActorOfferingsEnvelopeDTO>(payload)
                .toOfflineProductCatalog()
        }.getOrNull()
    }

    // MARK: - Internal

    private suspend fun fetchOfferings(forceRefresh: Boolean, generation: Long): AppActorOfferings {
        val requestLocales = currentLocales()
        return try {
            val validator = if (forceRefresh) null else cacheStore.loadLocaleCompatible(requestLocales)
            val sentETag = validator?.eTag
            var response = requestOfferings(validator)
            if (response.isNotModified) {
                val cachedValue = cacheStore.handleNotModified(
                    rotatedETag = response.eTag, currentLocales = requestLocales,
                ) ?: cacheStore.loadLocaleCompatible(requestLocales)
                if (!forceRefresh) {
                    memoryConfirmedBy(sentETag, cachedValue?.eTag, requestLocales, generation)?.let { return it }
                }
                offeringsWithoutPayload(cachedValue, generation, forceRefresh = forceRefresh)?.let { return it }
                cacheStore.clear()
                response = requestOfferings(null)
            }
            enrichAndCache(saveFreshSeed(response, requestLocales), generation, forceRefresh = forceRefresh)
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            if (!shouldFallbackToCache(throwable)) {
                throw throwable.toAppActorError("Failed to fetch offerings.")
            }
            offeringsWithoutPayload(cacheStore.loadLocaleCompatible(requestLocales), generation, forceRefresh = forceRefresh)
                ?: throw throwable.toAppActorError("Failed to fetch offerings.")
        }
    }

    /**
     * Offerings when the backend sent no payload to use: [cachedValue], else the offerings in memory
     * (though built from an older entry), else the bundled fallback; null without any of them.
     */
    private suspend fun offeringsWithoutPayload(
        cachedValue: AppActorCachedValue?,
        generation: Long,
        forceRefresh: Boolean = false,
    ): AppActorOfferings? {
        if (cachedValue != null) {
            try {
                return enrichAndCache(seedOf(cachedValue), generation, forceRefresh = forceRefresh)
            } catch (e: Exception) {
                throwIfCancellation(e)
            }
        }
        if (forceRefresh) return null
        stateMutex.withLock {
            suitableInMemoryCacheLocked()?.let { memory ->
                lastLoadSource = AppActorDiagnosticsDataSource.Cache
                return memory
            }
        }
        return fallbackDTO?.let { enrichAndCache(fallbackSeed(it), generation, forceRefresh = false) }
    }

    private suspend fun requestOfferings(validator: AppActorCachedValue?) =
        backendClient.getOfferings(validator?.eTag, validator?.bodySha256)

    private suspend fun fetchBootstrapSeed(): OfferingsSeed {
        val requestLocales = currentLocales()
        return try {
            var response = requestOfferings(cacheStore.loadLocaleCompatible(requestLocales))
            if (response.isNotModified) {
                val cached = cacheStore.handleNotModified(
                    rotatedETag = response.eTag, currentLocales = requestLocales,
                ) ?: cacheStore.loadLocaleCompatible(requestLocales)
                cached?.let { return seedOf(it) }
                fallbackDTO?.let { return fallbackSeed(it) }
                cacheStore.clear()
                response = requestOfferings(null)
            }
            saveFreshSeed(response, requestLocales)
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            if (!shouldFallbackToCache(throwable)) {
                throw throwable.toAppActorError("Failed to fetch offerings.")
            }
            cacheStore.loadLocaleCompatible(requestLocales)?.let(::seedOf)
                ?: fallbackDTO?.let(::fallbackSeed)
                ?: throw throwable.toAppActorError("Failed to fetch offerings.")
        }
    }

    private fun saveFreshSeed(
        response: com.appactor.android.backend.client.AppActorBackendHttpResponse<AppActorOfferingsEnvelopeDTO>,
        requestLocales: List<String>,
    ): OfferingsSeed {
        val body = requireNotNull(response.body) { "Offerings response body was null." }
        cacheStore.save(
            payload = AppActorBackendJson.instance.encodeToString(body),
            eTag = response.eTag,
            verified = response.signatureVerified,
            bodySha256 = response.bodySha256,
            preferredLocales = requestLocales,
        )
        return OfferingsSeed(
            dto = body,
            cachedAtMillis = dateProviderMillis(),
            cachedAtElapsedMillis = elapsedRealtimeProviderMillis(),
            source = AppActorDiagnosticsDataSource.Network,
            verification = AppActorVerificationResult.from(response.signatureVerified),
            eTag = response.eTag,
        )
    }

    private fun isMemoryCacheFreshLocked(): Boolean {
        val cachedAt = cachedAtMillis ?: return false
        val ttl = if (isBackground) BACKGROUND_TTL_MILLIS else FOREGROUND_TTL_MILLIS
        // Require both monotonic elapsed age and wall-clock age to stay in [0, ttl) so a backward
        // wall-clock jump cannot extend a stale in-memory cache (and tests advancing wall clock still expire it).
        val cachedAtElapsed = cachedAtElapsedMillis
        if (cachedAtElapsed != null && elapsedRealtimeProviderMillis() - cachedAtElapsed !in 0L until ttl) {
            return false
        }
        if (dateProviderMillis() - cachedAt !in 0L until ttl) return false
        return cachedLocales == currentLocales()
    }

    private fun suitableInMemoryCacheLocked(): AppActorOfferings? {
        return cachedOfferings?.takeIf { cachedLocales == currentLocales() }
    }

    private fun currentLocales(): List<String> =
        listOf(Locale.getDefault().toLanguageTag())

    private fun launchBootstrapEnrichment(
        request: CompletableDeferred<AppActorOfferings>,
        seed: OfferingsSeed,
        generation: Long,
    ) {
        launchRequest(request) { enrichAndCache(seed, generation) }
    }

    /** Runs [block] in the background for every caller of [request], clearing it from inFlight first. */
    private fun launchRequest(
        request: CompletableDeferred<AppActorOfferings>,
        block: suspend () -> AppActorOfferings,
    ) {
        backgroundScope.launchSharedRequest(
            request = request,
            cleanup = { clearInFlight(request) },
            block = block,
        )
    }

    private suspend fun clearInFlight(request: CompletableDeferred<AppActorOfferings>) {
        stateMutex.withLock {
            if (inFlight === request) inFlight = null
            if (forcedInFlight === request) forcedInFlight = null
            if (diskEnrichment === request) diskEnrichment = null
        }
    }

    private fun seedOf(cachedValue: AppActorCachedValue): OfferingsSeed {
        val now = dateProviderMillis()
        val wallAge = now - cachedValue.cachedAtMillis
        val isWallFresh = !cachedValue.freshnessReset && wallAge in 0L until FOREGROUND_TTL_MILLIS
        val anchoredElapsed = if (isWallFresh) elapsedRealtimeProviderMillis() - wallAge else null
        return OfferingsSeed(
            dto = AppActorBackendJson.instance.decodeFromString<AppActorOfferingsEnvelopeDTO>(cachedValue.payload),
            cachedAtMillis = if (isWallFresh) cachedValue.cachedAtMillis else 0L,
            source = AppActorDiagnosticsDataSource.Cache,
            verification = cachedValue.verification,
            eTag = cachedValue.eTag,
            cachedAtElapsedMillis = anchoredElapsed,
        )
    }

    // Stamped 0L (epoch): stale at once, so the next call goes to the backend instead of serving
    // the bundled offerings for a whole TTL.
    private fun fallbackSeed(dto: AppActorOfferingsEnvelopeDTO): OfferingsSeed =
        OfferingsSeed(dto = dto, cachedAtMillis = 0L, source = AppActorDiagnosticsDataSource.Cache)

    /**
     * The offerings in memory, with their freshness restarted, when a 304 for [sentETag] confirms
     * the entry they were built from. Null otherwise: a 200 whose enrichment failed leaves memory
     * on the previous payload while disk already holds the new one and sends its ETag.
     */
    private suspend fun memoryConfirmedBy(
        sentETag: String?,
        confirmedETag: String?,
        requestLocales: List<String>,
        generation: Long,
    ): AppActorOfferings? = stateMutex.withLock {
        val offerings = cachedOfferings
        // The locales too: the backend isn't sent them, so another locale's entry can share the ETag.
        if (offerings == null || sentETag == null || cachedETag != sentETag ||
            cachedLocales != requestLocales || cacheGeneration != generation
        ) {
            return@withLock null
        }
        cachedAtMillis = dateProviderMillis()
        cachedAtElapsedMillis = elapsedRealtimeProviderMillis()
        // The entry's ETag as the 304 left it, which the next request sends.
        cachedETag = confirmedETag ?: sentETag
        lastLoadSource = AppActorDiagnosticsDataSource.Cache
        offerings
    }

    private suspend fun enrichAndCache(
        seed: OfferingsSeed,
        generation: Long,
        diskRequest: CompletableDeferred<AppActorOfferings>? = null,
        forceRefresh: Boolean = false,
    ): AppActorOfferings {
        val enriched = enrich(seed.dto, forceRefresh = forceRefresh)
        val offerings = enriched.offerings.copy(verification = seed.verification)
        var didCache = false
        stateMutex.withLock {
            if (cacheGeneration == generation && (diskRequest == null || diskRequest === inFlight)) {
                offlineProductCatalogStore.save(offerings.toOfflineProductCatalog())
                cachedOfferings = offerings
                cachedAtMillis = seed.cachedAtMillis
                cachedAtElapsedMillis = seed.cachedAtElapsedMillis
                cachedETag = seed.eTag
                cachedLocales = currentLocales()
                lastLoadSource = seed.source
                didCache = true
            }
        }
        if (didCache) {
            onPlayPricesEnriched?.invoke(
                AppActorPlayPricesMetrics(
                    durationMs = enriched.playDurationMs,
                    requestedCount = enriched.requestedCount,
                    resolvedCount = enriched.resolvedCount,
                    source = seed.source,
                )
            )
        }
        return offerings
    }

    private suspend fun enrich(
        dto: AppActorOfferingsEnvelopeDTO,
        forceRefresh: Boolean = false,
    ): EnrichResult {
        val sourceOfferings = linkedMapOf<String, AppActorOfferingDTO>().apply {
            dto.data.offerings.forEach { offering -> put(offering.id, offering) }
            dto.data.currentOffering?.let { offering -> put(offering.id, offering) }
        }.values.toList()

        val productRequests = sourceOfferings
            .flatMap { offering ->
                offering.packages.flatMap { packageDTO ->
                    packageDTO.playStoreProducts().map { product ->
                        product.toStoreRequest(packageDTO.packageType)
                    }
                }
            }
            .distinctBy { it.cacheKey() }

        // Key each product by the request it was resolved for (see sourceRequest), so every
        // package shows what its own request resolved to.
        val playStartNanos = System.nanoTime()
        val rawResolvedProducts = if (forceRefresh) {
            storeAdapter.queryProductDetails(productRequests, forceRefresh = true)
        } else {
            storeAdapter.queryProductDetails(productRequests)
        }
        val playDurationMs = maxOf(0L, (System.nanoTime() - playStartNanos) / 1_000_000)
        val resolvedProducts = rawResolvedProducts
            .associateBy { product -> product.sourceRequest?.cacheKey() ?: product.cacheKey() }
        val droppedPackageRefs = linkedSetOf<String>()

        val offeringPairs = sourceOfferings.mapNotNull { offeringDTO ->
            val packages = offeringDTO.packages.mapNotNull { packageDTO ->
                packageDTO.toEnrichedPackage(resolvedProducts, offeringId = offeringDTO.id) ?: run {
                    val playRefs = packageDTO.playStoreProducts()
                    if (playRefs.isNotEmpty()) {
                        val packageRefs = playRefs.map { product -> product.logDescriptor(packageDTO.packageType) }
                        droppedPackageRefs += packageRefs
                        AppActorLogger.warn(
                            "[Offerings] Dropped package id=${packageDTO.id} offeringId=${offeringDTO.id} " +
                                "because no Play product matched refs=${packageRefs.joinToString("; ")}"
                        )
                    }
                    null
                }
            }
            if (packages.isEmpty()) {
                if (offeringDTO.packages.any { packageDTO -> packageDTO.playStoreProducts().isNotEmpty() }) {
                    AppActorLogger.warn(
                        "[Offerings] Dropped offering id=${offeringDTO.id} because all Play-backed packages were unresolved."
                    )
                }
                null
            } else {
                AppActorOffering(
                    id = offeringDTO.id,
                    displayName = offeringDTO.displayName ?: offeringDTO.id,
                    isCurrent = offeringDTO.isCurrent,
                    lookupKey = offeringDTO.lookupKey,
                    metadata = offeringDTO.metadata.toMetadata(),
                    packages = packages,
                )
            }
        }

        val allOfferings = linkedMapOf<String, AppActorOffering>().apply {
            offeringPairs.forEach { offering -> put(offering.offeringKey, offering) }
        }
        val currentOfferingId = dto.data.currentOffering?.id
        val currentOffering = currentOfferingId?.let { targetId ->
            allOfferings.values.firstOrNull { it.id == targetId }
        } ?: allOfferings.values.firstOrNull { it.isCurrent }

        if (allOfferings.isEmpty() && productRequests.isNotEmpty()) {
            val unresolvedSummary = droppedPackageRefs.ifEmpty {
                productRequests.map { request -> request.logDescriptor() }.toSet()
            }.joinToString("; ")
            AppActorLogger.error(
                "[Offerings] All Play-backed offerings were dropped during enrichment. unresolved=$unresolvedSummary"
            )
            throw AppActorError.StoreProductsMissing(
                "Failed to resolve Play product details for $unresolvedSummary"
            )
        }

        if (currentOfferingId != null && currentOffering == null && allOfferings.isNotEmpty()) {
            AppActorLogger.warn(
                "[Offerings] Current offering id=$currentOfferingId was dropped during enrichment. " +
                    "Remaining offerings=${allOfferings.keys.joinToString(",")}"
            )
        }

        return EnrichResult(
            offerings = AppActorOfferings(
                current = currentOffering,
                all = allOfferings,
                productEntitlements = dto.data.productEntitlements,
            ),
            playDurationMs = playDurationMs,
            requestedCount = productRequests.size,
            resolvedCount = resolvedProducts.size,
        )
    }

    private fun AppActorPackageDTO.toEnrichedPackage(
        resolvedProducts: Map<String, AppActorStoreProduct>,
        offeringId: String,
    ): AppActorPackage? {
        val selected = products
            .filter { AppActorStore.fromWireValue(it.store) == AppActorStore.PlayStore }
            .mapNotNull { product ->
                val request = product.toStoreRequest(packageType)
                resolvedProducts[request.cacheKey()]?.let { resolved ->
                    product to resolved
                }
            }
            .firstOrNull()
            ?: return null

        val productRef = selected.first
        val resolved = selected.second
        val resolvedPackageType = AppActorPackageType.fromServerValue(packageType)
        val customTypeIdentifier = if (resolvedPackageType == AppActorPackageType.Custom) packageType else null

        return AppActorPackage(
            id = id,
            packageType = resolvedPackageType,
            customTypeIdentifier = customTypeIdentifier,
            store = AppActorStore.PlayStore,
            productId = productRef.productId,
            storeProductId = productRef.storeLookupProductId(),
            productType = resolved.productType,
            basePlanId = resolved.basePlanId,
            offerId = resolved.offerId,
            localizedPriceString = resolved.localizedPrice,
            price = resolved.priceAmountMicros?.div(1_000_000.0),
            currencyCode = resolved.currencyCode,
            displayName = displayName,
            productName = resolved.displayName ?: productRef.displayName,
            productDescription = resolved.description,
            metadata = metadata.toMetadata(),
            tokenAmount = tokenAmount,
            position = position,
            offeringId = offeringId,
            pricingPhases = resolved.pricingPhases,
            lookupKey = lookupKey.normalizedPackageLookupKey(),
        )
    }

    private fun AppActorStoreProduct.cacheKey(): String {
        return listOf(productType.name, productId, basePlanId.orEmpty(), offerId.orEmpty()).joinToString("|")
    }

    private fun AppActorStoreProductRequest.cacheKey(): String {
        return listOf(productType.name, productId, basePlanId.orEmpty(), offerId.orEmpty()).joinToString("|")
    }

    private fun AppActorProductReferenceDTO.cacheKey(): String {
        val resolvedType = resolvedProductType(packageType = null)
        return listOf(resolvedType.name, storeLookupProductId(), basePlanId.orEmpty(), offerId.orEmpty()).joinToString("|")
    }

    private fun AppActorPackageDTO.playStoreProducts(): List<AppActorProductReferenceDTO> {
        return products.filter { AppActorStore.fromWireValue(it.store) == AppActorStore.PlayStore }
    }

    private fun AppActorProductReferenceDTO.toStoreRequest(
        packageType: String?,
    ): AppActorStoreProductRequest {
        return AppActorStoreProductRequest(
            productId = storeLookupProductId(),
            productType = resolvedProductType(packageType),
            basePlanId = basePlanId,
            offerId = offerId,
        )
    }

    private fun AppActorProductReferenceDTO.resolvedProductType(
        packageType: String?,
    ): AppActorProductType {
        val packageKind = AppActorPackageType.fromServerValue(packageType)
        return when {
            productType == AppActorProductType.NonRenewingSubscription.wireValue -> AppActorProductType.NonRenewingSubscription
            !basePlanId.isNullOrBlank() || !offerId.isNullOrBlank() -> AppActorProductType.Subscription
            packageKind == AppActorPackageType.Weekly ||
                packageKind == AppActorPackageType.Monthly ||
                packageKind == AppActorPackageType.TwoMonth ||
                packageKind == AppActorPackageType.ThreeMonth ||
                packageKind == AppActorPackageType.SixMonth ||
                packageKind == AppActorPackageType.Annual -> AppActorProductType.Subscription
            packageKind == AppActorPackageType.Lifetime -> AppActorProductType.NonConsumable
            packageKind == AppActorPackageType.Consumable -> AppActorProductType.Consumable
            else -> AppActorProductType.fromWireValue(productType)
        }
    }

    private fun AppActorProductReferenceDTO.logDescriptor(
        packageType: String?,
    ): String {
        return listOfNotNull(
            "productId=$productId",
            "storeProductId=${storeLookupProductId()}",
            "productType=${resolvedProductType(packageType).wireValue}",
            "basePlanId=${basePlanId ?: "null"}",
            "offerId=${offerId ?: "null"}",
            "packageType=${packageType ?: "null"}",
        ).joinToString(",")
    }

    private fun AppActorProductReferenceDTO.storeLookupProductId(): String {
        return appActorStoreLookupProductId(productId = productId, storeProductId = storeProductId)
    }

    private fun AppActorStoreProductRequest.logDescriptor(): String {
        return listOf(
            "productId=$productId",
            "productType=${productType.wireValue}",
            "basePlanId=${basePlanId ?: "null"}",
            "offerId=${offerId ?: "null"}",
        ).joinToString(",")
    }

    private fun Map<String, JsonElement>.toMetadata(): AppActorMetadata {
        return mapValues { (_, value) -> value.toAnyValue() }
    }

    private fun JsonElement.toAnyValue(): Any? {
        return when (this) {
            JsonNull -> null
            is JsonPrimitive -> when {
                isString -> content
                booleanOrNull != null -> booleanOrNull
                longOrNull != null -> longOrNull
                doubleOrNull != null -> doubleOrNull
                else -> content
            }

            is JsonArray -> map { it.toAnyValue() }
            is JsonObject -> mapValues { (_, value) -> value.toAnyValue() }
        }
    }

    private data class EnrichResult(
        val offerings: AppActorOfferings,
        val playDurationMs: Long,
        val requestedCount: Int,
        val resolvedCount: Int,
    )

    private sealed interface BootstrapPrefetchAction {
        data class Skip(val source: AppActorDiagnosticsDataSource?) : BootstrapPrefetchAction
        data class Await(
            val deferred: CompletableDeferred<AppActorOfferings>,
            val source: AppActorDiagnosticsDataSource?,
        ) : BootstrapPrefetchAction
        data class Execute(
            val request: CompletableDeferred<AppActorOfferings>,
            val generation: Long,
        ) : BootstrapPrefetchAction
    }

    /** What memory is built from: an offerings DTO and the entry it came from. */
    private data class OfferingsSeed(
        val dto: AppActorOfferingsEnvelopeDTO,
        val cachedAtMillis: Long,
        val source: AppActorDiagnosticsDataSource,
        val verification: AppActorVerificationResult = AppActorVerificationResult.NotRequested,
        // Null for the bundled fallback.
        val eTag: String? = null,
        val cachedAtElapsedMillis: Long? = null,
    )

    private companion object {
        const val FOREGROUND_TTL_MILLIS: Long = 5 * 60 * 1_000
        const val BACKGROUND_TTL_MILLIS: Long = 24 * 60 * 60 * 1_000
    }
}

private fun AppActorOfferings.toOfflineProductCatalog(): AppActorOfflineProductCatalog {
    val oneTimeProductKinds = all.values
        .asSequence()
        .flatMap { offering -> offering.packages.asSequence() }
        .filter { appActorPackage ->
            appActorPackage.store == AppActorStore.PlayStore &&
                appActorPackage.productType.isOneTime
        }
        .groupBy { appActorPackage ->
            AppActorOfflineProductCatalog.oneTimeKey(
                appActorStoreLookupProductId(
                    productId = appActorPackage.productId,
                    storeProductId = appActorPackage.storeProductId,
                )
            )
        }
        .mapNotNull { (key, packages) ->
            packages.map { it.productType }.distinct().singleOrNull()?.wireValue?.let { key to it }
        }
        .toMap(linkedMapOf())

    return AppActorOfflineProductCatalog(
        productEntitlements = productEntitlements,
        oneTimeProductKinds = oneTimeProductKinds,
    )
}

private fun AppActorOfferingsEnvelopeDTO.toOfflineProductCatalog(): AppActorOfflineProductCatalog {
    val sourceOfferings = linkedMapOf<String, AppActorOfferingDTO>().apply {
        data.offerings.forEach { offering -> put(offering.id, offering) }
        data.currentOffering?.let { offering -> put(offering.id, offering) }
    }.values.toList()

    val oneTimeProductKinds = sourceOfferings
        .asSequence()
        .flatMap { offering ->
            offering.packages.asSequence().flatMap { packageDTO ->
                packageDTO.products
                    .asSequence()
                    .filter { productRef -> AppActorStore.fromWireValue(productRef.store) == AppActorStore.PlayStore }
                    .map { productRef -> productRef to packageDTO.packageType }
            }
        }
        .mapNotNull { (productRef, packageType) ->
            val packageKind = AppActorPackageType.fromServerValue(packageType)
            val productType = when {
                productRef.productType == AppActorProductType.NonRenewingSubscription.wireValue ->
                    AppActorProductType.NonRenewingSubscription
                !productRef.basePlanId.isNullOrBlank() || !productRef.offerId.isNullOrBlank() -> {
                    AppActorProductType.Subscription
                }
                packageKind == AppActorPackageType.Weekly ||
                    packageKind == AppActorPackageType.Monthly ||
                    packageKind == AppActorPackageType.TwoMonth ||
                    packageKind == AppActorPackageType.ThreeMonth ||
                    packageKind == AppActorPackageType.SixMonth ||
                    packageKind == AppActorPackageType.Annual -> AppActorProductType.Subscription
                packageKind == AppActorPackageType.Lifetime -> AppActorProductType.NonConsumable
                packageKind == AppActorPackageType.Consumable -> AppActorProductType.Consumable
                else -> AppActorProductType.fromWireValue(productRef.productType)
            }
            if (productType.isOneTime) {
                AppActorOfflineProductCatalog.oneTimeKey(
                    appActorStoreLookupProductId(
                        productId = productRef.productId,
                        storeProductId = productRef.storeProductId,
                    )
                ) to productType.wireValue
            } else {
                null
            }
        }
        .groupBy(keySelector = { it.first }, valueTransform = { it.second })
        .mapNotNull { (key, types) ->
            types.distinct().singleOrNull()?.let { key to it }
        }
        .toMap(linkedMapOf())

    return AppActorOfflineProductCatalog(
        productEntitlements = data.productEntitlements,
        oneTimeProductKinds = oneTimeProductKinds,
    )
}
