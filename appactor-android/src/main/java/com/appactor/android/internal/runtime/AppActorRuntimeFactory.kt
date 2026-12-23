package com.appactor.android.internal.runtime

import java.io.File
import android.content.Context
import androidx.core.content.pm.PackageInfoCompat
import com.appactor.android.backend.client.AppActorHttpBackendClient
import com.appactor.android.backend.dto.AppActorExperimentSummaryDTO
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.cache.AppActorCacheDiskStore
import com.appactor.android.cache.AppActorCacheResource
import com.appactor.android.cache.AppActorCustomerCacheStore
import com.appactor.android.cache.AppActorETagManager
import com.appactor.android.cache.AppActorExperimentCacheStore
import com.appactor.android.cache.AppActorOfflineProductCatalogStore
import com.appactor.android.cache.AppActorOfferingsCacheStore
import com.appactor.android.cache.AppActorRemoteConfigsCacheStore
import com.appactor.android.managers.AppActorCustomerManager
import com.appactor.android.managers.AppActorAttributesManager
import com.appactor.android.managers.AppActorDeviceIdentifierCollector
import com.appactor.android.managers.AppActorExperimentManager
import com.appactor.android.managers.AppActorIntegrationContextManager
import com.appactor.android.managers.AppActorOfferingsManager
import com.appactor.android.managers.AppActorRemoteConfigManager
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorIntegrationEnvironmentResolver
import com.appactor.android.models.AppActorReceiptPipelineEvent
import com.appactor.android.pipeline.AppActorPaymentProcessor
import com.appactor.android.storage.AppActorAtomicJsonPostedLedgerStore
import com.appactor.android.storage.AppActorAtomicJsonReceiptQueueStore
import com.appactor.android.storage.AppActorEncryptedIntegrationContextStore
import com.appactor.android.storage.AppActorSharedPrefsAttributeQueueStore
import com.appactor.android.storage.AppActorSharedPrefsIdentityStore
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext

internal class AppActorRuntimeFactory(
    private val storeAdapterFactory: (AppActorConfiguration) -> AppActorStoreAdapter,
    private val appVersionProvider: (Context) -> String?,
    private val countryProvider: () -> String?,
) {

    // No SDK singleton, lifecycle observers, identification or startup sync.
    suspend fun drainHeadless(configuration: AppActorConfiguration, queue: AppActorAtomicJsonReceiptQueueStore): Boolean {
        val context = configuration.applicationContext
        val directory = configuration.storageDirectory
        val identity = AppActorSharedPrefsIdentityStore(context, directory)
        val attributeQueueStore = AppActorSharedPrefsAttributeQueueStore(context, configuration.apiKey, directory)
        if (identity.currentAppUserId == null) return true
        val backend = AppActorHttpBackendClient(configuration)
        val cache = AppActorETagManager(
            diskStore = AppActorCacheDiskStore(context, File(directory, "http-cache")),
            responseVerificationEnabled = configuration.options.verifyResponseSignatures ||
                configuration.options.requireResponseSignatures,
        )
        val catalog = AppActorOfflineProductCatalogStore(cache)
        val adapter = storeAdapterFactory(configuration)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + appActorBackgroundExceptionHandler)
        try {
            val offerings = AppActorOfferingsManager(
                backendClient = backend, cacheStore = AppActorOfferingsCacheStore(cache),
                offlineProductCatalogStore = catalog, storeAdapter = adapter, backgroundScope = scope,
            )
            val customer = AppActorCustomerManager(
                configuration = configuration, backendClient = backend, cacheStore = AppActorCustomerCacheStore(cache),
                identityStore = identity, offeringsManager = offerings, offlineProductCatalogStore = catalog,
                storeAdapter = adapter, backgroundScope = scope, receiptQueueStore = queue,
            )
            // Only deliver already queued mutations. No new profile or identifier collection in a job.
            val attributes = AppActorAttributesManager(
                backendClient = backend,
                queueStore = attributeQueueStore,
                identityStore = identity,
                packageName = context.packageName,
                appVersionProvider = { null },
                countryProvider = { null },
            )
            val worker = AppActorPaymentProcessor(
                configuration, backend, adapter, queue, AppActorAtomicJsonPostedLedgerStore(context, directory),
                customer, identity, offerings, catalog, context.packageName, backgroundScope = scope, headless = true,
                beforeReceipt = { user -> attributes.prepareForReceipt(user, collectProfile = false) },
            )
            return try {
                worker.drainForScheduler()
            } finally {
                worker.shutdown()
            }
        } finally {
            scope.cancel()
            adapter.shutdown()
            // Shared catalog and customer fetches use a separate scope and may still write caches.
            withContext(NonCancellable) { scope.coroutineContext[Job]?.join() }
        }
    }

    fun create(
        configuration: AppActorConfiguration,
        sessionId: Long,
        callbackState: AppActorCallbackState = AppActorCallbackState(),
        onPipelineEvent: (AppActorReceiptPipelineEvent) -> Unit,
    ): AppActorRuntimeState {
        val directory = configuration.storageDirectory
        val identityStore = AppActorSharedPrefsIdentityStore(configuration.applicationContext, directory)
        val cacheDiskStore = AppActorCacheDiskStore(configuration.applicationContext, File(directory, "http-cache"))
        val eTagManager = AppActorETagManager(
            diskStore = cacheDiskStore,
            responseVerificationEnabled = configuration.options.verifyResponseSignatures ||
                configuration.options.requireResponseSignatures,
        )
        eTagManager.clearUnverifiedIfNeeded()

        identityStore.installId
        val previousUser = identityStore.currentAppUserId
        var freshlyMintedAnonymousAppUserId: String? = null
        identityStore.onAnonymousAppUserMinted = { minted -> freshlyMintedAnonymousAppUserId = minted }
        identityStore.resolveAppUserId(configuration.appUserId)
        identityStore.clearLegacyIdentityState()

        val backendClient = AppActorHttpBackendClient(configuration)
        val storeAdapter = storeAdapterFactory(configuration)
        val offeringsCacheStore = AppActorOfferingsCacheStore(eTagManager)
        val offlineProductCatalogStore = AppActorOfflineProductCatalogStore(eTagManager)
        val customerCacheStore = AppActorCustomerCacheStore(eTagManager)
        val remoteConfigsCacheStore = AppActorRemoteConfigsCacheStore(eTagManager)
        val experimentCacheStore = AppActorExperimentCacheStore(
            eTagManager = eTagManager,
            apiKeyHash = AppActorCacheResource.apiKeyScopeHash(configuration.apiKey),
        )
        val attributeQueueStore = AppActorSharedPrefsAttributeQueueStore(configuration.applicationContext, configuration.apiKey, directory)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + appActorBackgroundExceptionHandler)
        var experimentManagerRef: AppActorExperimentManager? = null
        if (previousUser != null && previousUser != identityStore.currentAppUserId) experimentCacheStore.clearAssignments()
        val onExperiments: (AppActorExperimentSummaryDTO, Boolean) -> Unit = { summary, verified ->
            identityStore.currentAppUserId?.let { experimentManagerRef?.observeCatalog(it, summary, verified) }
        }
        val offeringsManager = AppActorOfferingsManager(
            onExperiments = onExperiments,
            backendClient = backendClient,
            cacheStore = offeringsCacheStore,
            offlineProductCatalogStore = offlineProductCatalogStore,
            storeAdapter = storeAdapter,
            backgroundScope = scope,
            offeringOverrideProvider = {
                experimentManagerRef?.activeOfferingOverride(identityStore.currentAppUserId)
            },
            onOfferingOverrideApplied = { offeringId ->
                experimentManagerRef?.reportOfferingOverrideExposureIfNeeded(
                    appUserId = identityStore.currentAppUserId,
                    offeringId = offeringId,
                )
            },
        )
        val receiptQueueStore = AppActorAtomicJsonReceiptQueueStore(configuration.applicationContext, directory)
        val customerManager = AppActorCustomerManager(
            configuration = configuration,
            backendClient = backendClient,
            cacheStore = customerCacheStore,
            identityStore = identityStore,
            offeringsManager = offeringsManager,
            offlineProductCatalogStore = offlineProductCatalogStore,
            storeAdapter = storeAdapter,
            backgroundScope = scope,
            receiptQueueStore = receiptQueueStore,
        )
        val remoteConfigManager = AppActorRemoteConfigManager(
            onExperiments = onExperiments,
            backendClient = backendClient,
            cacheStore = remoteConfigsCacheStore,
            appVersionProvider = { appVersionProvider(configuration.applicationContext) },
            countryProvider = countryProvider,
            backgroundScope = scope,
        )
        val experimentManager = AppActorExperimentManager(
            activeEntitlements = { customerManager.cachedInfo(it)?.activeEntitlementKeys.orEmpty() },
            backendClient = backendClient,
            cacheStore = experimentCacheStore,
            appVersionProvider = { appVersionProvider(configuration.applicationContext) },
            countryProvider = countryProvider,
            backgroundScope = scope,
            context = configuration.applicationContext,
            directory = directory,
        ).also { experimentManagerRef = it }
        identityStore.onIdentityChanged = experimentManager::invalidateIdentity
        val postedLedgerStore = AppActorAtomicJsonPostedLedgerStore(configuration.applicationContext, directory)
        val attributesManager = AppActorAttributesManager(
            appBuildProvider = {
                val context = configuration.applicationContext
                try {
                    PackageInfoCompat.getLongVersionCode(
                        context.packageManager.getPackageInfo(context.packageName, 0),
                    ).toString()
                } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                    null
                } catch (_: SecurityException) {
                    null
                }
            },
            backendClient = backendClient,
            queueStore = attributeQueueStore,
            identityStore = identityStore,
            packageName = configuration.applicationContext.packageName,
            appVersionProvider = { appVersionProvider(configuration.applicationContext) },
            platformInfoProvider = { configuration.options.platformInfo },
            countryProvider = countryProvider,
        )
        val integrationContextStore = AppActorEncryptedIntegrationContextStore(
            context = configuration.applicationContext,
            apiKey = configuration.apiKey,
            directory = directory,
        )
        val integrationContextManager = AppActorIntegrationContextManager(
            backendClient = backendClient,
            store = integrationContextStore,
            environment = AppActorIntegrationEnvironmentResolver.resolve(
                explicitOverride = configuration.integrationEnvironment,
                configurationEnvironment = configuration.environment,
            ),
            deviceIdentifierCollector = AppActorDeviceIdentifierCollector(configuration.applicationContext),
            initialFreshlyMintedAnonymousAppUserId = freshlyMintedAnonymousAppUserId,
        )
        identityStore.onAnonymousAppUserMinted = integrationContextManager::markFreshlyMintedAnonymousUser
        val cachedCustomerInfo = identityStore.currentAppUserId
            ?.let(customerManager::cachedInfo)
            ?: AppActorCustomerInfo.empty

        return AppActorRuntimeState(
            sessionId = sessionId,
            configuration = configuration,
            identityStore = identityStore,
            eTagManager = eTagManager,
            backendClient = backendClient,
            storeAdapter = storeAdapter,
            offeringsCacheStore = offeringsCacheStore,
            offlineProductCatalogStore = offlineProductCatalogStore,
            customerCacheStore = customerCacheStore,
            receiptQueueStore = receiptQueueStore,
            postedLedgerStore = postedLedgerStore,
            offeringsManager = offeringsManager,
            customerManager = customerManager,
            attributesManager = attributesManager,
            integrationContextManager = integrationContextManager,
            paymentProcessor = AppActorPaymentProcessor(
                configuration = configuration,
                backendClient = backendClient,
                storeAdapter = storeAdapter,
                queueStore = receiptQueueStore,
                postedLedgerStore = postedLedgerStore,
                customerManager = customerManager,
                identityStore = identityStore,
                offeringsManager = offeringsManager,
                offlineProductCatalogStore = offlineProductCatalogStore,
                packageName = configuration.applicationContext.packageName,
                beforeReceipt = { user -> attributesManager.prepareForReceipt(user) },
                onPipelineEvent = onPipelineEvent,
                backgroundScope = scope,
                integrationInstallIdProvider = { integrationContextManager.cachedInstallId },
            ),
            scope = scope,
            remoteConfigManager = remoteConfigManager,
            experimentManager = experimentManager,
            onCustomerInfoChanged = callbackState.onCustomerInfoChanged,
            onReceiptPipelineEvent = callbackState.onReceiptPipelineEvent,
            lastCustomerInfo = cachedCustomerInfo,
        )
    }
}
