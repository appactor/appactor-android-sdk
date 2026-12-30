package com.appactor.screens

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

/**
 * Isolated per-project (`sha256(apiKey)`) and per-environment storage layout under `noBackupFilesDir`.
 */
internal class ScreenStorageNamespace(
    noBackupFilesDir: File,
    internal val apiKey: String,
    environment: ScreenEnvironment,
) {
    val rootDir: File = File(
        noBackupFilesDir,
        "appactor/screens/${ScreenCrypto.sha256Hex(apiKey)}/${environment.wireValue}",
    )

    internal fun canonicalRootPath(): String =
        runCatching { rootDir.canonicalPath }.getOrElse { rootDir.absolutePath }

    val manifestFile: File = File(rootDir, "manifest.json")
    val blockedRevisionsFile: File = File(rootDir, "blocked-revisions.json")
    val assignmentsFile: File = File(rootDir, "assignments.json")
    val frequencyFile: File = File(rootDir, "frequency.json")
    val telemetryQueueFile: File = File(rootDir, "telemetry-queue.json")
    val casDir: File = File(rootDir, "screens-cas")
    val casIndexFile: File = File(casDir, "index.json")

    fun packFile(jsonSha256: String): File {
        require(ScreenCrypto.sha256HexRegex.matches(jsonSha256)) { "Invalid pack SHA-256 key" }
        return File(casDir, "$jsonSha256.json")
    }

    companion object {
        @Throws(IOException::class)
        fun atomicWriteBytes(target: File, bytes: ByteArray) {
            val parent = target.parentFile
                ?: throw IOException("Target file has no parent directory: ${target.path}")
            if (!parent.exists() && !parent.mkdirs()) {
                throw IOException("Failed to create parent directory: ${parent.path}")
            }
            val tempFile = File(parent, "${target.name}.${UUID.randomUUID()}.tmp")
            try {
                FileOutputStream(tempFile).use { stream ->
                    stream.write(bytes)
                    runCatching { stream.fd.sync() }
                }
                if (!tempFile.renameTo(target)) {
                    throw IOException("Atomic rename failed for ${target.name}")
                }
            } catch (io: IOException) {
                throw io
            } catch (t: Throwable) {
                throw IOException("Atomic write failed for ${target.name}: ${t.message}", t)
            } finally {
                if (tempFile.exists()) {
                    tempFile.delete()
                }
            }
        }
    }
}
