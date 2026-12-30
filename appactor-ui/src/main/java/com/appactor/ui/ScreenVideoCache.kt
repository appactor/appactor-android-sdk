package com.appactor.ui

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.resume

/** Bounded on-disk LRU cache for remote MP4 videos. */
internal class ScreenVideoCache(
    private val cacheDir: File,
    private val httpClient: OkHttpClient,
    private val allowInsecureLocalhost: Boolean = false,
    private val maxCacheBytes: Long = MAX_CACHE_BYTES,
    private val maxSingleFileBytes: Long = MAX_SINGLE_FILE_BYTES,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxConcurrentDownloads: Int = MAX_CONCURRENT_DOWNLOADS,
) {
    internal enum class Priority {
        HIGH,
        BACKGROUND,
    }

    private class InFlightEntry(
        val deferred: Deferred<File?>,
        val id: String = UUID.randomUUID().toString(),
        val isHighPriority: AtomicBoolean,
        val waiters: AtomicInteger = AtomicInteger(0),
        val hasBackgroundDemand: AtomicBoolean = AtomicBoolean(false),
    )

    private class SlotWaiter(
        val entryId: String,
        val signal: CompletableDeferred<Unit> = CompletableDeferred(),
        var granted: Boolean = false,
    )

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val maxSlots = maxConcurrentDownloads.coerceAtLeast(1)
    private val backgroundHeadroomBytes = (maxCacheBytes * 3L) / 4L
    private val slotLock = ReentrantLock()
    private var activeDownloads = 0
    private val highWaitQueue = ArrayDeque<SlotWaiter>()
    private val backgroundWaitQueue = ArrayDeque<SlotWaiter>()
    private val inFlight = ConcurrentHashMap<String, InFlightEntry>()
    private val fileLock = Any()
    private val pinLock = Any()
    private val pinnedCounts = HashMap<String, Int>()
    private val activeTempFiles = HashSet<String>()

    fun cachedFile(remoteUrl: String): File? {
        val trimmed = remoteUrl.trim()
        if (!isAllowedVideoUrl(trimmed)) return null
        val fileName = fileNameFor(trimmed)
        return synchronized(fileLock) {
            val file = File(cacheDir, fileName)
            if (file.isFile && file.length() > 0L) {
                file.setLastModified(System.currentTimeMillis())
                file
            } else {
                null
            }
        }
    }

    fun pin(remoteUrl: String) {
        val trimmed = remoteUrl.trim()
        if (trimmed.isEmpty()) return
        val fileName = fileNameFor(trimmed)
        synchronized(pinLock) {
            pinnedCounts[fileName] = (pinnedCounts[fileName] ?: 0) + 1
        }
    }

    fun unpin(remoteUrl: String) {
        val trimmed = remoteUrl.trim()
        if (trimmed.isEmpty()) return
        val fileName = fileNameFor(trimmed)
        synchronized(pinLock) {
            val next = (pinnedCounts[fileName] ?: 0) - 1
            if (next <= 0) {
                pinnedCounts.remove(fileName)
            } else {
                pinnedCounts[fileName] = next
            }
        }
    }

    suspend fun prefetch(
        remoteUrl: String,
        priority: Priority = Priority.HIGH,
    ): File? {
        val trimmed = remoteUrl.trim()
        if (!isAllowedVideoUrl(trimmed)) return null
        cachedFile(trimmed)?.let { return it }
        val entry = getOrStartEntry(trimmed, priority = priority, isFireAndForget = false)
        return try {
            entry.deferred.await()
        } finally {
            releaseWaiter(trimmed, entry)
        }
    }

    fun prefetchInBackground(remoteUrl: String) {
        val trimmed = remoteUrl.trim()
        if (!isAllowedVideoUrl(trimmed)) return
        if (cachedFile(trimmed) != null) return
        getOrStartEntry(trimmed, priority = Priority.HIGH, isFireAndForget = true)
    }

    fun remove(remoteUrl: String) {
        val trimmed = remoteUrl.trim()
        if (trimmed.isEmpty()) return
        val fileName = fileNameFor(trimmed)
        synchronized(fileLock) {
            val target = File(cacheDir, fileName)
            if (target.exists()) {
                target.delete()
            }
        }
    }

    fun clear() {
        val pending = inFlight.values.toList()
        inFlight.clear()
        pending.forEach { it.deferred.cancel() }
        synchronized(pinLock) {
            pinnedCounts.clear()
        }
        synchronized(fileLock) {
            activeTempFiles.clear()
            cacheDir.listFiles()?.forEach { it.delete() }
        }
    }

    private fun getOrStartEntry(
        url: String,
        priority: Priority,
        isFireAndForget: Boolean,
    ): InFlightEntry {
        var created: InFlightEntry? = null
        var shouldPromoteId: String? = null
        val entry = inFlight.compute(url) { _, existing ->
            if (existing != null && !existing.deferred.isCompleted && !existing.deferred.isCancelled) {
                if (isFireAndForget) {
                    existing.hasBackgroundDemand.set(true)
                } else {
                    existing.waiters.incrementAndGet()
                }
                if (priority == Priority.HIGH && existing.isHighPriority.compareAndSet(false, true)) {
                    shouldPromoteId = existing.id
                }
                existing
            } else {
                lateinit var newEntry: InFlightEntry
                newEntry = InFlightEntry(
                    deferred = scope.async(ioDispatcher, start = CoroutineStart.LAZY) {
                        if (!newEntry.isHighPriority.get() && currentCachedVideoBytes() >= backgroundHeadroomBytes) {
                            return@async null
                        }
                        if (!acquireDownloadSlot(newEntry)) return@async null
                        try {
                            currentCoroutineContext().ensureActive()
                            if (!newEntry.isHighPriority.get() && currentCachedVideoBytes() >= backgroundHeadroomBytes) {
                                return@async null
                            }
                            cachedFile(url) ?: downloadAndStore(url, newEntry)
                        } finally {
                            releaseDownloadSlot()
                        }
                    },
                    isHighPriority = AtomicBoolean(priority == Priority.HIGH),
                    waiters = AtomicInteger(if (isFireAndForget) 0 else 1),
                    hasBackgroundDemand = AtomicBoolean(isFireAndForget),
                )
                created = newEntry
                newEntry
            }
        }!!
        shouldPromoteId?.let(::promoteWaiter)
        if (created === entry) {
            entry.deferred.invokeOnCompletion {
                inFlight.remove(url, entry)
            }
            entry.deferred.start()
        }
        return entry
    }

    private fun releaseWaiter(url: String, entry: InFlightEntry) {
        if (entry.waiters.decrementAndGet() <= 0) {
            var shouldCancel = false
            inFlight.computeIfPresent(url) { _, current ->
                if (current === entry && entry.waiters.get() <= 0 && !entry.hasBackgroundDemand.get()) {
                    shouldCancel = true
                    null
                } else {
                    current
                }
            }
            if (shouldCancel && !entry.deferred.isCompleted) {
                entry.deferred.cancel()
            }
        }
    }

    private suspend fun acquireDownloadSlot(entry: InFlightEntry): Boolean {
        val immediate = slotLock.withLock {
            if (activeDownloads < maxSlots) {
                activeDownloads += 1
                true
            } else {
                false
            }
        }
        if (immediate) return true

        val waiter = SlotWaiter(entryId = entry.id)
        val acquired = slotLock.withLock {
            if (activeDownloads < maxSlots) {
                activeDownloads += 1
                true
            } else {
                if (entry.isHighPriority.get()) {
                    highWaitQueue.addLast(waiter)
                } else {
                    backgroundWaitQueue.addLast(waiter)
                }
                false
            }
        }
        if (acquired) return true

        return try {
            waiter.signal.await()
            true
        } catch (e: CancellationException) {
            val mustRelease = slotLock.withLock {
                val removed = highWaitQueue.remove(waiter) || backgroundWaitQueue.remove(waiter)
                !removed && waiter.granted
            }
            if (mustRelease) {
                releaseDownloadSlot()
            }
            throw e
        }
    }

    private fun releaseDownloadSlot() {
        val nextWaiter = slotLock.withLock {
            var picked: SlotWaiter? = null
            while (picked == null) {
                val candidate = highWaitQueue.pollFirst() ?: backgroundWaitQueue.pollFirst() ?: break
                if (!candidate.signal.isCompleted) {
                    candidate.granted = true
                    picked = candidate
                }
            }
            if (picked == null) {
                activeDownloads = (activeDownloads - 1).coerceAtLeast(0)
            }
            picked
        }
        nextWaiter?.signal?.complete(Unit)
    }

    private fun promoteWaiter(entryId: String) {
        slotLock.withLock {
            val iterator = backgroundWaitQueue.iterator()
            while (iterator.hasNext()) {
                val waiter = iterator.next()
                if (waiter.entryId == entryId) {
                    iterator.remove()
                    highWaitQueue.addLast(waiter)
                }
            }
        }
    }

    private fun currentCachedVideoBytes(): Long = synchronized(fileLock) {
        currentCachedVideoBytesLocked()
    }

    private fun currentCachedVideoBytesLocked(): Long {
        val entries = cacheDir.listFiles() ?: return 0L
        var total = 0L
        for (entry in entries) {
            if (entry.isFile && entry.name.endsWith(".mp4")) {
                total += entry.length()
            }
        }
        return total
    }

    private suspend fun downloadAndStore(url: String, entry: InFlightEntry): File? = withContext(ioDispatcher) {
        val fileName = fileNameFor(url)
        val tempName = "${fileName.removeSuffix(".mp4")}.${UUID.randomUUID()}.tmp"
        val tempFile = synchronized(fileLock) {
            if (!cacheDir.exists() && !cacheDir.mkdirs()) return@withContext null
            activeTempFiles.add(tempName)
            File(cacheDir, tempName)
        }

        val request = Request.Builder().url(url).get().build()
        val call = httpClient.newCall(request)
        try {
            val validDownload = coroutineScope {
                val completedNormally = AtomicBoolean(false)
                val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (!completedNormally.get()) {
                            call.cancel()
                        }
                    }
                }
                try {
                    val response = awaitResponse(call) ?: return@coroutineScope false
                    response.use { resp ->
                        if (resp.code != HTTP_OK) return@use false
                        if (!isSupportedVideoMimeType(resp.header("Content-Type"))) return@use false

                        val body = resp.body ?: return@use false
                        val declaredLength = body.contentLength()
                        if (declaredLength > maxSingleFileBytes) return@use false

                        streamToTempFile(body.byteStream(), tempFile)
                    }
                } finally {
                    completedNormally.set(true)
                    cancelWatcher.cancel()
                }
            }
            if (!validDownload) return@withContext null
            currentCoroutineContext().ensureActive()

            synchronized(fileLock) {
                if (!cacheDir.exists() && !cacheDir.mkdirs()) return@synchronized null
                val targetFile = File(cacheDir, fileName)
                if (!entry.isHighPriority.get()) {
                    val existingBytes = if (targetFile.isFile) targetFile.length() else 0L
                    val projected = currentCachedVideoBytesLocked() - existingBytes + tempFile.length()
                    if (projected > maxCacheBytes) {
                        return@synchronized null
                    }
                }
                if (!commitTempFile(tempFile, targetFile)) return@synchronized null
                targetFile.setLastModified(System.currentTimeMillis())
                if (entry.isHighPriority.get()) {
                    evictIfNeededLocked(protectedFileName = fileName)
                }
                targetFile
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            null
        } finally {
            synchronized(fileLock) {
                activeTempFiles.remove(tempName)
                if (tempFile.exists()) {
                    tempFile.delete()
                }
            }
        }
    }

    private suspend fun streamToTempFile(
        input: java.io.InputStream,
        tempFile: File,
    ): Boolean {
        val buffer = ByteArray(8 * 1024)
        val header = ByteArray(MP4_HEADER_CHECK_BYTES)
        var headerFilled = 0
        var totalBytes = 0L

        FileOutputStream(tempFile).use { output ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read == -1) break
                totalBytes += read
                if (totalBytes > maxSingleFileBytes) return false

                if (headerFilled < MP4_HEADER_CHECK_BYTES) {
                    val copyLen = minOf(read, MP4_HEADER_CHECK_BYTES - headerFilled)
                    System.arraycopy(buffer, 0, header, headerFilled, copyLen)
                    headerFilled += copyLen
                    if (headerFilled == MP4_HEADER_CHECK_BYTES && !hasMp4FtypMagic(header)) {
                        return false
                    }
                }
                output.write(buffer, 0, read)
            }
            output.flush()
        }
        return headerFilled == MP4_HEADER_CHECK_BYTES && hasMp4FtypMagic(header) && totalBytes > 0L
    }

    private fun evictIfNeededLocked(protectedFileName: String?) {
        val entries = cacheDir.listFiles() ?: return
        var totalBytes = 0L
        val videoFiles = ArrayList<File>(entries.size)

        for (entry in entries) {
            if (!entry.isFile) continue
            when {
                entry.name.endsWith(".tmp") -> {
                    if (entry.name !in activeTempFiles) {
                        entry.delete()
                    }
                }
                entry.name.endsWith(".mp4") -> {
                    totalBytes += entry.length()
                    videoFiles.add(entry)
                }
            }
        }

        if (totalBytes <= maxCacheBytes) return
        val pinnedKeys = synchronized(pinLock) { pinnedCounts.keys.toSet() }
        videoFiles.sortWith(compareBy<File>({ it.lastModified() }, { it.name }))

        for (file in videoFiles) {
            if (totalBytes <= maxCacheBytes) break
            if (file.name == protectedFileName) continue
            if (file.name in pinnedKeys) continue
            val size = file.length()
            if (file.delete()) {
                totalBytes -= size
            }
        }
    }

    private fun commitTempFile(tmp: File, target: File): Boolean =
        try {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
            true
        } catch (_: AtomicMoveNotSupportedException) {
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                true
            } catch (_: IOException) {
                fallbackRename(tmp, target)
            }
        } catch (_: IOException) {
            fallbackRename(tmp, target)
        }

    private fun fallbackRename(tmp: File, target: File): Boolean {
        if (target.exists() && !target.delete()) return false
        return tmp.renameTo(target)
    }

    private suspend fun awaitResponse(call: Call): Response? =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (cont.isActive) {
                            cont.resume(response)
                        } else {
                            response.close()
                        }
                    }
                },
            )
        }

    private fun isAllowedVideoUrl(url: String): Boolean =
        url.isNotEmpty() &&
            ScreenImageLoader.isAllowedImageUrl(url, allowInsecureLocalhost) &&
            !ScreenImageLoader.hasGifExtension(url)

    internal companion object {
        internal const val MAX_CACHE_BYTES: Long = 75L * 1024L * 1024L
        internal const val MAX_CONCURRENT_DOWNLOADS: Int = 2
        internal const val MAX_SINGLE_FILE_BYTES: Long = 15L * 1024L * 1024L
        internal const val CACHE_DIR_NAME: String = "appactor_ui_video_cache"
        private const val HTTP_OK = 200
        private const val MP4_HEADER_CHECK_BYTES = 8

        private val ALLOWED_VIDEO_MIME_TYPES = setOf(
            "video/mp4",
            "application/octet-stream",
        )

        @Volatile
        private var sharedInstance: ScreenVideoCache? = null

        @Volatile
        private var sharedAllowInsecure: Boolean = false

        internal fun shared(
            context: Context,
            allowInsecureLocalhost: Boolean = sharedAllowInsecure,
        ): ScreenVideoCache {
            val existing = sharedInstance
            if (existing != null && sharedAllowInsecure == allowInsecureLocalhost) {
                return existing
            }
            synchronized(this) {
                val doubleCheck = sharedInstance
                if (doubleCheck != null && sharedAllowInsecure == allowInsecureLocalhost) {
                    return doubleCheck
                }
                val dir = File(context.applicationContext.cacheDir, CACHE_DIR_NAME)
                return ScreenVideoCache(
                    cacheDir = dir,
                    httpClient = createVideoOkHttpClient(allowInsecureLocalhost),
                    allowInsecureLocalhost = allowInsecureLocalhost,
                ).also {
                    sharedAllowInsecure = allowInsecureLocalhost
                    sharedInstance = it
                }
            }
        }

        internal fun configure(allowInsecureLocalhost: Boolean) {
            if (sharedAllowInsecure != allowInsecureLocalhost) {
                synchronized(this) {
                    sharedAllowInsecure = allowInsecureLocalhost
                    sharedInstance = null
                }
            }
        }

        internal fun createVideoOkHttpClient(allowInsecureLocalhost: Boolean): OkHttpClient =
            OkHttpClient.Builder()
                .followRedirects(true)
                .followSslRedirects(false)
                .addNetworkInterceptor(ScreenImageLoader.createImageRedirectInterceptor(allowInsecureLocalhost))
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build()

        internal fun fileNameFor(url: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
            val hex = StringBuilder(digest.size * 2)
            for (byte in digest) {
                val value = byte.toInt() and 0xFF
                hex.append(HEX_CHARS[value ushr 4])
                hex.append(HEX_CHARS[value and 0x0F])
            }
            return "$hex.mp4"
        }

        internal fun hasMp4FtypMagic(bytes: ByteArray): Boolean {
            if (bytes.size < MP4_HEADER_CHECK_BYTES) return false
            return bytes[4] == 'f'.code.toByte() &&
                bytes[5] == 't'.code.toByte() &&
                bytes[6] == 'y'.code.toByte() &&
                bytes[7] == 'p'.code.toByte()
        }

        internal fun isSupportedVideoMimeType(contentType: String?): Boolean {
            val normalized = contentType
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase(Locale.ROOT)
                ?.takeIf { it.isNotEmpty() }
                ?: return true
            return normalized in ALLOWED_VIDEO_MIME_TYPES
        }

        private const val HEX_CHARS = "0123456789abcdef"
    }
}
