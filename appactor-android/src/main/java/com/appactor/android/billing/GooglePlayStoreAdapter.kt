package com.appactor.android.billing

import java.io.File
import com.appactor.android.storage.AppActorProjectStorage
import com.appactor.android.storage.appActorPreferences
import android.app.Activity
import android.content.Context
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.internal.AppActorClock
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorPricingPhase
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.isOneTime
import com.appactor.android.models.AppActorStore
import com.appactor.android.models.AppActorStoreCapability
import com.appactor.android.models.AppActorStorefront
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap

internal class GooglePlayStoreAdapter(
    context: Context,
    private val billingClient: AppActorGoogleBillingClient = GooglePlayBillingClientBridge(context),
    directory: File? = null,
    private val elapsedRealtimeMs: () -> Long = { AppActorClock.elapsedRealtimeMillis() },
) : AppActorStoreAdapter {

    // Keyed by the offer each product resolved to, never by the request: a package shows the
    // resolved offer, and two requests can share a key while resolving to different offers.
    private val resolvedProductsByKey = ConcurrentHashMap<String, ResolvedProduct>()
    private val appContext = context.applicationContext
    private val tokenPlanPrefs by lazy {
        appContext.appActorPreferences(TOKEN_PLAN_PREFS_NAME, directory ?: AppActorProjectStorage.root(appContext))
    }
    private val tokenPlansByToken = ConcurrentHashMap<String, StoredTokenPlan>()

    override suspend fun connect() {
        billingClient.connect()
    }

    override fun shutdown() {
        resolvedProductsByKey.clear()
        billingClient.shutdown()
    }

    override fun isConnected(): Boolean = billingClient.isConnected()

    override fun currentStorefront(): AppActorStorefront? = billingClient.currentStorefront()

    override fun currentCapabilities(): Set<AppActorStoreCapability> = billingClient.currentCapabilities()

    override fun canMakePurchases(requiredCapabilities: Set<AppActorStoreCapability>): Boolean {
        val capabilities = currentCapabilities()
        return isConnected() &&
            capabilities.contains(AppActorStoreCapability.Purchases) &&
            capabilities.containsAll(requiredCapabilities)
    }

    override suspend fun queryProductDetails(
        requests: List<AppActorStoreProductRequest>,
    ): List<AppActorStoreProduct> = queryProductDetails(requests, forceRefresh = false)

    override suspend fun queryProductDetails(
        requests: List<AppActorStoreProductRequest>,
        forceRefresh: Boolean,
    ): List<AppActorStoreProduct> {
        if (forceRefresh) {
            val productIds = requests.mapTo(hashSetOf()) { it.productId }
            resolvedProductsByKey.entries.removeIf { (_, resolved) -> resolved.product.productId in productIds }
        }
        return resolveProducts(requests, autoSelectOffer = true).map { (request, resolved) ->
            resolved.product.copy(sourceRequest = request)
        }
    }

    private suspend fun resolveProducts(
        requests: List<AppActorStoreProductRequest>,
        autoSelectOffer: Boolean,
    ): List<Pair<AppActorStoreProductRequest, ResolvedProduct>> {
        if (requests.isEmpty()) return emptyList()
        connect()

        val payloadsByProductId = queryProductDetailsPayloads(requests)
        val refreshedProductIds = requests.mapTo(hashSetOf()) { it.productId }
        resolvedProductsByKey.entries.removeIf { (_, resolved) -> resolved.product.productId in refreshedProductIds }

        return requests.mapNotNull { request ->
            val payloads = payloadsByProductId[request.productId].orEmpty()
            val resolved = resolveProduct(payloads, request, autoSelectOffer)
            if (resolved == null) {
                logUnresolvedRequest(request, payloads)
                return@mapNotNull null
            }
            cacheResolvedProduct(resolved)
            request to resolved
        }
    }

    // A purchase request names the offer the package shows (or direct resolution picked). Cached
    // entries expire after PRODUCT_DETAILS_TTL_MILLIS (monotonic) or when forceRefresh is set.
    // Targeted promo offers never silently degrade to the standard-price base plan.
    override suspend fun launchPurchase(
        activity: Activity,
        request: AppActorStoreProductRequest,
    ): AppActorStorePurchaseLaunchResult = launchPurchase(activity, request, forceRefresh = false)

    override suspend fun launchPurchase(
        activity: Activity,
        request: AppActorStoreProductRequest,
        forceRefresh: Boolean,
    ): AppActorStorePurchaseLaunchResult {
        connect()
        val cacheKey = request.cacheKey()
        val nowElapsed = elapsedRealtimeMs()
        val cached = if (!forceRefresh) {
            resolvedProductsByKey[cacheKey]?.also { entry ->
                if (!entry.isFresh(nowElapsed)) {
                    resolvedProductsByKey.remove(cacheKey, entry)
                }
            }?.takeIf { it.isFresh(nowElapsed) }
        } else {
            resolvedProductsByKey.remove(cacheKey)
            null
        }
        val resolved = cached
            ?: resolveProducts(listOf(request), autoSelectOffer = false).firstOrNull()?.second
            ?: if (!request.offerId.isNullOrBlank()) {
                throw AppActorError.InvalidOffer(
                    "Requested Google Play offer '${request.offerId}' is no longer available for ${request.productId} " +
                        "(basePlanId=${request.basePlanId ?: "null"})."
                )
            } else {
                throw AppActorError.InvalidConfiguration(
                    "No Google Play product details available for ${request.productId}."
                )
            }
        val expectedPhases = request.expectedPricingPhases
        if (expectedPhases != null && !pricingPhasesMatch(expectedPhases, resolved.product.pricingPhases)) {
            resolvedProductsByKey.remove(cacheKey)
            throw AppActorError.InvalidOffer(
                "Google Play offer pricing or billing phases changed for ${request.productId} " +
                    "(basePlanId=${request.basePlanId ?: "null"}, offerId=${request.offerId ?: "null"})."
            )
        }

        val launchResult = billingClient.launchPurchase(
            activity = activity,
            productDetails = resolved.nativeProductDetails,
            productType = resolved.product.productType,
            offerToken = resolved.offerToken,
            obfuscatedAccountId = request.obfuscatedAccountId,
            oldPurchaseToken = request.oldPurchaseToken,
            replacementMode = request.replacementMode,
        )
        val resolvedRequest = resolved.toRequest(obfuscatedAccountId = request.obfuscatedAccountId)
            .copy(oldPurchaseToken = request.oldPurchaseToken)
        return when (launchResult) {
            is AppActorBillingLaunchResult.Purchased -> {
                val mapped = launchResult.purchases.flatMap { it.toLaunchedStorePurchases(resolvedRequest) }
                recordTokenPlans(mapped)
                AppActorStorePurchaseLaunchResult.Purchased(purchases = mapped)
            }

            is AppActorBillingLaunchResult.Pending -> {
                val mapped = launchResult.purchases.flatMap { it.toLaunchedStorePurchases(resolvedRequest) }
                recordTokenPlans(mapped)
                AppActorStorePurchaseLaunchResult.Pending(purchases = mapped)
            }

            AppActorBillingLaunchResult.Cancelled -> AppActorStorePurchaseLaunchResult.Cancelled
            is AppActorBillingLaunchResult.Failed -> AppActorStorePurchaseLaunchResult.Failed(launchResult.error)
        }
    }

    override fun purchaseUpdates(): Flow<List<AppActorStorePurchase>> {
        return billingClient.purchaseUpdates().map { update ->
            val activeByToken = runCatching {
                queryActivePurchases().groupBy { it.purchaseToken }
            }.getOrDefault(emptyMap())
            val resolvedFromActive = update.purchaseTokens
                .flatMap { token -> activeByToken[token].orEmpty() }
                .distinctBy { it.purchaseToken to it.productId }
            if (resolvedFromActive.isNotEmpty()) {
                resolvedFromActive
            } else {
                update.purchases.filter { it.purchaseState == AppActorStorePurchaseState.Purchased }.flatMap { payload ->
                    payload.products.map { productId ->
                        val payloadRequest = AppActorStoreProductRequest(
                            productId = productId,
                            productType = payload.productType,
                            obfuscatedAccountId = payload.obfuscatedAccountId,
                        )
                        // See withoutSubscriptionPlan.
                        if (payload.productType == AppActorProductType.Subscription) {
                            return@map payload.toStorePurchase(payloadRequest)
                        }
                        val resolvedRequest = runCatching {
                            resolveDirectPurchaseRequest(payloadRequest)
                        }.getOrElse {
                            cachedRequest(productId, payload.obfuscatedAccountId)
                        } ?: payloadRequest
                        payload.toStorePurchase(resolvedRequest.withoutSubscriptionPlan())
                    }
                }
            }
        }
    }

    override suspend fun resolveDirectPurchaseRequest(
        request: AppActorStoreProductRequest,
    ): AppActorStoreProductRequest = resolveDirectPurchaseRequest(request, forceRefresh = false)

    internal suspend fun resolveDirectPurchaseRequest(
        request: AppActorStoreProductRequest,
        forceRefresh: Boolean,
    ): AppActorStoreProductRequest {
        connect()
        val productId = request.productId
        if (forceRefresh) {
            resolvedProductsByKey.entries.removeIf { (_, resolved) -> resolved.product.productId == productId }
        }

        val payloads = queryProductDetailsPayloads(listOf(request))[productId].orEmpty()

        val subscriptionPayload = payloads.firstOrNull { it.productType == AppActorProductType.Subscription }
        val inAppPayload = payloads.firstOrNull { it.productType != AppActorProductType.Subscription }

        when (request.resolutionKind()) {
            ProductResolutionKind.Subscription -> {
                val payload = subscriptionPayload
                    ?: throw AppActorError.InvalidConfiguration(
                        "No Play subscription target found for $productId."
                    )
                val resolved = resolveSubscriptionPayload(payload, request, autoSelectOffer = true)
                    ?: if (!request.offerId.isNullOrBlank()) {
                        throw AppActorError.InvalidOffer(
                            "Requested Google Play offer '${request.offerId}' is no longer available for $productId " +
                                "(basePlanId=${request.basePlanId ?: "null"})."
                        )
                    } else {
                        throw AppActorError.InvalidConfiguration(
                            "No matching Play subscription offer found for $productId " +
                                "(basePlanId=${request.basePlanId}, offerId=${request.offerId})."
                        )
                    }
                val resolvedRequest = request.copy(
                    productType = AppActorProductType.Subscription,
                    basePlanId = resolved.product.basePlanId,
                    offerId = resolved.product.offerId,
                )
                cacheResolvedProduct(resolved)
                return resolvedRequest
            }

            ProductResolutionKind.OneTime -> {
                val payload = inAppPayload
                    ?: throw AppActorError.InvalidConfiguration(
                        "No matching Play one-time target found for $productId."
                    )
                validateExplicitOneTimeProductType(request)
                val resolved = resolveOneTimePayload(payload, request)
                cacheResolvedProduct(resolved)
                return request
            }

            ProductResolutionKind.Ambiguous -> Unit
        }

        if (subscriptionPayload != null && inAppPayload != null) {
            throw AppActorError.InvalidConfiguration(
                "Ambiguous Play target for $productId. The product exists as both SUBS and INAPP."
            )
        }

        if (subscriptionPayload != null) {
            val offers = subscriptionPayload.subscriptionOffers
            if (offers.size != 1) {
                throw AppActorError.InvalidConfiguration(
                    "Ambiguous Play target for $productId. " +
                        "A single subscription base plan/offer is required."
                )
            }
            val offer = offers.single()
            val resolvedRequest = request.copy(
                productId = productId,
                productType = AppActorProductType.Subscription,
                basePlanId = offer.basePlanId,
                offerId = offer.offerId,
            )
            val resolved = resolveSubscriptionPayload(subscriptionPayload, resolvedRequest, autoSelectOffer = true)
                ?: throw AppActorError.InvalidConfiguration("No Play subscription offer found for $productId.")
            cacheResolvedProduct(resolved)
            return resolvedRequest
        }

        if (inAppPayload != null) {
            val oneTimeProductType = resolveKnownOneTimeProductType(productId)
                ?: throw AppActorError.InvalidConfiguration(
                    "Direct one-time purchase for $productId requires offerings metadata to determine whether it is consumable or non-consumable."
                )
            val resolvedRequest = request.copy(
                productId = productId,
                productType = oneTimeProductType,
            )
            val resolved = resolveOneTimePayload(inAppPayload, resolvedRequest)
            cacheResolvedProduct(resolved)
            return resolvedRequest
        }

        throw AppActorError.InvalidConfiguration("No Play product details found for $productId.")
    }

    override suspend fun queryActivePurchases(): List<AppActorStorePurchase> {
        connect()
        val subscriptions = billingClient.queryPurchases(AppActorProductType.Subscription)
            .filter { it.purchaseState == AppActorStorePurchaseState.Purchased }
        val inAppPurchases = billingClient.queryPurchases(AppActorProductType.NonConsumable)
            .filter { it.purchaseState == AppActorStorePurchaseState.Purchased }
        val missingPlanSubProductIds = subscriptions
            .filter { payload ->
                payload.products.any { productId -> loadTokenPlan(payload.purchaseToken, productId) == null }
            }
            .flatMap { it.products }
            .distinct()
        val fetchedSubDetails = querySubscriptionDetailsByProductId(missingPlanSubProductIds)
        return (subscriptions + inAppPurchases).flatMap { payload ->
            payload.products.map { productId ->
                payload.toStorePurchase(
                    inferPurchaseRequest(
                        productId = productId,
                        purchaseToken = payload.purchaseToken,
                        payloadProductType = payload.productType,
                        obfuscatedAccountId = payload.obfuscatedAccountId,
                        fetchedSubDetails = fetchedSubDetails[productId],
                    )
                )
            }
        }
    }

    override suspend fun queryPurchaseHistory(): List<AppActorStorePurchaseHistoryRecord> {
        connect()
        val subscriptions = billingClient.queryPurchaseHistory(AppActorProductType.Subscription)
        val inAppHistory = billingClient.queryPurchaseHistory(AppActorProductType.NonConsumable)
        val missingPlanSubProductIds = subscriptions
            .filter { payload ->
                payload.products.any { productId -> loadTokenPlan(payload.purchaseToken, productId) == null }
            }
            .flatMap { it.products }
            .distinct()
        val fetchedSubDetails = querySubscriptionDetailsByProductId(missingPlanSubProductIds)
        return (subscriptions + inAppHistory).flatMap { payload ->
            payload.products.map { productId ->
                payload.toHistoryRecord(
                    inferPurchaseRequest(
                        productId = productId,
                        purchaseToken = payload.purchaseToken,
                        payloadProductType = payload.productType,
                        obfuscatedAccountId = payload.obfuscatedAccountId,
                        fetchedSubDetails = fetchedSubDetails[productId],
                    )
                )
            }
        }
    }

    private suspend fun querySubscriptionDetailsByProductId(
        productIds: List<String>,
    ): Map<String, AppActorBillingProductDetailsPayload> {
        if (productIds.isEmpty()) return emptyMap()
        return runCatching {
            billingClient.queryProductDetails(
                productIds.distinct().map { productId ->
                    AppActorBillingQueryProduct(productId, AppActorProductType.Subscription)
                }
            )
        }.getOrDefault(emptyList()).associateBy { it.productId }
    }

    /** Infers product/plan metadata from recorded launch state or an unambiguous single base plan. */
    private suspend fun inferPurchaseRequest(
        productId: String,
        purchaseToken: String,
        payloadProductType: AppActorProductType,
        obfuscatedAccountId: String?,
        fetchedSubDetails: AppActorBillingProductDetailsPayload?,
    ): AppActorStoreProductRequest {
        val recovery = recoveryRequest(
            productId = productId,
            payloadProductType = payloadProductType,
            obfuscatedAccountId = obfuscatedAccountId,
        )
        if (recovery.productType == AppActorProductType.Subscription) {
            loadTokenPlan(purchaseToken, productId)?.let { plan ->
                return recovery.copy(
                    basePlanId = plan.basePlanId,
                    offerId = plan.offerId,
                    priceAmountMicros = plan.priceAmountMicros,
                    currencyCode = plan.currencyCode,
                )
            }
            val uniqueBasePlanId = uniqueSubscriptionBasePlanId(fetchedSubDetails)
            if (uniqueBasePlanId != null) {
                return recovery.copy(basePlanId = uniqueBasePlanId)
            }
            return recovery
        }
        return (cachedRequest(productId, obfuscatedAccountId) ?: recovery).withoutSubscriptionPlan()
    }

    private fun uniqueSubscriptionBasePlanId(
        fetchedSubDetails: AppActorBillingProductDetailsPayload?,
    ): String? {
        return fetchedSubDetails?.subscriptionOffers
            ?.mapNotNull { it.basePlanId?.takeIf(String::isNotBlank) }
            ?.distinct()
            ?.singleOrNull()
    }

    private fun recordTokenPlans(purchases: List<AppActorStorePurchase>) {
        purchases.forEach { purchase ->
            val basePlanId = purchase.basePlanId?.takeIf(String::isNotBlank) ?: return@forEach
            if (purchase.productType != AppActorProductType.Subscription || purchase.purchaseToken.isBlank()) {
                return@forEach
            }
            val plan = StoredTokenPlan(
                productId = purchase.productId,
                basePlanId = basePlanId,
                offerId = purchase.offerId,
                priceAmountMicros = purchase.priceAmountMicros,
                currencyCode = purchase.currencyCode,
            )
            tokenPlansByToken[purchase.purchaseToken] = plan
            runCatching {
                tokenPlanPrefs.edit()
                    .putString(purchase.purchaseToken, AppActorBackendJson.instance.encodeToString(plan))
                    .apply()
            }
        }
    }

    private fun loadTokenPlan(purchaseToken: String, productId: String): StoredTokenPlan? {
        if (purchaseToken.isBlank()) return null
        val cached = tokenPlansByToken[purchaseToken]
            ?: runCatching { tokenPlanPrefs.getString(purchaseToken, null) }
                .getOrNull()
                ?.let { raw -> runCatching { AppActorBackendJson.instance.decodeFromString<StoredTokenPlan>(raw) }.getOrNull() }
                ?.also { tokenPlansByToken[purchaseToken] = it }
        return cached?.takeIf { it.productId == productId && it.basePlanId.isNotBlank() }
    }

    private fun cachedRequest(productId: String, obfuscatedAccountId: String?): AppActorStoreProductRequest? =
        resolvedProductsByKey.values
            .firstOrNull { resolved -> resolved.product.productId == productId }
            ?.toRequest(obfuscatedAccountId = obfuscatedAccountId)

    override suspend fun acknowledgePurchase(purchaseToken: String) {
        billingClient.acknowledgePurchase(purchaseToken)
    }

    override suspend fun consumePurchase(purchaseToken: String) {
        billingClient.consumePurchase(purchaseToken)
    }

    private fun resolveProduct(
        payloads: List<AppActorBillingProductDetailsPayload>,
        request: AppActorStoreProductRequest,
        autoSelectOffer: Boolean,
    ): ResolvedProduct? {
        val subscriptionPayload = payloads.firstOrNull { it.productType == AppActorProductType.Subscription }
        val inAppPayload = payloads.firstOrNull { it.productType != AppActorProductType.Subscription }

        return when (request.resolutionKind()) {
            ProductResolutionKind.Subscription -> subscriptionPayload?.let { payload ->
                resolveSubscriptionPayload(payload, request, autoSelectOffer)
            }

            ProductResolutionKind.OneTime -> inAppPayload?.let { payload ->
                resolveOneTimePayload(payload, request)
            }

            ProductResolutionKind.Ambiguous -> resolveAmbiguousPayload(
                subscriptionPayload = subscriptionPayload,
                inAppPayload = inAppPayload,
                request = request,
            )
        }
    }

    private suspend fun queryProductDetailsPayloads(
        requests: List<AppActorStoreProductRequest>,
    ): Map<String, List<AppActorBillingProductDetailsPayload>> {
        val requestsByProductId = requests.groupBy { it.productId }
        val uniqueProductIds = requests.map { it.productId }.distinct()
        val subscriptionPayloads = billingClient.queryProductDetails(
            uniqueProductIds.map { productId ->
                AppActorBillingQueryProduct(
                    productId = productId,
                    productType = AppActorProductType.Subscription,
                )
            }
        )
        val subscriptionProductIds = subscriptionPayloads.mapTo(linkedSetOf()) { it.productId }
        val inAppQueryProductIds = uniqueProductIds.filter { productId ->
            !subscriptionProductIds.contains(productId) ||
                requestsByProductId[productId].orEmpty().any { request ->
                    request.resolutionKind() != ProductResolutionKind.Subscription
                }
        }
        val inAppPayloads = if (inAppQueryProductIds.isEmpty()) {
            emptyList()
        } else {
            billingClient.queryProductDetails(
                inAppQueryProductIds.map { productId ->
                    AppActorBillingQueryProduct(
                        productId = productId,
                        productType = AppActorProductType.NonConsumable,
                    )
                }
            )
        }

        return (subscriptionPayloads + inAppPayloads).groupBy { it.productId }
    }

    private fun resolveAmbiguousPayload(
        subscriptionPayload: AppActorBillingProductDetailsPayload?,
        inAppPayload: AppActorBillingProductDetailsPayload?,
        request: AppActorStoreProductRequest,
    ): ResolvedProduct? {
        return when {
            subscriptionPayload != null && inAppPayload != null -> {
                AppActorLogger.warn(
                    "[Billing] Ambiguous Play product request matched both SUBS and INAPP " +
                        "for productId=${request.productId}; refusing to guess."
                )
                null
            }

            subscriptionPayload != null -> resolveSingleSubscriptionPayload(subscriptionPayload, request)
            inAppPayload != null -> resolveOneTimePayload(inAppPayload, request)
            else -> null
        }
    }

    private fun resolveSubscriptionPayload(
        payload: AppActorBillingProductDetailsPayload,
        request: AppActorStoreProductRequest,
        autoSelectOffer: Boolean,
    ): ResolvedProduct? {
        val resolvedOffer = resolveSubscriptionOffer(payload, request, autoSelectOffer) ?: run {
            AppActorLogger.warn(
                "[Billing] No matching Play subscription offer for productId=${request.productId} " +
                    "basePlanId=${request.basePlanId ?: "null"} offerId=${request.offerId ?: "null"}"
            )
            return null
        }
        return subscriptionProduct(payload, resolvedOffer)
    }

    private fun resolveSingleSubscriptionPayload(
        payload: AppActorBillingProductDetailsPayload,
        request: AppActorStoreProductRequest,
    ): ResolvedProduct? {
        val offers = payload.subscriptionOffers
        if (offers.size != 1) {
            AppActorLogger.warn(
                "[Billing] Ambiguous Play subscription match for productId=${request.productId} " +
                    "with no package hint; offers=${offers.size}."
            )
            return null
        }
        return subscriptionProduct(payload, offers.single())
    }

    /** Builds the resolved subscription product; the price fields snapshot the recurring (final) phase. */
    private fun subscriptionProduct(
        payload: AppActorBillingProductDetailsPayload,
        resolvedOffer: AppActorBillingSubscriptionOfferPayload,
    ): ResolvedProduct {
        val recurringPhase = resolvedOffer.pricingPhases.lastOrNull()
        return ResolvedProduct(
            product = AppActorStoreProduct(
                productId = payload.productId,
                productType = AppActorProductType.Subscription,
                basePlanId = resolvedOffer.basePlanId,
                offerId = resolvedOffer.offerId,
                localizedPrice = recurringPhase?.formattedPrice,
                priceAmountMicros = recurringPhase?.priceAmountMicros,
                currencyCode = recurringPhase?.currencyCode,
                title = payload.title,
                displayName = payload.displayName,
                description = payload.description,
                pricingPhases = resolvedOffer.pricingPhases,
            ),
            nativeProductDetails = payload.nativeProductDetails,
            offerToken = resolvedOffer.offerToken,
        )
    }

    private fun resolveOneTimePayload(
        payload: AppActorBillingProductDetailsPayload,
        request: AppActorStoreProductRequest,
    ): ResolvedProduct {
        return ResolvedProduct(
            product = AppActorStoreProduct(
                productId = payload.productId,
                productType = request.productType,
                localizedPrice = payload.oneTimeOffer?.formattedPrice,
                priceAmountMicros = payload.oneTimeOffer?.priceAmountMicros,
                currencyCode = payload.oneTimeOffer?.currencyCode,
                title = payload.title,
                displayName = payload.displayName,
                description = payload.description,
            ),
            nativeProductDetails = payload.nativeProductDetails,
            offerToken = null,
        )
    }

    private fun resolveSubscriptionOffer(
        payload: AppActorBillingProductDetailsPayload,
        request: AppActorStoreProductRequest,
        autoSelectOffer: Boolean,
    ): AppActorBillingSubscriptionOfferPayload? {
        val offers = payload.subscriptionOffers
        if (offers.isEmpty()) return null

        // Auto-select the best eligible offer for the base plan when no offerId is pinned.
        if (autoSelectOffer && !request.basePlanId.isNullOrBlank() && request.offerId.isNullOrBlank()) {
            val autoSelected = SubscriptionOfferSelector.selectBestOffer(
                offers.filter { offer -> offer.basePlanId == request.basePlanId }
            )
            if (autoSelected != null) {
                if (!autoSelected.offerId.isNullOrBlank()) {
                    AppActorLogger.info(
                        "[Billing] Auto-selected Play subscription offer for productId=${request.productId} " +
                            "basePlanId=${request.basePlanId} offerId=${autoSelected.offerId}"
                    )
                }
                return autoSelected
            }
            // No trial, no intro price, and no base-plan pseudo-offer under this base plan —
            // fall through to single-match / ambiguity fail-fast resolution.
        }

        val resolved = selectUniqueOffer(
            payload = payload,
            request = request,
            candidates = offers.filter { offer ->
                offer.basePlanId == request.basePlanId && offer.offerId == request.offerId
            },
            ambiguityDescription = "matching base plan and offer"
        ) ?: selectUniqueOffer(
            payload = payload,
            request = request,
            candidates = offers.filter { offer ->
                offer.basePlanId == request.basePlanId &&
                    request.offerId.isNullOrBlank() &&
                    offer.offerId.isNullOrBlank()
            },
            ambiguityDescription = "matching base plan with no offer id"
        ) ?: selectUniqueOffer(
            payload = payload,
            request = request,
            candidates = offers.filter { offer ->
                offer.basePlanId == request.basePlanId && request.offerId.isNullOrBlank()
            },
            ambiguityDescription = "matching base plan"
        ) ?: selectUniqueOffer(
            payload = payload,
            request = request,
            candidates = offers.filter { offer ->
                request.basePlanId.isNullOrBlank() && request.offerId == offer.offerId
            },
            ambiguityDescription = "matching offer id"
        )
        if (resolved != null) return resolved

        // Do NOT silently fall back from a targeted promotional offer to the standard-price base
        // plan. Callers fail closed with AppActorError.InvalidOffer instead of charging full price.
        if (!request.offerId.isNullOrBlank()) {
            AppActorLogger.warn(
                "[Billing] Requested Play offer unavailable for productId=${request.productId} " +
                    "basePlanId=${request.basePlanId ?: "null"} offerId=${request.offerId}; " +
                    "refusing silent base-plan fallback."
            )
        }

        return null
    }

    private fun selectUniqueOffer(
        payload: AppActorBillingProductDetailsPayload,
        request: AppActorStoreProductRequest,
        candidates: List<AppActorBillingSubscriptionOfferPayload>,
        ambiguityDescription: String,
    ): AppActorBillingSubscriptionOfferPayload? {
        return when (candidates.size) {
            0 -> null
            1 -> candidates.single()
            else -> throw AppActorError.InvalidConfiguration(
                "Ambiguous Play subscription purchase for ${payload.productId}. Expected a single offer for $ambiguityDescription " +
                    "(basePlanId=${request.basePlanId}, offerId=${request.offerId})."
            )
        }
    }

    private fun resolveKnownOneTimeProductType(
        productId: String,
    ): AppActorProductType? {
        val matches = resolvedProductsByKey.values
            .map { it.product }
            .filter { it.productId == productId }
            .map { it.productType }
            .filter { it.isOneTime }
            .distinct()

        return when (matches.size) {
            1 -> matches.single()
            else -> null
        }
    }

    private fun validateExplicitOneTimeProductType(
        request: AppActorStoreProductRequest,
    ) {
        val knownType = resolveKnownOneTimeProductType(request.productId) ?: return
        if (knownType != request.productType) {
            throw AppActorError.InvalidConfiguration(
                "Conflicting Play one-time target for ${request.productId}. " +
                    "Expected $knownType but direct purchase requested ${request.productType}."
            )
        }
    }

    private fun cacheResolvedProduct(resolvedProduct: ResolvedProduct) {
        resolvedProductsByKey[resolvedProduct.toRequest().cacheKey()] =
            resolvedProduct.copy(cachedAtElapsedMillis = elapsedRealtimeMs())
    }

    private fun pricingPhasesMatch(
        expected: List<AppActorPricingPhase>,
        actual: List<AppActorPricingPhase>,
    ): Boolean {
        if (expected.size != actual.size) return false
        return expected.zip(actual).all { (exp, act) ->
            exp.priceAmountMicros == act.priceAmountMicros &&
                exp.currencyCode == act.currencyCode &&
                exp.billingPeriod == act.billingPeriod &&
                exp.billingCycleCount == act.billingCycleCount &&
                exp.recurrenceMode == act.recurrenceMode
        }
    }

    private fun logUnresolvedRequest(
        request: AppActorStoreProductRequest,
        payloads: List<AppActorBillingProductDetailsPayload>,
    ) {
        val payloadTypes = payloads.mapTo(linkedSetOf()) { it.productType.name }
        AppActorLogger.warn(
            "[Billing] Unresolved Play product request productId=${request.productId} " +
                "resolutionHint=${request.resolutionKind().name.lowercase()} " +
                "productType=${request.productType.wireValue} " +
                "basePlanId=${request.basePlanId ?: "null"} offerId=${request.offerId ?: "null"} " +
                "returnedTypes=${payloadTypes.joinToString(",").ifBlank { "<none>" }}"
        )
    }

    @Serializable
    private data class StoredTokenPlan(
        val productId: String,
        val basePlanId: String,
        val offerId: String? = null,
        val priceAmountMicros: Long? = null,
        val currencyCode: String? = null,
    )

    private companion object {
        private const val TOKEN_PLAN_PREFS_NAME = "appactor_token_plans"
        internal const val PRODUCT_DETAILS_TTL_MILLIS: Long = 5 * 60 * 1_000L
    }

    private data class ResolvedProduct(
        val product: AppActorStoreProduct,
        val nativeProductDetails: com.android.billingclient.api.ProductDetails?,
        val offerToken: String?,
        val cachedAtElapsedMillis: Long = 0L,
    ) {
        fun isFresh(nowElapsedMillis: Long): Boolean {
            return nowElapsedMillis - cachedAtElapsedMillis in 0L until PRODUCT_DETAILS_TTL_MILLIS
        }

        fun toRequest(obfuscatedAccountId: String? = null): AppActorStoreProductRequest {
            return AppActorStoreProductRequest(
                productId = product.productId,
                productType = product.productType,
                basePlanId = product.basePlanId,
                offerId = product.offerId,
                priceAmountMicros = product.priceAmountMicros,
                currencyCode = product.currencyCode,
                obfuscatedAccountId = obfuscatedAccountId,
            )
        }
    }
}

private enum class ProductResolutionKind {
    Subscription,
    OneTime,
    Ambiguous,
}

private fun AppActorStoreProductRequest.resolutionKind(): ProductResolutionKind {
    return when {
        !basePlanId.isNullOrBlank() || !offerId.isNullOrBlank() -> ProductResolutionKind.Subscription
        productType == AppActorProductType.Subscription -> ProductResolutionKind.Subscription
        productType.isOneTime -> ProductResolutionKind.OneTime
        else -> ProductResolutionKind.Ambiguous
    }
}

private fun AppActorStoreProductRequest.cacheKey(): String {
    return listOf(productType.name, productId, basePlanId.orEmpty(), offerId.orEmpty()).joinToString("|")
}

/** Clears subscription plan fields so out-of-flow purchases resolve authoritative plan data server-side. */
private fun AppActorStoreProductRequest.withoutSubscriptionPlan(): AppActorStoreProductRequest {
    if (productType != AppActorProductType.Subscription) return this
    return copy(basePlanId = null, offerId = null, priceAmountMicros = null, currencyCode = null)
}

private fun recoveryRequest(
    productId: String,
    payloadProductType: AppActorProductType,
    obfuscatedAccountId: String?,
): AppActorStoreProductRequest {
    return AppActorStoreProductRequest(
        productId = productId,
        productType = if (payloadProductType == AppActorProductType.Subscription) {
            AppActorProductType.Subscription
        } else {
            AppActorProductType.Unknown
        },
        obfuscatedAccountId = obfuscatedAccountId,
    )
}

/** Maps a purchase-flow result using the products reported by Play (handling deferred product changes). */
private fun AppActorBillingPurchasePayload.toLaunchedStorePurchases(
    request: AppActorStoreProductRequest,
): List<AppActorStorePurchase> {
    if (products.isEmpty() || request.productId in products) return listOf(toStorePurchase(request))
    // Only a deferred subscription can report a different product for a launch.
    if (request.oldPurchaseToken.isNullOrBlank() || request.productType != AppActorProductType.Subscription) {
        return emptyList()
    }
    return products.map { productId ->
        toStorePurchase(
            AppActorStoreProductRequest(
                productId = productId,
                productType = productType,
                obfuscatedAccountId = request.obfuscatedAccountId,
            )
        )
    }
}

private fun AppActorBillingPurchasePayload.toStorePurchase(
    request: AppActorStoreProductRequest,
): AppActorStorePurchase {
    return AppActorStorePurchase(
        productId = request.productId,
        productType = request.productType,
        purchaseToken = purchaseToken,
        orderId = orderId,
        purchaseTimeMillis = purchaseTimeMillis,
        purchaseState = purchaseState,
        basePlanId = request.basePlanId,
        offerId = request.offerId,
        priceAmountMicros = request.priceAmountMicros,
        currencyCode = request.currencyCode,
        isAcknowledged = isAcknowledged,
        isAutoRenewing = isAutoRenewing,
        obfuscatedAccountId = obfuscatedAccountId ?: request.obfuscatedAccountId,
        rawPurchaseData = rawPurchaseData,
        purchaseSignature = purchaseSignature,
        quantity = quantity,
    )
}

private fun AppActorBillingPurchaseHistoryPayload.toHistoryRecord(
    request: AppActorStoreProductRequest,
): AppActorStorePurchaseHistoryRecord {
    return AppActorStorePurchaseHistoryRecord(
        productId = request.productId,
        productType = request.productType,
        purchaseToken = purchaseToken,
        orderId = orderId,
        purchaseTimeMillis = purchaseTimeMillis,
        basePlanId = request.basePlanId,
        offerId = request.offerId,
        priceAmountMicros = request.priceAmountMicros,
        currencyCode = request.currencyCode,
        isAutoRenewing = isAutoRenewing,
        obfuscatedAccountId = obfuscatedAccountId ?: request.obfuscatedAccountId,
        rawPurchaseData = rawPurchaseData,
        purchaseSignature = purchaseSignature,
    )
}
