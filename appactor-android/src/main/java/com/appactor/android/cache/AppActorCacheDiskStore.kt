package com.appactor.android.cache

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.internal.AppActorClock
import com.appactor.android.internal.logging.AppActorLogger
import kotlinx.serialization.Serializable
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.withLock

internal class AppActorCacheDiskStore(
    context: Context,
    directory: File = File(context.noBackupFilesDir, "appactor/http-cache"),
    private val dateProviderMillis: () -> Long = { AppActorClock.currentTimeMillis() },
) {

    private companion object {
        private const val TAG = "CacheDiskStore"
        private const val FORMAT_VERSION = 2
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "appactor_cache_hmac_v2"
        private const val HMAC_ALGORITHM = "HmacSHA256"
    }

    @Serializable
    private data class AuthenticatedCacheEnvelope(
        val formatVersion: Int,
        val resourceKey: String,
        val entry: AppActorCacheEntry,
        val hmac: String,
    )

    private val appContext = context.applicationContext
    private val lock = ReentrantLock()
    private val directory: File = directory
    private val legacyCacheDir = File(appContext.cacheDir, "appactor/http-cache")
    private val hmacKeyProvider by lazy { loadOrCreateHmacKey(appContext) }
    private var wiped = false

    init {
        // Drop pre-v2 unauthenticated cache files from backed-up/temp cacheDir.
        if (directory != legacyCacheDir && legacyCacheDir.exists()) {
            runCatching { legacyCacheDir.deleteRecursively() }
        }
    }

    fun load(resource: AppActorCacheResource): AppActorCacheEntry? = lock.withLock {
        val file = fileFor(resource)
        if (!file.exists()) return null
        return decodeAndVerify(file, expectedResourceKey = resource.cacheKey)
    }

    fun save(
        entry: AppActorCacheEntry,
        resource: AppActorCacheResource,
    ) = lock.withLock {
        saveUnlocked(entry, resource)
    }

    private fun saveUnlocked(
        entry: AppActorCacheEntry,
        resource: AppActorCacheResource,
    ) {
        if (wiped) return
        ensureDirectory()
        val hmac = computeHmac(resourceKey = resource.cacheKey, entry = entry)
            ?: return
        val envelope = AuthenticatedCacheEnvelope(
            formatVersion = FORMAT_VERSION,
            resourceKey = resource.cacheKey,
            entry = entry,
            hmac = hmac,
        )
        val encoded = runCatching {
            AppActorBackendJson.instance.encodeToString(envelope)
        }.onFailure { AppActorLogger.warn("[$TAG] Cache encode failed: ${it.message}") }
            .getOrNull() ?: return

        val targetFile = fileFor(resource)
        val tempFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        runCatching {
            tempFile.writeText(encoded)
            if (!tempFile.renameTo(targetFile)) {
                targetFile.writeText(encoded)
                tempFile.delete()
            }
        }.onFailure { AppActorLogger.warn("[$TAG] Cache write failed: ${it.message}") }
    }

    fun updateTimestamp(
        resource: AppActorCacheResource,
        rotatedETag: String? = null,
        customerPollTtl: Long? = null,
        requiresUserContext: Boolean? = null,
    ): AppActorCacheEntry? = lock.withLock {
        val file = fileFor(resource)
        if (!file.exists()) return null
        val entry = decodeAndVerify(file, expectedResourceKey = resource.cacheKey) ?: return null
        val updated = entry.copy(
            customerPollTtl = customerPollTtl ?: entry.customerPollTtl,
            requiresUserContext = requiresUserContext ?: entry.requiresUserContext,
            eTag = rotatedETag ?: entry.eTag,
            cachedAtMillis = dateProviderMillis(),
            freshnessReset = false,
        )
        saveUnlocked(updated, resource)
        return updated
    }

    fun resetFreshness(resource: AppActorCacheResource) = lock.withLock {
        val file = fileFor(resource)
        if (!file.exists()) return
        val entry = decodeAndVerify(file, expectedResourceKey = resource.cacheKey) ?: return
        // Mark stale without resetting cachedAtMillis so offline grace window and cachedInfo remain intact.
        val stale = entry.copy(freshnessReset = true)
        saveUnlocked(stale, resource)
    }

    fun clear(resource: AppActorCacheResource) = lock.withLock {
        fileFor(resource).delete()
    }

    fun clearPrefix(prefix: String) = lock.withLock {
        directory.listFiles().orEmpty()
            .filter { file -> file.extension == "json" && file.name.startsWith(prefix) }
            .forEach { file -> file.delete() }
    }

    /**
     * Deletes the whole cache for good, for reset(): later saves through this instance are
     * dropped, so a fetch of the ended session still running can't write its user's data back.
     */
    fun wipe() = lock.withLock {
        wiped = true
        directory.deleteRecursively()
        if (directory != legacyCacheDir) {
            legacyCacheDir.deleteRecursively()
        }
    }

    /** Removes every entry that doesn't hold a verified, MAC-authentic response; returns removed keys. */
    fun clearAllUnverified(): Set<String> = lock.withLock {
        val removed = mutableSetOf<String>()
        val files = directory.listFiles().orEmpty()
        files.filter { it.extension == "json" }.forEach { file ->
            val key = file.nameWithoutExtension
            val entry = decodeAndVerify(file, expectedResourceKey = key)
            if (entry == null || !entry.resolvedStatus.isVerified) {
                removed += key
                file.delete()
            }
        }
        removed
    }

    private fun decodeAndVerify(file: File, expectedResourceKey: String): AppActorCacheEntry? {
        val raw = runCatching { file.readText() }
            .onFailure { AppActorLogger.warn("[$TAG] Cache read failed: ${it.message}") }
            .getOrNull() ?: return null
        val envelope = runCatching {
            AppActorBackendJson.instance.decodeFromString<AuthenticatedCacheEnvelope>(raw)
        }.onFailure { AppActorLogger.warn("[$TAG] Cache decode rejected (legacy or malformed): ${it.message}") }
            .getOrNull()

        if (envelope == null ||
            envelope.formatVersion != FORMAT_VERSION ||
            envelope.resourceKey != expectedResourceKey ||
            !verifyHmac(envelope)
        ) {
            AppActorLogger.warn("[$TAG] Cache integrity check failed for $expectedResourceKey; deleting.")
            file.delete()
            return null
        }
        return envelope.entry
    }

    private fun verifyHmac(envelope: AuthenticatedCacheEnvelope): Boolean {
        val expected = computeHmac(envelope.resourceKey, envelope.entry) ?: return false
        val actualBytes = runCatching { Base64.getDecoder().decode(envelope.hmac) }.getOrNull() ?: return false
        val expectedBytes = runCatching { Base64.getDecoder().decode(expected) }.getOrNull() ?: return false
        return MessageDigest.isEqual(actualBytes, expectedBytes)
    }

    private fun computeHmac(resourceKey: String, entry: AppActorCacheEntry): String? {
        return runCatching {
            val mac = Mac.getInstance(HMAC_ALGORITHM)
            mac.init(hmacKeyProvider)
            val canonical = buildString {
                append(FORMAT_VERSION).append('\n')
                append(resourceKey).append('\n')
                append(entry.payload).append('\n')
                append(entry.eTag.orEmpty()).append('\n')
                append(entry.cachedAtMillis).append('\n')
                append(entry.responseVerified).append('\n')
                append(entry.verificationStatus?.name.orEmpty())
                entry.bodySha256?.let { append("\nbodySha256=").append(it) }
                entry.customerPollTtl?.let { append("\ncustomerPollTtl=").append(it) }
                entry.requiresUserContext?.let { append("\nrequiresUserContext=").append(it) }
                if (entry.freshnessReset) {
                    append('\n').append("freshnessReset=true")
                }
            }
            Base64.getEncoder().encodeToString(mac.doFinal(canonical.toByteArray(Charsets.UTF_8)))
        }.onFailure {
            AppActorLogger.warn("[$TAG] HMAC computation failed: ${it.message}")
        }.getOrNull()
    }

    private fun loadOrCreateHmacKey(context: Context): SecretKey {
        loadOrCreateKeystoreHmacKey()?.let { return it }
        return loadOrCreateFallbackHmacKey(context)
    }

    private fun loadOrCreateKeystoreHmacKey(): SecretKey? {
        return runCatching {
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return@runCatching existing
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, KEYSTORE_PROVIDER)
            generator.init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                    .setKeySize(256)
                    .build()
            )
            generator.generateKey()
        }.getOrNull()
    }

    private fun loadOrCreateFallbackHmacKey(context: Context): SecretKey {
        val keyFile = File(context.noBackupFilesDir, "appactor/.cache_hmac_key")
        synchronized(AppActorCacheDiskStore::class.java) {
            if (keyFile.exists()) {
                val decoded = runCatching { Base64.getDecoder().decode(keyFile.readText().trim()) }.getOrNull()
                if (decoded != null && decoded.size == 32) {
                    return SecretKeySpec(decoded, HMAC_ALGORITHM)
                }
            }
            keyFile.parentFile?.mkdirs()
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            runCatching { keyFile.writeText(Base64.getEncoder().encodeToString(bytes)) }
            return SecretKeySpec(bytes, HMAC_ALGORITHM)
        }
    }

    private fun fileFor(resource: AppActorCacheResource): File {
        return File(directory, "${resource.cacheKey}.json")
    }

    private fun ensureDirectory() {
        if (!directory.exists()) {
            directory.mkdirs()
        }
    }
}
