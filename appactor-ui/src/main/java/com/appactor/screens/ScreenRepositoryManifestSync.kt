package com.appactor.screens

import com.appactor.screens.ScreenRepository.Companion.MAX_MANIFEST_BYTES
import com.appactor.screens.ScreenRepository.InFlight
import com.appactor.screens.ScreenRepository.ManifestCandidate
import com.appactor.screens.ScreenRepository.PendingManifest
import com.appactor.android.spi.AppActorScreensSpi
import com.appactor.android.spi.AppActorScreensVerificationResult
import com.appactor.android.spi.InternalAppActorScreensApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal suspend fun ScreenRepository.promoteIfMatchingPending(
    manifestSnapshot: VerifiedManifestSnapshot,
    startEpoch: Long,
    preferredLocales: List<String>,
): ScreenOperationResult.Failure? {
    val pending = validPendingManifest(startEpoch) ?: return null
    if (pending.snapshot.bodySha256 != manifestSnapshot.bodySha256) return null
    return promotePendingManifestIfNeeded(
        snapshot = manifestSnapshot,
        fetchSeq = pending.fetchSeq,
        startEpoch = startEpoch,
        preferredLocales = preferredLocales,
        failOnSuperseded = false,
    )
}

internal suspend fun ScreenRepository.areAllNonBlockedEntriesVerified(
    manifest: PublicScreenManifest,
    preferredLocales: List<String>,
    blockedLower: Set<String>,
): Boolean {
    if (manifest.entries.isEmpty()) return true
    return withContext(Dispatchers.IO) {
        manifest.entries.values.all { entry ->
            if (entry.revisionId.lowercase(Locale.ROOT) in blockedLower) {
                return@all true
            }
            if (ScreenPackValidator.validateCompatibility(
                    minSdkVersion = entry.minSdkVersion,
                    capabilities = entry.capabilities,
                    currentSdkVersion = currentSdkVersion,
                    supportedCapabilities = supportedCapabilities,
                ) != null
            ) {
                return@all false
            }
            val locale = ScreenLocaleResolver.resolve(preferredLocales, entry.artifacts.keys)
            val artifact = entry.artifacts[locale.language] ?: return@all false
            casStore.get(artifact.jsonSha256) != null
        }
    }
}

internal suspend fun ScreenRepository.downloadAndVerifyMissingEntryPacks(
    manifest: PublicScreenManifest,
    preferredLocales: List<String>,
    blockedLower: Set<String>,
    startEpoch: Long,
): ScreenOperationResult.Failure? {
    for (entry in manifest.entries.values) {
        if (operationEpochProvider() != startEpoch) {
            return ScreenOperationResult.Failure(ScreenError.Skipped("epoch_changed"))
        }
        if (entry.revisionId.lowercase(Locale.ROOT) in blockedLower) continue
        ScreenPackValidator.validateCompatibility(
            minSdkVersion = entry.minSdkVersion,
            capabilities = entry.capabilities,
            currentSdkVersion = currentSdkVersion,
            supportedCapabilities = supportedCapabilities,
        )?.let { return ScreenOperationResult.Failure(it) }

        val locale = ScreenLocaleResolver.resolve(preferredLocales, entry.artifacts.keys)
        val artifact = entry.artifacts[locale.language]
            ?: return ScreenOperationResult.Failure(ScreenError.Failed("Missing artifact for ${locale.language}"))

        val cached = withContext(Dispatchers.IO) { casStore.get(artifact.jsonSha256) }
        if (cached != null) continue

        val packBaseUrl = manifest.packBaseUrl
            ?: return ScreenOperationResult.Failure(ScreenError.Failed("Manifest packBaseUrl missing"))

        val downloaded = getOrStartPackFetch(packBaseUrl, artifact, preferredLocales).await()
        if (downloaded is ScreenOperationResult.Failure) {
            return downloaded
        }
    }
    return null
}

internal suspend fun ScreenRepository.promotePendingManifestIfNeeded(
    snapshot: VerifiedManifestSnapshot,
    fetchSeq: Long,
    startEpoch: Long,
    preferredLocales: List<String>,
    failOnSuperseded: Boolean,
): ScreenOperationResult.Failure? = manifestMutex.withLock {
    if (operationEpochProvider() != startEpoch) {
        return@withLock ScreenOperationResult.Failure(ScreenError.Skipped("epoch_changed"))
    }
    val currentPending = pendingManifest
    if (fetchSeq < latestAppliedSequence ||
        currentPending == null ||
        currentPending.epoch != startEpoch ||
        currentPending.fetchSeq != fetchSeq ||
        currentPending.snapshot.bodySha256 != snapshot.bodySha256
    ) {
        return@withLock if (failOnSuperseded) {
            ScreenOperationResult.Failure(ScreenError.Skipped("manifest_superseded"))
        } else {
            null
        }
    }
    val blockedLower = withContext(Dispatchers.IO) {
        effectiveBlockedIds(startEpoch, snapshot.manifest)
    }
    if (!areAllNonBlockedEntriesVerified(snapshot.manifest, preferredLocales, blockedLower)) {
        return@withLock if (failOnSuperseded) {
            ScreenOperationResult.Failure(ScreenError.Failed("Manifest entries incomplete after verification"))
        } else {
            null
        }
    }
    try {
        withContext(Dispatchers.IO) {
            manifestStore.save(snapshot)
        }
        memoryManifest = snapshot
        memoryEpoch = startEpoch
        pendingManifest = null
        null
    } catch (io: IOException) {
        ScreenOperationResult.Failure(ScreenError.Failed("Manifest persistence failed: ${io.message}"))
    }
}

internal suspend fun ScreenRepository.loadManifestCandidateUntil(
    deadlineMs: Long,
    forceRefresh: Boolean,
    verifyEntryPacks: Boolean,
    preferredLocales: List<String>,
): ScreenOperationResult<ManifestCandidate> {
    val startEpoch = operationEpochProvider()
    if (!forceRefresh) {
        val cached = currentValidManifest()
        if (cached != null) {
            val complete = !verifyEntryPacks || areAllNonBlockedEntriesVerified(
                manifest = cached.manifest,
                preferredLocales = preferredLocales,
                blockedLower = withContext(Dispatchers.IO) { effectiveBlockedIds(startEpoch, cached.manifest) },
            )
            if (complete) {
                val now = nowEpochSecondsProvider()
                if (cached.expiresAt - now <= refreshThresholdSeconds) {
                    triggerBackgroundManifestRefresh(preferredLocales)
                }
                return ScreenOperationResult.Success(
                    ManifestCandidate(snapshot = cached, fetchSeq = -1L, fromPending = false),
                )
            }
        }
    }

    val remainingMs = remainingBudgetMs(deadlineMs)
    if (remainingMs <= 0L) {
        return ScreenOperationResult.Failure(ScreenError.Timeout)
    }

    val deferred = getOrStartManifestFetch(
        verifyEntryPacks = verifyEntryPacks,
        preferredLocales = preferredLocales,
    )
    val fetched = withTimeoutOrNull(remainingMs) { deferred.await() }
        ?: return ScreenOperationResult.Failure(ScreenError.Timeout)

    if (fetched is ScreenOperationResult.Success &&
        verifyEntryPacks &&
        fetched.value.packsVerifiedForLocales != preferredLocales
    ) {
        val postRemainingMs = remainingBudgetMs(deadlineMs)
        if (postRemainingMs <= 0L) {
            return ScreenOperationResult.Failure(ScreenError.Timeout)
        }
        return withTimeoutOrNull(postRemainingMs) {
            verifyAndPromoteManifestCandidate(fetched.value, preferredLocales, startEpoch)
        } ?: ScreenOperationResult.Failure(ScreenError.Timeout)
    }
    return fetched
}

internal suspend fun ScreenRepository.verifyAndPromoteManifestCandidate(
    candidate: ManifestCandidate,
    preferredLocales: List<String>,
    startEpoch: Long,
): ScreenOperationResult<ManifestCandidate> {
    val blockedLower = withContext(Dispatchers.IO) {
        effectiveBlockedIds(startEpoch, candidate.snapshot.manifest)
    }
    downloadAndVerifyMissingEntryPacks(
        manifest = candidate.snapshot.manifest,
        preferredLocales = preferredLocales,
        blockedLower = blockedLower,
        startEpoch = startEpoch,
    )?.let { return it }

    if (candidate.fromPending) {
        promotePendingManifestIfNeeded(
            snapshot = candidate.snapshot,
            fetchSeq = candidate.fetchSeq,
            startEpoch = startEpoch,
            preferredLocales = preferredLocales,
            failOnSuperseded = true,
        )?.let { return it }
    }
    return ScreenOperationResult.Success(
        candidate.copy(fromPending = false, packsVerifiedForLocales = preferredLocales),
    )
}

internal suspend fun ScreenRepository.validManifestUnlocked(epoch: Long, now: Double): VerifiedManifestSnapshot? {
    val mem = memoryManifest
    if (mem != null && memoryEpoch == epoch && isSnapshotValid(mem, now)) {
        return mem
    }
    return withContext(Dispatchers.IO) {
        manifestStore.loadValid(now, allowedKeyIds = keyring.keys)
    }
}

internal suspend fun ScreenRepository.currentValidManifest(): VerifiedManifestSnapshot? {
    val now = nowEpochSecondsProvider()
    val epoch = operationEpochProvider()
    val mem = memoryManifest
    if (mem != null && memoryEpoch == epoch && isSnapshotValid(mem, now)) {
        return mem
    }
    val fromDisk = withContext(Dispatchers.IO) {
        manifestStore.loadValid(now, allowedKeyIds = keyring.keys)
    } ?: return null
    manifestMutex.withLock {
        if (operationEpochProvider() == epoch) {
            val currentMem = memoryManifest
            if (currentMem == null || memoryEpoch != epoch || !isSnapshotValid(currentMem, now)) {
                memoryManifest = fromDisk
                memoryEpoch = epoch
            }
        }
    }
    return fromDisk
}

internal suspend fun ScreenRepository.triggerBackgroundManifestRefresh(preferredLocales: List<String>) {
    val startEpoch = operationEpochProvider()
    val deferred = getOrStartManifestFetch(verifyEntryPacks = true, preferredLocales = preferredLocales)
    backgroundScope.launch {
        val fetched = deferred.await()
        if (fetched is ScreenOperationResult.Success &&
            (fetched.value.fromPending || fetched.value.packsVerifiedForLocales != preferredLocales)
        ) {
            verifyAndPromoteManifestCandidate(
                candidate = fetched.value,
                preferredLocales = preferredLocales,
                startEpoch = startEpoch,
            )
        }
    }
}

internal suspend fun ScreenRepository.getOrStartManifestFetch(
    verifyEntryPacks: Boolean,
    preferredLocales: List<String>,
): Deferred<ScreenOperationResult<ManifestCandidate>> {
    val epoch = operationEpochProvider()
    return manifestMutex.withLock {
        val existing = inFlightManifest
        if (existing != null && existing.epoch == epoch && existing.deferred.isActive) {
            return@withLock existing.deferred
        }
        val fetchSeq = ++manifestSequence
        val created = backgroundScope.async {
            val selfJob = coroutineContext[Job]
            val cleared = AtomicBoolean(false)
            suspend fun clearInFlight() {
                if (cleared.compareAndSet(false, true)) {
                    withContext(NonCancellable) {
                        manifestMutex.withLock {
                            if (inFlightManifest?.epoch == epoch && inFlightManifest?.deferred === selfJob) {
                                inFlightManifest = null
                            }
                        }
                    }
                }
            }
            try {
                fetchAndVerifyManifest(
                    startEpoch = epoch,
                    fetchSeq = fetchSeq,
                    verifyEntryPacks = verifyEntryPacks,
                    preferredLocales = preferredLocales,
                    onNetworkPhaseComplete = { clearInFlight() },
                )
            } finally {
                clearInFlight()
            }
        }
        inFlightManifest = InFlight(epoch, created)
        created
    }
}

@OptIn(InternalAppActorScreensApi::class)
internal suspend fun ScreenRepository.fetchAndVerifyManifest(
    startEpoch: Long,
    fetchSeq: Long,
    verifyEntryPacks: Boolean,
    preferredLocales: List<String>,
    onNetworkPhaseComplete: suspend () -> Unit,
): ScreenOperationResult<ManifestCandidate> {
    val baseHttpUrl = baseUrl.toHttpUrlOrNull()
        ?: return ScreenOperationResult.Failure(ScreenError.Failed("Invalid API base URL"))
    val path = "/v1/public/catalog/$pkHash/screens/${environment.wireValue}/manifest"
    val url = baseHttpUrl.newBuilder().encodedPath(path).build()
    val previous = withContext(Dispatchers.IO) { manifestStore.loadForRevalidation() }
        ?: memoryManifest?.takeIf { memoryEpoch == startEpoch }

    val headers = Headers.Builder().apply {
        set("Accept", "application/json")
        set("X-API-Key", apiKey)
        if (previous != null) {
            set("If-None-Match", previous.etag)
        }
    }.build()
    val request = Request.Builder().url(url).get().headers(headers).build()

    val networkResult = withContext(Dispatchers.IO) {
        coroutineScope {
            val call = catalogClient.newCall(request)
            val finished = AtomicBoolean(false)
            val canceller = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!finished.get()) call.cancel()
                }
            }
            try {
                call.execute().use { response ->
                    val status = response.code
                    if (status != 200 && status != 304) {
                        return@coroutineScope ScreenOperationResult.Failure(
                            ScreenError.Failed("Manifest fetch failed with HTTP $status"),
                        )
                    }
                    val mode = response.header("X-AppActor-Signature-Mode")
                    if (!mode.equals("catalog-v1", ignoreCase = true)) {
                        return@coroutineScope ScreenOperationResult.Failure(
                            ScreenError.Failed("Manifest signature mode missing or invalid"),
                        )
                    }
                    val rawBytes = if (status == 304) {
                        ByteArray(0)
                    } else {
                        response.body?.byteStream()?.use { stream ->
                            ScreenCrypto.readBounded(stream, MAX_MANIFEST_BYTES)
                        } ?: return@coroutineScope ScreenOperationResult.Failure(
                            ScreenError.Failed("Manifest body exceeded byte limit"),
                        )
                    }

                    val eTag = response.header("ETag")
                    val keyId = response.header("X-AppActor-Key-Id")
                    val signedAtHeader = response.header("X-AppActor-Signature-Timestamp")
                    val expiresHeader = response.header("X-AppActor-Signature-Expires")
                    val bodySha256Header = response.header("X-AppActor-Body-SHA256")

                    val verification = AppActorScreensSpi.verifyCatalog(
                        signature = response.header("X-AppActor-Signature"),
                        signatureTimestamp = signedAtHeader,
                        expires = expiresHeader,
                        bodySha256 = bodySha256Header,
                        keyId = keyId,
                        mode = mode,
                        rawBytes = rawBytes,
                        apiKey = apiKey,
                        target = request.url.encodedPath,
                        eTag = eTag,
                        status = status,
                        sentETag = previous?.etag,
                        cachedBodySha256 = previous?.bodySha256,
                        httpDate = response.header("Date"),
                        keyring = keyring,
                    )
                    if (verification != AppActorScreensVerificationResult.SUCCESS) {
                        return@coroutineScope ScreenOperationResult.Failure(
                            ScreenError.Failed("Manifest catalog-v1 verification failed: $verification"),
                        )
                    }

                    val signedAt = signedAtHeader!!.toLong()
                    val expiresAt = expiresHeader!!.toLong()
                    val bodySha256 = bodySha256Header!!
                    val verifiedEtag = eTag!!

                    // Enforce symmetric signedAt <= now + 300 && now < expiresAt against caller-supplied clock provider.
                    val now = nowEpochSecondsProvider()
                    if (!now.isFinite() ||
                        signedAt.toDouble() > now + VerifiedManifestSnapshot.MAX_CLOCK_BACKWARD_DRIFT_SECONDS ||
                        now >= expiresAt.toDouble()
                    ) {
                        return@coroutineScope ScreenOperationResult.Failure(
                            ScreenError.Failed("Manifest catalog-v1 signature expired or clock drifted"),
                        )
                    }

                    val snapshot = if (status == 304) {
                        val cached = previous
                            ?: return@coroutineScope ScreenOperationResult.Failure(
                                ScreenError.Failed("Unexpected 304 without cached manifest"),
                            )
                        cached.copy(
                            etag = verifiedEtag,
                            bodySha256 = bodySha256,
                            signedAt = signedAt,
                            expiresAt = expiresAt,
                            keyId = keyId,
                            changed = false,
                        )
                    } else {
                        val rawJson = rawBytes.toString(Charsets.UTF_8)
                        val manifest = runCatching {
                            ScreenJson.instance.decodeFromString<PublicScreenManifestEnvelope>(rawJson).data
                        }.getOrElse {
                            return@coroutineScope ScreenOperationResult.Failure(
                                ScreenError.Failed("Manifest JSON decoding failed"),
                            )
                        }
                        if (manifest.schemaVersion != 1 || manifest.environment != environment.wireValue) {
                            return@coroutineScope ScreenOperationResult.Failure(
                                ScreenError.Failed("Manifest schemaVersion or environment mismatch"),
                            )
                        }
                        manifest.packBaseUrl?.let { packBase ->
                            if (ScreenPackValidator.validatePackBaseUrl(packBase, allowInsecureLocalhost) == null) {
                                return@coroutineScope ScreenOperationResult.Failure(
                                    ScreenError.Failed("Manifest packBaseUrl invalid"),
                                )
                            }
                        }
                        val changed = previous == null ||
                            previous.etag != verifiedEtag ||
                            previous.bodySha256 != bodySha256
                        VerifiedManifestSnapshot(
                            manifest = manifest,
                            rawJson = rawJson,
                            etag = verifiedEtag,
                            bodySha256 = bodySha256,
                            signedAt = signedAt,
                            expiresAt = expiresAt,
                            keyId = keyId,
                            changed = changed,
                        )
                    }

                    ScreenOperationResult.Success(snapshot)
                }
            } catch (io: IOException) {
                ScreenOperationResult.Failure(ScreenError.Failed("Manifest fetch IO error: ${io.message}"))
            } finally {
                finished.set(true)
                canceller.cancel()
            }
        }
    }

    val snapshot = when (networkResult) {
        is ScreenOperationResult.Success -> networkResult.value
        is ScreenOperationResult.Failure -> return networkResult
    }

    var staged = false
    var mergedBlocked: Set<String> = emptySet()
    var earlyFailure: ScreenOperationResult.Failure? = null

    manifestMutex.withLock {
        // Drop late responses from superseded sessions/epochs or older sequence/signedAt
        // WITHOUT touching blocked-revisions.json or memoryBlockedRevisions.
        if (operationEpochProvider() != startEpoch) {
            earlyFailure = ScreenOperationResult.Failure(ScreenError.Skipped("epoch_changed"))
            return@withLock
        }
        if (latestAppliedSignedAt == Long.MIN_VALUE) {
            val persistedSignedAt = withContext(Dispatchers.IO) {
                manifestStore.loadForRevalidation()?.signedAt
            }
            if (persistedSignedAt != null) {
                latestAppliedSignedAt = persistedSignedAt
            }
        }
        if (fetchSeq < latestAppliedSequence || snapshot.signedAt < latestAppliedSignedAt) {
            earlyFailure = ScreenOperationResult.Failure(ScreenError.Skipped("manifest_superseded"))
            return@withLock
        }
        latestAppliedSequence = fetchSeq
        latestAppliedSignedAt = maxOf(latestAppliedSignedAt, snapshot.signedAt)

        // Immediately merge and persist revocations across Tier 0/1/2 even if
        // the new manifest's pack(s) are not yet verified and promotion is staged.
        mergedBlocked = try {
            val idsToMerge = LinkedHashSet<String>()
            memoryBlockedRevisions?.takeIf { memoryBlockedEpoch == startEpoch }?.let(idsToMerge::addAll)
            idsToMerge.addAll(snapshot.manifest.blockedRevisionIds)
            withContext(Dispatchers.IO) {
                manifestStore.mergeAndSaveBlockedRevisionIds(idsToMerge)
            }.also {
                memoryBlockedRevisions = it
                memoryBlockedEpoch = startEpoch
            }
        } catch (io: IOException) {
            val failClosed = LinkedHashSet<String>()
            memoryBlockedRevisions?.takeIf { memoryBlockedEpoch == startEpoch }?.let(failClosed::addAll)
            snapshot.manifest.blockedRevisionIds.forEach { failClosed.add(it.lowercase(Locale.ROOT)) }
            memoryBlockedRevisions = failClosed
            memoryBlockedEpoch = startEpoch
            earlyFailure = ScreenOperationResult.Failure(
                ScreenError.Failed("Blocked revisions persistence failed: ${io.message}"),
            )
            return@withLock
        }

        val newComplete = areAllNonBlockedEntriesVerified(snapshot.manifest, preferredLocales, mergedBlocked)
        val shouldPromoteNow = if (!verifyEntryPacks) {
            // Persist immediately on cold start / expired cache or when replacing an
            // incomplete active manifest; only stage in pendingManifest when protecting an
            // existing valid, unexpired, complete active generation.
            val previousValid = validManifestUnlocked(startEpoch, nowEpochSecondsProvider())
            previousValid == null ||
                !areAllNonBlockedEntriesVerified(previousValid.manifest, preferredLocales, mergedBlocked) ||
                newComplete
        } else {
            newComplete
        }

        if (shouldPromoteNow) {
            try {
                withContext(Dispatchers.IO) {
                    manifestStore.save(snapshot)
                }
            } catch (io: IOException) {
                earlyFailure = ScreenOperationResult.Failure(
                    ScreenError.Failed("Manifest persistence failed: ${io.message}"),
                )
                return@withLock
            }
            memoryManifest = snapshot
            memoryEpoch = startEpoch
            pendingManifest = null
            staged = false
        } else {
            // Keep previous complete manifest intact on disk/memory until all non-blocked entries verify.
            pendingManifest = PendingManifest(
                snapshot = snapshot,
                epoch = startEpoch,
                fetchSeq = fetchSeq,
            )
            staged = true
        }
    }

    earlyFailure?.let { return it }

    // Release in-flight manifest coalescing slot before async pack verification so newer
    // manifest fetches (e.g. gen 12) can proceed and supersede a slow gen 11 pack verification.
    onNetworkPhaseComplete()

    if (!verifyEntryPacks) {
        return ScreenOperationResult.Success(
            ManifestCandidate(
                snapshot = snapshot,
                fetchSeq = fetchSeq,
                fromPending = staged,
                packsVerifiedForLocales = null,
            ),
        )
    }

    downloadAndVerifyMissingEntryPacks(
        manifest = snapshot.manifest,
        preferredLocales = preferredLocales,
        blockedLower = mergedBlocked,
        startEpoch = startEpoch,
    )?.let { return it }

    if (staged) {
        promotePendingManifestIfNeeded(
            snapshot = snapshot,
            fetchSeq = fetchSeq,
            startEpoch = startEpoch,
            preferredLocales = preferredLocales,
            failOnSuperseded = true,
        )?.let { return it }
    }

    return ScreenOperationResult.Success(
        ManifestCandidate(
            snapshot = snapshot,
            fetchSeq = fetchSeq,
            fromPending = false,
            packsVerifiedForLocales = preferredLocales,
        ),
    )
}
