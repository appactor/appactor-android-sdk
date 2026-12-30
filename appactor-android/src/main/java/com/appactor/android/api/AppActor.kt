package com.appactor.android.api

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.appactor.android.backend.dto.AppActorOfferingsEnvelopeDTO
import com.appactor.android.backend.dto.decodeFallbackOfferings
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.billing.GooglePlayStoreAdapter
import com.appactor.android.internal.runtime.AppActorCallbackState
import com.appactor.android.internal.runtime.AppActorLifecycleCoordinator
import com.appactor.android.internal.runtime.AppActorOperationSnapshot
import com.appactor.android.internal.runtime.AppActorRuntimeFactory
import com.appactor.android.internal.runtime.AppActorRuntimeState
import com.appactor.android.internal.runtime.AppActorStartupCoordinator
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.models.AppActorAttributeReservedKeys
import com.appactor.android.models.AppActorAttributeValue
import com.appactor.android.models.AppActorAttributesValidation
import com.appactor.android.models.AppActorConfigValue
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorDebugCategory
import com.appactor.android.models.AppActorDiagnosticsDataSource
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorIdentityTokenProvider
import com.appactor.android.models.AppActorIntegrationConsentDecision
import com.appactor.android.models.AppActorIntegrationConsentPurpose
import com.appactor.android.models.AppActorIntegrationEnvironment
import com.appactor.android.models.AppActorIntegrationIdentifier
import com.appactor.android.models.AppActorOffering
import com.appactor.android.models.AppActorOfferings
import com.appactor.android.models.AppActorOptions
import com.appactor.android.models.AppActorPackage
import com.appactor.android.models.AppActorSubscriptionReplacementMode
import com.appactor.android.models.AppActorPurchaseResult
import com.appactor.android.models.AppActorReceiptPipelineEvent
import com.appactor.android.internal.AppActorSDK
import com.appactor.android.models.AppActorRemoteConfigs
import com.appactor.android.models.toLegacyOptions
import com.appactor.android.models.AppActorStoreCapability
import com.appactor.android.models.AppActorStorefront
import com.appactor.android.models.AppActorWebPurchaseRedemption
import com.appactor.android.models.AppActorWebPurchaseRedemptionResult
import com.appactor.android.storage.isAnonymousAppUserId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.InputStream
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference

public object AppActor {
    public val shared: AppActor
        get() = this

    public val sdkVersion: String
        get() = AppActorSDK.version


    @Volatile
    internal var runtime: AppActorRuntimeState? = null
    internal val transitionMutex = Mutex()
    internal var headlessDrain: Job? = null
    internal var headlessContext: Context? = null
    internal const val HEADLESS_DRAIN_TIMEOUT_MS = 60_000L
    internal const val MAX_REDEMPTION_RETRY_KEYS = 32
    internal data class RedemptionRetryKey(
        val sessionId: Long,
        val epoch: Long,
        val appUserId: String,
        val token: String,
    )
    internal val redemptionRetryKeys = object : LinkedHashMap<RedemptionRetryKey, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RedemptionRetryKey, String>?): Boolean =
            size > MAX_REDEMPTION_RETRY_KEYS
    }
    internal val retryKeyRandom = SecureRandom()
    internal var preconfiguredCallbacks = AppActorCallbackState()
    internal val identityTokenProviderRef: AtomicReference<AppActorIdentityTokenProvider?> = AtomicReference(null)
    // Process-wide bundled fallback offerings: every runtime receives them when installed so they outlive reset().
    internal var fallbackOfferingsDTO: AppActorOfferingsEnvelopeDTO? = null
    // Process-wide flow so collectors registered before configure() or across reset() keep receiving updates.
    internal val customerInfoStateFlow = MutableStateFlow(AppActorCustomerInfo.empty)

    @Volatile
    internal var identityEpoch: Long = 0L

    @Volatile
    internal var nextRuntimeSessionId: Long = 1L

    // The wipe of a reset() in progress; configure() is a no-op while it runs.
    internal var resetWipe: CompletableDeferred<Unit>? = null

    internal var storeAdapterFactory: (AppActorConfiguration) -> AppActorStoreAdapter = { config ->
        GooglePlayStoreAdapter(config.applicationContext, directory = config.storageDirectory)
    }

    /** For tests, which share this object: reset() keeps the fallback offerings. */
    internal fun clearFallbackOfferings(): Unit = synchronized(this) { fallbackOfferingsDTO = null }

    internal val runtimeFactory: AppActorRuntimeFactory
        get() = AppActorRuntimeFactory(
            storeAdapterFactory = storeAdapterFactory,
            appVersionProvider = ::currentAppVersion,
            countryProvider = ::currentCountryCode,
            identityTokenProviderRef = identityTokenProviderRef,
        )

    internal val startupCoordinator: AppActorStartupCoordinator by lazy { createStartupCoordinator() }

    internal val lifecycleCoordinator: AppActorLifecycleCoordinator by lazy { createLifecycleCoordinator() }

    public val appUserId: String?
        get() = currentRuntimeSnapshot()?.identityStore?.currentAppUserId

    public val isAnonymous: Boolean
        get() = appUserId?.let(::isAnonymousAppUserId) ?: true

    internal val installId: String?
        get() = currentRuntimeSnapshot()?.identityStore?.installId?.takeIf { it.isNotBlank() }

    internal val operationEpoch: Long
        get() = synchronized(this) { identityEpoch }

    @OptIn(com.appactor.android.spi.InternalAppActorScreensApi::class)
    internal val screensResetListeners =
        mutableListOf<java.lang.ref.WeakReference<com.appactor.android.spi.AppActorScreensResetListener>>()

    @OptIn(com.appactor.android.spi.InternalAppActorScreensApi::class)
    internal fun registerScreensResetListener(
        listener: com.appactor.android.spi.AppActorScreensResetListener,
    ): AutoCloseable {
        val ref = java.lang.ref.WeakReference(listener)
        synchronized(screensResetListeners) {
            screensResetListeners.removeAll { it.get() == null }
            screensResetListeners.add(ref)
        }
        return AutoCloseable {
            synchronized(screensResetListeners) {
                screensResetListeners.removeAll { it.get() == null || it.get() === listener }
            }
        }
    }

    internal fun screensApplicationContext(): Context? =
        synchronized(this) { runtime?.configuration?.applicationContext }

    @OptIn(com.appactor.android.spi.InternalAppActorScreensApi::class)
    internal fun screensRuntimeSnapshot(): com.appactor.android.spi.AppActorScreensRuntimeSnapshot? {
        val (currentRuntime, epoch) = synchronized(this) {
            (runtime ?: return null) to identityEpoch
        }
        val currentUserId = currentRuntime.identityStore.currentAppUserId?.takeIf { it.isNotBlank() }
        val resolvedInstallId = currentRuntime.identityStore.installId.takeIf { it.isNotBlank() } ?: return null
        val config = currentRuntime.configuration
        return com.appactor.android.spi.AppActorScreensRuntimeSnapshot(
            apiKey = config.apiKey,
            baseUrl = config.baseUrl,
            headerMode = when (config.headerMode) {
                AppActorConfiguration.HeaderMode.Bearer -> "bearer"
                AppActorConfiguration.HeaderMode.ApiKey -> "api_key"
            },
            environment = config.environment.name.lowercase(java.util.Locale.ROOT),
            verifyResponseSignatures = config.options.verifyResponseSignatures,
            requireResponseSignatures = config.options.requireResponseSignatures,
            sessionId = currentRuntime.sessionId,
            operationEpoch = epoch,
            installId = resolvedInstallId,
            appUserId = currentUserId,
            isAnonymous = currentUserId?.let(::isAnonymousAppUserId) ?: true,
            activeEntitlementKeys = currentRuntime.lastCustomerInfo.activeEntitlementKeys,
            queuedAttributes = currentRuntime.attributesManager.pendingAttributesSnapshot(currentUserId),
        )
    }

    public val customerInfo: AppActorCustomerInfo
        get() = currentRuntimeSnapshot()?.lastCustomerInfo ?: AppActorCustomerInfo.empty

    public val customerInfoFlow: StateFlow<AppActorCustomerInfo> = customerInfoStateFlow.asStateFlow()

    public val cachedOfferings: AppActorOfferings?
        get() = currentRuntimeSnapshot()?.offeringsManager?.cached()

    public val cachedRemoteConfigs: AppActorRemoteConfigs?
        get() = currentRuntimeSnapshot()?.remoteConfigManager?.cached()

    // The listeners live in preconfiguredCallbacks; installRuntimeLocked copies them into the runtime.
    public var onCustomerInfoChanged: ((AppActorCustomerInfo) -> Unit)?
        get() = synchronized(this) { preconfiguredCallbacks.onCustomerInfoChanged }
        set(value) {
            synchronized(this) {
                preconfiguredCallbacks = preconfiguredCallbacks.copy(onCustomerInfoChanged = value)
                runtime?.let { installRuntimeLocked(it) }
            }
        }

    public var onReceiptPipelineEvent: ((AppActorReceiptPipelineEvent) -> Unit)?
        get() = synchronized(this) { preconfiguredCallbacks.onReceiptPipelineEvent }
        set(value) {
            synchronized(this) {
                preconfiguredCallbacks = preconfiguredCallbacks.copy(onReceiptPipelineEvent = value)
                runtime?.let { installRuntimeLocked(it) }
            }
        }

    /**
     * Called when a previously pending (deferred) purchase resolves.
     * Provides the product ID and updated customer info.
     */
    public var onDeferredPurchaseResolved: ((productId: String, customerInfo: AppActorCustomerInfo) -> Unit)?
        get() = synchronized(this) { preconfiguredCallbacks.onDeferredPurchaseResolved }
        set(value) {
            synchronized(this) {
                preconfiguredCallbacks = preconfiguredCallbacks.copy(onDeferredPurchaseResolved = value)
                runtime?.let { installRuntimeLocked(it) }
            }
        }

    /**
     * Sets a custom log handler that receives SDK log messages alongside Android Log.
     * Pass `null` to remove the handler.
     */
    public fun setLogHandler(
        handler: ((level: String, message: String, category: String, timestamp: String) -> Unit)?
    ) {
        AppActorLogger.logHandler = handler
    }

    /**
     * Sets the SDK log level at runtime.
     */
    public fun setLogLevel(level: com.appactor.android.models.AppActorLogLevel) {
        AppActorLogger.setLevel(level)
    }

    /**
     * Sets or clears the provider that supplies user ID tokens (JWTs) for authenticated requests.
     * Pass `null` to disable provider JWT authentication.
     */
    public fun setIdentityTokenProvider(provider: AppActorIdentityTokenProvider?) {
        identityTokenProviderRef.set(provider)
    }

    internal suspend fun configure(configuration: AppActorConfiguration) {
        lockedTransition("Failed to configure AppActor.") { configureInternal(configuration) }
    }

    /**
     * Configures AppActor synchronously using [apiKey]. Safe to call directly in
     * `Application.onCreate()`. Repeated calls are no-ops until [reset] completes.
     */
    @JvmOverloads
    public fun configure(
        context: Context,
        apiKey: String,
        appUserId: String? = null,
        options: AppActorOptions = AppActorOptions(),
    ) {
        configureSync(
            context = context,
            apiKey = apiKey,
            appUserId = appUserId,
            options = options,
            integrationEnvironment = null,
        )
    }

    /**
     * Configures AppActor synchronously with an explicit [integrationEnvironment] override.
     * Safe to call directly in `Application.onCreate()`. Repeated calls are no-ops until [reset]
     * completes.
     */
    public fun configure(
        context: Context,
        apiKey: String,
        appUserId: String? = null,
        options: AppActorOptions = AppActorOptions(),
        integrationEnvironment: AppActorIntegrationEnvironment?,
    ) {
        configureSync(
            context = context,
            apiKey = apiKey,
            appUserId = appUserId,
            options = options,
            integrationEnvironment = integrationEnvironment,
        )
    }

    // The wipe must finish even when the caller is cancelled.
    public suspend fun reset(): Unit = resetInternal()

    internal suspend fun identify(): AppActorCustomerInfo = identifyInternal()

    /**
     * Logs in using the configured [AppActorIdentityTokenProvider] JWT without specifying a manual app user ID.
     * The server verifies the token and returns the canonical `appUserId` (matching Web direct purchases).
     */
    public suspend fun logInWithIdentityToken(): AppActorCustomerInfo = logInInternal(newAppUserId = null)

    public suspend fun logIn(newAppUserId: String): AppActorCustomerInfo = logInInternal(newAppUserId)

    public suspend fun logOut(): Unit = logOutInternal()

    public suspend fun offerings(): AppActorOfferings {
        return offerings(forceRefresh = false)
    }

    public suspend fun offerings(forceRefresh: Boolean): AppActorOfferings {
        val currentRuntime = requireConfiguredRuntime()
        return currentRuntime.offeringsManager.getOfferings(forceRefresh = forceRefresh).also {
            persistOfferingsSource(
                runtimeSessionId = currentRuntime.sessionId,
                source = currentRuntime.offeringsManager.lastLoadSource(),
            )
        }
    }

    /**
     * Fetches offerings (see [offerings]) and returns the one with the given
     * [AppActorOffering.offeringKey], or `null` if the app has no such offering.
     *
     * ```kotlin
     * AppActor.shared.offering("onboarding")?.annual?.let { AppActor.shared.purchase(activity, it) }
     * ```
     */
    public suspend fun offering(offeringKey: String): AppActorOffering? =
        offerings().offering(offeringKey)

    /**
     * Sets bundled JSON as fallback offerings for offline first-launch scenarios.
     * Used only when network and disk cache are unavailable; refreshed on the next call.
     */
    public fun setFallbackOfferings(jsonData: ByteArray) {
        loadFallbackOfferings { jsonData }
    }

    /** Reads from the current position. The caller owns and closes the stream. */
    public fun setFallbackOfferings(inputStream: InputStream) {
        loadFallbackOfferings { inputStream.readBytes() }
    }

    public fun setFallbackOfferings(file: File) {
        loadFallbackOfferings { file.readBytes() }
    }

    private inline fun loadFallbackOfferings(read: () -> ByteArray) {
        val dto = try {
            decodeFallbackOfferings(read().decodeToString())
        } catch (error: Exception) {
            throw AppActorError.Decoding(error.message ?: "Invalid fallback offerings JSON", error)
        }
        synchronized(this) {
            fallbackOfferingsDTO = dto
            runtime?.offeringsManager?.setFallbackOfferings(dto)
        }
    }

    public suspend fun getCustomerInfo(): AppActorCustomerInfo {
        return getCustomerInfo(forceRefresh = false)
    }

    internal suspend fun getCustomerInfo(forceRefresh: Boolean = false): AppActorCustomerInfo =
        getCustomerInfoInternal(forceRefresh = forceRefresh)

    internal suspend fun fetchAndReconcileCustomerInfo(
        snapshot: AppActorOperationSnapshot,
        forceRefresh: Boolean = false,
        allowOfflineFallbackOnTransientError: Boolean = false,
    ): Pair<AppActorCustomerInfo, AppActorDiagnosticsDataSource?> =
        fetchAndReconcileCustomerInfoInternal(
            snapshot = snapshot,
            forceRefresh = forceRefresh,
            allowOfflineFallbackOnTransientError = allowOfflineFallbackOnTransientError,
        )

    internal suspend fun seedOfflineCustomerInfoIfEmpty(
        snapshot: AppActorOperationSnapshot,
        preloadedActivePurchases: List<AppActorStorePurchase>? = null,
    ): Boolean = seedOfflineCustomerInfoIfEmptyInternal(
        snapshot = snapshot,
        preloadedActivePurchases = preloadedActivePurchases,
    )

    internal fun isConfigured(): Boolean = synchronized(this) { runtime != null }

    internal fun captureOsRetryJobProcessor(): com.appactor.android.pipeline.AppActorPaymentProcessor? =
        synchronized(this) {
            runtime?.takeIf { it.identityStore.currentAppUserId != null }?.paymentProcessor
        }

    internal suspend fun drainAfterProcessDeath(
        context: Context,
        timeoutMillis: Long = HEADLESS_DRAIN_TIMEOUT_MS,
    ): Boolean = drainAfterProcessDeathInternal(context = context, timeoutMillis = timeoutMillis)

    internal suspend fun drainPendingReceiptsForScheduler(): Boolean {
        val snapshot = synchronized(this) {
            runtime?.let { current ->
                AppActorOperationSnapshot(
                    runtime = current,
                    epoch = identityEpoch,
                    appUserId = current.identityStore.currentAppUserId ?: return false,
                )
            }
        } ?: return false
        return snapshot.runtime.let { current ->
            current.priorHeadlessDrainJob?.join()
            current.paymentProcessor.drainForScheduler()
        }
    }

    public suspend fun activeEntitlementKeysOffline(): Set<String> {
        val snapshot = captureOperationSnapshot(resolveAppUserId = true)
        val keys = snapshot.runtime.customerManager.activeEntitlementKeysOffline(snapshot.appUserId)
        return transitionMutex.withLock {
            val current = runtimeIfCurrentLocked(snapshot)
            if (current?.identityStore?.currentAppUserId == snapshot.appUserId) keys else emptySet()
        }
    }

    /**
     * Sets developer-defined custom attributes. Keys starting with `$` or
     * `appactor.` are reserved for AppActor system/profile context helpers.
     * A `null` value unsets that custom attribute.
     */
    public suspend fun setAttributes(attributes: Map<String, AppActorAttributeValue?>) {
        executeWrite { snapshot ->
            snapshot.runtime.attributesManager.setAttributes(
                appUserId = snapshot.appUserId,
                attributes = attributes,
            )
        }
    }

    public suspend fun setAttribute(
        key: String,
        value: AppActorAttributeValue,
    ) {
        executeWrite { snapshot ->
            snapshot.runtime.attributesManager.setAttribute(
                appUserId = snapshot.appUserId,
                key = key,
                value = value,
            )
        }
    }

    public suspend fun unsetAttribute(key: String) {
        executeWrite { snapshot ->
            snapshot.runtime.attributesManager.unsetAttribute(
                appUserId = snapshot.appUserId,
                key = key,
            )
        }
    }

    public suspend fun setEmail(email: String?) {
        email?.let(AppActorAttributesValidation::validateEmail)
        setReservedString(AppActorAttributeReservedKeys.email, email)
    }

    public suspend fun setDisplayName(displayName: String?) {
        setReservedString(AppActorAttributeReservedKeys.displayName, displayName)
    }

    public suspend fun setPhoneNumber(phoneNumber: String?) {
        phoneNumber?.let(AppActorAttributesValidation::validatePhoneNumber)
        setReservedString(AppActorAttributeReservedKeys.phoneNumber, phoneNumber)
    }

    public suspend fun setIntegrationConsent(
        purpose: AppActorIntegrationConsentPurpose,
        decision: AppActorIntegrationConsentDecision,
    ) {
        executeWrite { snapshot ->
            snapshot.runtime.integrationContextManager.setConsent(
                appUserId = snapshot.appUserId,
                purpose = purpose,
                decision = decision,
                isIdentityCurrent = { isIdentitySnapshotCurrent(snapshot) },
            )
        }
    }

    public suspend fun setIntegrationIdentifier(
        identifier: AppActorIntegrationIdentifier,
        value: String,
    ) {
        executeWrite { snapshot ->
            snapshot.runtime.integrationContextManager.setIdentifier(
                appUserId = snapshot.appUserId,
                identifier = identifier,
                value = value,
                isIdentityCurrent = { isIdentitySnapshotCurrent(snapshot) },
            )
        }
    }

    public suspend fun setIntegrationIdentifiers(
        identifiers: Map<AppActorIntegrationIdentifier, String>,
    ) {
        executeWrite { snapshot ->
            snapshot.runtime.integrationContextManager.setIdentifiers(
                appUserId = snapshot.appUserId,
                identifiers = identifiers,
                isIdentityCurrent = { isIdentitySnapshotCurrent(snapshot) },
            )
        }
    }

    public suspend fun clearIntegrationIdentifier(
        identifier: AppActorIntegrationIdentifier,
    ) {
        executeWrite { snapshot ->
            snapshot.runtime.integrationContextManager.clearIdentifier(
                appUserId = snapshot.appUserId,
                identifier = identifier,
                isIdentityCurrent = { isIdentitySnapshotCurrent(snapshot) },
            )
        }
    }

    public suspend fun collectDeviceIdentifiers() {
        executeWrite { snapshot ->
            snapshot.runtime.integrationContextManager.collectDeviceIdentifiers(
                appUserId = snapshot.appUserId,
                isIdentityCurrent = { isIdentitySnapshotCurrent(snapshot) },
            )
        }
    }

    public suspend fun getRemoteConfigs(): AppActorRemoteConfigs {
        return executeGuardedRead(resolveAppUserId = true) { snapshot ->
            val configs = snapshot.runtime.remoteConfigManager.getRemoteConfigs(appUserId = snapshot.appUserId)
            persistLastRequestIdIfCurrent(snapshot, snapshot.runtime.remoteConfigManager.requestId())
            persistRemoteConfigSource(
                snapshot = snapshot,
                source = snapshot.runtime.remoteConfigManager.lastLoadSource(),
            )
            configs
        }
    }

    public fun getRemoteConfig(key: String): AppActorConfigValue? {
        return cachedRemoteConfigs?.get(key)
    }

    public fun getRemoteConfigBool(key: String): Boolean? = getRemoteConfig(key)?.boolValue

    public fun getRemoteConfigString(key: String): String? = getRemoteConfig(key)?.stringValue

    public fun getRemoteConfigNumber(key: String): Double? = getRemoteConfig(key)?.doubleValue

    public fun getRemoteConfigInt(key: String): Int? = getRemoteConfig(key)?.intValue

    public suspend fun getStorefront(): AppActorStorefront? {
        val currentRuntime = currentRuntimeSnapshot() ?: return null
        awaitStartupIfNeeded(currentRuntime)
        return currentRuntimeSnapshot()
            ?.takeIf { it.sessionId == currentRuntime.sessionId }
            ?.storeAdapter
            ?.currentStorefront()
    }

    public fun getStoreCapabilities(): Set<AppActorStoreCapability> {
        return currentRuntimeSnapshot()
            ?.storeAdapter
            ?.currentCapabilities()
            .orEmpty()
    }

    public fun canMakePurchases(
        requiredCapabilities: Set<AppActorStoreCapability> = emptySet(),
    ): Boolean {
        return currentRuntimeSnapshot()
            ?.storeAdapter
            ?.canMakePurchases(requiredCapabilities)
            ?: false
    }

    public suspend fun purchase(
        activity: Activity,
        appActorPackage: AppActorPackage,
        oldPurchaseToken: String? = null,
        replacementMode: AppActorSubscriptionReplacementMode? = null,
    ): AppActorPurchaseResult = purchaseInternal(
        activity = activity,
        appActorPackage = appActorPackage,
        oldPurchaseToken = oldPurchaseToken,
        replacementMode = replacementMode,
        screenContext = null,
    )

    internal suspend fun purchaseForScreens(
        activity: Activity,
        appActorPackage: AppActorPackage,
        screenContext: com.appactor.android.models.AppActorScreenContext,
        oldPurchaseToken: String? = null,
        replacementMode: AppActorSubscriptionReplacementMode? = null,
    ): AppActorPurchaseResult = purchaseInternal(
        activity = activity,
        appActorPackage = appActorPackage,
        oldPurchaseToken = oldPurchaseToken,
        replacementMode = replacementMode,
        screenContext = screenContext,
    )

    public suspend fun restorePurchases(): AppActorCustomerInfo =
        executeStoreSync { snapshot ->
            val info = snapshot.runtime.paymentProcessor.restorePurchases(
                appUserIdOverride = snapshot.appUserId,
            )
            snapshot.runtime.purchaseActivityGeneration.incrementAndGet()
            val effectiveUserId = info.appUserId?.takeIf { it.isNotBlank() }
                ?: snapshot.runtime.identityStore.currentAppUserId
                ?: snapshot.appUserId
            reconcileAndPublishCustomerInfo(
                snapshot = snapshot.copy(appUserId = effectiveUserId),
                info = info,
                defaultSource = AppActorDiagnosticsDataSource.Network,
            )
        }

    /** Recovery hook for plugin bridges. Drains queued receipts before refreshing the customer. */
    public suspend fun drainReceiptQueueAndRefreshCustomer(): AppActorCustomerInfo =
        executeGuardedRead(resolveAppUserId = true) { snapshot ->
            snapshot.runtime.paymentProcessor.drainAll()
            refreshCurrentUsersCustomerInfo(snapshot)
        }

    public suspend fun syncPurchases(): AppActorCustomerInfo =
        executeStoreSync { snapshot ->
            snapshot.runtime.paymentProcessor.syncCurrentPurchases(
                appUserIdOverride = snapshot.appUserId,
            )
            snapshot.runtime.purchaseActivityGeneration.incrementAndGet()
            refreshCurrentUsersCustomerInfo(snapshot)
        }

    /**
     * Parses a web-purchase redemption URL string (such as a Stripe checkout bounce URL with
     * `#token=<token>`). Returns `null` if the URL does not contain a valid redemption token.
     */
    public fun parseAsWebPurchaseRedemption(url: String): AppActorWebPurchaseRedemption? =
        AppActorWebPurchaseRedemption.parse(url)

    /**
     * Parses a web-purchase redemption [Uri]. Returns `null` if the URI does not contain a valid
     * redemption token.
     */
    public fun parseAsWebPurchaseRedemption(uri: Uri): AppActorWebPurchaseRedemption? =
        AppActorWebPurchaseRedemption.parse(uri)

    /**
     * Parses a web-purchase redemption [Intent]. Returns `null` if the intent is `null`, has a
     * non-`ACTION_VIEW` action, does not satisfy [matching] (or the default redemption URI matcher
     * when [matching] is `null`), or its data URI does not contain a valid redemption token.
     *
     * When [matching] is `null`, only URIs containing an explicit `redemption_token` parameter in
     * the fragment or query, or whose lowercased host or any path segment is `redeem` or
     * `redeem_web_purchase`, are parsed.
     */
    @JvmOverloads
    public fun parseAsWebPurchaseRedemption(
        intent: Intent?,
        matching: ((Uri) -> Boolean)? = null,
    ): AppActorWebPurchaseRedemption? {
        if (intent == null) return null
        if (intent.action != null && intent.action != Intent.ACTION_VIEW) return null
        val uri = intent.data ?: return null
        val matches = if (matching != null) {
            matching(uri)
        } else {
            AppActorWebPurchaseRedemption.isDefaultRedemptionUri(uri)
        }
        if (!matches) return null
        return AppActorWebPurchaseRedemption.parse(uri)
    }

    /**
     * Redeems a single-use web-purchase token for the current `appUserId` and refreshes
     * the customer snapshot on success.
     */
    public suspend fun redeemWebPurchase(
        redemption: AppActorWebPurchaseRedemption,
    ): AppActorWebPurchaseRedemptionResult = redeemWebPurchaseInternal(redemption)

    /**
     * Parses [intent] as a web-purchase redemption link and redeems it if present. Returns `null`
     * when [intent] does not satisfy [matching] (or the default redemption URI matcher) or does
     * not contain a valid redemption token.
     */
    public suspend fun redeemWebPurchase(
        intent: Intent?,
        matching: ((Uri) -> Boolean)? = null,
    ): AppActorWebPurchaseRedemptionResult? {
        val redemption = parseAsWebPurchaseRedemption(intent, matching) ?: return null
        return redeemWebPurchase(redemption)
    }

    internal suspend fun getOrCreateRedemptionRetryKeyIfCurrent(
        snapshot: AppActorOperationSnapshot,
        token: String,
    ): String? = getOrCreateRedemptionRetryKeyIfCurrentInternal(snapshot = snapshot, token = token)

    internal fun redemptionRetryKeyCountForTests(): Int =
        synchronized(redemptionRetryKeys) { redemptionRetryKeys.size }

    private fun publishReceiptPipelineEvent(
        runtimeSessionId: Long,
        event: AppActorReceiptPipelineEvent,
    ) {
        val (callback, platformInfo) = synchronized(this) {
            val currentRuntime = runtime ?: return
            if (currentRuntime.sessionId != runtimeSessionId) {
                return
            }
            currentRuntime.onReceiptPipelineEvent to currentRuntime.configuration.options.platformInfo
        }
        deliverOnMainIfCurrent(runtimeSessionId) {
            callback?.invoke(event)
        }
        emitDebugEvent(
            runtimeSessionId = runtimeSessionId,
            category = AppActorDebugCategory.ReceiptPipeline,
            level = com.appactor.android.models.AppActorLogLevel.Debug,
            name = "receipt_pipeline_event",
            message = "Receipt pipeline event emitted.",
            requestId = (event as? AppActorReceiptPipelineEvent.PostedOk)?.requestId,
            attributes = platformDebugAttributes(platformInfo),
        )
    }

    internal fun publishReceiptPipelineEventInternal(
        runtimeSessionId: Long,
        event: AppActorReceiptPipelineEvent,
    ): Unit = publishReceiptPipelineEvent(runtimeSessionId, event)

    internal suspend fun awaitBootstrapForTests() {
        val currentRuntime = currentRuntimeSnapshot() ?: return
        awaitStartupIfNeeded(currentRuntime)
    }

    internal suspend fun captureOperationSnapshot(
        resolveAppUserId: Boolean,
        awaitBootstrapCompletion: Boolean = false,
    ): AppActorOperationSnapshot = captureOperationSnapshotInternal(
        resolveAppUserId = resolveAppUserId,
        awaitBootstrapCompletion = awaitBootstrapCompletion,
    )

    internal fun deliverOnMain(block: () -> Unit) {
        val mainLooper = Looper.getMainLooper()
        if (mainLooper == null || mainLooper.thread === Thread.currentThread()) {
            block()
        } else {
            Handler(mainLooper).post(block)
        }
    }

    internal fun deliverOnMainIfCurrent(
        runtimeSessionId: Long,
        expectedEpoch: Long? = null,
        block: () -> Unit,
    ) {
        deliverOnMain {
            val isCurrent = synchronized(this) {
                val currentRuntime = runtime ?: return@synchronized false
                currentRuntime.sessionId == runtimeSessionId &&
                    (expectedEpoch == null || identityEpoch == expectedEpoch)
            }
            if (!isCurrent) {
                return@deliverOnMain
            }
            block()
        }
    }
}
