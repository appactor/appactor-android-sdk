package com.appactor.ui

import android.graphics.Bitmap
import com.appactor.screens.ResolvedFlowDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppActorUiMediaPreloadAndCacheTest {
    private lateinit var tempDir: File
    private lateinit var server: MockWebServer
    private lateinit var baseUrl: String

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("appactor_media_cache_test").toFile()
        server = MockWebServer()
        server.start()
        baseUrl = server.url("/").toString().trimEnd('/')
    }

    @After
    fun tearDown() {
        MediaPlayerReleaseDispatcher.executorOverride = null
        server.shutdown()
        tempDir.deleteRecursively()
    }

    @Test
    fun `extractEntryScreenMedia collects only entry screen valid images and videos`() {
        val flowJson = """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "test",
              "minSdkVersion": "0.0.1",
              "id": "media_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "entry_screen",
              "screens": [
                {
                  "type": "Screen",
                  "id": "entry_screen",
                  "header": {
                    "type": "ScreenHeader",
                    "leading": {
                      "type": "Image",
                      "source": "https://cdn.example.com/header-logo.png"
                    }
                  },
                  "body": {
                    "type": "Stack",
                    "background": {
                      "image": {
                        "source": "https://cdn.example.com/bg.webp"
                      }
                    },
                    "backgroundImage": "https://cdn.example.com/bg-legacy.jpg",
                    "children": [
                      {
                        "type": "Video",
                        "source": "https://cdn.example.com/hero.mp4",
                        "poster": "https://cdn.example.com/hero-poster.jpg"
                      },
                      {
                        "type": "Video",
                        "source": "https://cdn.example.com/loop.gif",
                        "poster": "http://insecure.example.com/poster.png"
                      },
                      {
                        "type": "Image",
                        "source": "https://cdn.example.com/anim.GIF?v=1"
                      },
                      {
                        "type": "Image",
                        "source": "file:///etc/passwd"
                      },
                      {
                        "type": "Sequence",
                        "children": [
                          {
                            "type": "Image",
                            "source": "https://cdn.example.com/seq-frame.png"
                          },
                          {
                            "type": "Image",
                            "source": "https://cdn.example.com/header-logo.png"
                          }
                        ]
                      }
                    ]
                  },
                  "footer": {
                    "type": "Box",
                    "child": {
                      "type": "Image",
                      "source": "https://cdn.example.com/footer-badge.png"
                    }
                  }
                },
                {
                  "type": "Screen",
                  "id": "second_screen",
                  "body": {
                    "type": "Stack",
                    "children": [
                      { "type": "Image", "source": "https://cdn.example.com/second-screen.png" },
                      { "type": "Video", "source": "https://cdn.example.com/second-screen.mp4" }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val flow = ResolvedFlowDecoder.decode(flowJson)
        val media = ScreenMediaPreloader.extractEntryScreenMedia(flow, allowInsecureLocalhost = false)

        assertEquals(
            listOf(
                "https://cdn.example.com/header-logo.png",
                "https://cdn.example.com/bg.webp",
                "https://cdn.example.com/bg-legacy.jpg",
                "https://cdn.example.com/hero-poster.jpg",
                "https://cdn.example.com/seq-frame.png",
                "https://cdn.example.com/footer-badge.png",
            ),
            media.imageUrls,
        )
        assertEquals(listOf("https://cdn.example.com/hero.mp4"), media.videoUrls)
    }

    @Test
    fun `video cache stores valid mp4, hits disk, enforces pinned LRU, rejects bad payloads, and caps downloads at 2`() = runBlocking {
        val validMp4Small = makeFakeMp4(totalBytes = 400)
        val validMp4Large = makeFakeMp4(totalBytes = 900)
        val activeDownloads = AtomicInteger(0)
        val maxObservedConcurrency = AtomicInteger(0)
        val twoActiveLatch = CountDownLatch(2)
        val requestCounts = HashMap<String, AtomicInteger>()

        fun bump(path: String): Int = synchronized(requestCounts) {
            requestCounts.getOrPut(path) { AtomicInteger(0) }.incrementAndGet()
        }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                bump(path)
                return when (path) {
                    "/a.mp4", "/b.mp4", "/c.mp4" -> {
                        val nowActive = activeDownloads.incrementAndGet()
                        maxObservedConcurrency.accumulateAndGet(nowActive, ::max)
                        try {
                            if (path == "/a.mp4" || path == "/b.mp4") {
                                twoActiveLatch.countDown()
                                twoActiveLatch.await(2, TimeUnit.SECONDS)
                            }
                            Thread.sleep(60)
                            MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "video/mp4")
                                .setBody(Buffer().write(validMp4Small))
                        } finally {
                            activeDownloads.decrementAndGet()
                        }
                    }
                    "/html.mp4" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/html")
                        .setBody("<html>not a video</html>")
                    "/fake-magic.mp4" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "video/mp4")
                        .setBody("NOT_AN_MP4_HEADER_BYTES")
                    "/oversized.mp4" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "video/mp4")
                        .setBody(Buffer().write(validMp4Large))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val cacheDir = File(tempDir, "videos")
        val cache = ScreenVideoCache(
            cacheDir = cacheDir,
            httpClient = ScreenVideoCache.createVideoOkHttpClient(allowInsecureLocalhost = true),
            allowInsecureLocalhost = true,
            maxCacheBytes = 850L,
            maxSingleFileBytes = 600L,
        )

        val urlA = "$baseUrl/a.mp4"
        val urlB = "$baseUrl/b.mp4"
        val urlC = "$baseUrl/c.mp4"

        // Concurrent requests: 2 for urlA (deduplicated) + 1 for urlB (runs in parallel with 2-slot cap).
        val results = listOf(
            async(Dispatchers.Default) { cache.prefetch(urlA) },
            async(Dispatchers.Default) { cache.prefetch(urlA) },
            async(Dispatchers.Default) { cache.prefetch(urlB) },
        ).awaitAll()

        assertTrue(results.all { it != null && it.isFile })
        assertEquals(2, maxObservedConcurrency.get())
        assertEquals(1, requestCounts["/a.mp4"]?.get())
        assertEquals(1, requestCounts["/b.mp4"]?.get())

        // Repeat lookup hits disk without issuing another HTTP call.
        val fileA = cache.cachedFile(urlA)
        val fileB = cache.cachedFile(urlB)
        assertNotNull(fileA)
        assertNotNull(fileB)
        assertEquals(1, requestCounts["/a.mp4"]?.get())

        // Pin A even though it has the oldest mtime; caching C (total 1200 > 850) must evict B and keep A + C.
        fileA!!.setLastModified(System.currentTimeMillis() - 20_000L)
        fileB!!.setLastModified(System.currentTimeMillis() - 10_000L)
        cache.pin(urlA)
        val fileC = cache.prefetch(urlC)
        assertNotNull(fileC)
        assertTrue(fileA.exists())
        assertFalse(fileB.exists())
        assertTrue(fileC!!.exists())
        cache.unpin(urlA)

        // Reject HTML MIME, invalid magic bytes, and oversized payload; leave zero .tmp files.
        assertNull(cache.prefetch("$baseUrl/html.mp4"))
        assertNull(cache.prefetch("$baseUrl/fake-magic.mp4"))
        assertNull(cache.prefetch("$baseUrl/oversized.mp4"))
        val leftovers = cacheDir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue("Expected no leftover .tmp files, found: $leftovers", leftovers.isEmpty())

        // remove() evicts corrupt entry cleanly.
        cache.remove(urlA)
        assertNull(cache.cachedFile(urlA))
    }

    @Test
    fun `warmEntryScreenMedia skips videos under reduceMotion, caps image concurrency at 6, and swallows errors`() = runBlocking {
        val pngBytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D,
        )
        val validMp4 = makeFakeMp4(totalBytes = 128)
        val activeImages = AtomicInteger(0)
        val maxImageConcurrency = AtomicInteger(0)
        val videoRequests = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/hero.mp4" -> {
                        videoRequests.incrementAndGet()
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "video/mp4")
                            .setBody(Buffer().write(validMp4))
                    }
                    path == "/broken.png" -> MockResponse().setResponseCode(500)
                    path.endsWith(".png") -> {
                        val active = activeImages.incrementAndGet()
                        maxImageConcurrency.accumulateAndGet(active, ::max)
                        try {
                            Thread.sleep(100)
                            MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "image/png")
                                .setBody(Buffer().write(pngBytes))
                        } finally {
                            activeImages.decrementAndGet()
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val fakeBitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val imageLoader = ScreenImageLoader(
            httpClient = OkHttpClient(),
            allowInsecureLocalhost = true,
            bitmapDecoder = { _, _, _ -> fakeBitmap },
        )
        val videoCache = ScreenVideoCache(
            cacheDir = File(tempDir, "warm_videos"),
            httpClient = ScreenVideoCache.createVideoOkHttpClient(allowInsecureLocalhost = true),
            allowInsecureLocalhost = true,
        )

        val packBytes = """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "test",
              "minSdkVersion": "0.0.1",
              "id": "warm_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "main",
              "screens": [
                {
                  "type": "Screen",
                  "id": "main",
                  "body": {
                    "type": "Stack",
                    "children": [
                      { "type": "Image", "source": "$baseUrl/1.png" },
                      { "type": "Image", "source": "$baseUrl/2.png" },
                      { "type": "Image", "source": "$baseUrl/3.png" },
                      { "type": "Image", "source": "$baseUrl/4.png" },
                      { "type": "Image", "source": "$baseUrl/5.png" },
                      { "type": "Image", "source": "$baseUrl/6.png" },
                      { "type": "Image", "source": "$baseUrl/7.png" },
                      { "type": "Image", "source": "$baseUrl/broken.png" },
                      { "type": "Video", "source": "$baseUrl/hero.mp4", "poster": "$baseUrl/poster.png" }
                    ]
                  }
                }
              ]
            }
        """.trimIndent().encodeToByteArray()

        // Reduce motion skips video completely while still warming images/poster with max concurrency 6.
        ScreenMediaPreloader.warmEntryScreenMedia(
            packBytes = packBytes,
            imageLoader = imageLoader,
            videoCache = videoCache,
            reduceMotion = true,
            allowInsecureLocalhost = true,
            budgetMs = 5_000L,
        )
        assertEquals(0, videoRequests.get())
        assertTrue(
            "Expected image prefetch concurrency in 1..6, got ${maxImageConcurrency.get()}",
            maxImageConcurrency.get() in 1..6,
        )
        assertNotNull(imageLoader.load("$baseUrl/poster.png", 0, 0))

        // Invalid pack bytes are swallowed cleanly.
        ScreenMediaPreloader.warmEntryScreenMedia(
            packBytes = "{not-json".encodeToByteArray(),
            imageLoader = imageLoader,
            videoCache = videoCache,
            reduceMotion = false,
            allowInsecureLocalhost = true,
            budgetMs = 1_000L,
        )
    }

    @Test
    fun `cancelling one foreground video prefetch frees its slot while second slot remains occupied`() = runBlocking {
        val validMp4 = makeFakeMp4(totalBytes = 256)
        val bothSlowStarted = CountDownLatch(2)
        val releaseSlow1 = CountDownLatch(1)
        val releaseSlow2 = CountDownLatch(1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/slow1.mp4" -> {
                    bothSlowStarted.countDown()
                    releaseSlow1.await(10, TimeUnit.SECONDS)
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "video/mp4")
                        .setBody(Buffer().write(validMp4))
                }
                "/slow2.mp4" -> {
                    bothSlowStarted.countDown()
                    releaseSlow2.await(10, TimeUnit.SECONDS)
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "video/mp4")
                        .setBody(Buffer().write(validMp4))
                }
                "/fast.mp4" -> MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "video/mp4")
                    .setBody(Buffer().write(validMp4))
                else -> MockResponse().setResponseCode(404)
            }
        }

        val cache = ScreenVideoCache(
            cacheDir = File(tempDir, "cancel_slot_videos"),
            httpClient = ScreenVideoCache.createVideoOkHttpClient(allowInsecureLocalhost = true),
            allowInsecureLocalhost = true,
        )

        try {
            val slow1Job = launch(Dispatchers.Default) {
                cache.prefetch("$baseUrl/slow1.mp4")
            }
            val slow2Job = launch(Dispatchers.Default) {
                cache.prefetch("$baseUrl/slow2.mp4")
            }
            assertTrue("Expected both download slots to be occupied", bothSlowStarted.await(2, TimeUnit.SECONDS))

            slow1Job.cancel()
            slow1Job.join()

            val fastFile = withTimeoutOrNull(2_000L) {
                cache.prefetch("$baseUrl/fast.mp4")
            }
            assertNotNull("Expected subsequent prefetch to acquire freed slot while slow2 runs", fastFile)
            assertTrue(fastFile!!.isFile)
            assertNull(cache.cachedFile("$baseUrl/slow1.mp4"))
            assertTrue(slow2Job.isActive)

            releaseSlow2.countDown()
            slow2Job.join()
            assertNotNull(cache.cachedFile("$baseUrl/slow2.mp4"))
        } finally {
            releaseSlow1.countDown()
            releaseSlow2.countDown()
        }
    }

    @Test
    fun `cache cap is 75 MiB and high priority overtakes background queue including dedup promotion`() = runBlocking {
        assertEquals(75L * 1024L * 1024L, ScreenVideoCache.MAX_CACHE_BYTES)

        val validMp4 = makeFakeMp4(totalBytes = 256)
        val blockersStarted = CountDownLatch(2)
        val releaseBlockers = CountDownLatch(1)
        val startOrder = Collections.synchronizedList(ArrayList<String>())
        val thirdStarted = CountDownLatch(1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path == "/hold1.mp4" || path == "/hold2.mp4") {
                    blockersStarted.countDown()
                    releaseBlockers.await(10, TimeUnit.SECONDS)
                } else {
                    startOrder.add(path)
                    thirdStarted.countDown()
                }
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "video/mp4")
                    .setBody(Buffer().write(validMp4))
            }
        }

        val cache = ScreenVideoCache(
            cacheDir = File(tempDir, "priority_queue_videos"),
            httpClient = ScreenVideoCache.createVideoOkHttpClient(allowInsecureLocalhost = true),
            allowInsecureLocalhost = true,
            maxConcurrentDownloads = 2,
        )

        try {
            val hold1 = async(Dispatchers.Default) { cache.prefetch("$baseUrl/hold1.mp4", ScreenVideoCache.Priority.HIGH) }
            val hold2 = async(Dispatchers.Default) { cache.prefetch("$baseUrl/hold2.mp4", ScreenVideoCache.Priority.HIGH) }
            assertTrue(blockersStarted.await(2, TimeUnit.SECONDS))

            val bgFirst = async(Dispatchers.Default) {
                cache.prefetch("$baseUrl/bg-first.mp4", ScreenVideoCache.Priority.BACKGROUND)
            }
            val bgPromoted = async(Dispatchers.Default) {
                cache.prefetch("$baseUrl/bg-promoted.mp4", ScreenVideoCache.Priority.BACKGROUND)
            }
            Thread.sleep(60)
            // Promote the second queued background entry via a foreground dedup request.
            val promotedHigh = async(Dispatchers.Default) {
                cache.prefetch("$baseUrl/bg-promoted.mp4", ScreenVideoCache.Priority.HIGH)
            }
            val highUrgent = async(Dispatchers.Default) {
                cache.prefetch("$baseUrl/high-urgent.mp4", ScreenVideoCache.Priority.HIGH)
            }
            Thread.sleep(60)

            releaseBlockers.countDown()
            assertTrue(thirdStarted.await(2, TimeUnit.SECONDS))
            listOf(hold1, hold2, bgFirst, bgPromoted, promotedHigh, highUrgent).awaitAll()

            assertEquals(setOf("/bg-promoted.mp4", "/high-urgent.mp4"), startOrder.take(2).toSet())
            assertEquals("/bg-first.mp4", startOrder.last())
        } finally {
            releaseBlockers.countDown()
        }
    }

    @Test
    fun `background headroom guard skips above 75 percent and never evicts priority 1 video on commit`() = runBlocking {
        val p1Video = makeFakeMp4(totalBytes = 600)
        val bgVideo = makeFakeMp4(totalBytes = 500)
        val bgRequests = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/p1.mp4" -> MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "video/mp4")
                    .setBody(Buffer().write(p1Video))
                "/bg-skip.mp4", "/bg-over-commit.mp4" -> {
                    bgRequests.incrementAndGet()
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "video/mp4")
                        .setBody(Buffer().write(bgVideo))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        // Phase 1: >= 75% already used skips background download before hitting the network.
        val cacheSkip = ScreenVideoCache(
            cacheDir = File(tempDir, "headroom_skip"),
            httpClient = ScreenVideoCache.createVideoOkHttpClient(allowInsecureLocalhost = true),
            allowInsecureLocalhost = true,
            maxCacheBytes = 800L,
            maxSingleFileBytes = 700L,
        )
        val p1File = cacheSkip.prefetch("$baseUrl/p1.mp4", ScreenVideoCache.Priority.HIGH)
        assertNotNull(p1File)
        assertNull(cacheSkip.prefetch("$baseUrl/bg-skip.mp4", ScreenVideoCache.Priority.BACKGROUND))
        assertEquals(0, bgRequests.get())
        assertTrue(p1File!!.exists())

        // Phase 2: < 75% before download (600 < 750), but commit would exceed maxCacheBytes (600 + 500 > 1000).
        // Must drop background temp file and keep priority 1 video intact.
        val cacheCommit = ScreenVideoCache(
            cacheDir = File(tempDir, "headroom_commit"),
            httpClient = ScreenVideoCache.createVideoOkHttpClient(allowInsecureLocalhost = true),
            allowInsecureLocalhost = true,
            maxCacheBytes = 1000L,
            maxSingleFileBytes = 700L,
        )
        val p1CommitFile = cacheCommit.prefetch("$baseUrl/p1.mp4", ScreenVideoCache.Priority.HIGH)
        assertNotNull(p1CommitFile)
        assertNull(cacheCommit.prefetch("$baseUrl/bg-over-commit.mp4", ScreenVideoCache.Priority.BACKGROUND))
        assertEquals(1, bgRequests.get())
        assertTrue(p1CommitFile!!.exists())
        assertNull(cacheCommit.cachedFile("$baseUrl/bg-over-commit.mp4"))
        val leftovers = File(tempDir, "headroom_commit").listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue("Expected no leftover .tmp files, found: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun `warmPriorityFlow uses 2-slot sliding window, returns after entry images and first 2 videos, and warms tail`() = runBlocking {
        val pngBytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D,
        )
        val validMp4 = makeFakeMp4(totalBytes = 128)
        val v1Started = CountDownLatch(1)
        val v2Started = CountDownLatch(1)
        val v3Started = CountDownLatch(1)
        val releaseV1 = CountDownLatch(1)
        val releaseV2 = CountDownLatch(1)
        val releaseTail = CountDownLatch(1)
        val trailingImageStarted = AtomicBoolean(false)
        val entryImageFinished = AtomicBoolean(false)
        val trailingAfterEntry = AtomicBoolean(true)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/v1.mp4" -> {
                    v1Started.countDown()
                    releaseV1.await(10, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(200).setHeader("Content-Type", "video/mp4").setBody(Buffer().write(validMp4))
                }
                "/v2.mp4" -> {
                    v2Started.countDown()
                    releaseV2.await(10, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(200).setHeader("Content-Type", "video/mp4").setBody(Buffer().write(validMp4))
                }
                "/v3.mp4" -> {
                    v3Started.countDown()
                    releaseTail.await(10, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(200).setHeader("Content-Type", "video/mp4").setBody(Buffer().write(validMp4))
                }
                "/v4.mp4", "/v5.mp4" -> {
                    releaseTail.await(10, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(200).setHeader("Content-Type", "video/mp4").setBody(Buffer().write(validMp4))
                }
                "/entry.png" -> {
                    Thread.sleep(60)
                    entryImageFinished.set(true)
                    MockResponse().setResponseCode(200).setHeader("Content-Type", "image/png").setBody(Buffer().write(pngBytes))
                }
                "/trailing.png" -> {
                    trailingImageStarted.set(true)
                    if (!entryImageFinished.get()) trailingAfterEntry.set(false)
                    MockResponse().setResponseCode(200).setHeader("Content-Type", "image/png").setBody(Buffer().write(pngBytes))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val fakeBitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val imageLoader = ScreenImageLoader(
            httpClient = OkHttpClient(),
            allowInsecureLocalhost = true,
            bitmapDecoder = { _, _, _ -> fakeBitmap },
        )
        val videoCache = ScreenVideoCache(
            cacheDir = File(tempDir, "sliding_window_videos"),
            httpClient = ScreenVideoCache.createVideoOkHttpClient(allowInsecureLocalhost = true),
            allowInsecureLocalhost = true,
            maxConcurrentDownloads = 2,
        )

        val packBytes = """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "test",
              "minSdkVersion": "0.0.1",
              "id": "sliding_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "s1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "s1",
                  "body": {
                    "type": "Stack",
                    "children": [
                      { "type": "Image", "source": "$baseUrl/entry.png" },
                      { "type": "Video", "source": "$baseUrl/v1.mp4" },
                      { "type": "Video", "source": "$baseUrl/v2.mp4" }
                    ]
                  }
                },
                {
                  "type": "Screen",
                  "id": "s2",
                  "body": {
                    "type": "Stack",
                    "children": [
                      { "type": "Image", "source": "$baseUrl/trailing.png" },
                      { "type": "Video", "source": "$baseUrl/v3.mp4" },
                      { "type": "Video", "source": "$baseUrl/v4.mp4" },
                      { "type": "Video", "source": "$baseUrl/v5.mp4" }
                    ]
                  }
                }
              ]
            }
        """.trimIndent().encodeToByteArray()

        val continuationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val foreground = async(Dispatchers.Default) {
                ScreenMediaPreloader.warmPriorityFlow(
                    packBytes = packBytes,
                    imageLoader = imageLoader,
                    videoCache = videoCache,
                    reduceMotion = false,
                    allowInsecureLocalhost = true,
                    budgetMs = 5_000L,
                    continuationScope = continuationScope,
                )
            }

            assertTrue("Expected V1 and V2 to start in parallel", v1Started.await(2, TimeUnit.SECONDS))
            assertTrue("Expected V1 and V2 to start in parallel", v2Started.await(2, TimeUnit.SECONDS))
            assertFalse("Expected foreground await to wait for V1 and V2", foreground.isCompleted)

            // Release V1 while V2 stays blocked; V3 must immediately start in the freed slot.
            releaseV1.countDown()
            assertTrue("Expected V3 to slide into V1's slot while V2 is still running", v3Started.await(2, TimeUnit.SECONDS))
            assertFalse("Expected foreground await to still wait for V2", foreground.isCompleted)

            // Release V2 while V3/V4/V5 remain blocked; foreground await must return promptly.
            releaseV2.countDown()
            val continuationJob = withTimeoutOrNull(2_000L) { foreground.await() }
            assertNotNull("Expected continuation Job to stay active for tail videos", continuationJob)
            assertTrue(continuationJob!!.isActive)

            releaseTail.countDown()
            withTimeoutOrNull(3_000L) { continuationJob.join() }
            assertTrue("Expected continuation Job to finish cleanly", continuationJob.isCompleted)
            assertTrue(trailingImageStarted.get())
            assertTrue("Expected trailing images to wait for entry images", trailingAfterEntry.get())
            for (idx in 1..5) {
                assertNotNull("Expected v$idx.mp4 cached", videoCache.cachedFile("$baseUrl/v$idx.mp4"))
            }
        } finally {
            releaseV1.countDown()
            releaseV2.countDown()
            releaseTail.countDown()
            continuationScope.cancel()
        }
    }

    @Test
    fun `ScreenPreloadScheduler preempts background warmup, deduplicates by manifest generation, and cancels all`() = runBlocking {
        val schedulerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scheduler = ScreenPreloadScheduler(scope = schedulerScope)
        try {
            val bgStarted = CountDownLatch(1)
            val bgCancelled = CountDownLatch(1)
            val warmedByCall = Collections.synchronizedList(ArrayList<String>())
            val activeWarmers = AtomicInteger(0)
            val maxWarmers = AtomicInteger(0)
            val manifestGenRef = AtomicInteger(1)

            val blockingTask = ScreenPreloadScheduler.BackgroundWarmupTask(
                loadManifestKeys = { manifestGenRef.get() to listOf("p1", "p2", "p3", "p4", "p2") },
                warmPlacement = { key, _ ->
                    if (key == "p1") bgStarted.countDown()
                    try {
                        awaitCancellation()
                    } catch (e: CancellationException) {
                        if (key == "p1") bgCancelled.countDown()
                        throw e
                    }
                },
            )

            scheduler.scheduleBackgroundWarmup(debounceMs = 0L, task = blockingTask)
            assertTrue(bgStarted.await(2, TimeUnit.SECONDS))

            // High-priority operation preempts running background warmup.
            val opToken = scheduler.beginHighPriorityOperation()
            assertTrue(bgCancelled.await(2, TimeUnit.SECONDS))

            val idleTask = ScreenPreloadScheduler.BackgroundWarmupTask(
                loadManifestKeys = { manifestGenRef.get() to listOf("p1", "p2", "p3", "p4", "p2") },
                warmPlacement = { key, _ ->
                    val active = activeWarmers.incrementAndGet()
                    maxWarmers.accumulateAndGet(active, ::max)
                    try {
                        Thread.sleep(60)
                        warmedByCall.add(key)
                        true
                    } finally {
                        activeWarmers.decrementAndGet()
                    }
                },
            )

            // Finishing high-priority op marks p1 warmed for generation 1 and triggers idle warmup for p2, p3, p4.
            scheduler.finishHighPriorityOperation(
                token = opToken,
                continuationJob = null,
                warmedPlacementKey = "p1",
                manifestGeneration = 1,
                scheduleBackgroundWhenIdle = true,
                backgroundTask = idleTask,
            )

            val deadline = System.currentTimeMillis() + 3_000L
            while (warmedByCall.size < 3 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            assertEquals(setOf("p2", "p3", "p4"), warmedByCall.toSet())
            assertTrue("Expected max background concurrency <= 3, got ${maxWarmers.get()}", maxWarmers.get() in 1..3)

            // Same manifest generation skips already-warmed keys.
            scheduler.scheduleBackgroundWarmup(debounceMs = 0L, task = idleTask)
            Thread.sleep(100)
            assertEquals(3, warmedByCall.size)

            // New manifest generation resets warmed set and warms all 4 unique keys.
            manifestGenRef.set(2)
            warmedByCall.clear()
            scheduler.scheduleBackgroundWarmup(debounceMs = 0L, task = idleTask)
            val gen2Deadline = System.currentTimeMillis() + 3_000L
            while (warmedByCall.size < 4 && System.currentTimeMillis() < gen2Deadline) {
                Thread.sleep(20)
            }
            assertEquals(setOf("p1", "p2", "p3", "p4"), warmedByCall.toSet())

            // cancelAll cancels active high-priority continuation job and ignores stale token.
            val staleToken = scheduler.beginHighPriorityOperation()
            val contStarted = CountDownLatch(1)
            val contCancelled = CountDownLatch(1)
            val contJob = schedulerScope.launch {
                contStarted.countDown()
                try {
                    awaitCancellation()
                } catch (e: CancellationException) {
                    contCancelled.countDown()
                    throw e
                }
            }
            assertTrue(contStarted.await(2, TimeUnit.SECONDS))
            scheduler.trackHighPriorityJob(staleToken, contJob)

            scheduler.cancelAll()
            assertTrue(contCancelled.await(2, TimeUnit.SECONDS))

            // Stale token must not schedule background warmup.
            warmedByCall.clear()
            scheduler.finishHighPriorityOperation(
                token = staleToken,
                scheduleBackgroundWhenIdle = true,
                backgroundTask = idleTask,
            )
            Thread.sleep(100)
            assertTrue(warmedByCall.isEmpty())
        } finally {
            scheduler.cancelAll()
            schedulerScope.cancel()
        }
    }

    @Test
    fun `active continuationJob keeps background warmup blocked until completion then resumes`() = runBlocking {
        val schedulerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scheduler = ScreenPreloadScheduler(scope = schedulerScope)
        try {
            val contGate = CompletableDeferred<Unit>()
            val contJob = schedulerScope.launch { contGate.await() }
            val bgStarted = CountDownLatch(1)
            val warmed = Collections.synchronizedList(ArrayList<String>())
            val idleTask = ScreenPreloadScheduler.BackgroundWarmupTask(
                loadManifestKeys = { 1 to listOf("p1", "p2", "p3") },
                warmPlacement = { key, _ ->
                    bgStarted.countDown()
                    warmed.add(key)
                    true
                },
            )

            val token = scheduler.beginHighPriorityOperation()
            // Mimic preloadPlacement: track the same job before handing it to finishHighPriorityOperation.
            scheduler.trackHighPriorityJob(token, contJob)
            scheduler.finishHighPriorityOperation(
                token = token,
                continuationJob = contJob,
                warmedPlacementKey = "p1",
                manifestGeneration = 1,
                scheduleBackgroundWhenIdle = true,
                backgroundTask = idleTask,
            )

            Thread.sleep(100)
            assertEquals("Background warmup must wait while continuationJob is active", 1L, bgStarted.count)

            scheduler.scheduleBackgroundWarmup(debounceMs = 0L, task = idleTask)
            Thread.sleep(80)
            assertEquals("Direct scheduleBackgroundWarmup must also wait while continuationJob is active", 1L, bgStarted.count)

            contGate.complete(Unit)
            withTimeoutOrNull(2_000L) { contJob.join() }

            assertTrue("Expected background warmup to start after continuationJob completed", bgStarted.await(2, TimeUnit.SECONDS))
            val deadline = System.currentTimeMillis() + 2_000L
            while (warmed.size < 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            assertEquals(setOf("p2", "p3"), warmed.toSet())
        } finally {
            scheduler.cancelAll()
            schedulerScope.cancel()
        }
    }

    @Test
    fun `PackWarmupDeduplicator awaits first worker result and clears failed or cancelled keys for retry`() = runBlocking {
        val dedup = PackWarmupDeduplicator()

        // Duplicate callers share the first worker's true result.
        val trueGate = CompletableDeferred<Unit>()
        val trueCalls = AtomicInteger(0)
        val trueStarted = CountDownLatch(1)
        val trueFirst = async(Dispatchers.Default) {
            dedup.runOrAwait("r1|b1|en") {
                trueCalls.incrementAndGet()
                trueStarted.countDown()
                trueGate.await()
                true
            }
        }
        assertTrue(trueStarted.await(2, TimeUnit.SECONDS))
        val trueSecond = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            dedup.runOrAwait("r1|b1|en") {
                trueCalls.incrementAndGet()
                true
            }
        }
        trueGate.complete(Unit)
        assertEquals(listOf(true, true), listOf(trueFirst.await(), trueSecond.await()))
        assertEquals(1, trueCalls.get())

        // False result propagates to waiter and clears entry so a later retry succeeds.
        val falseGate = CompletableDeferred<Unit>()
        val falseCalls = AtomicInteger(0)
        val falseStarted = CountDownLatch(1)
        val falseFirst = async(Dispatchers.Default) {
            dedup.runOrAwait("r2|b1|en") {
                falseCalls.incrementAndGet()
                falseStarted.countDown()
                falseGate.await()
                false
            }
        }
        assertTrue(falseStarted.await(2, TimeUnit.SECONDS))
        val falseSecond = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            dedup.runOrAwait("r2|b1|en") {
                falseCalls.incrementAndGet()
                true
            }
        }
        falseGate.complete(Unit)
        assertEquals(listOf(false, false), listOf(falseFirst.await(), falseSecond.await()))
        assertEquals(1, falseCalls.get())
        assertTrue(dedup.runOrAwait("r2|b1|en") {
            falseCalls.incrementAndGet()
            true
        })
        assertEquals(2, falseCalls.get())

        // Thrown error returns false to waiter and clears entry for retry.
        val errorGate = CompletableDeferred<Unit>()
        val errorCalls = AtomicInteger(0)
        val errorStarted = CountDownLatch(1)
        val errorFirst = async(Dispatchers.Default) {
            dedup.runOrAwait("r3|b1|en") {
                errorCalls.incrementAndGet()
                errorStarted.countDown()
                errorGate.await()
                throw IllegalStateException("boom")
            }
        }
        assertTrue(errorStarted.await(2, TimeUnit.SECONDS))
        val errorSecond = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            dedup.runOrAwait("r3|b1|en") {
                errorCalls.incrementAndGet()
                true
            }
        }
        errorGate.complete(Unit)
        assertEquals(listOf(false, false), listOf(errorFirst.await(), errorSecond.await()))
        assertEquals(1, errorCalls.get())
        assertTrue(dedup.runOrAwait("r3|b1|en") {
            errorCalls.incrementAndGet()
            true
        })
        assertEquals(2, errorCalls.get())

        // Cancellation propagates to waiter and clears entry for retry.
        val cancelCalls = AtomicInteger(0)
        val cancelStarted = CountDownLatch(1)
        val cancelFirst = async(Dispatchers.Default) {
            dedup.runOrAwait("r4|b1|en") {
                cancelCalls.incrementAndGet()
                cancelStarted.countDown()
                awaitCancellation()
            }
        }
        assertTrue(cancelStarted.await(2, TimeUnit.SECONDS))
        val cancelSecondCancelled = CompletableDeferred<Boolean>()
        val cancelSecond = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try {
                dedup.runOrAwait("r4|b1|en") {
                    cancelCalls.incrementAndGet()
                    true
                }
                cancelSecondCancelled.complete(false)
            } catch (_: CancellationException) {
                cancelSecondCancelled.complete(true)
            }
        }
        cancelFirst.cancel()
        assertTrue(withTimeoutOrNull(2_000L) { cancelSecondCancelled.await() } == true)
        cancelSecond.join()
        assertEquals(1, cancelCalls.get())
        assertTrue(dedup.runOrAwait("r4|b1|en") {
            cancelCalls.incrementAndGet()
            true
        })
        assertEquals(2, cancelCalls.get())
    }

    @Test
    fun `cancelling download blocked mid-body interrupts read and frees slot for next prefetch`() = runBlocking {
        val slowBody = makeFakeMp4(totalBytes = 256)
        val fastBody = makeFakeMp4(totalBytes = 128)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/slow-body.mp4" -> MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "video/mp4")
                    .setBody(Buffer().write(slowBody))
                    .throttleBody(8, 2, TimeUnit.SECONDS)
                "/fast.mp4" -> MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "video/mp4")
                    .setBody(Buffer().write(fastBody))
                else -> MockResponse().setResponseCode(404)
            }
        }

        val cacheDir = File(tempDir, "cancel_mid_body_videos")
        val cache = ScreenVideoCache(
            cacheDir = cacheDir,
            httpClient = ScreenVideoCache.createVideoOkHttpClient(allowInsecureLocalhost = true),
            allowInsecureLocalhost = true,
            maxConcurrentDownloads = 1,
        )

        val slowJob = launch(Dispatchers.Default) {
            cache.prefetch("$baseUrl/slow-body.mp4")
        }

        // Wait until headers + first 8 bytes have been read into the temp file, so input.read() is blocked.
        val bodyStartedDeadline = System.currentTimeMillis() + 3_000L
        var wroteFirstChunk = false
        while (System.currentTimeMillis() < bodyStartedDeadline) {
            if (cacheDir.listFiles().orEmpty().any { it.name.endsWith(".tmp") && it.length() >= 8L }) {
                wroteFirstChunk = true
                break
            }
            Thread.sleep(15)
        }
        assertTrue("Expected download to receive headers and initial body bytes before cancel", wroteFirstChunk)

        slowJob.cancel()
        assertNotNull("Expected cancellation to interrupt blocked input.read() promptly", withTimeoutOrNull(1_000L) {
            slowJob.join()
        })

        val fastFile = withTimeoutOrNull(2_000L) {
            cache.prefetch("$baseUrl/fast.mp4")
        }
        assertNotNull("Expected freed slot to download fast.mp4 promptly", fastFile)
        assertTrue(fastFile!!.isFile)
        assertNull(cache.cachedFile("$baseUrl/slow-body.mp4"))
        val leftovers = cacheDir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue("Expected no leftover .tmp files, found: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun `warmPriorityFlow registers continuationJob before V1 and V2 finish so early cancellation stops cleanly`() = runBlocking {
        val validMp4 = makeFakeMp4(totalBytes = 128)
        val v1Started = CountDownLatch(1)
        val v2Started = CountDownLatch(1)
        val releaseVideos = CountDownLatch(1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/v1.mp4" -> {
                    v1Started.countDown()
                    releaseVideos.await(10, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(200).setHeader("Content-Type", "video/mp4").setBody(Buffer().write(validMp4))
                }
                "/v2.mp4" -> {
                    v2Started.countDown()
                    releaseVideos.await(10, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(200).setHeader("Content-Type", "video/mp4").setBody(Buffer().write(validMp4))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val fakeBitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val imageLoader = ScreenImageLoader(
            httpClient = OkHttpClient(),
            allowInsecureLocalhost = true,
            bitmapDecoder = { _, _, _ -> fakeBitmap },
        )
        val videoCache = ScreenVideoCache(
            cacheDir = File(tempDir, "early_cancel_videos"),
            httpClient = ScreenVideoCache.createVideoOkHttpClient(allowInsecureLocalhost = true),
            allowInsecureLocalhost = true,
            maxConcurrentDownloads = 2,
        )

        val packBytes = """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "test",
              "minSdkVersion": "0.0.1",
              "id": "early_cancel_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "s1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "s1",
                  "body": {
                    "type": "Stack",
                    "children": [
                      { "type": "Video", "source": "$baseUrl/v1.mp4" },
                      { "type": "Video", "source": "$baseUrl/v2.mp4" }
                    ]
                  }
                }
              ]
            }
        """.trimIndent().encodeToByteArray()

        val continuationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val registeredJob = AtomicReference<Job?>(null)
        val registeredLatch = CountDownLatch(1)
        try {
            val foreground = async(Dispatchers.Default) {
                ScreenMediaPreloader.warmPriorityFlow(
                    packBytes = packBytes,
                    imageLoader = imageLoader,
                    videoCache = videoCache,
                    reduceMotion = false,
                    allowInsecureLocalhost = true,
                    budgetMs = 5_000L,
                    continuationScope = continuationScope,
                    onContinuationStarted = { job ->
                        registeredJob.set(job)
                        registeredLatch.countDown()
                    },
                )
            }

            assertTrue("Expected onContinuationStarted before V1/V2 finish", registeredLatch.await(2, TimeUnit.SECONDS))
            assertTrue(v1Started.await(2, TimeUnit.SECONDS))
            assertTrue(v2Started.await(2, TimeUnit.SECONDS))
            assertFalse(foreground.isCompleted)

            val job = registeredJob.get()
            assertNotNull(job)
            job!!.cancel()

            val returnedJob = withTimeoutOrNull(2_000L) { foreground.await() }
            assertNotNull(returnedJob)
            assertTrue(returnedJob === job)
            assertTrue(withTimeoutOrNull(2_000L) { job.join() } != null)
            assertTrue(job.isCancelled)
            assertNull(videoCache.cachedFile("$baseUrl/v1.mp4"))
            assertNull(videoCache.cachedFile("$baseUrl/v2.mp4"))
        } finally {
            releaseVideos.countDown()
            continuationScope.cancel()
        }
    }

    @Test
    fun `MediaPlayerReleaseDispatcher runs release work off caller thread and handles rejection`() {
        val callerThread = Thread.currentThread()
        val executedThread = AtomicReference<Thread?>()
        val latch = CountDownLatch(1)

        val accepted = MediaPlayerReleaseDispatcher.dispatch {
            executedThread.set(Thread.currentThread())
            latch.countDown()
        }

        assertTrue(accepted)
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertNotNull(executedThread.get())
        assertTrue(executedThread.get() !== callerThread)
        assertEquals("appactor-video-release", executedThread.get()?.name)

        MediaPlayerReleaseDispatcher.executorOverride = Executor {
            throw RejectedExecutionException("shutting down")
        }
        assertFalse(MediaPlayerReleaseDispatcher.dispatch { })
    }

    @Test
    fun `extractFlowMedia orders firstPaint, orderedRemaining, and videos by screen and carousel defaultPage`() {
        val flowJson = """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "test",
              "minSdkVersion": "0.0.1",
              "id": "staged_plan_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "s0",
              "screens": [
                {
                  "type": "Screen",
                  "id": "s0",
                  "body": {
                    "type": "Stack",
                    "backgroundImage": "https://cdn.example.com/s0-bg.png",
                    "children": [
                      { "type": "Image", "source": "https://cdn.example.com/s0-logo.png" },
                      {
                        "type": "Carousel",
                        "defaultPage": 1,
                        "children": [
                          { "type": "Page", "child": { "type": "Image", "source": "https://cdn.example.com/c-p0.png" } },
                          {
                            "type": "Page",
                            "child": {
                              "type": "Stack",
                              "children": [
                                { "type": "Image", "source": "https://cdn.example.com/c-p1.png" },
                                { "type": "Image", "source": "https://cdn.example.com/s0-bg.png" }
                              ]
                            }
                          },
                          { "type": "Page", "child": { "type": "Image", "source": "https://cdn.example.com/c-p2.png" } }
                        ]
                      },
                      { "type": "Video", "source": "https://cdn.example.com/s0.mp4" }
                    ]
                  }
                },
                {
                  "type": "Screen",
                  "id": "s1",
                  "body": {
                    "type": "Stack",
                    "children": [
                      { "type": "Image", "source": "https://cdn.example.com/s1.png" },
                      { "type": "Image", "source": "https://cdn.example.com/c-p0.png" },
                      { "type": "Video", "source": "https://cdn.example.com/s1.mp4" },
                      { "type": "Video", "source": "https://cdn.example.com/s0.mp4" }
                    ]
                  }
                },
                {
                  "type": "Screen",
                  "id": "s2",
                  "body": {
                    "type": "Stack",
                    "children": [
                      { "type": "Image", "source": "https://cdn.example.com/s2.png" },
                      { "type": "Video", "source": "https://cdn.example.com/s2.mp4" }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val plan = ScreenMediaPreloader.extractFlowMedia(ResolvedFlowDecoder.decode(flowJson))
        assertEquals(
            listOf(
                "https://cdn.example.com/s0-bg.png",
                "https://cdn.example.com/s0-logo.png",
                "https://cdn.example.com/c-p1.png",
            ),
            plan.firstPaintImageUrls,
        )
        assertEquals(
            listOf(
                "https://cdn.example.com/c-p0.png",
                "https://cdn.example.com/c-p2.png",
            ),
            plan.entrySecondaryImageUrls,
        )
        assertEquals(
            listOf(
                "https://cdn.example.com/s1.png",
                "https://cdn.example.com/s2.png",
            ),
            plan.trailingImageUrls,
        )
        assertEquals(
            listOf(
                "https://cdn.example.com/c-p0.png",
                "https://cdn.example.com/c-p2.png",
                "https://cdn.example.com/s1.png",
                "https://cdn.example.com/s2.png",
            ),
            plan.orderedRemainingImageUrls,
        )
        assertEquals(plan.firstPaintImageUrls + plan.entrySecondaryImageUrls, plan.entryImageUrls)
        assertEquals(
            listOf(
                "https://cdn.example.com/s0.mp4",
                "https://cdn.example.com/s1.mp4",
                "https://cdn.example.com/s2.mp4",
            ),
            plan.videoUrls,
        )
    }

    @Test
    fun `warmPriorityFlow and warmFlowAllMedia gate Phase 2 dual ordered lanes behind firstPaintImageUrls`() = runBlocking {
        val pngBytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D,
        )
        val validMp4 = makeFakeMp4(totalBytes = 128)
        val events = Collections.synchronizedList(ArrayList<String>())
        val firstPaintStarted = CountDownLatch(2)
        val releaseFirstPaint = CountDownLatch(1)
        val phase2ImageStarted = CountDownLatch(2)
        val phase2VideoStarted = CountDownLatch(1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                events.add("start:$path")
                when (path) {
                    "/s0-bg.png", "/s0-p0.png" -> {
                        firstPaintStarted.countDown()
                        releaseFirstPaint.await(10, TimeUnit.SECONDS)
                    }
                    "/s0-p1.png", "/s1.png" -> phase2ImageStarted.countDown()
                    "/s1.mp4" -> phase2VideoStarted.countDown()
                }
                events.add("end:$path")
                return if (path.endsWith(".mp4")) {
                    MockResponse().setResponseCode(200).setHeader("Content-Type", "video/mp4").setBody(Buffer().write(validMp4))
                } else {
                    MockResponse().setResponseCode(200).setHeader("Content-Type", "image/png").setBody(Buffer().write(pngBytes))
                }
            }
        }

        val fakeBitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val imageLoaderA = ScreenImageLoader(
            httpClient = OkHttpClient(),
            allowInsecureLocalhost = true,
            bitmapDecoder = { _, _, _ -> fakeBitmap },
        )
        val videoCacheA = ScreenVideoCache(
            cacheDir = File(tempDir, "phase2_videos_a"),
            httpClient = ScreenVideoCache.createVideoOkHttpClient(allowInsecureLocalhost = true),
            allowInsecureLocalhost = true,
        )

        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "test",
              "minSdkVersion": "0.0.1",
              "id": "two_phase_priority_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "s0",
              "screens": [
                {
                  "type": "Screen",
                  "id": "s0",
                  "body": {
                    "type": "Stack",
                    "backgroundImage": "$baseUrl/s0-bg.png",
                    "children": [
                      {
                        "type": "Carousel",
                        "children": [
                          { "type": "Page", "child": { "type": "Image", "source": "$baseUrl/s0-p0.png" } },
                          { "type": "Page", "child": { "type": "Image", "source": "$baseUrl/s0-p1.png" } }
                        ]
                      }
                    ]
                  }
                },
                {
                  "type": "Screen",
                  "id": "s1",
                  "body": {
                    "type": "Stack",
                    "children": [
                      { "type": "Image", "source": "$baseUrl/s1.png" },
                      { "type": "Video", "source": "$baseUrl/s1.mp4" }
                    ]
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val continuationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val p0Started = CountDownLatch(1)
        val releaseP0 = CountDownLatch(1)
        val allPhase2Started = CountDownLatch(2)
        try {
            val warmJob = async(Dispatchers.Default) {
                ScreenMediaPreloader.warmPriorityFlow(
                    flow = flow,
                    imageLoader = imageLoaderA,
                    videoCache = videoCacheA,
                    reduceMotion = false,
                    allowInsecureLocalhost = true,
                    budgetMs = 5_000L,
                    continuationScope = continuationScope,
                )
            }
            assertTrue(firstPaintStarted.await(2, TimeUnit.SECONDS))
            Thread.sleep(60)
            synchronized(events) {
                assertFalse(events.any { it == "start:/s0-p1.png" || it == "start:/s1.png" || it == "start:/s1.mp4" })
            }

            releaseFirstPaint.countDown()
            assertTrue(phase2ImageStarted.await(2, TimeUnit.SECONDS))
            assertTrue(phase2VideoStarted.await(2, TimeUnit.SECONDS))
            val cont = withTimeoutOrNull(2_000L) { warmJob.await() }
            withTimeoutOrNull(2_000L) { cont?.join() }

            synchronized(events) {
                assertTrue(events.indexOf("end:/s0-bg.png") < events.indexOf("start:/s0-p1.png"))
                assertTrue(events.indexOf("end:/s0-p0.png") < events.indexOf("start:/s0-p1.png"))
                assertTrue(events.indexOf("end:/s0-bg.png") < events.indexOf("start:/s1.mp4"))
                assertTrue(events.indexOf("end:/s0-p0.png") < events.indexOf("start:/s1.mp4"))
            }

            // warmFlowAllMedia enforces the same Phase 1 gate before dual Phase 2 lanes start.
            val allEvents = Collections.synchronizedList(ArrayList<String>())
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    allEvents.add("start:$path")
                    when (path) {
                        "/s0-p0.png" -> {
                            p0Started.countDown()
                            releaseP0.await(10, TimeUnit.SECONDS)
                        }
                        "/s0-p1.png", "/s1.mp4" -> allPhase2Started.countDown()
                    }
                    allEvents.add("end:$path")
                    return if (path.endsWith(".mp4")) {
                        MockResponse().setResponseCode(200).setHeader("Content-Type", "video/mp4").setBody(Buffer().write(validMp4))
                    } else {
                        MockResponse().setResponseCode(200).setHeader("Content-Type", "image/png").setBody(Buffer().write(pngBytes))
                    }
                }
            }

            val imageLoaderB = ScreenImageLoader(
                httpClient = OkHttpClient(),
                allowInsecureLocalhost = true,
                bitmapDecoder = { _, _, _ -> fakeBitmap },
            )
            val videoCacheB = ScreenVideoCache(
                cacheDir = File(tempDir, "phase2_videos_b"),
                httpClient = ScreenVideoCache.createVideoOkHttpClient(allowInsecureLocalhost = true),
                allowInsecureLocalhost = true,
            )

            val allJob = launch(Dispatchers.Default) {
                ScreenMediaPreloader.warmFlowAllMedia(
                    flow = flow,
                    imageLoader = imageLoaderB,
                    videoCache = videoCacheB,
                    reduceMotion = false,
                    allowInsecureLocalhost = true,
                    priority = ScreenVideoCache.Priority.HIGH,
                )
            }
            assertTrue(p0Started.await(2, TimeUnit.SECONDS))
            Thread.sleep(60)
            synchronized(allEvents) {
                assertFalse(allEvents.any { it == "start:/s0-p1.png" || it == "start:/s1.png" || it == "start:/s1.mp4" })
            }

            releaseP0.countDown()
            assertTrue(allPhase2Started.await(2, TimeUnit.SECONDS))
            withTimeoutOrNull(2_000L) { allJob.join() }
            assertTrue(allJob.isCompleted)

            synchronized(allEvents) {
                assertTrue(allEvents.indexOf("end:/s0-p0.png") < allEvents.indexOf("start:/s0-p1.png"))
                assertTrue(allEvents.indexOf("end:/s0-p0.png") < allEvents.indexOf("start:/s1.mp4"))
            }
        } finally {
            releaseFirstPaint.countDown()
            releaseP0.countDown()
            continuationScope.cancel()
        }
    }

    @Test
    fun `ScreenImageLoader coalesces bucketed load onto active prefetch download`() = runBlocking {
        val pngBytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D,
        )
        val requestStarted = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestStarted.countDown()
                releaseResponse.await(10, TimeUnit.SECONDS)
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "image/png")
                    .setBody(Buffer().write(pngBytes))
            }
        }

        val fakeBitmap = Bitmap.createBitmap(1024, 1024, Bitmap.Config.ARGB_8888)
        val loader = ScreenImageLoader(
            httpClient = OkHttpClient(),
            allowInsecureLocalhost = true,
            bitmapDecoder = { _, _, _ -> fakeBitmap },
        )
        val url = "$baseUrl/hero.png"
        try {
            val prefetchJob = launch(Dispatchers.Default) {
                loader.prefetch(listOf(url))
            }
            assertTrue(requestStarted.await(2, TimeUnit.SECONDS))

            val bucketedLoad = async(Dispatchers.Default) {
                loader.load(url, 800, 800)
            }
            Thread.sleep(60)
            assertEquals(1, server.requestCount)

            releaseResponse.countDown()
            val bmp = withTimeoutOrNull(2_000L) { bucketedLoad.await() }
            withTimeoutOrNull(2_000L) { prefetchJob.join() }

            assertNotNull(bmp)
            assertEquals(1, server.requestCount)
            val syncHit = loader.cachedSync(url, 800, 800)
            assertNotNull(syncHit)
            assertTrue(syncHit!!.second)
        } finally {
            releaseResponse.countDown()
        }
    }

    @Test
    fun `warmPriorityFlow leaves Phase 1 running past budgetMs and keeps Phase 2 gated until it finishes`() = runBlocking {
        val pngBytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D,
        )
        val validMp4 = makeFakeMp4(totalBytes = 128)
        val events = Collections.synchronizedList(ArrayList<String>())
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val firstRequests = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                events.add("start:$path")
                if (path == "/first.png") {
                    firstRequests.incrementAndGet()
                    firstStarted.countDown()
                    releaseFirst.await(10, TimeUnit.SECONDS)
                }
                events.add("end:$path")
                return if (path.endsWith(".mp4")) {
                    MockResponse().setResponseCode(200).setHeader("Content-Type", "video/mp4").setBody(Buffer().write(validMp4))
                } else {
                    MockResponse().setResponseCode(200).setHeader("Content-Type", "image/png").setBody(Buffer().write(pngBytes))
                }
            }
        }

        val fakeBitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val imageLoader = ScreenImageLoader(
            httpClient = OkHttpClient(),
            allowInsecureLocalhost = true,
            bitmapDecoder = { _, _, _ -> fakeBitmap },
        )
        val videoCache = ScreenVideoCache(
            cacheDir = File(tempDir, "phase1_budget_videos"),
            httpClient = ScreenVideoCache.createVideoOkHttpClient(allowInsecureLocalhost = true),
            allowInsecureLocalhost = true,
        )
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "test",
              "minSdkVersion": "0.0.1",
              "id": "phase1_budget_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "s0",
              "screens": [
                {
                  "type": "Screen",
                  "id": "s0",
                  "body": {
                    "type": "Stack",
                    "children": [
                      { "type": "Image", "source": "$baseUrl/first.png" }
                    ]
                  }
                },
                {
                  "type": "Screen",
                  "id": "s1",
                  "body": {
                    "type": "Stack",
                    "children": [
                      { "type": "Image", "source": "$baseUrl/s1.png" },
                      { "type": "Video", "source": "$baseUrl/v1.mp4" }
                    ]
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val continuationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val foreground = async(Dispatchers.Default) {
                ScreenMediaPreloader.warmPriorityFlow(
                    flow = flow,
                    imageLoader = imageLoader,
                    videoCache = videoCache,
                    reduceMotion = false,
                    allowInsecureLocalhost = true,
                    budgetMs = 80L,
                    continuationScope = continuationScope,
                )
            }
            assertTrue(firstStarted.await(2, TimeUnit.SECONDS))

            val continuationJob = withTimeoutOrNull(2_000L) { foreground.await() }
            assertNotNull("Expected warmPriorityFlow to return continuationJob on budget timeout", continuationJob)
            assertTrue("Expected Phase 1 continuationJob to stay active after budgetMs", continuationJob!!.isActive)

            Thread.sleep(60)
            synchronized(events) {
                assertFalse(
                    "Phase 2 must wait until Phase 1 finishes even after budgetMs expires",
                    events.any { it == "start:/s1.png" || it == "start:/v1.mp4" },
                )
            }

            releaseFirst.countDown()
            assertNotNull(withTimeoutOrNull(3_000L) { continuationJob.join() })
            assertFalse("Phase 1 continuationJob must complete without cancellation", continuationJob.isCancelled)
            assertEquals(1, firstRequests.get())
            assertNotNull(imageLoader.cachedSync("$baseUrl/first.png", 0, 0))
            assertNotNull(imageLoader.cachedSync("$baseUrl/s1.png", 0, 0))
            assertNotNull(videoCache.cachedFile("$baseUrl/v1.mp4"))
            synchronized(events) {
                assertTrue(events.indexOf("end:/first.png") < events.indexOf("start:/s1.png"))
                assertTrue(events.indexOf("end:/first.png") < events.indexOf("start:/v1.mp4"))
            }
        } finally {
            releaseFirst.countDown()
            continuationScope.cancel()
        }
    }

    @Test
    fun `warmPriorityFlow awaits entrySecondaryImageUrls and completes them before starting trailingImageUrls`() = runBlocking {
        val pngBytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D,
        )
        val events = Collections.synchronizedList(ArrayList<String>())
        val p1Started = CountDownLatch(1)
        val releaseP1 = CountDownLatch(1)
        val p1Ended = AtomicBoolean(false)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                events.add("start:$path")
                if (path == "/p1.png") {
                    p1Started.countDown()
                    releaseP1.await(10, TimeUnit.SECONDS)
                    p1Ended.set(true)
                }
                events.add("end:$path")
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "image/png")
                    .setBody(Buffer().write(pngBytes))
            }
        }

        val fakeBitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val imageLoader = ScreenImageLoader(
            httpClient = OkHttpClient(),
            allowInsecureLocalhost = true,
            bitmapDecoder = { _, _, _ -> fakeBitmap },
        )
        val videoCache = ScreenVideoCache(
            cacheDir = File(tempDir, "entry_secondary_videos"),
            httpClient = ScreenVideoCache.createVideoOkHttpClient(allowInsecureLocalhost = true),
            allowInsecureLocalhost = true,
        )
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "test",
              "minSdkVersion": "0.0.1",
              "id": "entry_secondary_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "s0",
              "screens": [
                {
                  "type": "Screen",
                  "id": "s0",
                  "body": {
                    "type": "Carousel",
                    "children": [
                      { "type": "Page", "child": { "type": "Image", "source": "$baseUrl/p0.png" } },
                      { "type": "Page", "child": { "type": "Image", "source": "$baseUrl/p1.png" } }
                    ]
                  }
                },
                {
                  "type": "Screen",
                  "id": "s1",
                  "body": {
                    "type": "Stack",
                    "children": [
                      { "type": "Image", "source": "$baseUrl/s1.png" }
                    ]
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val continuationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val foreground = async(Dispatchers.Default) {
                ScreenMediaPreloader.warmPriorityFlow(
                    flow = flow,
                    imageLoader = imageLoader,
                    videoCache = videoCache,
                    reduceMotion = false,
                    allowInsecureLocalhost = true,
                    budgetMs = 5_000L,
                    continuationScope = continuationScope,
                )
            }
            assertTrue(p1Started.await(2, TimeUnit.SECONDS))
            Thread.sleep(60)
            assertFalse("Expected warmPriorityFlow to await entrySecondaryImageUrls", foreground.isCompleted)
            synchronized(events) {
                assertFalse(
                    "trailingImageUrls must not start before entrySecondaryImageUrls complete",
                    events.any { it == "start:/s1.png" },
                )
            }

            releaseP1.countDown()
            val continuationJob = withTimeoutOrNull(2_000L) { foreground.await() }
            assertTrue("Expected p1.png to finish before warmPriorityFlow returned", p1Ended.get())
            assertNotNull(continuationJob)
            assertNotNull(withTimeoutOrNull(2_000L) { continuationJob!!.join() })
            synchronized(events) {
                assertTrue(events.indexOf("end:/p1.png") >= 0)
                assertTrue(events.indexOf("start:/s1.png") >= 0)
                assertTrue(events.indexOf("end:/p1.png") < events.indexOf("start:/s1.png"))
            }
        } finally {
            releaseP1.countDown()
            continuationScope.cancel()
        }
    }

    private fun makeFakeMp4(totalBytes: Int): ByteArray {
        val data = ByteArray(totalBytes) { (it % 127).toByte() }
        data[0] = 0x00
        data[1] = 0x00
        data[2] = 0x00
        data[3] = 0x18
        data[4] = 'f'.code.toByte()
        data[5] = 't'.code.toByte()
        data[6] = 'y'.code.toByte()
        data[7] = 'p'.code.toByte()
        return data
    }
}
