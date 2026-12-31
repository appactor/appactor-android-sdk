package com.appactor.screens

import com.appactor.android.spi.AppActorScreensResetListener
import com.appactor.android.spi.AppActorScreensRuntimeSnapshot
import com.appactor.android.spi.AppActorScreensSpi
import com.appactor.android.spi.InternalAppActorScreensApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.lang.ref.WeakReference
import java.time.Instant
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Coordinates placement evaluation, local bucketing, sticky `variantId`, atomic frequency
 * reservations, and the single presentation lock for `:appactor-screens`.
 * Completely independent from the core purchase lock.
 */
@OptIn(InternalAppActorScreensApi::class)
internal class PresentationCoordinator(
    private val screenRepository: ScreenRepository,
    private val assignmentStore: PlacementAssignmentStore = PlacementAssignmentStore(
        screenRepository.storageNamespaceForPlacements(),
    ),
    private val frequencyStore: PlacementFrequencyStore = sharedFrequencyStoreFor(
        namespace = screenRepository.storageNamespaceForPlacements(),
    ),
    private val runtimeSnapshotProvider: () -> AppActorScreensRuntimeSnapshot? = {
        AppActorScreensSpi.runtimeSnapshot()
    },
    private val operationEpochProvider: () -> Long = { AppActorScreensSpi.operationEpoch },
    private val nowEpochSecondsProvider: () -> Double = { AppActorScreensSpi.calibratedNowSeconds() },
    private val elapsedMsProvider: () -> Long = { AppActorScreensSpi.elapsedRealtimeMs() },
    private val onScreenShown: ((ScreenShownExposure) -> Unit)? = null,
    private val platform: String = "android",
    private val countryProvider: () -> String? = { null },
    private val appVersionProvider: () -> String? = { null },
    private val telemetryQueue: ScreenTelemetryQueue? = null,
) {
    private enum class PresentationState {
        READY,
        COMMITTED,
        ENDED,
    }

    private data class ResolvedOnlineSelection(
        val manifestSnapshot: VerifiedManifestSnapshot,
        val campaign: PublicScreenManifestCampaign,
        val variant: PublicScreenManifestVariant,
        val entry: ScreenCatalogEntry,
        val reservationId: String?,
    )

    private val sharedState: SharedNamespaceState = sharedStateFor(
        screenRepository.storageNamespaceForPlacements(),
    )
    private val activePresentationId: AtomicReference<String?>
        get() = sharedState.activePresentationId

    private val resetListener = AppActorScreensResetListener { resetApiKey ->
        if (resetApiKey == screenRepository.storageNamespaceForPlacements().apiKey) {
            sharedState.activePresentationId.set(null)
            frequencyStore.clear()
            assignmentStore.clear()
        }
    }

    init {
        AppActorScreensSpi.registerResetListener(resetListener)
    }

    internal fun cachedManifestPlacementKeys(): Pair<Int, List<String>>? {
        val snapshot = screenRepository.currentValidManifestSnapshot() ?: return null
        return snapshot.manifest.generation to snapshot.manifest.placements.map { it.key }
    }

    internal suspend fun cachedManifestPlacementKeysAsync(): Pair<Int, List<String>>? =
        withContext(Dispatchers.IO) { cachedManifestPlacementKeys() }

    /**
     * Warms the verified manifest and winning variant pack for [placementKey].
     * Never acquires the presentation lock, never reserves frequency, never persists sticky
     * assignments, and never emits `screen_shown`.
     */
    internal suspend fun preloadPlacement(
        placementKey: String,
        preferredLocales: List<String> = listOf(ScreenLocaleResolver.DEFAULT_LANGUAGE),
        attributes: Map<String, JsonPrimitive> = emptyMap(),
        country: String? = countryProvider(),
        appVersion: String? = appVersionProvider(),
        timeoutMs: Long = screenRepository.coldStartDeadlineMs,
    ): ScreenOperationResult<VerifiedScreenPack> {
        val snapshot = runtimeSnapshotProvider()
            ?: return ScreenOperationResult.Failure(ScreenError.NotConfigured)
        if (snapshot.installId.isBlank()) {
            return ScreenOperationResult.Failure(ScreenError.Failed("installId must not be blank"))
        }

        val startEpoch = operationEpochProvider()
        val startAppUserId = snapshot.appUserId
        val deadlineMs = elapsedMsProvider() + timeoutMs.coerceAtLeast(0L)
        val mergedAttributes = mergeAttributes(snapshot.queuedAttributes, attributes)

        val manifestSnapshot = when (
            val manifestResult = screenRepository.loadManifest(
                timeoutMs = remainingBudgetMs(deadlineMs),
                forceRefresh = false,
                verifyEntryPacks = false,
                preferredLocales = preferredLocales,
            )
        ) {
            is ScreenOperationResult.Success -> manifestResult.value
            is ScreenOperationResult.Failure -> return manifestResult
        }

        if (!isIdentityUnchanged(startEpoch, startAppUserId)) {
            return ScreenOperationResult.Failure(ScreenError.Skipped(identityMismatchReason(startEpoch)))
        }

        val selection = when (
            val selected = withContext(Dispatchers.IO) {
                selectOnlineCandidate(
                    manifestSnapshot = manifestSnapshot,
                    placementKey = placementKey,
                    snapshot = snapshot,
                    mergedAttributes = mergedAttributes,
                    country = country,
                    appVersion = appVersion,
                    reserveFrequency = false,
                    preferredLocales = preferredLocales,
                )
            }
        ) {
            is ScreenOperationResult.Success -> selected.value
            is ScreenOperationResult.Failure -> return selected
        }

        val packResult = screenRepository.loadPackForEntry(
            manifestSnapshot = selection.manifestSnapshot,
            entry = selection.entry,
            preferredLocales = preferredLocales,
            deadlineMs = deadlineMs,
            startEpoch = startEpoch,
        )
        if (!isIdentityUnchanged(startEpoch, startAppUserId)) {
            return ScreenOperationResult.Failure(ScreenError.Skipped(identityMismatchReason(startEpoch)))
        }
        return packResult
    }

    /** Acquires the presentation lock, evaluates rules, prepares the winning pack, and returns a presentation handle. */
    internal suspend fun presentPlacement(
        placementKey: String,
        preferredLocales: List<String> = listOf(ScreenLocaleResolver.DEFAULT_LANGUAGE),
        attributes: Map<String, JsonPrimitive> = emptyMap(),
        country: String? = countryProvider(),
        appVersion: String? = appVersionProvider(),
        timeoutMs: Long = screenRepository.coldStartDeadlineMs,
    ): ScreenOperationResult<PreparedPresentation> {
        val presentationId = UUID.randomUUID().toString()
        if (!activePresentationId.compareAndSet(null, presentationId)) {
            return ScreenOperationResult.Failure(ScreenError.AlreadyPresented)
        }

        val reservedIdRef = AtomicReference<String?>(null)
        var transferredToHandle = false
        try {
            val snapshot = runtimeSnapshotProvider()
                ?: return ScreenOperationResult.Failure(ScreenError.NotConfigured)
            if (snapshot.installId.isBlank()) {
                return ScreenOperationResult.Failure(ScreenError.Failed("installId must not be blank"))
            }

            val startEpoch = operationEpochProvider()
            val startAppUserId = snapshot.appUserId
            val deadlineMs = elapsedMsProvider() + timeoutMs.coerceAtLeast(0L)
            val mergedAttributes = mergeAttributes(snapshot.queuedAttributes, attributes)

            val manifestResult = screenRepository.loadManifest(
                timeoutMs = remainingBudgetMs(deadlineMs),
                forceRefresh = false,
                verifyEntryPacks = false,
                preferredLocales = preferredLocales,
            )

            if (!isIdentityUnchanged(startEpoch, startAppUserId)) {
                return ScreenOperationResult.Failure(ScreenError.Skipped(identityMismatchReason(startEpoch)))
            }

            val manifestSnapshot = when (manifestResult) {
                is ScreenOperationResult.Success -> manifestResult.value
                is ScreenOperationResult.Failure -> {
                    val fallbackOutcome = withContext(Dispatchers.IO) {
                        tryOfflineFallbackIfEligible(
                            presentationId = presentationId,
                            placementKey = placementKey,
                            preferredLocales = preferredLocales,
                            startEpoch = startEpoch,
                            appUserId = startAppUserId,
                            onlineError = manifestResult.error,
                        )
                    }
                    if (fallbackOutcome is ScreenOperationResult.Success) {
                        transferredToHandle = true
                    }
                    return fallbackOutcome
                }
            }

            val selection = when (
                val selected = withContext(Dispatchers.IO) {
                    selectOnlineCandidate(
                        manifestSnapshot = manifestSnapshot,
                        placementKey = placementKey,
                        snapshot = snapshot,
                        mergedAttributes = mergedAttributes,
                        country = country,
                        appVersion = appVersion,
                        reserveFrequency = true,
                        preferredLocales = preferredLocales,
                        onReserved = { id -> reservedIdRef.set(id) },
                    )
                }
            ) {
                is ScreenOperationResult.Success -> selected.value
                is ScreenOperationResult.Failure -> return selected
            }
            val reservedId = selection.reservationId ?: reservedIdRef.get()

            val packResult = screenRepository.loadPackForEntry(
                manifestSnapshot = selection.manifestSnapshot,
                entry = selection.entry,
                preferredLocales = preferredLocales,
                deadlineMs = deadlineMs,
                startEpoch = startEpoch,
            )
            if (!isIdentityUnchanged(startEpoch, startAppUserId)) {
                return ScreenOperationResult.Failure(ScreenError.Skipped(identityMismatchReason(startEpoch)))
            }

            val pack = when (packResult) {
                is ScreenOperationResult.Success -> packResult.value
                is ScreenOperationResult.Failure -> {
                    // Release reservation before considering Tier 2 fallback for transient pack unavailability.
                    reservedIdRef.getAndSet(null)?.let(frequencyStore::release)
                    val fallbackOutcome = withContext(Dispatchers.IO) {
                        tryOfflineFallbackIfEligible(
                            presentationId = presentationId,
                            placementKey = placementKey,
                            preferredLocales = preferredLocales,
                            startEpoch = startEpoch,
                            appUserId = startAppUserId,
                            onlineError = packResult.error,
                        )
                    }
                    if (fallbackOutcome is ScreenOperationResult.Success) {
                        transferredToHandle = true
                    }
                    return fallbackOutcome
                }
            }

            val handle = buildHandle(
                presentationId = presentationId,
                placementKey = placementKey,
                campaignId = selection.campaign.id,
                variantId = selection.variant.id,
                splitVersion = selection.campaign.splitVersion,
                screenId = selection.variant.screenId,
                revisionId = selection.variant.revisionId,
                buildId = selection.variant.buildId,
                environment = manifestSnapshot.manifest.environment,
                pack = pack,
                isOfflineFallback = false,
                reservationId = reservedId,
                startEpoch = startEpoch,
                appUserId = startAppUserId,
            )
            reservedIdRef.set(null)
            transferredToHandle = true
            return ScreenOperationResult.Success(handle)
        } catch (cancel: CancellationException) {
            throw cancel
        } finally {
            if (!transferredToHandle) {
                reservedIdRef.getAndSet(null)?.let(frequencyStore::release)
                activePresentationId.compareAndSet(presentationId, null)
            }
        }
    }

    private fun selectOnlineCandidate(
        manifestSnapshot: VerifiedManifestSnapshot,
        placementKey: String,
        snapshot: AppActorScreensRuntimeSnapshot,
        mergedAttributes: Map<String, JsonPrimitive>,
        country: String?,
        appVersion: String?,
        reserveFrequency: Boolean,
        preferredLocales: List<String>,
        onReserved: ((String) -> Unit)? = null,
    ): ScreenOperationResult<ResolvedOnlineSelection> {
        val placement = manifestSnapshot.manifest.placements.firstOrNull { it.key == placementKey }
        if (placement == null) {
            // Valid online manifest has no matching placement: explicitly block Tier 2 fallback.
            screenRepository.resolveFallbackScreen(
                placementKey = placementKey,
                preferredLocales = preferredLocales,
                onlineDecision = FallbackEligibility.ONLINE_NO_MATCH,
            )
            return ScreenOperationResult.Failure(ScreenError.Skipped("online_no_match"))
        }

        val combinedBlocked = manifestSnapshot.manifest.blockedRevisionIds.toSet() +
            screenRepository.knownBlockedRevisionIds()

        // Retry only if an external concurrent reservation filled the matched campaign's cap between evaluate & reserve.
        val maxAttempts = placement.campaigns.size.coerceAtLeast(1)
        for (attempt in 0 until maxAttempts) {
            val now = nowEpochSecondsProvider()
            val impressions = frequencyStore.activeImpressions(placement.campaigns, now)
            val evaluation = PlacementRuleEngine.evaluate(
                campaigns = placement.campaigns,
                entries = manifestSnapshot.manifest.entries,
                blockedRevisionIds = combinedBlocked,
                context = PlacementEvaluationContext(
                    nowEpochSeconds = now,
                    country = country,
                    appVersion = appVersion,
                    platform = platform,
                    entitlements = snapshot.activeEntitlementKeys,
                    attributes = mergedAttributes,
                    campaignImpressions = impressions,
                ),
            )

            val matchedCampaign = evaluation.matched
            if (matchedCampaign == null) {
                val eligibility = evaluation.fallbackEligibility()
                // Pass exact online decision so Tier 2 fallback is strictly blocked.
                screenRepository.resolveFallbackScreen(
                    placementKey = placementKey,
                    preferredLocales = preferredLocales,
                    blockedRevisionIds = combinedBlocked,
                    onlineDecision = eligibility,
                )
                return ScreenOperationResult.Failure(ScreenError.Skipped(eligibility.skippedReason()))
            }

            val variant = assignmentStore.resolveVariant(matchedCampaign, snapshot.installId)
                ?: return ScreenOperationResult.Failure(ScreenError.Skipped("missing_target"))
            val entry = manifestSnapshot.manifest.entries[variant.screenId]
                ?: return ScreenOperationResult.Failure(ScreenError.Skipped("not_active_in_catalog"))
            if (ScreenPackValidator.validateCompatibility(
                    minSdkVersion = entry.minSdkVersion,
                    capabilities = entry.capabilities,
                    currentSdkVersion = screenRepository.currentSdkVersion,
                    supportedCapabilities = screenRepository.supportedCapabilities,
                ) != null
            ) {
                return ScreenOperationResult.Failure(ScreenError.Skipped("incompatible_screen"))
            }

            var reservationId: String? = null
            val cap = matchedCampaign.frequencyCap
            if (reserveFrequency && cap != null) {
                reservationId = frequencyStore.reserve(matchedCampaign.id, cap)
                if (reservationId == null) {
                    if (attempt + 1 < maxAttempts) continue
                    screenRepository.resolveFallbackScreen(
                        placementKey = placementKey,
                        preferredLocales = preferredLocales,
                        blockedRevisionIds = combinedBlocked,
                        onlineDecision = FallbackEligibility.FREQUENCY_CAP_REACHED,
                    )
                    return ScreenOperationResult.Failure(ScreenError.Skipped("frequency_cap_reached"))
                }
                onReserved?.invoke(reservationId)
            }

            return ScreenOperationResult.Success(
                ResolvedOnlineSelection(
                    manifestSnapshot = manifestSnapshot,
                    campaign = matchedCampaign,
                    variant = variant,
                    entry = entry,
                    reservationId = reservationId,
                ),
            )
        }

        screenRepository.resolveFallbackScreen(
            placementKey = placementKey,
            preferredLocales = preferredLocales,
            blockedRevisionIds = combinedBlocked,
            onlineDecision = FallbackEligibility.FREQUENCY_CAP_REACHED,
        )
        return ScreenOperationResult.Failure(ScreenError.Skipped("frequency_cap_reached"))
    }

    private fun tryOfflineFallbackIfEligible(
        presentationId: String,
        placementKey: String,
        preferredLocales: List<String>,
        startEpoch: Long,
        appUserId: String?,
        onlineError: ScreenError,
    ): ScreenOperationResult<PreparedPresentation> {
        if (onlineError is ScreenError.Skipped) {
            return ScreenOperationResult.Failure(onlineError)
        }
        if (!isIdentityUnchanged(startEpoch, appUserId)) {
            return ScreenOperationResult.Failure(ScreenError.Skipped(identityMismatchReason(startEpoch)))
        }

        val fallback = screenRepository.resolveFallbackScreen(
            placementKey = placementKey,
            preferredLocales = preferredLocales,
            onlineDecision = FallbackEligibility.UNAVAILABLE,
        )
        return when (fallback) {
            is ScreenOperationResult.Success -> {
                val valid = fallback.value
                val pack = offlinePackToVerifiedScreenPack(valid)
                val handle = buildHandle(
                    presentationId = presentationId,
                    placementKey = placementKey,
                    campaignId = null,
                    variantId = null,
                    splitVersion = null,
                    screenId = valid.payload.screenKey,
                    revisionId = valid.payload.revisionId,
                    buildId = valid.payload.buildId,
                    environment = valid.payload.environment,
                    pack = pack,
                    isOfflineFallback = true,
                    reservationId = null,
                    startEpoch = startEpoch,
                    appUserId = appUserId,
                )
                ScreenOperationResult.Success(handle)
            }
            is ScreenOperationResult.Failure -> {
                if (fallback.error is ScreenError.Skipped && fallback.error.reason == "revision_blocked") {
                    fallback
                } else {
                    ScreenOperationResult.Failure(onlineError)
                }
            }
        }
    }

    private fun buildHandle(
        presentationId: String,
        placementKey: String,
        campaignId: String?,
        variantId: String?,
        splitVersion: Int?,
        screenId: String,
        revisionId: String,
        buildId: String,
        environment: String,
        pack: VerifiedScreenPack,
        isOfflineFallback: Boolean,
        reservationId: String?,
        startEpoch: Long,
        appUserId: String?,
    ): PreparedPresentation {
        val stateLock = ReentrantLock()
        var state = PresentationState.READY

        val funnel = telemetryQueue?.takeIf {
            it.environment == ScreenEnvironment.PRODUCTION && environment == it.environment.wireValue
        }?.let(::PresentationFunnel)

        val commitAction: (String?, Double) -> Boolean = { firstStepId, visibleAt ->
            var exposureToEmit: ScreenShownExposure? = null
            val committed = stateLock.withLock {
                fun abortUnlocked(): Boolean {
                    state = PresentationState.ENDED
                    reservationId?.let(frequencyStore::release)
                    activePresentationId.compareAndSet(presentationId, null)
                    return false
                }

                if (state != PresentationState.READY) {
                    return@withLock false
                }
                if (!isIdentityUnchanged(startEpoch, appUserId) || activePresentationId.get() != presentationId) {
                    return@withLock abortUnlocked()
                }
                if (revisionId.lowercase(Locale.ROOT) in screenRepository.knownBlockedRevisionIds()) {
                    return@withLock abortUnlocked()
                }
                if (reservationId != null && !frequencyStore.isReservationActive(reservationId)) {
                    return@withLock abortUnlocked()
                }

                val now = nowEpochSecondsProvider()
                if (campaignId != null && variantId != null && splitVersion != null) {
                    val assignmentOutcome = assignmentStore.commitAssignmentWithRollback(
                        campaignId = campaignId,
                        splitVersion = splitVersion,
                        variantId = variantId,
                        nowEpochSeconds = now,
                    )
                    if (assignmentOutcome !is PlacementAssignmentStore.CommitOutcome.Committed) {
                        return@withLock abortUnlocked()
                    }
                    if (reservationId != null && !frequencyStore.commit(reservationId)) {
                        assignmentOutcome.rollbackToken?.let(assignmentStore::rollbackAssignment)
                        return@withLock abortUnlocked()
                    }
                }

                state = PresentationState.COMMITTED
                exposureToEmit = ScreenShownExposure(
                    placementId = placementKey,
                    campaignId = campaignId,
                    variantId = variantId,
                    splitVersion = splitVersion,
                    presentationId = presentationId,
                    screenId = screenId,
                    revisionId = revisionId,
                    buildId = buildId,
                    environment = environment,
                    occurredAt = formatOccurredAt(visibleAt),
                    appUserId = appUserId,
                ).also { funnel?.commit(it, firstStepId) }
                true
            }
            exposureToEmit?.let { onScreenShown?.invoke(it) }
            committed
        }

        val navigationAction: (String, String) -> Unit = { type, stepId ->
            stateLock.withLock {
                if (state != PresentationState.ENDED && activePresentationId.get() == presentationId) {
                    funnel?.navigate(type, stepId, formatOccurredAt(nowEpochSecondsProvider()))
                }
            }
        }

        val dismissAction: (FlowDismissReason) -> Unit = { reason ->
            val shouldFlushTelemetry = stateLock.withLock {
                if (state == PresentationState.ENDED) return@withLock false
                val wasReady = state == PresentationState.READY
                state = PresentationState.ENDED
                if (wasReady) {
                    reservationId?.let(frequencyStore::release)
                } else if (activePresentationId.get() == presentationId) {
                    funnel?.dismiss(reason, formatOccurredAt(nowEpochSecondsProvider()))
                }
                activePresentationId.compareAndSet(presentationId, null)
                !wasReady && funnel != null
            }
            if (shouldFlushTelemetry) {
                telemetryQueue?.onScreenDismissed()
            }
        }

        val cancelIfUnexposedAction: () -> Boolean = {
            stateLock.withLock {
                when (state) {
                    PresentationState.READY -> {
                        state = PresentationState.ENDED
                        reservationId?.let(frequencyStore::release)
                        activePresentationId.compareAndSet(presentationId, null)
                        true
                    }
                    PresentationState.ENDED -> {
                        activePresentationId.compareAndSet(presentationId, null)
                        true
                    }
                    PresentationState.COMMITTED -> false
                }
            }
        }

        val cancelAction: () -> Unit = {
            cancelIfUnexposedAction()
        }

        return PreparedPresentation(
            presentationId = presentationId,
            placementKey = placementKey,
            campaignId = campaignId,
            variantId = variantId,
            splitVersion = splitVersion,
            screenId = screenId,
            revisionId = revisionId,
            buildId = buildId,
            environment = environment,
            pack = pack,
            isOfflineFallback = isOfflineFallback,
            commitAction = commitAction,
            nowEpochSecondsProvider = nowEpochSecondsProvider,
            navigationAction = navigationAction,
            dismissAction = dismissAction,
            cancelAction = cancelAction,
            cancelIfUnexposedAction = cancelIfUnexposedAction,
        )
    }

    private fun isIdentityUnchanged(startEpoch: Long, startAppUserId: String?): Boolean {
        if (operationEpochProvider() != startEpoch) return false
        val currentSnapshot = runtimeSnapshotProvider() ?: return false
        return currentSnapshot.appUserId == startAppUserId
    }

    private fun identityMismatchReason(startEpoch: Long): String =
        if (operationEpochProvider() != startEpoch) "epoch_changed" else "identity_changed"

    private fun remainingBudgetMs(deadlineMs: Long): Long =
        (deadlineMs - elapsedMsProvider()).coerceAtLeast(0L)

    private fun offlinePackToVerifiedScreenPack(valid: OfflinePackVerificationResult.Valid): VerifiedScreenPack {
        val payload = valid.payload
        val artifact = ScreenBuildArtifact(
            language = valid.selectedLanguage,
            r2Key = "",
            jsonSha256 = ScreenCrypto.sha256Hex(valid.jsonBytes),
            gzipSha256 = "",
            jsonBytes = valid.jsonBytes.size,
            gzipBytes = 0,
            verifiedAt = payload.issuedAt,
        )
        val entry = ScreenCatalogEntry(
            screenRowId = payload.screenRowId,
            buildId = payload.buildId,
            revisionId = payload.revisionId,
            revisionNumber = payload.revisionNumber,
            schemaVersion = payload.schemaVersion,
            compilerVersion = payload.compilerVersion,
            compilerDigest = payload.compilerDigest,
            minSdkVersion = payload.minSdkVersion,
            capabilities = payload.capabilities,
            sourceLanguage = payload.sourceLanguage,
            languages = payload.languages,
            cdnNamespace = "",
            artifacts = mapOf(valid.selectedLanguage to artifact),
            assetIds = emptyList(),
            screenRefs = emptyList(),
            publishContentHash = "",
        )
        return VerifiedScreenPack(
            entry = entry,
            artifact = artifact,
            language = valid.selectedLanguage,
            direction = valid.direction,
            jsonBytes = valid.jsonBytes,
            fromCache = true,
        )
    }

    private fun FallbackEligibility.skippedReason(): String = when (this) {
        FallbackEligibility.UNAVAILABLE -> "unavailable"
        FallbackEligibility.TARGETING_REJECTED -> "targeting_rejected"
        FallbackEligibility.FREQUENCY_CAP_REACHED -> "frequency_cap_reached"
        FallbackEligibility.ONLINE_NO_MATCH -> "online_no_match"
        FallbackEligibility.REVISION_BLOCKED -> "revision_blocked"
    }

    internal companion object {
        internal class SharedNamespaceState {
            val activePresentationId = AtomicReference<String?>(null)
            var defaultFrequencyStore: PlacementFrequencyStore? = null
        }

        private val namespaceRegistryLock = Any()
        private val namespaceRegistry = HashMap<String, WeakReference<SharedNamespaceState>>()

        internal fun sharedStateFor(namespace: ScreenStorageNamespace): SharedNamespaceState {
            val key = namespace.canonicalRootPath()
            synchronized(namespaceRegistryLock) {
                namespaceRegistry.entries.removeAll { it.value.get() == null }
                namespaceRegistry[key]?.get()?.let { return it }
                return SharedNamespaceState().also { namespaceRegistry[key] = WeakReference(it) }
            }
        }

        internal fun sharedFrequencyStoreFor(namespace: ScreenStorageNamespace): PlacementFrequencyStore {
            val state = sharedStateFor(namespace)
            return synchronized(state) {
                state.defaultFrequencyStore ?: PlacementFrequencyStore(
                    namespace = namespace,
                    nowEpochSecondsProvider = { AppActorScreensSpi.calibratedNowSeconds() },
                    elapsedMsProvider = { AppActorScreensSpi.elapsedRealtimeMs() },
                ).also { state.defaultFrequencyStore = it }
            }
        }

        fun mergeAttributes(
            queuedAttributes: Map<String, JsonElement>,
            callerOverrides: Map<String, JsonPrimitive>,
        ): Map<String, JsonPrimitive> {
            val merged = LinkedHashMap<String, JsonPrimitive>(queuedAttributes.size + callerOverrides.size)
            for ((key, value) in queuedAttributes) {
                if (value is JsonPrimitive && value !is JsonNull) {
                    merged[key] = value
                }
            }
            for ((key, value) in callerOverrides) {
                if (value !is JsonNull) {
                    merged[key] = value
                } else {
                    merged.remove(key)
                }
            }
            return merged
        }

        private fun formatOccurredAt(nowEpochSeconds: Double): String {
            val instant = if (nowEpochSeconds.isFinite()) {
                Instant.ofEpochMilli((nowEpochSeconds * 1_000.0).toLong())
            } else {
                Instant.now()
            }
            return instant.toString()
        }
    }
}
