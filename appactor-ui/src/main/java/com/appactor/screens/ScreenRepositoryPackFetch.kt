package com.appactor.screens

import com.appactor.screens.ScreenRepository.InFlight
import com.appactor.screens.ScreenRepository.ManifestCandidate
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

internal suspend fun ScreenRepository.loadScreenPackInternal(
    screenSlug: String,
    preferredLocales: List<String>,
    timeoutMs: Long = coldStartDeadlineMs,
): ScreenOperationResult<VerifiedScreenPack> {
    val startEpoch = operationEpochProvider()
    val deadlineMs = elapsedMsProvider() + timeoutMs.coerceAtLeast(0L)
    val pending = validPendingManifest(startEpoch)
    val candidate = pending?.let {
        ManifestCandidate(snapshot = it.snapshot, fetchSeq = it.fetchSeq, fromPending = true)
    } ?: when (
        val result = loadManifestCandidateUntil(
            deadlineMs = deadlineMs,
            forceRefresh = false,
            verifyEntryPacks = false,
            preferredLocales = preferredLocales,
        )
    ) {
        is ScreenOperationResult.Success -> result.value
        is ScreenOperationResult.Failure -> return result
    }
    val manifestSnapshot = candidate.snapshot

    val entry = manifestSnapshot.manifest.entries[screenSlug]
        ?: return ScreenOperationResult.Failure(ScreenError.Skipped("screen_not_found"))

    if (isRevisionBlocked(entry.revisionId, manifestSnapshot.manifest)) {
        return ScreenOperationResult.Failure(ScreenError.Skipped("revision_blocked"))
    }

    ScreenPackValidator.validateCompatibility(
        minSdkVersion = entry.minSdkVersion,
        capabilities = entry.capabilities,
        currentSdkVersion = currentSdkVersion,
        supportedCapabilities = supportedCapabilities,
    )?.let { return ScreenOperationResult.Failure(it) }

    val locale = ScreenLocaleResolver.resolve(preferredLocales, entry.artifacts.keys)
    val artifact = entry.artifacts[locale.language]
        ?: return ScreenOperationResult.Failure(ScreenError.Failed("Missing artifact for ${locale.language}"))

    // Re-check disk CAS first; block enforcement already ran above so blocked cached packs are never served.
    val cachedBytes = withContext(Dispatchers.IO) { casStore.get(artifact.jsonSha256) }
    if (cachedBytes != null) {
        if (candidate.fromPending) {
            promotePendingManifestIfNeeded(
                snapshot = manifestSnapshot,
                fetchSeq = candidate.fetchSeq,
                startEpoch = startEpoch,
                preferredLocales = preferredLocales,
                failOnSuperseded = false,
            )?.let { return it }
        }
        return ScreenOperationResult.Success(
            VerifiedScreenPack(
                entry = entry,
                artifact = artifact,
                language = locale.language,
                direction = locale.direction,
                jsonBytes = cachedBytes,
                fromCache = true,
                manifestGeneration = manifestSnapshot.manifest.generation,
            ),
        )
    }

    manifestSnapshot.refreshError?.let { return ScreenOperationResult.Failure(it) }
    val packBaseUrl = manifestSnapshot.manifest.packBaseUrl
    if (packBaseUrl == null) {
        tryFallbackToPreviousPack(screenSlug, preferredLocales, startEpoch, manifestSnapshot)?.let { return it }
        return ScreenOperationResult.Failure(ScreenError.Failed("Manifest packBaseUrl missing"))
    }

    val remainingMs = remainingBudgetMs(deadlineMs)
    if (remainingMs <= 0L) {
        return ScreenOperationResult.Failure(ScreenError.Timeout)
    }

    val deferred = getOrStartPackFetch(packBaseUrl, artifact, preferredLocales)
    val downloaded = withTimeoutOrNull(remainingMs) { deferred.await() }
        ?: return ScreenOperationResult.Failure(ScreenError.Timeout)

    return when (downloaded) {
        is ScreenOperationResult.Failure -> {
            if (downloaded.error is ScreenError.Failed) {
                tryFallbackToPreviousPack(screenSlug, preferredLocales, startEpoch, manifestSnapshot)
                    ?.let { return it }
            }
            downloaded
        }
        is ScreenOperationResult.Success -> {
            // Re-verify blocked state after awaiting network in case a newer manifest revoked it.
            val latestManifest = currentValidManifest()
            if (isRevisionBlocked(entry.revisionId, latestManifest?.manifest ?: manifestSnapshot.manifest)) {
                return ScreenOperationResult.Failure(ScreenError.Skipped("revision_blocked"))
            }
            if (candidate.fromPending) {
                promotePendingManifestIfNeeded(
                    snapshot = manifestSnapshot,
                    fetchSeq = candidate.fetchSeq,
                    startEpoch = startEpoch,
                    preferredLocales = preferredLocales,
                    failOnSuperseded = false,
                )?.let { return it }
            }
            ScreenOperationResult.Success(
                VerifiedScreenPack(
                    entry = entry,
                    artifact = artifact,
                    language = locale.language,
                    direction = locale.direction,
                    jsonBytes = downloaded.value,
                    fromCache = false,
                    manifestGeneration = manifestSnapshot.manifest.generation,
                ),
            )
        }
    }
}

internal suspend fun ScreenRepository.loadPackForEntryInternal(
    manifestSnapshot: VerifiedManifestSnapshot,
    entry: ScreenCatalogEntry,
    preferredLocales: List<String>,
    deadlineMs: Long,
    startEpoch: Long,
): ScreenOperationResult<VerifiedScreenPack> {
    if (operationEpochProvider() != startEpoch) {
        return ScreenOperationResult.Failure(ScreenError.Skipped("epoch_changed"))
    }
    val currentManifest = currentValidManifest()?.manifest ?: manifestSnapshot.manifest
    if (isRevisionBlocked(entry.revisionId, currentManifest)) {
        return ScreenOperationResult.Failure(ScreenError.Skipped("revision_blocked"))
    }

    ScreenPackValidator.validateCompatibility(
        minSdkVersion = entry.minSdkVersion,
        capabilities = entry.capabilities,
        currentSdkVersion = currentSdkVersion,
        supportedCapabilities = supportedCapabilities,
    )?.let { return ScreenOperationResult.Failure(it) }

    val locale = ScreenLocaleResolver.resolve(preferredLocales, entry.artifacts.keys)
    val artifact = entry.artifacts[locale.language]
        ?: return ScreenOperationResult.Failure(ScreenError.Failed("Missing artifact for ${locale.language}"))

    val cachedBytes = withContext(Dispatchers.IO) { casStore.get(artifact.jsonSha256) }
    if (cachedBytes != null) {
        if (operationEpochProvider() != startEpoch) {
            return ScreenOperationResult.Failure(ScreenError.Skipped("epoch_changed"))
        }
        val latest = currentValidManifest()?.manifest ?: manifestSnapshot.manifest
        if (isRevisionBlocked(entry.revisionId, latest)) {
            return ScreenOperationResult.Failure(ScreenError.Skipped("revision_blocked"))
        }
        promoteIfMatchingPending(manifestSnapshot, startEpoch, preferredLocales)?.let { return it }
        return ScreenOperationResult.Success(
            VerifiedScreenPack(
                entry = entry,
                artifact = artifact,
                language = locale.language,
                direction = locale.direction,
                jsonBytes = cachedBytes,
                fromCache = true,
                manifestGeneration = manifestSnapshot.manifest.generation,
            ),
        )
    }

    manifestSnapshot.refreshError?.let { return ScreenOperationResult.Failure(it) }
    val packBaseUrl = manifestSnapshot.manifest.packBaseUrl
        ?: return ScreenOperationResult.Failure(ScreenError.Failed("Manifest packBaseUrl missing"))

    val remainingMs = remainingBudgetMs(deadlineMs)
    if (remainingMs <= 0L) {
        return ScreenOperationResult.Failure(ScreenError.Timeout)
    }

    val deferred = getOrStartPackFetch(packBaseUrl, artifact, preferredLocales)
    val downloaded = withTimeoutOrNull(remainingMs) { deferred.await() }
        ?: return ScreenOperationResult.Failure(ScreenError.Timeout)

    return when (downloaded) {
        is ScreenOperationResult.Failure -> downloaded
        is ScreenOperationResult.Success -> {
            if (operationEpochProvider() != startEpoch) {
                return ScreenOperationResult.Failure(ScreenError.Skipped("epoch_changed"))
            }
            val latestManifest = currentValidManifest()?.manifest ?: manifestSnapshot.manifest
            if (isRevisionBlocked(entry.revisionId, latestManifest)) {
                return ScreenOperationResult.Failure(ScreenError.Skipped("revision_blocked"))
            }
            promoteIfMatchingPending(manifestSnapshot, startEpoch, preferredLocales)?.let { return it }
            ScreenOperationResult.Success(
                VerifiedScreenPack(
                    entry = entry,
                    artifact = artifact,
                    language = locale.language,
                    direction = locale.direction,
                    jsonBytes = downloaded.value,
                    fromCache = false,
                    manifestGeneration = manifestSnapshot.manifest.generation,
                ),
            )
        }
    }
}

internal suspend fun ScreenRepository.tryFallbackToPreviousPack(
    screenSlug: String,
    preferredLocales: List<String>,
    startEpoch: Long,
    failedManifest: VerifiedManifestSnapshot,
): ScreenOperationResult<VerifiedScreenPack>? {
    if (operationEpochProvider() != startEpoch) return null
    val previous = currentValidManifest() ?: return null
    if (previous.bodySha256 == failedManifest.bodySha256) return null
    val entry = previous.manifest.entries[screenSlug] ?: return null
    if (isRevisionBlocked(entry.revisionId, previous.manifest)) {
        return ScreenOperationResult.Failure(ScreenError.Skipped("revision_blocked"))
    }
    ScreenPackValidator.validateCompatibility(
        minSdkVersion = entry.minSdkVersion,
        capabilities = entry.capabilities,
        currentSdkVersion = currentSdkVersion,
        supportedCapabilities = supportedCapabilities,
    )?.let { return null }
    val locale = ScreenLocaleResolver.resolve(preferredLocales, entry.artifacts.keys)
    val artifact = entry.artifacts[locale.language] ?: return null
    val cachedBytes = withContext(Dispatchers.IO) { casStore.get(artifact.jsonSha256) } ?: return null
    return ScreenOperationResult.Success(
        VerifiedScreenPack(
            entry = entry,
            artifact = artifact,
            language = locale.language,
            direction = locale.direction,
            jsonBytes = cachedBytes,
            fromCache = true,
            manifestGeneration = previous.manifest.generation,
        ),
    )
}

internal suspend fun ScreenRepository.activeManifestProtectedHashes(
    preferredLocales: List<String>,
    epoch: Long,
): Set<String> {
    val active = currentValidManifest() ?: return emptySet()
    if (operationEpochProvider() != epoch) return emptySet()
    val blockedLower = withContext(Dispatchers.IO) {
        effectiveBlockedIds(epoch, active.manifest)
    }
    return active.manifest.entries.values.mapNotNullTo(LinkedHashSet()) { entry ->
        if (entry.revisionId.lowercase(Locale.ROOT) in blockedLower) {
            return@mapNotNullTo null
        }
        val locale = ScreenLocaleResolver.resolve(preferredLocales, entry.artifacts.keys)
        entry.artifacts[locale.language]?.jsonSha256
    }
}

internal suspend fun ScreenRepository.getOrStartPackFetch(
    packBaseUrl: String,
    artifact: ScreenBuildArtifact,
    preferredLocales: List<String>,
): Deferred<ScreenOperationResult<ByteArray>> {
    val epoch = operationEpochProvider()
    val coalesceKey = artifact.gzipSha256
    return packMutex.withLock {
        val existing = inFlightPacks[coalesceKey]
        if (existing != null && existing.epoch == epoch && existing.deferred.isActive) {
            return@withLock existing.deferred
        }
        val created = backgroundScope.async {
            val selfJob = coroutineContext[Job]
            try {
                val result = packDownloader.download(packBaseUrl, artifact)
                if (result is ScreenOperationResult.Success) {
                    if (operationEpochProvider() != epoch) {
                        return@async ScreenOperationResult.Failure(ScreenError.Skipped("epoch_changed"))
                    }
                    val protectedHashes = activeManifestProtectedHashes(preferredLocales, epoch)
                    // The downloader already verified the bytes. A full CAS only prevents reuse.
                    withContext(Dispatchers.IO) {
                        casStore.put(artifact.jsonSha256, result.value, protectedHashes)
                    }
                }
                result
            } finally {
                withContext(NonCancellable) {
                    packMutex.withLock {
                        val current = inFlightPacks[coalesceKey]
                        if (current?.epoch == epoch && current.deferred === selfJob) {
                            inFlightPacks.remove(coalesceKey)
                        }
                    }
                }
            }
        }
        inFlightPacks[coalesceKey] = InFlight(epoch, created)
        created
    }
}
