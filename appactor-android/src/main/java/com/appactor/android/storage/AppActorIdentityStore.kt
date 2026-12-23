package com.appactor.android.storage

import android.content.Context
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorValidation
import kotlinx.serialization.Serializable
import java.io.File
import java.util.UUID

private const val ANONYMOUS_APP_USER_ID_PREFIX: String = "appactor-anon-"

internal fun isAnonymousAppUserId(appUserId: String): Boolean = appUserId.startsWith(ANONYMOUS_APP_USER_ID_PREFIX)

/** An anonymous user a logIn folded into the user it logged in to. */
@Serializable
internal data class AppActorFoldedAppUser(val anonymousId: String, val into: String)

internal interface AppActorIdentityStore {
    val currentAppUserId: String?
    val installId: String
    val lastRequestId: String?

    /**
     * The anonymous user the last logIn from an anonymous user folded into the user it logged in
     * to. The backend normally keeps the anonymous ID as that user's alias, so a purchase made
     * under it and posted later (a pending one approved after the login) is theirs. Kept through
     * later logIns, as iOS keeps it; logOut and reset() clear it.
     */
    val foldedAppUser: AppActorFoldedAppUser?
    fun setFoldedAppUser(fold: AppActorFoldedAppUser?)

    fun ensureAppUserId(): String
    fun resolveAppUserId(explicitAppUserId: String?): String
    fun clearLegacyIdentityState()
    fun setAppUserId(appUserId: String?, fold: AppActorFoldedAppUser? = null)
    fun newAnonymousAppUserId(): String
    /** Sets [appUserId] only while [expected] is still current, atomically with the other identity writes. */
    fun replaceAppUserId(expected: String, appUserId: String)
    fun setLastRequestId(requestId: String?)
    fun clearIdentity()
}

internal class AppActorSharedPrefsIdentityStore(
    context: Context,
    directory: File = AppActorProjectStorage.root(context),
) : AppActorIdentityStore {
    private val appContext: Context = context.applicationContext
    private val storageDirectory: File = directory
    private val preferences = context.appActorPreferences(
        name = PREFS_NAME,
        directory = directory,
        shouldMigrateKey = { it != KEY_LEGACY_INSTALL_REFERRER },
        quarantineCorrupt = false,
    )

    @Volatile
    internal var legacyDiskPurgePending: Boolean = false
        private set

    init {
        purgeLegacyInstallReferrer(logFailure = true)
    }

    internal fun retryPendingLegacyPurge(): Boolean {
        if (!legacyDiskPurgePending && !preferences.contains(KEY_LEGACY_INSTALL_REFERRER)) {
            return true
        }
        return purgeLegacyInstallReferrer(logFailure = false)
    }

    private fun purgeLegacyInstallReferrer(logFailure: Boolean): Boolean {
        var purgeComplete = true
        if (preferences.contains(KEY_LEGACY_INSTALL_REFERRER)) {
            try {
                preferences.edit().remove(KEY_LEGACY_INSTALL_REFERRER).apply()
            } catch (throwable: Throwable) {
                if (!isLegacyPurgeDiskFailure(throwable)) throw throwable
                purgeComplete = false
                if (logFailure) {
                    AppActorLogger.warn("Deferred legacy install referrer purge due to storage I/O failure.")
                } else {
                    AppActorLogger.debug("Legacy install referrer purge still deferred due to storage I/O failure.")
                }
            }
        }
        // Best-effort purge of legacy referrer state and corrupt/temp identity files across
        // active + sibling project scopes and legacy SharedPreferences without touching core installId.
        runCatching {
            val legacy = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (legacy.contains(KEY_LEGACY_INSTALL_REFERRER)) {
                legacy.edit().remove(KEY_LEGACY_INSTALL_REFERRER).apply()
            }
        }.onFailure { throwable ->
            if (!isLegacyPurgeDiskFailure(throwable)) throw throwable
            purgeComplete = false
        }
        runCatching {
            val currentPath = AppActorDevicePreferences.location(storageDirectory, PREFS_NAME).canonicalFile
            val root = AppActorProjectStorage.root(appContext)
            val candidateDirs = linkedSetOf<File>().apply {
                add(storageDirectory)
                add(root)
                File(root, "projects").listFiles()
                    ?.filter { it.isDirectory && PROJECT_SCOPE_REGEX.matches(it.name) }
                    ?.let(::addAll)
            }
            for (dir in candidateDirs) {
                val file = AppActorDevicePreferences.location(dir, PREFS_NAME)
                val corruptFile = File(file.parentFile, "$PREFS_NAME.json.corrupt")
                if (corruptFile.isFile) {
                    val deleted = runCatching { corruptFile.delete() }.getOrDefault(false)
                    if (!deleted && corruptFile.exists()) purgeComplete = false
                }
                val newTempFile = File(file.parentFile, "$PREFS_NAME.json.new")
                if (newTempFile.isFile) {
                    val cleaned = runCatching { AppActorDevicePreferences.purgeOrphanedWriteTemp(file) }
                        .getOrDefault(false)
                    if (!cleaned && newTempFile.exists()) purgeComplete = false
                }
                if (!file.isFile || file.canonicalFile == currentPath) continue
                runCatching {
                    val sibling = AppActorDevicePreferences.openExisting(file, quarantineCorrupt = false)
                        ?: return@runCatching
                    if (sibling.contains(KEY_LEGACY_INSTALL_REFERRER)) {
                        sibling.edit().remove(KEY_LEGACY_INSTALL_REFERRER).apply()
                    }
                }.onFailure { throwable ->
                    if (!isLegacyPurgeDiskFailure(throwable)) throw throwable
                    purgeComplete = false
                }
            }
        }.onFailure { throwable ->
            if (!isLegacyPurgeDiskFailure(throwable)) throw throwable
            purgeComplete = false
        }
        legacyDiskPurgePending = !purgeComplete
        return purgeComplete
    }

    override val currentAppUserId: String?
        get() = preferences.getString(KEY_APP_USER_ID, null)

    override val installId: String
        get() {
            val existing = preferences.getString(KEY_INSTALL_ID, null)
            if (!existing.isNullOrBlank()) {
                return existing
            }
            val generated = "appactor-install-${UUID.randomUUID()}".lowercase()
            preferences.edit().putString(KEY_INSTALL_ID, generated).apply()
            return generated
        }

    override val lastRequestId: String?
        get() = preferences.getString(KEY_LAST_REQUEST_ID, null)

    override fun ensureAppUserId(): String {
        val existing = currentAppUserId
        if (existing != null && AppActorValidation.isValidAppUserId(existing)) {
            return existing
        }
        // Older versions stored ids the backend rejects (e.g. "null"). Every backend call for
        // such an id fails, so it holds no server state worth keeping.
        if (!existing.isNullOrBlank()) {
            AppActorLogger.warn("[Identity] Replacing a stored appUserId the backend rejects with a new anonymous id.")
        }
        return newAnonymousAppUserId()
    }

    override fun resolveAppUserId(explicitAppUserId: String?): String {
        val normalizedExplicit = explicitAppUserId
            ?.takeIf { it.trim().isNotEmpty() }
        if (normalizedExplicit != null && AppActorValidation.isPlaceholderAppUserId(normalizedExplicit)) {
            // A placeholder such as "null" (e.g. `user?.id.toString()` while signed out) means
            // nobody is signed in: keep an anonymous id, never the last signed-in user's.
            AppActorLogger.warn("[Identity] appUserId '$normalizedExplicit' is a placeholder the backend rejects; using an anonymous id.")
            return currentAppUserId?.takeIf(::isAnonymousAppUserId) ?: newAnonymousAppUserId()
        }
        if (normalizedExplicit != null) {
            AppActorValidation.validateAppUserId(normalizedExplicit)
            setAppUserId(normalizedExplicit)
            return normalizedExplicit
        }
        return ensureAppUserId()
    }

    internal var onIdentityChanged: (() -> Unit)? = null
    internal var onAnonymousAppUserMinted: ((String) -> Unit)? = null

    override fun newAnonymousAppUserId(): String = synchronized(WRITE_LOCK) {
        val generated = "$ANONYMOUS_APP_USER_ID_PREFIX${UUID.randomUUID()}".lowercase()
        preferences.edit()
            .putString(KEY_APP_USER_ID, generated)
            .remove(KEY_LEGACY_SERVER_USER_ID)
            .remove(KEY_FOLDED_APP_USER)
            .remove(KEY_LAST_REQUEST_ID)
            .apply()
        if (legacyDiskPurgePending) purgeLegacyInstallReferrer(logFailure = false)
        onAnonymousAppUserMinted?.invoke(generated)
        onIdentityChanged?.invoke()
        generated
    }

    override fun setAppUserId(appUserId: String?, fold: AppActorFoldedAppUser?) {
        synchronized(WRITE_LOCK) {
            val changed = currentAppUserId != appUserId
            val editor = preferences.edit().putString(KEY_APP_USER_ID, appUserId?.takeUnless(String::isBlank))
            if (fold != null) editor.putString(KEY_FOLDED_APP_USER, encodeFold(fold))
            editor.apply()
            if (changed) onIdentityChanged?.invoke()
            if (legacyDiskPurgePending) purgeLegacyInstallReferrer(logFailure = false)
        }
    }

    override fun replaceAppUserId(expected: String, appUserId: String) {
        synchronized(WRITE_LOCK) {
            if (currentAppUserId == expected) setAppUserId(appUserId)
        }
    }

    // One key, so a reader never pairs one fold's anonymous ID with another's target.
    override val foldedAppUser: AppActorFoldedAppUser?
        get() = preferences.getString(KEY_FOLDED_APP_USER, null)?.let { stored ->
            runCatching { AppActorBackendJson.instance.decodeFromString(AppActorFoldedAppUser.serializer(), stored) }.getOrNull()
        }

    private fun encodeFold(fold: AppActorFoldedAppUser) =
        AppActorBackendJson.instance.encodeToString(AppActorFoldedAppUser.serializer(), fold)

    override fun setFoldedAppUser(fold: AppActorFoldedAppUser?) {
        preferences.edit().putString(KEY_FOLDED_APP_USER, fold?.let(::encodeFold)).apply()
        if (legacyDiskPurgePending) purgeLegacyInstallReferrer(logFailure = false)
    }

    override fun setLastRequestId(requestId: String?) {
        // Diagnostic metadata must not turn a successful customer operation into a failure.
        try {
            preferences.edit().putString(KEY_LAST_REQUEST_ID, requestId?.takeUnless(String::isBlank)).apply()
            if (legacyDiskPurgePending) purgeLegacyInstallReferrer(logFailure = false)
        } catch (_: AppActorError.Unknown) {
            // The device store already logged the failed write.
        }
    }

    override fun clearLegacyIdentityState() {
        if (preferences.contains(KEY_LEGACY_SERVER_USER_ID)) {
            preferences.edit()
                .remove(KEY_LEGACY_SERVER_USER_ID)
                .remove(KEY_LEGACY_INSTALL_REFERRER)
                .apply()
            if (legacyDiskPurgePending) purgeLegacyInstallReferrer(logFailure = false)
        } else if (preferences.contains(KEY_LEGACY_INSTALL_REFERRER) || legacyDiskPurgePending) {
            purgeLegacyInstallReferrer(logFailure = false)
        }
    }

    override fun clearIdentity() {
        synchronized(WRITE_LOCK) {
            preferences.edit()
                .remove(KEY_APP_USER_ID)
                .remove(KEY_LEGACY_SERVER_USER_ID)
                .remove(KEY_LAST_REQUEST_ID)
                .remove(KEY_FOLDED_APP_USER)
                .remove(KEY_LEGACY_INSTALL_REFERRER)
                .apply()
            if (legacyDiskPurgePending) purgeLegacyInstallReferrer(logFailure = false)
        }
    }

    private companion object {
        // Process-wide: every runtime's store writes the same preferences.
        val WRITE_LOCK = Any()
        const val PREFS_NAME = "appactor_identity"
        const val KEY_APP_USER_ID = "appactor_billing_app_user_id"
        const val KEY_LEGACY_SERVER_USER_ID = "appactor_billing_server_user_id"
        const val KEY_INSTALL_ID = "appactor_billing_install_id"
        const val KEY_LAST_REQUEST_ID = "appactor_billing_last_request_id"
        const val KEY_LEGACY_INSTALL_REFERRER = "appactor_billing_install_referrer"
        const val KEY_FOLDED_APP_USER = "appactor_billing_folded_app_user"
        val PROJECT_SCOPE_REGEX = Regex("^[0-9a-f]{16}$")
    }
}

/**
 * Whether a purchase made under [appUserId] is the current user's: made under their ID, or under
 * the anonymous ID folded into them (see [AppActorIdentityStore.foldedAppUser]).
 */
internal fun AppActorIdentityStore.isCurrentUsersPurchase(appUserId: String): Boolean {
    val currentAppUserId = currentAppUserId ?: return false
    return appUserId == currentAppUserId || foldedAppUser == AppActorFoldedAppUser(appUserId, currentAppUserId)
}
