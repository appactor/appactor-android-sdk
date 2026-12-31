package com.appactor.screens

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.IOException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal data class ScreenCasStats(
    internal val entryCount: Int,
    internal val totalBytes: Long,
)

/**
 * Bounded content-addressed disk LRU storing verified screen pack JSON under
 * `screens-cas/<jsonSha256>.json` with atomic metadata tracking in `index.json`.
 */
internal class ScreenCasStore(
    private val namespace: ScreenStorageNamespace,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clockEpochMs: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val DEFAULT_MAX_BYTES: Long = 16L * 1024L * 1024L
        const val DEFAULT_MAX_ENTRIES: Int = 64
    }

    @Serializable
    private data class CasIndex(
        val nextSeq: Long = 1L,
        val entries: List<CasIndexEntry> = emptyList(),
    )

    @Serializable
    private data class CasIndexEntry(
        val sha256: String,
        val sizeBytes: Int,
        val lastAccessSeq: Long,
        val lastAccessEpochMs: Long,
    )

    private val lock = ReentrantLock()

    fun get(jsonSha256: String): ByteArray? = lock.withLock {
        if (!ScreenCrypto.sha256HexRegex.matches(jsonSha256)) return null
        val file = namespace.packFile(jsonSha256)
        var index = readIndexUnlocked()
        if (!file.isFile) {
            val pruned = index.entries.filterNot { it.sha256 == jsonSha256 }
            if (pruned.size != index.entries.size) {
                writeIndexUnlocked(index.copy(entries = pruned))
            }
            return null
        }

        val bytes = readFileBounded(file, ScreenPackValidator.MAX_JSON_BYTES)
        if (bytes == null || ScreenCrypto.sha256Hex(bytes) != jsonSha256) {
            // Corrupt or oversized file on disk: evict file and index entry cleanly.
            file.delete()
            val pruned = index.entries.filterNot { it.sha256 == jsonSha256 }
            writeIndexUnlocked(index.copy(entries = pruned))
            return null
        }

        val seq = index.nextSeq
        val nowMs = clockEpochMs()
        val updatedEntries = index.entries
            .filterNot { it.sha256 == jsonSha256 }
            .plus(
                CasIndexEntry(
                    sha256 = jsonSha256,
                    sizeBytes = bytes.size,
                    lastAccessSeq = seq,
                    lastAccessEpochMs = nowMs,
                ),
            )
        index = evictUnlocked(CasIndex(nextSeq = seq + 1L, entries = updatedEntries), protectHashes = setOf(jsonSha256))
        writeIndexUnlocked(index)
        return bytes
    }

    /** Returns whether the pack was persisted. Protected entries are never evicted to make room. */
    fun put(
        jsonSha256: String,
        jsonBytes: ByteArray,
        protectedHashes: Set<String> = emptySet(),
        canCommit: () -> Boolean = { true },
    ): Boolean = lock.withLock {
        if (!canCommit()) return false
        if (!ScreenCrypto.sha256HexRegex.matches(jsonSha256)) return false
        if (jsonBytes.size > ScreenPackValidator.MAX_JSON_BYTES || jsonBytes.size > maxBytes) return false
        if (ScreenCrypto.sha256Hex(jsonBytes) != jsonSha256) return false

        val index = readIndexUnlocked()
        val seq = index.nextSeq
        val nowMs = clockEpochMs()
        val updatedEntries = index.entries
            .filterNot { it.sha256 == jsonSha256 }
            .plus(
                CasIndexEntry(
                    sha256 = jsonSha256,
                    sizeBytes = jsonBytes.size,
                    lastAccessSeq = seq,
                    lastAccessEpochMs = nowMs,
                ),
            )
        val protectSet = if (protectedHashes.isEmpty()) setOf(jsonSha256) else protectedHashes + jsonSha256
        val protectedEntries = updatedEntries.filter { entry ->
            entry.sha256 in protectSet &&
                (entry.sha256 == jsonSha256 || namespace.packFile(entry.sha256).isFile)
        }
        if (protectedEntries.size > maxEntries || protectedEntries.sumOf { it.sizeBytes.toLong() } > maxBytes) {
            return false
        }

        val target = namespace.packFile(jsonSha256)
        try {
            ScreenStorageNamespace.atomicWriteBytes(target, jsonBytes)
        } catch (_: IOException) {
            return false
        }

        val evicted = evictUnlocked(
            index = CasIndex(nextSeq = seq + 1L, entries = updatedEntries),
            protectHashes = protectSet,
        )
        return writeIndexUnlocked(evicted)
    }

    fun remove(jsonSha256: String): Unit = lock.withLock {
        if (!ScreenCrypto.sha256HexRegex.matches(jsonSha256)) return
        namespace.packFile(jsonSha256).delete()
        val index = readIndexUnlocked()
        val pruned = index.entries.filterNot { it.sha256 == jsonSha256 }
        if (pruned.size != index.entries.size) {
            writeIndexUnlocked(index.copy(entries = pruned))
        }
    }

    fun stats(): ScreenCasStats = lock.withLock {
        val index = readIndexUnlocked()
        val existing = index.entries.filter { namespace.packFile(it.sha256).isFile }
        ScreenCasStats(
            entryCount = existing.size,
            totalBytes = existing.sumOf { it.sizeBytes.toLong() },
        )
    }

    fun clear(): Unit = lock.withLock {
        namespace.casDir.deleteRecursively()
    }

    private fun evictUnlocked(index: CasIndex, protectHashes: Set<String>): CasIndex {
        // Drop index entries whose backing files disappeared before calculating budget.
        val live = index.entries.filter { entry ->
            namespace.packFile(entry.sha256).isFile
        }.toMutableList()

        live.sortWith(compareBy<CasIndexEntry> { it.lastAccessSeq }.thenBy { it.lastAccessEpochMs })

        var totalBytes = live.sumOf { it.sizeBytes.toLong() }
        val iterator = live.iterator()
        while (iterator.hasNext() && (live.size > maxEntries || totalBytes > maxBytes)) {
            val candidate = iterator.next()
            if (candidate.sha256 in protectHashes) continue
            namespace.packFile(candidate.sha256).delete()
            totalBytes -= candidate.sizeBytes.toLong()
            iterator.remove()
        }
        return index.copy(entries = live)
    }

    private fun readIndexUnlocked(): CasIndex {
        val file = namespace.casIndexFile
        if (!file.isFile) return CasIndex()
        val decoded = runCatching {
            ScreenJson.instance.decodeFromString<CasIndex>(file.readText(Charsets.UTF_8))
        }.getOrNull() ?: return CasIndex()
        val validEntries = decoded.entries.filter {
            ScreenCrypto.sha256HexRegex.matches(it.sha256) && it.sizeBytes >= 0
        }
        val maxSeenSeq = validEntries.maxOfOrNull { it.lastAccessSeq } ?: 0L
        return CasIndex(
            nextSeq = maxOf(decoded.nextSeq, maxSeenSeq + 1L),
            entries = validEntries,
        )
    }

    private fun writeIndexUnlocked(index: CasIndex): Boolean {
        val encoded = ScreenJson.instance.encodeToString(index).toByteArray(Charsets.UTF_8)
        return try {
            ScreenStorageNamespace.atomicWriteBytes(namespace.casIndexFile, encoded)
            true
        } catch (_: IOException) {
            false
        }
    }

    private fun readFileBounded(file: File, maxBytes: Int): ByteArray? =
        runCatching {
            if (file.length() > maxBytes.toLong()) return null
            file.inputStream().use { ScreenCrypto.readBounded(it, maxBytes) }
        }.getOrNull()
}
