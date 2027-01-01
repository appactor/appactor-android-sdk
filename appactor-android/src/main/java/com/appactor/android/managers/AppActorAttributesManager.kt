package com.appactor.android.managers

import android.os.Build
import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.toAppActorError
import com.appactor.android.backend.dto.AppActorAttributesPatchRequestDTO
import com.appactor.android.internal.AppActorSDK
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.models.AppActorAttributeReservedKeys
import com.appactor.android.models.AppActorAttributeValue
import com.appactor.android.models.AppActorAttributesValidation
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorIso8601
import com.appactor.android.models.AppActorPlatformInfo
import com.appactor.android.storage.AppActorAttributeQueueStore
import com.appactor.android.storage.AppActorIdentityStore
import com.appactor.android.storage.AppActorQueuedAttributeMutation
import com.appactor.android.storage.isLegacyPurgeDiskFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import java.security.MessageDigest
import java.util.Locale
import java.util.TimeZone

internal const val RECEIPT_FLUSH_TIMEOUT_MS = 2_500L

internal class LaunchProfile(
    val user: String,
    val epoch: Long,
    val fields: Map<String, JsonElement>,
    val fingerprint: String,
) {
    @Volatile var queued = false
    @Volatile var receiptStarted = false
}

internal class AppActorAttributesManager(
    private val backendClient: AppActorBackendClient,
    private val queueStore: AppActorAttributeQueueStore,
    private val identityStore: AppActorIdentityStore,
    private val packageName: String,
    private val appVersionProvider: () -> String?,
    private val platformInfoProvider: () -> AppActorPlatformInfo? = { null },
    private val appBuildProvider: () -> String? = { null },
    private val countryProvider: () -> String?,
) {
    private val queueMutex = Mutex()
    private var receiptFields: Pair<String, Set<String>>? = null
    @Volatile private var stagedLaunch: LaunchProfile? = null
    @Volatile private var launchFailure: Triple<String, Long, AppActorError>? = null

    suspend fun stageLaunch(appUserId: String, epoch: Long) {
        val fields = normalizeAttributes(buildAutomaticProfileContextAttributes(), allowReservedKeys = true)
            .mapNotNull { (key, value) -> value?.let { key to it } }.toMap()
        if (fields.isEmpty() || identityStore.currentAppUserId != appUserId) return
        // Persist before sending. Unconfirmed delivery always leaves a normal PATCH available.
        enqueueNormalizedAttributes(appUserId, fields)
        stagedLaunch = LaunchProfile(appUserId, epoch, fields, profileContextFingerprint(fields))
    }

    fun launchFor(user: String, epoch: Long): LaunchProfile? =
        stagedLaunch?.takeIf { !it.receiptStarted && it.user == user && it.epoch == epoch && identityStore.currentAppUserId == user }

    fun failedLaunchFor(user: String?, epoch: Long): AppActorError? =
        launchFailure?.takeIf { it.first == user && it.second == epoch }?.third

    fun recordLaunchFailure(launch: LaunchProfile, error: AppActorError) {
        launchFailure = Triple(launch.user, launch.epoch, error)
    }

    suspend fun acknowledgeLaunch(launch: LaunchProfile) {
        if (!launch.queued) return
        withOpenQueue {
            val user = launch.user
            if (stagedLaunch !== launch || identityStore.currentAppUserId != user) return@withOpenQueue
            // A racing receipt already owns delivery. Do not clear its PATCH or replay it twice.
            if (launch.receiptStarted) {
                rememberLaunchIfDelivered(launch)
                return@withOpenQueue
            }
            val remaining = queueStore.load(user)?.removeFlushed(AppActorQueuedAttributeMutation(launch.fields))
            queueStore.save(user, remaining)
            receiptFields = user to launch.fields.keys
            rememberLaunchIfDelivered(launch)
        }
    }

    private fun rememberLaunchIfDelivered(launch: LaunchProfile) {
        if (identityStore.currentAppUserId != launch.user) return
        if (queueStore.loadProfileContextFingerprint(launch.user) == launch.fingerprint) return
        // Unrelated custom attributes have their own retry path. Only outstanding writes
        // or removals of launch fields can make this automatic profile unconfirmed.
        val pending = queueStore.load(launch.user)
        if (pending != null && launch.fields.keys.any { it in pending.attributes || it in pending.unsetAttributes }) return
        val current = queueStore.loadKnownAttributes(launch.user)
        if (launch.fields.all { (k, v) -> current[k] == v }) {
            queueStore.saveProfileContextFingerprint(launch.user, launch.fingerprint)
        }
    }

    suspend fun flushAfterBootstrap() {
        val launch = stagedLaunch
        stagedLaunch = null
        val deferred = launchFailure?.takeIf {
            it.third.isTransient || (it.third.cause as? AppActorBackendException.Http)?.statusCode == 408
        }?.first
        flushPendingForAllUsers(excluding = deferred)
        if (launch != null && launch.user != deferred) {
            withOpenQueue { rememberLaunchIfDelivered(launch) }
        }
    }

    private suspend fun requeueBeforeFirstReceipt(user: String): Boolean = withOpenQueue {
        if (identityStore.currentAppUserId != user) return@withOpenQueue false
        val staged = stagedLaunch?.takeIf { it.user == user && !it.receiptStarted }
        val keys = receiptFields?.takeIf { it.first == user }?.second ?: staged?.fields?.keys
            ?: return@withOpenQueue false
        val pending = queueStore.load(user) ?: AppActorQueuedAttributeMutation()
        val known = queueStore.loadKnownAttributes(user).filterKeys { it in keys && it !in pending.unsetAttributes }
        // Preserve pending changes and never evict custom edits to make room for a replay.
        queueStore.save(user, pending.copy(attributes = known + pending.attributes).takeBounded())
        staged?.receiptStarted = true
        receiptFields = null
        true
    } ?: false

    // One flush per user at a time: concurrent flushes of a queue would send it twice, and a
    // DELETE could overtake the PATCH that creates the user on the server and find no user.
    private val flushMutexes = mutableMapOf<String, Mutex>()
    // Set by reset() through clearQueue(). A write or flush still running for the old session
    // must not put anything back into the store the next session uses.
    private var isCleared = false

    internal fun pendingAttributesSnapshot(appUserId: String?): Map<String, JsonElement> {
        val id = appUserId?.takeIf { it.isNotBlank() } ?: return emptyMap()
        val known = queueStore.loadKnownAttributes(id)
        val pending = queueStore.load(id) ?: return known
        return (known + pending.attributes) - pending.unsetAttributes.toSet()
    }

    suspend fun setAttributes(
        appUserId: String,
        attributes: Map<String, AppActorAttributeValue?>,
        allowReservedKeys: Boolean = false,
    ) {
        val normalized = normalizeAttributes(attributes, allowReservedKeys)
        if (normalized.isEmpty()) return
        enqueueNormalizedAttributes(appUserId, normalized)
        flushPending(appUserId)
    }

    suspend fun setAttribute(
        appUserId: String,
        key: String,
        value: AppActorAttributeValue,
    ) {
        setAttributes(appUserId, mapOf(key to value))
    }

    suspend fun unsetAttribute(
        appUserId: String,
        key: String,
        allowReservedKey: Boolean = false,
    ) {
        val normalized = if (allowReservedKey) {
            AppActorAttributesValidation.normalizeReservedKey(key)
        } else {
            AppActorAttributesValidation.normalizeCustomKey(key)
        }
        withOpenQueue {
            val existing = queueStore.load(appUserId) ?: AppActorQueuedAttributeMutation()
            queueStore.save(
                appUserId,
                existing.copy(
                    attributes = existing.attributes - normalized,
                    unsetAttributes = existing.unsetAttributes + normalized,
                ).takeBounded(),
            )
            val known = queueStore.loadKnownAttributes(appUserId)
            if (normalized in known) {
                queueStore.saveKnownAttributes(appUserId, known - normalized)
            }
        }
        flushPending(appUserId)
    }

    suspend fun setReservedString(
        appUserId: String,
        key: String,
        value: String?,
    ) {
        if (value.isNullOrBlank()) {
            unsetAttribute(appUserId = appUserId, key = key, allowReservedKey = true)
        } else {
            setAttributes(
                appUserId = appUserId,
                attributes = mapOf(key to AppActorAttributeValue.string(value)),
                allowReservedKeys = true,
            )
        }
    }

    // Receipts can originate from the billing listener, a retry, or a bulk sync.
    // Wait only for this receipt's owner. Never stamp another user's receipt with this device's profile.
    suspend fun prepareForReceipt(
        appUserId: String,
        timeoutMillis: Long = RECEIPT_FLUSH_TIMEOUT_MS,
        collectProfile: Boolean = true,
    ) {
        try {
            withTimeoutOrNull(timeoutMillis) {
                if (collectProfile && requeueBeforeFirstReceipt(appUserId)) {
                    flushPending(appUserId)
                } else if (collectProfile && identityStore.currentAppUserId == appUserId) {
                    collectAutomaticProfileContext(appUserId, flushUnchanged = true)
                } else {
                    flushPending(appUserId)
                }
            }
        } catch (error: Exception) {
            throwIfCancellation(error)
            AppActorLogger.debug("Attribute delivery deferred before receipt.")
        }
    }

    suspend fun collectAutomaticProfileContext(appUserId: String, flushUnchanged: Boolean = false) {
        val normalized = normalizeAttributes(buildAutomaticProfileContextAttributes(), allowReservedKeys = true)
        if (normalized.isEmpty()) return
        // Change-detection: skip the redundant per-launch PATCH when the device context is
        // identical to what was last confirmed delivered for this user.
        val fingerprint = profileContextFingerprint(normalized)
        if (queueStore.loadProfileContextFingerprint(appUserId) == fingerprint) {
            if (flushUnchanged) flushPending(appUserId)
            AppActorLogger.debug("Automatic profile context unchanged since last delivery; skipping attribute write.")
            return
        }
        try {
            enqueueNormalizedAttributes(appUserId, normalized)
        } catch (throwable: Throwable) {
            if (throwable is CancellationException || throwable is VirtualMachineError) throw throwable
            if (flushUnchanged && isLegacyPurgeDiskFailure(throwable)) {
                flushPending(appUserId)
            }
            throw throwable
        }
        try {
            // Persist the fingerprint only once nothing is left to send, so a transient failure
            // re-sends. A context key the server rejected was dropped and would only fail again.
            if (flushPending(appUserId)) {
                withOpenQueue { queueStore.saveProfileContextFingerprint(appUserId, fingerprint) }
            }
        } catch (throwable: Throwable) {
            if (throwable is CancellationException || throwable is VirtualMachineError) throw throwable
            dropQueuedAttributeValues(
                appUserId = appUserId,
                attributes = normalized.mapNotNull { (key, value) ->
                    value?.let { key to it }
                }.toMap(),
            )
            AppActorLogger.debug("Automatic profile context failed permanently; pending context was dropped.")
        }
    }

    private fun buildAutomaticProfileContextAttributes(): Map<String, AppActorAttributeValue> {
        val attributes = buildMap<String, AppActorAttributeValue> {
            putProfileString(AppActorAttributeReservedKeys.bundleId, packageName, MAX_BUNDLE_ID_LENGTH)
            putProfileString(
                AppActorAttributeReservedKeys.locale,
                Locale.getDefault().toLanguageTag(),
                MAX_LOCALE_LENGTH,
            )
            putProfileString(AppActorAttributeReservedKeys.timezone, TimeZone.getDefault().id, MAX_TIMEZONE_LENGTH)
            putProfileString(AppActorAttributeReservedKeys.platform, "android", MAX_PLATFORM_LENGTH)
            platformInfoProvider()?.let { platformInfo ->
                putProfileString(
                    AppActorAttributeReservedKeys.platformFlavor,
                    platformInfo.flavor,
                    MAX_PLATFORM_INFO_LENGTH,
                )
                putProfileString(
                    AppActorAttributeReservedKeys.platformVersion,
                    platformInfo.version,
                    MAX_PLATFORM_INFO_LENGTH,
                )
            }
            putProfileString(AppActorAttributeReservedKeys.appBuild, appBuildProvider(), MAX_VERSION_LENGTH)
            putProfileString(AppActorAttributeReservedKeys.manufacturer, Build.MANUFACTURER, MAX_DEVICE_MODEL_LENGTH)
            putProfileString(AppActorAttributeReservedKeys.osBuild, Build.ID, MAX_VERSION_LENGTH)
            putProfileString(AppActorAttributeReservedKeys.osApiLevel, Build.VERSION.SDK_INT.toString(), 16)
            putProfileString(AppActorAttributeReservedKeys.deviceModel, Build.MODEL, MAX_DEVICE_MODEL_LENGTH)
            putProfileString(AppActorAttributeReservedKeys.osVersion, Build.VERSION.RELEASE, MAX_VERSION_LENGTH)
            putProfileString(AppActorAttributeReservedKeys.sdkVersion, AppActorSDK.version, MAX_VERSION_LENGTH)
            putProfileString(AppActorAttributeReservedKeys.appVersion, appVersionProvider(), MAX_VERSION_LENGTH)
            normalizeAlpha2Country(countryProvider())?.let {
                put(AppActorAttributeReservedKeys.localeCountry, AppActorAttributeValue.string(it))
            }
        }
        return attributes
    }

    /**
     * Stable fingerprint of an automatic device-attribute bucket. Deterministic across
     * launches (sorted-key canonical form + SHA-256), used to skip the redundant
     * per-launch attribute write when the device context hasn't changed.
     */
    private fun profileContextFingerprint(normalized: Map<String, JsonElement?>): String {
        val canonical = normalized.entries
            .sortedBy { it.key }
            .joinToString("\n") { (key, value) -> "$key=${value?.toString() ?: "\u0000"}" }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun MutableMap<String, AppActorAttributeValue>.putProfileString(
        key: String,
        raw: String?,
        maxLength: Int,
    ) {
        val normalized = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= maxLength } ?: return
        put(key, AppActorAttributeValue.string(normalized))
    }

    /**
     * Moves queued attribute mutations from [fromAppUserId] to [toAppUserId] when an anonymous
     * user folds into a logged-in user.
     */
    suspend fun moveQueuedMutations(
        fromAppUserId: String,
        toAppUserId: String,
    ) {
        if (fromAppUserId == toAppUserId) return
        withOpenQueue {
            val moved = queueStore.load(fromAppUserId)
            val movedKnown = queueStore.loadKnownAttributes(fromAppUserId)
            if (moved == null && movedKnown.isEmpty()) return@withOpenQueue

            if (moved != null) {
                val target = queueStore.load(toAppUserId)
                val nextAttributes = ((target?.attributes ?: emptyMap()) - moved.unsetAttributes.toSet()) + moved.attributes
                val nextUnsetAttributes = (((target?.unsetAttributes ?: emptyList()) - moved.attributes.keys) + moved.unsetAttributes)
                    .distinct()
                val merged = AppActorQueuedAttributeMutation(
                    attributes = nextAttributes,
                    unsetAttributes = nextUnsetAttributes,
                ).takeBounded()

                queueStore.save(toAppUserId, merged.takeUnless { it.isEmpty() })
                queueStore.save(fromAppUserId, null)
            }

            if (movedKnown.isNotEmpty() || moved != null) {
                val targetKnown = queueStore.loadKnownAttributes(toAppUserId)
                val mergedKnown = (movedKnown + targetKnown).toMutableMap()
                if (moved != null) {
                    moved.attributes.forEach { (key, value) ->
                        mergedKnown.remove(key)
                        mergedKnown[key] = value
                    }
                    moved.unsetAttributes.forEach(mergedKnown::remove)
                }
                if (movedKnown.isNotEmpty()) {
                    queueStore.saveKnownAttributes(fromAppUserId, emptyMap())
                }
                if (mergedKnown != targetKnown) {
                    queueStore.saveKnownAttributes(toAppUserId, mergedKnown.takeLastBounded(MAX_PENDING_ATTRIBUTES))
                }
            }
        }
    }

    /**
     * Flushes queued attribute mutations for [appUserId], dropping permanently rejected keys.
     * Returns `true` when the queue is empty, or `false` if work remains or a flush is already running.
     */
    suspend fun flushPending(
        appUserId: String,
        waitForRunningFlush: Boolean = true,
    ): Boolean {
        val mutex = flushMutex(appUserId)
        if (waitForRunningFlush) {
            mutex.lock()
        } else if (!mutex.tryLock()) {
            return false
        }
        try {
            return flushLocked(appUserId)
        } finally {
            mutex.unlock()
        }
    }

    private suspend fun flushLocked(appUserId: String): Boolean {
        // A manager from before a reset() must not send what the next session queued.
        val pending = withOpenQueue { queueStore.load(appUserId) } ?: return true
        if (pending.isEmpty()) {
            queueMutex.withLock { queueStore.save(appUserId, null) }
            return true
        }

        // What was delivered or dropped so far, removed from the queue in one write at the end.
        var flushed = AppActorQueuedAttributeMutation()
        var rejected = emptyMap<String, JsonElement>()
        return try {
            if (pending.attributes.isNotEmpty()) {
                patchIsolatingRejections(
                    appUserId = appUserId,
                    attributes = pending.attributes,
                    onDone = { done ->
                        flushed = flushed.copy(attributes = flushed.attributes + done)
                    },
                    onRejected = { bad ->
                        rejected = rejected + bad
                    },
                )
            }
            pending.unsetAttributes.forEach { key ->
                deliver {
                    try {
                        backendClient.deleteUserAttribute(appUserId = appUserId, key = key)
                    } catch (throwable: AppActorBackendException.Http) {
                        if (throwable.statusCode != 404 || !throwable.signatureVerified) throw throwable
                    }
                }
                flushed = flushed.copy(unsetAttributes = flushed.unsetAttributes + key)
            }
            true
        } catch (throwable: Throwable) {
            if (throwable is VirtualMachineError) throw throwable
            throwIfCancellation(throwable)
            val error = throwable.toAppActorError(defaultMessage = "Attribute flush failed.")
            val http = throwable.httpFailure
            val unverifiedRejection = http != null && !http.signatureVerified &&
                (http.statusCode in REJECTED_PAYLOAD_STATUS_CODES || http.statusCode == 404)
            if (!error.isTransient && !unverifiedRejection) throw error
            AppActorLogger.debug("Attribute flush failed; pending mutations remain queued.")
            false
        } finally {
            withContext(NonCancellable) {
                removeFlushed(appUserId, flushed, rejected)
            }
        }
    }

    private fun flushMutex(appUserId: String): Mutex =
        synchronized(flushMutexes) { flushMutexes.getOrPut(appUserId) { Mutex() } }

    private suspend fun patchAttributes(appUserId: String, attributes: Map<String, JsonElement>) {
        backendClient.patchUserAttributes(
            appUserId = appUserId,
            request = AppActorAttributesPatchRequestDTO(
                attributes = attributes,
                sdkVersion = AppActorSDK.version,
                observedAt = AppActorIso8601.format(java.util.Date()),
            ),
        )
    }

    /** Sends one request. Returns `false` when the server rejected its payload for good. */
    private suspend fun deliver(send: suspend () -> Unit): Boolean {
        // A 409 for a replayed signing nonce never gets here: the backend client sends the
        // request again with a fresh nonce.
        val rejection = rejectionOf(send) ?: return true
        AppActorLogger.warn("Customer attribute mutation rejected by the server; dropping it: ${rejection.message}")
        return false
    }

    /** Sends one request. Returns the failure if the server rejected its payload for good. */
    private suspend fun rejectionOf(send: suspend () -> Unit): Throwable? {
        return try {
            send()
            null
        } catch (throwable: Throwable) {
            if (!throwable.isRejectedPayload) throw throwable
            throwable
        }
    }

    /** Sends [attributes] via PATCH, recursively splitting on rejection to isolate invalid keys. */
    private suspend fun patchIsolatingRejections(
        appUserId: String,
        attributes: Map<String, JsonElement>,
        onDone: (Map<String, JsonElement>) -> Unit,
        onRejected: (Map<String, JsonElement>) -> Unit,
    ) {
        val send: suspend () -> Unit = { patchAttributes(appUserId, attributes) }
        if (attributes.size == 1) {
            if (!deliver(send)) {
                onRejected(attributes)
            }
        } else if (rejectionOf(send) != null) {
            val keys = attributes.keys.sorted()
            keys.chunked((keys.size + 1) / 2).forEach { half ->
                patchIsolatingRejections(
                    appUserId = appUserId,
                    attributes = attributes.filterKeys { it in half },
                    onDone = onDone,
                    onRejected = onRejected,
                )
            }
            return
        }
        onDone(attributes)
    }

    private suspend fun removeFlushed(
        appUserId: String,
        flushed: AppActorQueuedAttributeMutation,
        rejected: Map<String, JsonElement>,
    ) {
        if (flushed.isEmpty() && rejected.isEmpty()) return
        withOpenQueue {
            var remainingPendingKeys = emptySet<String>()
            if (!flushed.isEmpty()) {
                val remaining = queueStore.load(appUserId)?.removeFlushed(flushed)
                remainingPendingKeys = remaining?.attributes?.keys.orEmpty()
                queueStore.save(appUserId, remaining)
            }
            val clearedUnsets = flushed.unsetAttributes.toSet() - remainingPendingKeys
            if (rejected.isNotEmpty() || clearedUnsets.isNotEmpty()) {
                val currentKnown = queueStore.loadKnownAttributes(appUserId)
                val remainingKnown = currentKnown.filterNot { (key, value) ->
                    rejected[key] == value || key in clearedUnsets
                }
                if (remainingKnown.size != currentKnown.size) {
                    queueStore.saveKnownAttributes(appUserId, remainingKnown)
                }
            }
        }
    }

    /**
     * Flushes every user's queue. One user's failure doesn't hold back the others, and the first
     * one is rethrown once all were tried. An auth failure (401, 403) would fail every user alike,
     * so it is rethrown at once.
     */
    suspend fun flushPendingForAllUsers(excluding: String? = null) {
        var firstFailure: Throwable? = null
        val userIds = withOpenQueue { queueStore.pendingAppUserIds() } ?: return
        for (id in userIds) {
            if (id == excluding) continue
            try {
                flushMutex(id).withLock { flushLocked(id) }
            } catch (throwable: Throwable) {
                throwIfCancellation(throwable)
                if (throwable.httpFailure?.statusCode in AUTH_FAILURE_STATUS_CODES) throw throwable
                if (firstFailure == null) firstFailure = throwable
            }
        }
        firstFailure?.let { throw it }
    }

    /** Runs [block] under the queue lock, unless reset() cleared this manager: then it does nothing. */
    private suspend inline fun <T> withOpenQueue(block: () -> T): T? =
        queueMutex.withLock { if (isCleared) null else block() }

    suspend fun clearQueue() {
        queueMutex.withLock {
            isCleared = true
            queueStore.clearAll()
        }
    }

    private suspend fun enqueueNormalizedAttributes(
        appUserId: String,
        normalized: Map<String, JsonElement?>,
    ) {
        withOpenQueue {
            val existing = queueStore.load(appUserId) ?: AppActorQueuedAttributeMutation()
            val nextAttributes = existing.attributes.toMutableMap()
            val nextUnset = existing.unsetAttributes.toMutableSet()
            val nextKnown = queueStore.loadKnownAttributes(appUserId).toMutableMap()
            normalized.forEach { (key, value) ->
                if (value == null) {
                    nextAttributes.remove(key)
                    nextUnset += key
                    nextKnown.remove(key)
                } else {
                    nextAttributes[key] = value
                    nextUnset -= key
                    nextKnown[key] = value
                }
            }
            queueStore.save(
                appUserId,
                existing.copy(
                    attributes = nextAttributes,
                    unsetAttributes = nextUnset.toList(),
                ).takeBounded(),
            )
            queueStore.saveKnownAttributes(appUserId, nextKnown.takeLastBounded(MAX_PENDING_ATTRIBUTES))
        }
    }

    private suspend fun dropQueuedAttributeValues(
        appUserId: String,
        attributes: Map<String, JsonElement>,
    ) {
        if (attributes.isEmpty()) return
        withOpenQueue {
            val current = queueStore.load(appUserId) ?: return@withOpenQueue
            queueStore.save(
                appUserId,
                current.copy(
                    attributes = current.attributes.filterNot { (key, value) ->
                        attributes[key] == value
                    },
                ),
            )
        }
    }

    private fun normalizeAttributes(
        attributes: Map<String, AppActorAttributeValue?>,
        allowReservedKeys: Boolean,
    ): Map<String, JsonElement?> {
        return attributes.mapKeys { (key, _) ->
            if (allowReservedKeys) {
                AppActorAttributesValidation.normalizeReservedKey(key)
            } else {
                AppActorAttributesValidation.normalizeCustomKey(key)
            }
        }.mapValues { (_, value) ->
            value?.also(AppActorAttributesValidation::validateValue)?.toAttributePatchElement()
        }
    }

    private fun AppActorQueuedAttributeMutation.takeBounded(): AppActorQueuedAttributeMutation {
        return copy(
            attributes = attributes.takeLastBounded(MAX_PENDING_ATTRIBUTES),
            unsetAttributes = unsetAttributes.distinct().takeLast(MAX_PENDING_ATTRIBUTES),
        )
    }

    private fun AppActorQueuedAttributeMutation.removeFlushed(
        flushed: AppActorQueuedAttributeMutation,
    ): AppActorQueuedAttributeMutation =
        copy(
            attributes = attributes.filterNot { (key, value) -> flushed.attributes[key] == value },
            unsetAttributes = unsetAttributes.filterNot { key -> key in flushed.unsetAttributes },
        ).takeBounded()

    private fun <K, V> Map<K, V>.takeLastBounded(max: Int): Map<K, V> {
        if (size <= max) return this
        return entries.toList().takeLast(max).associate { it.key to it.value }
    }

    private val Throwable.isRejectedPayload: Boolean
        get() {
            val http = httpFailure ?: return false
            return http.signatureVerified && !http.isConcurrentMerge && http.statusCode in REJECTED_PAYLOAD_STATUS_CODES
        }

    /** The HTTP status behind this failure, also when flushPending wrapped it in an AppActorError. */
    private val Throwable.httpFailure: AppActorBackendException.Http?
        get() = ((this as? AppActorError)?.cause ?: this) as? AppActorBackendException.Http

    private companion object {
        /** Statuses with which the server rejects a payload for good; resending can't succeed. */
        val REJECTED_PAYLOAD_STATUS_CODES = setOf(400, 409, 413, 422)
        val AUTH_FAILURE_STATUS_CODES = setOf(401, 403)
        const val MAX_PENDING_ATTRIBUTES = 100
        private const val MAX_PLATFORM_LENGTH = 24
        private const val MAX_PLATFORM_INFO_LENGTH = 50
        private const val MAX_VERSION_LENGTH = 64
        private const val MAX_DEVICE_MODEL_LENGTH = 120
        private const val MAX_BUNDLE_ID_LENGTH = 255
        private const val MAX_LOCALE_LENGTH = 32
        private const val MAX_TIMEZONE_LENGTH = 80
    }
}

private val ALPHA_2_COUNTRY = Regex("^[A-Z]{2}$")

/**
 * The ISO 3166-1 alpha-2 code in [raw], or null. Locale can report a UN M.49 region such as
 * "419", which the backend rejects.
 */
internal fun normalizeAlpha2Country(raw: String?): String? {
    val normalized = raw?.trim()?.uppercase(Locale.US).orEmpty()
    return normalized.takeIf { ALPHA_2_COUNTRY.matches(it) }
}
