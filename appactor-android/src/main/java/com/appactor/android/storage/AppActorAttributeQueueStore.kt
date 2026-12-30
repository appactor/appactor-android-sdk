package com.appactor.android.storage

import android.content.Context
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.cache.AppActorCacheResource
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.models.AppActorAttributesValidation
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import java.io.File

internal interface AppActorAttributeQueueStore {
    fun load(appUserId: String): AppActorQueuedAttributeMutation?
    fun save(appUserId: String, mutation: AppActorQueuedAttributeMutation?)
    fun pendingAppUserIds(): List<String>
    /** Fingerprint of the last successfully delivered automatic device-attribute bucket. */
    fun loadProfileContextFingerprint(appUserId: String): String?
    fun saveProfileContextFingerprint(appUserId: String, fingerprint: String?)
    fun loadKnownAttributes(appUserId: String): Map<String, JsonElement> = emptyMap()
    fun saveKnownAttributes(appUserId: String, attributes: Map<String, JsonElement>) = Unit
    fun clearAll()
}

@Serializable
internal data class AppActorQueuedAttributeMutation(
    val attributes: Map<String, JsonElement> = emptyMap(),
    val unsetAttributes: List<String> = emptyList(),
) {
    fun isEmpty(): Boolean = attributes.isEmpty() && unsetAttributes.isEmpty()
}

internal class AppActorSharedPrefsAttributeQueueStore(
    context: Context,
    apiKey: String,
    directory: File = AppActorProjectStorage.open(context, apiKey),
) : AppActorAttributeQueueStore {
    private val appContext: Context = context.applicationContext
    private val storageDirectory: File = directory
    private val scopeName = "${PREFS_NAME}_${AppActorCacheResource.apiKeyScopeHash(apiKey)}"
    private val preferences = context.appActorPreferences(
        name = scopeName,
        directory = directory,
        shouldMigrateKey = ::isAllowedTopLevelKey,
        quarantineCorrupt = false,
        sanitize = ::sanitizeMigratedString,
    )

    @Volatile
    internal var legacyDiskPurgePending: Boolean = false
        private set

    init {
        purgeLegacyState(logFailure = true)
    }

    internal fun retryPendingLegacyPurge(): Boolean {
        if (!legacyDiskPurgePending) return true
        return purgeLegacyState(logFailure = false)
    }

    private fun purgeLegacyState(logFailure: Boolean): Boolean {
        var purgeComplete = true
        // The old unscoped file has no project metadata. Never assign its contents to the first
        // project configured after upgrade, and discard any legacy plaintext identifiers.
        runCatching {
            val legacy = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (legacy.all.isNotEmpty()) legacy.edit().clear().apply()
        }.onFailure { throwable ->
            if (!isLegacyPurgeDiskFailure(throwable)) throw throwable
            purgeComplete = false
        }

        // Idempotent pre-network scrub for the active project and any sibling project scopes.
        // Isolate disk write/delete errors so read-only storage cannot block billing/offline entitlements;
        // in-memory reads still filter all retired keys and the disk purge retries once writable again.
        try {
            purgeLegacyEntries(preferences)
        } catch (throwable: Throwable) {
            if (!isLegacyPurgeDiskFailure(throwable)) throw throwable
            purgeComplete = false
            if (logFailure) {
                AppActorLogger.warn("Deferred legacy attribute queue purge due to storage I/O failure.")
            } else {
                AppActorLogger.debug("Legacy attribute queue purge still deferred due to storage I/O failure.")
            }
        }
        if (!purgeSiblingProjectQueues(appContext, storageDirectory)) {
            purgeComplete = false
        }
        legacyDiskPurgePending = !purgeComplete
        return purgeComplete
    }

    override fun load(appUserId: String): AppActorQueuedAttributeMutation? {
        if (legacyDiskPurgePending) {
            purgeLegacyState(logFailure = false)
        }
        return readMutation(appUserId)
    }

    private fun readMutation(appUserId: String): AppActorQueuedAttributeMutation? {
        val payload = preferences.getString(key(appUserId), null) ?: return null
        val clean = decodeAndSanitize(payload)
        if (clean == null) {
            try {
                preferences.edit().remove(key(appUserId)).apply()
            } catch (throwable: Throwable) {
                if (!isLegacyPurgeDiskFailure(throwable)) throw throwable
                legacyDiskPurgePending = true
            }
            return null
        }
        val encoded = AppActorBackendJson.instance.encodeToString(clean)
        if (encoded != payload) {
            try {
                preferences.edit().putString(key(appUserId), encoded).apply()
            } catch (throwable: Throwable) {
                if (!isLegacyPurgeDiskFailure(throwable)) throw throwable
                legacyDiskPurgePending = true
            }
        }
        return clean
    }

    override fun save(appUserId: String, mutation: AppActorQueuedAttributeMutation?) {
        val clean = mutation?.sanitized()
        val pendingKey = key(appUserId)
        val isSavingMutation = clean != null && !clean.isEmpty()
        preferences.edit().apply {
            if (!isSavingMutation) {
                remove(pendingKey)
            } else {
                putString(pendingKey, AppActorBackendJson.instance.encodeToString(clean))
            }
            trimToMaxUsers(
                editor = this,
                keepAppUserId = appUserId,
                willHaveRecord = isSavingMutation,
                updatedRecordKind = RecordKind.PENDING,
            )
        }.apply()
        if (legacyDiskPurgePending) purgeLegacyState(logFailure = false)
    }

    override fun pendingAppUserIds(): List<String> {
        return preferences.all.entries
            .asSequence()
            .filter { (key, _) -> key.startsWith(KEY_PREFIX) }
            .filter { (_, value) -> (value as? String)?.let(::decodeAndSanitize) != null }
            .map { (key, _) -> key.removePrefix(KEY_PREFIX) }
            .sorted()
            .toList()
    }

    override fun loadProfileContextFingerprint(appUserId: String): String? =
        preferences.getString(fingerprintKey(appUserId), null)

    override fun saveProfileContextFingerprint(appUserId: String, fingerprint: String?) {
        preferences.edit().apply {
            if (fingerprint == null) {
                remove(fingerprintKey(appUserId))
            } else {
                putString(fingerprintKey(appUserId), fingerprint)
            }
            trimToMaxUsers(
                editor = this,
                keepAppUserId = appUserId,
                willHaveRecord = fingerprint != null,
                updatedRecordKind = RecordKind.FINGERPRINT,
            )
        }.apply()
        if (legacyDiskPurgePending) purgeLegacyState(logFailure = false)
    }

    override fun loadKnownAttributes(appUserId: String): Map<String, JsonElement> {
        if (legacyDiskPurgePending) {
            purgeLegacyState(logFailure = false)
        }
        val payload = preferences.getString(knownKey(appUserId), null) ?: return emptyMap()
        val clean = decodeAndSanitizeKnown(payload)
        if (clean == null) {
            try {
                preferences.edit().remove(knownKey(appUserId)).apply()
            } catch (throwable: Throwable) {
                if (!isLegacyPurgeDiskFailure(throwable)) throw throwable
                legacyDiskPurgePending = true
            }
            return emptyMap()
        }
        val encoded = AppActorBackendJson.instance.encodeToString(clean)
        if (encoded != payload) {
            try {
                preferences.edit().putString(knownKey(appUserId), encoded).apply()
            } catch (throwable: Throwable) {
                if (!isLegacyPurgeDiskFailure(throwable)) throw throwable
                legacyDiskPurgePending = true
            }
        }
        return clean
    }

    override fun saveKnownAttributes(appUserId: String, attributes: Map<String, JsonElement>) {
        val clean = attributes
            .filterKeys(AppActorAttributesValidation::isAllowedQueuedAttributeKey)
            .takeLastBounded(MAX_KNOWN_ATTRIBUTES)
        val storageKey = knownKey(appUserId)
        val hasRecords = clean.isNotEmpty()
        preferences.edit().apply {
            if (!hasRecords) {
                remove(storageKey)
            } else {
                putString(storageKey, AppActorBackendJson.instance.encodeToString(clean))
            }
            trimToMaxUsers(
                editor = this,
                keepAppUserId = appUserId,
                willHaveRecord = hasRecords,
                updatedRecordKind = RecordKind.KNOWN,
            )
        }.apply()
        if (legacyDiskPurgePending) purgeLegacyState(logFailure = false)
    }

    override fun clearAll() {
        preferences.edit().clear().apply()
        if (legacyDiskPurgePending) purgeLegacyState(logFailure = false)
    }

    private fun key(appUserId: String): String = "$KEY_PREFIX$appUserId"

    private fun fingerprintKey(appUserId: String): String = "$FINGERPRINT_PREFIX$appUserId"

    private fun knownKey(appUserId: String): String = "$KNOWN_PREFIX$appUserId"

    private enum class RecordKind { PENDING, FINGERPRINT, KNOWN }

    private fun trimToMaxUsers(
        editor: AppActorDevicePreferences.Editor,
        keepAppUserId: String,
        willHaveRecord: Boolean,
        updatedRecordKind: RecordKind,
    ) {
        val records = preferences.all
        val userIds = records.keys.mapNotNull(::appUserIdForStoredKey).toMutableSet()
        val pendingUserIds = records.keys
            .filter { it.startsWith(KEY_PREFIX) }
            .map { it.removePrefix(KEY_PREFIX) }
            .toSet()
        val keepOtherRecord = when (updatedRecordKind) {
            RecordKind.PENDING -> fingerprintKey(keepAppUserId) in records || knownKey(keepAppUserId) in records
            RecordKind.FINGERPRINT -> keepAppUserId in pendingUserIds || knownKey(keepAppUserId) in records
            RecordKind.KNOWN -> keepAppUserId in pendingUserIds || fingerprintKey(keepAppUserId) in records
        }
        if (willHaveRecord || keepOtherRecord) {
            userIds.add(keepAppUserId)
            // Writes can share a millisecond, and the device clock may move backwards.
            val last = userIds.maxOfOrNull { updatedAtMillis(records, it) } ?: 0L
            editor.putLong(UPDATED_PREFIX + keepAppUserId, maxOf(System.currentTimeMillis(), last + 1))
        } else {
            userIds.remove(keepAppUserId)
            editor.remove(UPDATED_PREFIX + keepAppUserId)
        }
        if (userIds.size <= MAX_USERS) return

        val overflow = userIds.size - MAX_USERS
        val evicted = userIds.filterNot { it == keepAppUserId }
            .sortedWith(compareBy({ it in pendingUserIds }, { updatedAtMillis(records, it) }))
            .take(overflow)
        evicted.forEach { appUserId ->
            editor.remove(key(appUserId))
            editor.remove(fingerprintKey(appUserId))
            editor.remove(knownKey(appUserId))
            editor.remove(UPDATED_PREFIX + appUserId)
        }
    }

    private fun updatedAtMillis(records: Map<String, *>, id: String): Long =
        records[UPDATED_PREFIX + id] as? Long ?: 0L

    private fun appUserIdForStoredKey(key: String): String? {
        return when {
            key.startsWith(KEY_PREFIX) -> key.removePrefix(KEY_PREFIX)
            key.startsWith(FINGERPRINT_PREFIX) -> key.removePrefix(FINGERPRINT_PREFIX)
            key.startsWith(KNOWN_PREFIX) -> key.removePrefix(KNOWN_PREFIX)
            else -> null
        }
    }

    private fun purgeSiblingProjectQueues(appContext: Context, currentDirectory: File): Boolean {
        var purgeComplete = true
        runCatching {
            val currentFile = AppActorDevicePreferences.location(currentDirectory, scopeName).canonicalFile
            val root = AppActorProjectStorage.root(appContext)
            val preferenceDirs = linkedSetOf<File>().apply {
                add(File(currentDirectory, "preferences"))
                add(File(root, "preferences"))
                File(root, "projects").listFiles()
                    ?.filter { it.isDirectory && PROJECT_SCOPE_REGEX.matches(it.name) }
                    ?.forEach { projectDir -> add(File(projectDir, "preferences")) }
            }
            for (prefsDir in preferenceDirs) {
                if (!prefsDir.isDirectory) continue
                prefsDir.listFiles()?.forEach { file ->
                    if (!file.isFile) return@forEach
                    if (LEGACY_QUEUE_CORRUPT_REGEX.matches(file.name)) {
                        val deleted = runCatching { file.delete() }.getOrDefault(false)
                        if (!deleted && file.exists()) purgeComplete = false
                        return@forEach
                    }
                    if (LEGACY_QUEUE_NEW_REGEX.matches(file.name)) {
                        val cleaned = runCatching {
                            val baseJsonFile = File(prefsDir, file.name.removeSuffix(".new"))
                            AppActorDevicePreferences.purgeOrphanedWriteTemp(baseJsonFile)
                        }.getOrDefault(false)
                        if (!cleaned && file.exists()) purgeComplete = false
                        return@forEach
                    }
                    if (!SCOPED_QUEUE_JSON_REGEX.matches(file.name)) return@forEach
                    if (file.canonicalFile == currentFile) return@forEach
                    runCatching {
                        AppActorDevicePreferences.openExisting(file, quarantineCorrupt = false)
                            ?.let(::purgeLegacyEntries)
                    }.onFailure { throwable ->
                        if (!isLegacyPurgeDiskFailure(throwable)) throw throwable
                        purgeComplete = false
                    }
                }
            }
        }.onFailure { throwable ->
            if (!isLegacyPurgeDiskFailure(throwable)) throw throwable
            purgeComplete = false
        }
        // Also scrub any unmigrated legacy SharedPreferences queue files for other projects in-place
        // without moving them into the current project's directory or touching normal attributes.
        runCatching {
            val dataDir = appContext.applicationInfo?.dataDir?.takeIf(String::isNotBlank) ?: return@runCatching
            val sharedPrefsDir = File(dataDir, "shared_prefs")
            if (!sharedPrefsDir.isDirectory) return@runCatching
            sharedPrefsDir.listFiles()?.forEach { file ->
                if (!file.isFile) return@forEach
                if (!SCOPED_SHARED_PREFS_XML_REGEX.matches(file.name)) return@forEach
                val name = file.name.removeSuffix(".xml")
                if (name == scopeName) return@forEach
                runCatching {
                    purgeLegacySharedPreferences(appContext.getSharedPreferences(name, Context.MODE_PRIVATE))
                }.onFailure { throwable ->
                    if (!isLegacyPurgeDiskFailure(throwable)) throw throwable
                    purgeComplete = false
                }
            }
        }.onFailure { throwable ->
            if (!isLegacyPurgeDiskFailure(throwable)) throw throwable
            purgeComplete = false
        }
        return purgeComplete
    }

    private companion object {
        const val PREFS_NAME = "appactor_attribute_queue"
        const val KEY_PREFIX = "pending:"
        const val FINGERPRINT_PREFIX = "profile_fp:"
        const val KNOWN_PREFIX = "known:"
        const val UPDATED_PREFIX = "updated:"
        const val DELIVERED_ATTRIBUTION_USERS_KEY = "delivered_attribution_users"
        const val ADVERTISING_USERS_KEY = "advertising_users"
        const val PENDING_REVOCATIONS_KEY = "pending_ad_revocations"
        const val LEGACY_ATTRIBUTION_SNAPSHOT_PREFIX = "attribution_snapshot:"
        const val MAX_USERS = 8
        const val MAX_KNOWN_ATTRIBUTES = 100
        val PROJECT_SCOPE_REGEX = Regex("^[0-9a-f]{16}$")
        val SCOPED_QUEUE_JSON_REGEX = Regex("^appactor_attribute_queue_[0-9a-f]{16}\\.json$")
        val LEGACY_QUEUE_CORRUPT_REGEX = Regex("^appactor_attribute_queue(?:_[0-9a-f]{16})?\\.json\\.corrupt$")
        val LEGACY_QUEUE_NEW_REGEX = Regex("^appactor_attribute_queue(?:_[0-9a-f]{16})?\\.json\\.new$")
        val SCOPED_SHARED_PREFS_XML_REGEX = Regex("^appactor_attribute_queue_[0-9a-f]{16}\\.xml$")

        private fun isAllowedTopLevelKey(key: String): Boolean {
            if (key == DELIVERED_ATTRIBUTION_USERS_KEY) return false
            if (key == ADVERTISING_USERS_KEY) return false
            if (key == PENDING_REVOCATIONS_KEY) return false
            if (key.startsWith(LEGACY_ATTRIBUTION_SNAPSHOT_PREFIX)) return false
            return true
        }

        private fun AppActorQueuedAttributeMutation.sanitized(): AppActorQueuedAttributeMutation = copy(
            attributes = attributes.filterKeys(AppActorAttributesValidation::isAllowedQueuedAttributeKey),
            unsetAttributes = unsetAttributes
                .filter(AppActorAttributesValidation::isAllowedQueuedAttributeKey)
                .distinct(),
        )

        private fun decodeAndSanitize(payload: String): AppActorQueuedAttributeMutation? {
            val stored = runCatching {
                AppActorBackendJson.instance.decodeFromString<AppActorQueuedAttributeMutation>(payload)
            }.getOrNull() ?: return null
            return stored.sanitized().takeUnless { it.isEmpty() }
        }

        private fun decodeAndSanitizeKnown(payload: String): Map<String, JsonElement>? {
            val stored = runCatching {
                AppActorBackendJson.instance.decodeFromString<Map<String, JsonElement>>(payload)
            }.getOrNull() ?: return null
            return stored
                .filterKeys(AppActorAttributesValidation::isAllowedQueuedAttributeKey)
                .takeLastBounded(MAX_KNOWN_ATTRIBUTES)
                .takeIf { it.isNotEmpty() }
        }

        private fun <K, V> Map<K, V>.takeLastBounded(max: Int): Map<K, V> {
            if (size <= max) return this
            return entries.toList().takeLast(max).associate { it.key to it.value }
        }

        private fun sanitizeMigratedString(key: String, value: String): String? {
            return when {
                key.startsWith(KEY_PREFIX) -> {
                    val clean = decodeAndSanitize(value) ?: return null
                    AppActorBackendJson.instance.encodeToString(clean)
                }
                key.startsWith(KNOWN_PREFIX) -> {
                    val clean = decodeAndSanitizeKnown(value) ?: return null
                    AppActorBackendJson.instance.encodeToString(clean)
                }
                else -> value
            }
        }

        private fun purgeLegacyEntries(prefs: AppActorDevicePreferences) {
            val snapshot = prefs.all
            if (snapshot.isEmpty()) return
            val editor = prefs.edit()
            var changed = false
            val survivingPendingUsers = mutableSetOf<String>()
            val survivingKnownUsers = mutableSetOf<String>()
            val fingerprintUsers = snapshot.keys
                .filter { it.startsWith(FINGERPRINT_PREFIX) }
                .map { it.removePrefix(FINGERPRINT_PREFIX) }
                .toSet()

            for ((key, value) in snapshot) {
                when {
                    !isAllowedTopLevelKey(key) -> {
                        editor.remove(key)
                        changed = true
                    }
                    key.startsWith(KEY_PREFIX) -> {
                        val userId = key.removePrefix(KEY_PREFIX)
                        val raw = value as? String
                        val clean = raw?.let(::decodeAndSanitize)
                        if (clean == null) {
                            editor.remove(key)
                            changed = true
                        } else {
                            survivingPendingUsers += userId
                            val encoded = AppActorBackendJson.instance.encodeToString(clean)
                            if (encoded != raw) {
                                editor.putString(key, encoded)
                                changed = true
                            }
                        }
                    }
                    key.startsWith(KNOWN_PREFIX) -> {
                        val userId = key.removePrefix(KNOWN_PREFIX)
                        val raw = value as? String
                        val clean = raw?.let(::decodeAndSanitizeKnown)
                        if (clean == null) {
                            editor.remove(key)
                            changed = true
                        } else {
                            survivingKnownUsers += userId
                            val encoded = AppActorBackendJson.instance.encodeToString(clean)
                            if (encoded != raw) {
                                editor.putString(key, encoded)
                                changed = true
                            }
                        }
                    }
                }
            }
            for (key in snapshot.keys) {
                if (!key.startsWith(UPDATED_PREFIX)) continue
                val userId = key.removePrefix(UPDATED_PREFIX)
                if (userId !in survivingPendingUsers && userId !in survivingKnownUsers && userId !in fingerprintUsers) {
                    editor.remove(key)
                    changed = true
                }
            }
            if (changed) {
                editor.apply()
            }
        }

        private fun purgeLegacySharedPreferences(prefs: android.content.SharedPreferences) {
            val snapshot = prefs.all
            if (snapshot.isEmpty()) return
            val editor = prefs.edit()
            var changed = false
            val survivingPendingUsers = mutableSetOf<String>()
            val survivingKnownUsers = mutableSetOf<String>()
            val fingerprintUsers = snapshot.keys
                .filter { it.startsWith(FINGERPRINT_PREFIX) }
                .map { it.removePrefix(FINGERPRINT_PREFIX) }
                .toSet()

            for ((key, value) in snapshot) {
                when {
                    !isAllowedTopLevelKey(key) -> {
                        editor.remove(key)
                        changed = true
                    }
                    key.startsWith(KEY_PREFIX) -> {
                        val userId = key.removePrefix(KEY_PREFIX)
                        val raw = value as? String
                        val clean = raw?.let(::decodeAndSanitize)
                        if (clean == null) {
                            editor.remove(key)
                            changed = true
                        } else {
                            survivingPendingUsers += userId
                            val encoded = AppActorBackendJson.instance.encodeToString(clean)
                            if (encoded != raw) {
                                editor.putString(key, encoded)
                                changed = true
                            }
                        }
                    }
                    key.startsWith(KNOWN_PREFIX) -> {
                        val userId = key.removePrefix(KNOWN_PREFIX)
                        val raw = value as? String
                        val clean = raw?.let(::decodeAndSanitizeKnown)
                        if (clean == null) {
                            editor.remove(key)
                            changed = true
                        } else {
                            survivingKnownUsers += userId
                            val encoded = AppActorBackendJson.instance.encodeToString(clean)
                            if (encoded != raw) {
                                editor.putString(key, encoded)
                                changed = true
                            }
                        }
                    }
                }
            }
            for (key in snapshot.keys) {
                if (!key.startsWith(UPDATED_PREFIX)) continue
                val userId = key.removePrefix(UPDATED_PREFIX)
                if (userId !in survivingPendingUsers && userId !in survivingKnownUsers && userId !in fingerprintUsers) {
                    editor.remove(key)
                    changed = true
                }
            }
            if (changed) {
                editor.apply()
            }
        }
    }
}
