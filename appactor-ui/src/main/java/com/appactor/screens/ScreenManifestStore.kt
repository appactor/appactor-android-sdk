package com.appactor.screens

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.IOException
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Persists the verified manifest snapshot and enforces key and validity checks on reads. */
internal class ScreenManifestStore(
    private val namespace: ScreenStorageNamespace,
    private val expectedEnvironment: ScreenEnvironment,
) {
    @Serializable
    private data class PersistedManifest(
        val signedAt: Long,
        val expiresAt: Long,
        val etag: String,
        val bodySha256: String,
        val keyId: String? = null,
        val rawJson: String,
    )

    private val lock = ReentrantLock()

    @Throws(IOException::class)
    fun save(snapshot: VerifiedManifestSnapshot) = lock.withLock {
        val persisted = PersistedManifest(
            signedAt = snapshot.signedAt,
            expiresAt = snapshot.expiresAt,
            etag = snapshot.etag,
            bodySha256 = snapshot.bodySha256,
            keyId = snapshot.keyId,
            rawJson = snapshot.rawJson,
        )
        val encoded = ScreenJson.instance.encodeToString(persisted).toByteArray(Charsets.UTF_8)
        ScreenStorageNamespace.atomicWriteBytes(namespace.manifestFile, encoded)
    }

    /**
     * Loads persisted revoked revision IDs (lowercase-normalized) across verified manifests,
     * independent of whether the latest manifest's pack download has been promoted yet.
     */
    fun loadBlockedRevisionIds(): Set<String> = lock.withLock {
        loadBlockedRevisionIdsUnlocked()
    }

    /**
     * Immediately merges and atomically persists newly verified `blockedRevisionIds`
     * so revocation takes effect across Tier 0/1/2 even when pack promotion is staged/failed.
     */
    @Throws(IOException::class)
    fun mergeAndSaveBlockedRevisionIds(newIds: Collection<String>): Set<String> = lock.withLock {
        val existing = loadBlockedRevisionIdsUnlocked()
        val merged = LinkedHashSet<String>(existing.size + newIds.size)
        merged.addAll(existing)
        newIds.forEach { id -> merged.add(id.lowercase(Locale.ROOT)) }
        if (merged != existing || (merged.isNotEmpty() && !namespace.blockedRevisionsFile.isFile)) {
            val encoded = ScreenJson.instance.encodeToString(merged.sorted()).toByteArray(Charsets.UTF_8)
            ScreenStorageNamespace.atomicWriteBytes(namespace.blockedRevisionsFile, encoded)
        }
        merged
    }

    /** Loads the persisted manifest if integrity, key, and expiry checks pass. */
    fun loadValid(
        nowEpochSeconds: Double,
        allowedKeyIds: Set<String>? = null,
    ): VerifiedManifestSnapshot? = loadForRevalidation()?.takeIf {
        (allowedKeyIds == null || it.keyId == null || it.keyId in allowedKeyIds) && !it.isExpired(nowEpochSeconds)
    }

    /** Only expiry may be waived on a transient error. Require a known signing key. */
    fun loadStaleIfError(nowEpochSeconds: Double, allowedKeyIds: Set<String>): VerifiedManifestSnapshot? =
        loadForRevalidation()?.takeIf {
            nowEpochSeconds.isFinite() && nowEpochSeconds >= it.expiresAt && it.keyId in allowedKeyIds
        }

    /** Ignores expiry for conditional requests, revocations and offline recovery. */
    fun loadForRevalidation(): VerifiedManifestSnapshot? = lock.withLock {
        loadIntegrityVerifiedUnlocked()
    }

    fun clear(): Unit = lock.withLock {
        namespace.manifestFile.delete()
        namespace.blockedRevisionsFile.delete()
    }

    private fun loadBlockedRevisionIdsUnlocked(): Set<String> {
        val file = namespace.blockedRevisionsFile
        if (!file.isFile) return emptySet()
        val decoded = runCatching {
            ScreenJson.instance.decodeFromString<List<String>>(file.readText(Charsets.UTF_8))
        }.getOrNull() ?: run {
            file.delete()
            return emptySet()
        }
        return decoded.mapTo(LinkedHashSet(decoded.size)) { it.lowercase(Locale.ROOT) }
    }

    private fun loadIntegrityVerifiedUnlocked(): VerifiedManifestSnapshot? {
        val file = namespace.manifestFile
        if (!file.isFile) return null
        val persisted = runCatching {
            ScreenJson.instance.decodeFromString<PersistedManifest>(file.readText(Charsets.UTF_8))
        }.getOrNull() ?: run {
            file.delete()
            return null
        }

        if (!isValidMetadata(persisted)) {
            file.delete()
            return null
        }

        val actualHash = ScreenCrypto.sha256Hex(persisted.rawJson)
        val tag = persisted.etag.removePrefix("W/")
        if (actualHash != persisted.bodySha256 || tag != "\"${persisted.bodySha256}\"") {
            file.delete()
            return null
        }

        val envelope = runCatching {
            ScreenJson.instance.decodeFromString<PublicScreenManifestEnvelope>(persisted.rawJson)
        }.getOrNull() ?: run {
            file.delete()
            return null
        }

        val manifest = envelope.data
        if (manifest.schemaVersion != 1 || manifest.environment != expectedEnvironment.wireValue) {
            file.delete()
            return null
        }

        return VerifiedManifestSnapshot(
            manifest = manifest,
            rawJson = persisted.rawJson,
            etag = persisted.etag,
            bodySha256 = persisted.bodySha256,
            signedAt = persisted.signedAt,
            expiresAt = persisted.expiresAt,
            keyId = persisted.keyId,
            changed = false,
        )
    }

    private fun isValidMetadata(persisted: PersistedManifest): Boolean {
        if (!ScreenCrypto.sha256HexRegex.matches(persisted.bodySha256)) return false
        if (persisted.etag.isBlank()) return false
        if (persisted.signedAt < 0L || persisted.expiresAt <= persisted.signedAt) return false
        if (persisted.expiresAt - persisted.signedAt > 86_400L) return false
        if (persisted.keyId != null && !ScreenCrypto.ed25519KeyIdRegex.matches(persisted.keyId)) return false
        return true
    }
}
