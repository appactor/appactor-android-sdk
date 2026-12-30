package com.appactor.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.util.LruCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.min

/** Static-image loader (PNG/JPEG/WebP only) with bounded disk and memory caches. */
internal class ScreenImageLoader(
    private val httpClient: OkHttpClient,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val allowInsecureLocalhost: Boolean = false,
    maxMemoryCacheBytes: Int = defaultMemoryCacheBytes(),
    private val bitmapDecoder: (ByteArray, Int, Int) -> Bitmap? = ::decodeSampledBitmap,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val latestKeyByUrl = ConcurrentHashMap<String, String>()

    private val memoryCache = object : LruCache<String, Bitmap>(maxMemoryCacheBytes.coerceAtLeast(1024)) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            value.byteCount.coerceAtLeast(1)

        override fun entryRemoved(evicted: Boolean, key: String, oldValue: Bitmap, newValue: Bitmap?) {
            if (newValue == null) {
                val url = key.substringBeforeLast('|').substringBeforeLast('|')
                latestKeyByUrl.remove(url, key)
            }
        }
    }

    private class InFlightEntry(
        val key: String,
        val url: String,
        val bucketW: Int,
        val bucketH: Int,
        val deferred: Deferred<Bitmap?>,
        var waiters: Int = 0,
    ) {
        val effectiveW: Int get() = if (bucketW > 0) bucketW else DEFAULT_MAX_DIMENSION_PX
        val effectiveH: Int get() = if (bucketH > 0) bucketH else DEFAULT_MAX_DIMENSION_PX

        fun covers(reqBucketW: Int, reqBucketH: Int): Boolean {
            val reqEffW = if (reqBucketW > 0) reqBucketW else DEFAULT_MAX_DIMENSION_PX
            val reqEffH = if (reqBucketH > 0) reqBucketH else DEFAULT_MAX_DIMENSION_PX
            return effectiveW >= reqEffW && effectiveH >= reqEffH
        }
    }

    private val inFlightLock = Any()
    private val inFlight = HashMap<String, InFlightEntry>()

    internal fun cachedSync(
        url: String,
        targetWidthPx: Int = 0,
        targetHeightPx: Int = 0,
    ): Pair<Bitmap, Boolean>? {
        val trimmed = url.trim()
        if (!isAllowedImageUrl(trimmed, allowInsecureLocalhost) || hasGifExtension(trimmed)) return null
        val bucketW = bucketDimension(targetWidthPx)
        val bucketH = bucketDimension(targetHeightPx)
        val cacheKey = "$trimmed|$bucketW|$bucketH"
        memoryCache.get(cacheKey)?.let { cached ->
            if (!cached.isRecycled) return cached to true
            memoryCache.remove(cacheKey)
        }
        val preloadKey = "$trimmed|0|0"
        if (preloadKey != cacheKey) {
            memoryCache.get(preloadKey)?.let { preloaded ->
                if (!preloaded.isRecycled) {
                    val maxReq = maxOf(bucketW, bucketH)
                    val isSufficient = maxReq <= DEFAULT_MAX_DIMENSION_PX ||
                        (preloaded.width < DEFAULT_MAX_DIMENSION_PX && preloaded.height < DEFAULT_MAX_DIMENSION_PX)
                    return preloaded to isSufficient
                }
                memoryCache.remove(preloadKey)
            }
        }
        latestKeyByUrl[trimmed]?.let { latestKey ->
            if (latestKey != cacheKey && latestKey != preloadKey) {
                memoryCache.get(latestKey)?.let { latest ->
                    if (!latest.isRecycled) {
                        val isSufficient = (bucketW > 0 || bucketH > 0) &&
                            (bucketW <= 0 || latest.width >= bucketW) &&
                            (bucketH <= 0 || latest.height >= bucketH)
                        return latest to isSufficient
                    }
                    memoryCache.remove(latestKey)
                }
                latestKeyByUrl.remove(trimmed, latestKey)
            }
        }
        return null
    }

    suspend fun load(
        url: String,
        targetWidthPx: Int = 0,
        targetHeightPx: Int = 0,
    ): Bitmap? {
        val trimmed = url.trim()
        if (!isAllowedImageUrl(trimmed, allowInsecureLocalhost)) return null
        if (hasGifExtension(trimmed)) return null

        cachedSync(trimmed, targetWidthPx, targetHeightPx)?.let { (cached, exactOrLarger) ->
            if (exactOrLarger) return cached
        }

        val bucketW = bucketDimension(targetWidthPx)
        val bucketH = bucketDimension(targetHeightPx)
        val cacheKey = "$trimmed|$bucketW|$bucketH"

        val entry: InFlightEntry = synchronized(inFlightLock) {
            val exact = inFlight[cacheKey]?.takeIf { it.deferred.isActive }
            val reusable = exact ?: inFlight.values.firstOrNull {
                it.url == trimmed && it.deferred.isActive && it.covers(bucketW, bucketH)
            }
            if (reusable != null) {
                reusable.waiters += 1
                reusable
            } else {
                InFlightEntry(
                    key = cacheKey,
                    url = trimmed,
                    bucketW = bucketW,
                    bucketH = bucketH,
                    deferred = scope.async(ioDispatcher) {
                        fetchAndDecode(trimmed, bucketW, bucketH)?.also { bmp ->
                            memoryCache.put(cacheKey, bmp)
                            latestKeyByUrl[trimmed] = cacheKey
                        }
                    },
                    waiters = 1,
                ).also { created ->
                    inFlight[cacheKey] = created
                }
            }
        }

        return try {
            entry.deferred.await()
        } finally {
            var toCancel: Deferred<Bitmap?>? = null
            synchronized(inFlightLock) {
                entry.waiters -= 1
                if (entry.waiters <= 0) {
                    if (inFlight[entry.key] === entry) {
                        inFlight.remove(entry.key)
                        if (!entry.deferred.isCompleted) {
                            toCancel = entry.deferred
                        }
                    }
                } else if (entry.deferred.isCompleted && inFlight[entry.key] === entry) {
                    inFlight.remove(entry.key)
                }
            }
            toCancel?.cancel()
        }
    }

    private suspend fun fetchAndDecode(
        url: String,
        reqWidth: Int,
        reqHeight: Int,
    ): Bitmap? = withContext(ioDispatcher) {
        try {
            val request = Request.Builder().url(url).get().build()
            val response = awaitResponse(httpClient.newCall(request)) ?: return@withContext null
            response.use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val contentType = resp.header("Content-Type")
                if (isGifMimeType(contentType)) return@withContext null
                if (!isSupportedImageMimeType(contentType)) return@withContext null

                val body = resp.body ?: return@withContext null
                val contentLength = body.contentLength()
                if (contentLength > MAX_IMAGE_BYTES) return@withContext null

                val bytes = readBoundedBytes(body.byteStream(), MAX_IMAGE_BYTES) ?: return@withContext null
                if (isGifMagicBytes(bytes)) return@withContext null
                if (!isSupportedStaticImageMagicBytes(bytes)) return@withContext null

                runCatching { bitmapDecoder(bytes, reqWidth, reqHeight) }.getOrNull()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            null
        }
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

    suspend fun prefetch(
        urls: List<String>,
        maxConcurrency: Int = 4,
    ) {
        val deduped = LinkedHashSet<String>(urls.size)
        for (raw in urls) {
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty()) deduped.add(trimmed)
        }
        if (deduped.isEmpty()) return
        val semaphore = Semaphore(maxConcurrency.coerceAtLeast(1))
        coroutineScope {
            for (url in deduped) {
                launch {
                    semaphore.withPermit {
                        try {
                            load(url, 0, 0)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: IOException) {
                        }
                    }
                }
            }
        }
    }

    internal fun clearMemoryCache() {
        memoryCache.evictAll()
        latestKeyByUrl.clear()
    }

    companion object {
        internal const val MAX_IMAGE_BYTES: Int = 12 * 1024 * 1024
        internal const val DISK_CACHE_BYTES: Long = 32L * 1024L * 1024L
        internal const val DEFAULT_MAX_DIMENSION_PX: Int = 2048
        internal const val MAX_DECODED_PIXELS: Long = 4_000_000L
        private const val CACHE_DIR_NAME = "appactor_ui_image_cache"
        private const val DIMENSION_BUCKET_PX = 64

        private val ALLOWED_MIME_TYPES = setOf(
            "image/png",
            "image/jpeg",
            "image/jpg",
            "image/webp",
            "application/octet-stream",
        )

        @Volatile
        private var sharedInstance: ScreenImageLoader? = null

        @Volatile
        private var sharedAllowInsecure: Boolean = false

        fun shared(
            context: Context,
            allowInsecureLocalhost: Boolean = sharedAllowInsecure,
        ): ScreenImageLoader {
            val existing = sharedInstance
            if (existing != null && sharedAllowInsecure == allowInsecureLocalhost) {
                return existing
            }
            synchronized(this) {
                val doubleCheck = sharedInstance
                if (doubleCheck != null && sharedAllowInsecure == allowInsecureLocalhost) {
                    return doubleCheck
                }
                val cacheDir = File(context.applicationContext.cacheDir, CACHE_DIR_NAME)
                val client = createImageOkHttpClient(
                    cache = Cache(cacheDir, DISK_CACHE_BYTES),
                    allowInsecureLocalhost = allowInsecureLocalhost,
                )
                return ScreenImageLoader(
                    httpClient = client,
                    allowInsecureLocalhost = allowInsecureLocalhost,
                ).also {
                    sharedAllowInsecure = allowInsecureLocalhost
                    sharedInstance = it
                }
            }
        }

        fun configure(allowInsecureLocalhost: Boolean) {
            if (sharedAllowInsecure != allowInsecureLocalhost) {
                synchronized(this) {
                    sharedAllowInsecure = allowInsecureLocalhost
                    sharedInstance = null
                }
            }
        }

        internal fun createImageOkHttpClient(
            cache: Cache?,
            allowInsecureLocalhost: Boolean,
        ): OkHttpClient = OkHttpClient.Builder()
            .apply { if (cache != null) cache(cache) }
            .followRedirects(true)
            .followSslRedirects(false)
            .addNetworkInterceptor(createImageRedirectInterceptor(allowInsecureLocalhost))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()

        internal fun createImageRedirectInterceptor(allowInsecureLocalhost: Boolean): Interceptor =
            Interceptor { chain ->
                val request = chain.request()
                val reqUrl = request.url.toString()
                if (!isAllowedImageUrl(reqUrl, allowInsecureLocalhost) || isRejectedGifUrl(reqUrl)) {
                    throw IOException("Blocked image URL")
                }
                val response = chain.proceed(request)
                if (response.isRedirect) {
                    val location = response.header("Location")
                    if (location != null) {
                        val resolved = request.url.resolve(location)?.toString()
                        if (resolved == null ||
                            !isAllowedImageUrl(resolved, allowInsecureLocalhost) ||
                            isRejectedGifUrl(resolved)
                        ) {
                            response.close()
                            throw IOException("Blocked image redirect")
                        }
                    }
                }
                response
            }

        internal fun isRejectedGifUrl(url: String): Boolean = hasGifExtension(url)

        internal fun hasGifExtension(url: String): Boolean {
            val path = runCatching { URI(url).path }.getOrNull() ?: url.substringBefore('?').substringBefore('#')
            return path.lowercase(Locale.ROOT).endsWith(".gif")
        }

        internal fun isGifMimeType(contentType: String?): Boolean {
            val normalized = normalizeMimeType(contentType) ?: return false
            return normalized == "image/gif"
        }

        internal fun isSupportedImageMimeType(contentType: String?): Boolean {
            val normalized = normalizeMimeType(contentType) ?: return true
            return normalized in ALLOWED_MIME_TYPES
        }

        internal fun isGifMagicBytes(bytes: ByteArray): Boolean {
            if (bytes.size < 6) return false
            return bytes[0] == 'G'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == '8'.code.toByte() &&
                (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
                bytes[5] == 'a'.code.toByte()
        }

        internal fun isSupportedStaticImageMagicBytes(bytes: ByteArray): Boolean {
            if (bytes.size < 8) return false
            // PNG: 89 50 4E 47 0D 0A 1A 0A
            if (bytes[0] == 0x89.toByte() &&
                bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() &&
                bytes[3] == 0x47.toByte() &&
                bytes[4] == 0x0D.toByte() &&
                bytes[5] == 0x0A.toByte() &&
                bytes[6] == 0x1A.toByte() &&
                bytes[7] == 0x0A.toByte()
            ) {
                return true
            }
            // JPEG: FF D8 FF
            if (bytes[0] == 0xFF.toByte() &&
                bytes[1] == 0xD8.toByte() &&
                bytes[2] == 0xFF.toByte()
            ) {
                return true
            }
            // WebP: RIFF....WEBP
            if (bytes.size >= 12 &&
                bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == 'F'.code.toByte() &&
                bytes[8] == 'W'.code.toByte() &&
                bytes[9] == 'E'.code.toByte() &&
                bytes[10] == 'B'.code.toByte() &&
                bytes[11] == 'P'.code.toByte()
            ) {
                return true
            }
            return false
        }

        internal fun isAllowedImageUrl(raw: String, allowInsecureLocalhost: Boolean): Boolean {
            val uri = runCatching { URI(raw) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
            val host = uri.host?.lowercase(Locale.ROOT) ?: return false
            return when (scheme) {
                "https" -> host.isNotBlank()
                "http" -> allowInsecureLocalhost && (host == "127.0.0.1" || host == "localhost" || host == "::1")
                else -> false
            }
        }

        internal fun computeInSampleSize(
            srcWidth: Int,
            srcHeight: Int,
            reqWidth: Int,
            reqHeight: Int,
            maxPixels: Long = MAX_DECODED_PIXELS,
        ): Int {
            if (srcWidth <= 0 || srcHeight <= 0) return 1
            var inSampleSize = 1
            val hasW = reqWidth > 0
            val hasH = reqHeight > 0

            when {
                hasW && hasH -> {
                    val halfHeight = srcHeight / 2
                    val halfWidth = srcWidth / 2
                    while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                        inSampleSize *= 2
                    }
                }
                hasW -> {
                    val halfWidth = srcWidth / 2
                    while ((halfWidth / inSampleSize) >= reqWidth) {
                        inSampleSize *= 2
                    }
                }
                hasH -> {
                    val halfHeight = srcHeight / 2
                    while ((halfHeight / inSampleSize) >= reqHeight) {
                        inSampleSize *= 2
                    }
                }
                else -> {
                    val halfHeight = srcHeight / 2
                    val halfWidth = srcWidth / 2
                    while ((halfHeight / inSampleSize) >= DEFAULT_MAX_DIMENSION_PX ||
                        (halfWidth / inSampleSize) >= DEFAULT_MAX_DIMENSION_PX
                    ) {
                        inSampleSize *= 2
                    }
                }
            }

            // Hard decoded-pixel ceiling independent of target dimensions (~16 MiB ARGB_8888 at 4M px).
            if (maxPixels > 0L) {
                while (inSampleSize < Int.MAX_VALUE / 2) {
                    val sampledW = (srcWidth.toLong() + inSampleSize - 1L) / inSampleSize
                    val sampledH = (srcHeight.toLong() + inSampleSize - 1L) / inSampleSize
                    if (sampledW * sampledH <= maxPixels) break
                    inSampleSize *= 2
                }
            }

            return inSampleSize.coerceAtLeast(1)
        }

        internal fun readExifOrientation(bytes: ByteArray): Int =
            runCatching {
                ByteArrayInputStream(bytes).use { stream ->
                    ExifInterface(stream).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL,
                    )
                }
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        internal fun exifOrientationMatrix(orientation: Int): Matrix? {
            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.postRotate(90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.postRotate(-90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                else -> return null
            }
            return matrix
        }

        internal fun isSwappedExifOrientation(orientation: Int): Boolean =
            orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
                orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                orientation == ExifInterface.ORIENTATION_TRANSVERSE ||
                orientation == ExifInterface.ORIENTATION_ROTATE_270

        internal fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
            val matrix = exifOrientationMatrix(orientation) ?: return bitmap
            val transformed = runCatching {
                Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            }.getOrNull() ?: return bitmap
            if (transformed !== bitmap) {
                bitmap.recycle()
            }
            return transformed
        }

        internal fun decodeSampledBitmap(
            bytes: ByteArray,
            reqWidth: Int,
            reqHeight: Int,
        ): Bitmap? {
            if (isGifMagicBytes(bytes) || !isSupportedStaticImageMagicBytes(bytes)) return null
            val bounds = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val orientation = readExifOrientation(bytes)
            val srcW = if (isSwappedExifOrientation(orientation)) bounds.outHeight else bounds.outWidth
            val srcH = if (isSwappedExifOrientation(orientation)) bounds.outWidth else bounds.outHeight

            val sampleOptions = BitmapFactory.Options().apply {
                inJustDecodeBounds = false
                inSampleSize = computeInSampleSize(srcW, srcH, reqWidth, reqHeight)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, sampleOptions) ?: return null
            return applyExifOrientation(decoded, orientation)
        }

        private fun normalizeMimeType(contentType: String?): String? =
            contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

        internal fun bucketDimension(px: Int): Int {
            if (px <= 0) return 0
            return ((px + DIMENSION_BUCKET_PX - 1) / DIMENSION_BUCKET_PX) * DIMENSION_BUCKET_PX
        }

        private fun readBoundedBytes(stream: java.io.InputStream, maxBytes: Int): ByteArray? {
            val buffer = ByteArray(8 * 1024)
            val out = ByteArrayOutputStream()
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read == -1) break
                total += read
                if (total > maxBytes) return null
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }

        private fun defaultMemoryCacheBytes(): Int {
            val maxMem = Runtime.getRuntime().maxMemory().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            return min(maxMem / 8, 24 * 1024 * 1024)
        }
    }
}
