package com.appactor.screens

import com.appactor.android.spi.AppActorScreensResetListener
import com.appactor.android.spi.AppActorScreensSpi
import com.appactor.android.spi.InternalAppActorScreensApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates verified catalog-v1 manifest loading, coalesced raw-gzip pack downloads,
 * `screens-cas` disk LRU storage, isolated QR preview resolution, and Tier 2 offline fallbacks.
 */
@OptIn(InternalAppActorScreensApi::class)
internal class ScreenRepository(
    noBackupFilesDir: File,
    internal val apiKey: String,
    appId: String? = null,
    internal val baseUrl: String,
    internal val environment: ScreenEnvironment = ScreenEnvironment.PRODUCTION,
    okHttpClient: OkHttpClient = OkHttpClient(),
    internal val keyring: Map<String, ByteArray> = AppActorScreensSpi.v1Keyring,
    internal val currentSdkVersion: String = ScreenPackValidator.DEFAULT_SDK_VERSION,
    internal val supportedCapabilities: Set<String> = ScreenPackValidator.DEFAULT_SUPPORTED_CAPABILITIES,
    internal val coldStartDeadlineMs: Long = DEFAULT_COLD_START_DEADLINE_MS,
    internal val refreshThresholdSeconds: Long = DEFAULT_REFRESH_THRESHOLD_SECONDS,
    internal val allowInsecureLocalhost: Boolean = false,
    private val verifyPreviewSignatures: Boolean = true,
    casMaxBytes: Long = ScreenCasStore.DEFAULT_MAX_BYTES,
    casMaxEntries: Int = ScreenCasStore.DEFAULT_MAX_ENTRIES,
    internal val operationEpochProvider: () -> Long = { AppActorScreensSpi.operationEpoch },
    internal val nowEpochSecondsProvider: () -> Double = { AppActorScreensSpi.calibratedNowSeconds() },
    internal val elapsedMsProvider: () -> Long = { AppActorScreensSpi.elapsedRealtimeMs() },
    internal val backgroundScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    internal companion object {
        internal const val DEFAULT_COLD_START_DEADLINE_MS: Long = 5_000L
        internal const val DEFAULT_REFRESH_THRESHOLD_SECONDS: Long = 60L
        internal const val MAX_MANIFEST_BYTES = 2 * 1024 * 1024
        private val allowedCatalogHeaders = setOf("host", "accept", "accept-encoding", "x-api-key", "if-none-match")
    }

    internal data class InFlight<T>(
        val epoch: Long,
        val deferred: Deferred<T>,
    )

    internal data class PendingManifest(
        val snapshot: VerifiedManifestSnapshot,
        val epoch: Long,
        val fetchSeq: Long,
    )

    internal data class ManifestCandidate(
        val snapshot: VerifiedManifestSnapshot,
        val fetchSeq: Long,
        val fromPending: Boolean,
        val packsVerifiedForLocales: List<String>? = null,
    )

    internal val pkHash: String = ScreenCrypto.sha256Hex(apiKey)
    private val appId: String? = appId?.trim()?.takeIf { it.isNotEmpty() }
    private val storageNamespace = ScreenStorageNamespace(noBackupFilesDir, apiKey, environment)
    private val previewNamespace = ScreenStorageNamespace(noBackupFilesDir, apiKey, ScreenEnvironment.PREVIEW)
    internal val manifestStore = ScreenManifestStore(storageNamespace, environment)
    internal val casStore = ScreenCasStore(
        namespace = storageNamespace,
        maxBytes = casMaxBytes,
        maxEntries = casMaxEntries,
        clockEpochMs = { (nowEpochSecondsProvider() * 1000.0).toLong() },
    )
    private val previewCasStore = ScreenCasStore(
        namespace = previewNamespace,
        maxBytes = casMaxBytes,
        maxEntries = casMaxEntries,
        clockEpochMs = { (nowEpochSecondsProvider() * 1000.0).toLong() },
    )
    internal val packDownloader = ScreenPackDownloader(okHttpClient, allowInsecureLocalhost)
    private val previewResolver = ScreenPreviewResolver(
        baseUrl = baseUrl,
        apiKey = apiKey,
        expectedAppId = appId,
        baseClient = okHttpClient,
        previewCasStore = previewCasStore,
        packDownloader = packDownloader,
        keyring = keyring,
        currentSdkVersion = currentSdkVersion,
        supportedCapabilities = supportedCapabilities,
        allowInsecureLocalhost = allowInsecureLocalhost,
        verifyResponseSignatures = verifyPreviewSignatures,
        operationEpochProvider = operationEpochProvider,
        nowEpochSecondsProvider = nowEpochSecondsProvider,
    )

    // Catalog allowlist interceptor mirrors AppActorHttpBackendClient: no nonce, no cookies, no query leaks.
    internal val catalogClient: OkHttpClient = okHttpClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val builder = request.newBuilder()
            request.headers.names()
                .filterNot { it.lowercase(Locale.ROOT) in allowedCatalogHeaders }
                .forEach(builder::removeHeader)
            chain.proceed(builder.build())
        }
        .build()

    internal val manifestMutex = Mutex()
    internal var inFlightManifest: InFlight<ScreenOperationResult<ManifestCandidate>>? = null
    internal var manifestSequence: Long = 0L
    internal var latestAppliedSequence: Long = 0L
    internal var latestAppliedSignedAt: Long = Long.MIN_VALUE

    internal val packMutex = Mutex()
    internal val inFlightPacks = HashMap<String, InFlight<ScreenOperationResult<ByteArray>>>()

    @Volatile
    internal var memoryManifest: VerifiedManifestSnapshot? = null

    @Volatile
    internal var memoryEpoch: Long? = null

    @Volatile
    internal var pendingManifest: PendingManifest? = null

    @Volatile
    internal var memoryBlockedRevisions: Set<String>? = null

    @Volatile
    internal var memoryBlockedEpoch: Long? = null

    private val fallbackScreens = ConcurrentHashMap<String, ByteArray>()

    private val resetListener = AppActorScreensResetListener { resetApiKey ->
        if (resetApiKey == apiKey) {
            resetState()
        }
    }

    init {
        AppActorScreensSpi.registerResetListener(resetListener)
    }

    internal suspend fun resetState() {
        manifestMutex.withLock {
            inFlightManifest?.deferred?.cancel()
            inFlightManifest = null
            manifestSequence = 0L
            latestAppliedSequence = 0L
            latestAppliedSignedAt = Long.MIN_VALUE
            memoryManifest = null
            memoryEpoch = null
            pendingManifest = null
            memoryBlockedRevisions = null
            memoryBlockedEpoch = null
        }
        packMutex.withLock {
            inFlightPacks.values.forEach { it.deferred.cancel() }
            inFlightPacks.clear()
        }
    }

    /**
     * Loads the verified manifest within one single cold-start deadline.
     * Valid unexpired cached manifest returns immediately and triggers background refresh if stale.
     */
    internal suspend fun loadManifest(
        timeoutMs: Long = coldStartDeadlineMs,
        forceRefresh: Boolean = false,
        verifyEntryPacks: Boolean = false,
        preferredLocales: List<String> = emptyList(),
    ): ScreenOperationResult<VerifiedManifestSnapshot> {
        if (environment == ScreenEnvironment.PREVIEW) {
            return ScreenOperationResult.Failure(ScreenError.Failed("Manifests are unavailable for preview environment"))
        }
        val deadlineMs = elapsedMsProvider() + timeoutMs.coerceAtLeast(0L)
        return when (
            val result = loadManifestCandidateUntil(
                deadlineMs = deadlineMs,
                forceRefresh = forceRefresh,
                verifyEntryPacks = verifyEntryPacks,
                preferredLocales = preferredLocales,
            )
        ) {
            is ScreenOperationResult.Success -> ScreenOperationResult.Success(result.value.snapshot)
            is ScreenOperationResult.Failure -> result
        }
    }

    /**
     * Resolves and fetches a verified screen pack under one single total cold-start deadline
     * (never stacking manifest and pack timers).
     */
    internal suspend fun loadScreenPack(
        screenSlug: String,
        preferredLocales: List<String>,
        timeoutMs: Long = coldStartDeadlineMs,
    ): ScreenOperationResult<VerifiedScreenPack> = loadScreenPackInternal(screenSlug, preferredLocales, timeoutMs)

    /**
     * Resolves a QR preview token into the isolated `preview` namespace without mutating
     * production/sandbox manifests, CAS entries, or assignment/frequency state.
     */
    internal suspend fun resolvePreview(token: String): ScreenOperationResult<VerifiedPreviewPack> =
        previewResolver.resolve(token)

    /**
     * Explicitly registers an Ed25519 v2 signed offline fallback pack for [placementKey].
     */
    internal fun registerFallbackScreen(placementKey: String, data: ByteArray) {
        if (placementKey.isBlank()) return
        fallbackScreens[placementKey] = data.copyOf()
    }

    /**
     * Resolves a registered Tier 2 fallback pack. NEVER overrides targeting rejection,
     * frequency cap, known revocation, or successful online no-match.
     */
    internal fun resolveFallbackScreen(
        placementKey: String,
        preferredLocales: List<String>,
        blockedRevisionIds: Set<String> = emptySet(),
        onlineDecision: FallbackEligibility = FallbackEligibility.UNAVAILABLE,
    ): ScreenOperationResult<OfflinePackVerificationResult.Valid> {
        when (onlineDecision) {
            FallbackEligibility.UNAVAILABLE -> Unit
            FallbackEligibility.TARGETING_REJECTED ->
                return ScreenOperationResult.Failure(ScreenError.Skipped("targeting_rejected"))
            FallbackEligibility.FREQUENCY_CAP_REACHED ->
                return ScreenOperationResult.Failure(ScreenError.Skipped("frequency_cap_reached"))
            FallbackEligibility.ONLINE_NO_MATCH ->
                return ScreenOperationResult.Failure(ScreenError.Skipped("online_no_match"))
            FallbackEligibility.REVISION_BLOCKED ->
                return ScreenOperationResult.Failure(ScreenError.Skipped("revision_blocked"))
        }

        val data = fallbackScreens[placementKey]
            ?: return ScreenOperationResult.Failure(ScreenError.Skipped("fallback_not_registered"))
        val expectedAppId = appId
            ?: return ScreenOperationResult.Failure(
                ScreenError.Failed("Offline fallback verification requires a configured appId."),
            )

        val combinedBlocked = knownBlockedRevisionIds() + blockedRevisionIds
        return when (
            val result = OfflinePackV2Verifier.verify(
                envelopeBytes = data,
                expectedAppId = expectedAppId,
                expectedEnvironment = environment,
                blockedRevisionIds = combinedBlocked,
                preferredLocales = preferredLocales,
                currentSdkVersion = currentSdkVersion,
                supportedCapabilities = supportedCapabilities,
                keyring = keyring,
                nowEpochSeconds = nowEpochSecondsProvider(),
            )
        ) {
            is OfflinePackVerificationResult.Valid -> ScreenOperationResult.Success(result)
            is OfflinePackVerificationResult.Invalid ->
                if (result.reason == OfflinePackFailureReason.REVISION_BLOCKED) {
                    ScreenOperationResult.Failure(ScreenError.Skipped("revision_blocked"))
                } else {
                    ScreenOperationResult.Failure(ScreenError.Failed(result.message))
                }
        }
    }

    internal fun casStats(): ScreenCasStats = casStore.stats()

    internal fun previewCasStats(): ScreenCasStats = previewCasStore.stats()

    internal fun knownBlockedRevisionIds(): Set<String> = effectiveBlockedIds(operationEpochProvider())

    internal fun storageNamespaceForPlacements(): ScreenStorageNamespace = storageNamespace

    /**
     * Loads and verifies the pack for a specific catalog [entry] already selected from
     * [manifestSnapshot], sharing CAS, coalesced downloads, compatibility checks, and
     * one caller-supplied monotonic [deadlineMs] budget.
     */
    internal suspend fun loadPackForEntry(
        manifestSnapshot: VerifiedManifestSnapshot,
        entry: ScreenCatalogEntry,
        preferredLocales: List<String>,
        deadlineMs: Long,
        startEpoch: Long,
    ): ScreenOperationResult<VerifiedScreenPack> = loadPackForEntryInternal(manifestSnapshot, entry, preferredLocales, deadlineMs, startEpoch)

    internal fun effectiveBlockedIds(
        currentEpoch: Long,
        extraManifest: PublicScreenManifest? = null,
    ): Set<String> {
        val result = LinkedHashSet<String>()
        memoryBlockedRevisions?.takeIf { memoryBlockedEpoch == currentEpoch }?.let(result::addAll)
        result.addAll(manifestStore.loadBlockedRevisionIds())
        val active = memoryManifest?.takeIf { memoryEpoch == currentEpoch }
            ?: manifestStore.loadForRevalidation()
        active?.manifest?.blockedRevisionIds?.forEach { result.add(it.lowercase(Locale.ROOT)) }
        extraManifest?.blockedRevisionIds?.forEach { result.add(it.lowercase(Locale.ROOT)) }
        return result
    }

    internal fun isRevisionBlocked(revisionId: String, manifest: PublicScreenManifest): Boolean {
        if (manifest.isRevisionBlocked(revisionId)) return true
        return revisionId.lowercase(Locale.ROOT) in knownBlockedRevisionIds()
    }

    internal fun currentValidManifestSnapshot(): VerifiedManifestSnapshot? {
        val now = nowEpochSecondsProvider()
        val epoch = operationEpochProvider()
        val inMemory = memoryManifest?.takeIf { memoryEpoch == epoch && isSnapshotValid(it, now) }
        if (inMemory != null) return inMemory
        val persisted = manifestStore.loadForRevalidation()
        return persisted?.takeIf { isSnapshotValid(it, now) }
    }

    internal fun isSnapshotValid(snapshot: VerifiedManifestSnapshot, now: Double): Boolean {
        if (snapshot.keyId != null && snapshot.keyId !in keyring.keys) return false
        return !snapshot.isExpired(now)
    }

    internal fun validPendingManifest(epoch: Long): PendingManifest? {
        val pending = pendingManifest ?: return null
        if (pending.epoch != epoch || !isSnapshotValid(pending.snapshot, nowEpochSecondsProvider())) {
            return null
        }
        return pending
    }

    internal fun remainingBudgetMs(deadlineMs: Long): Long =
        (deadlineMs - elapsedMsProvider()).coerceAtLeast(0L)
}
