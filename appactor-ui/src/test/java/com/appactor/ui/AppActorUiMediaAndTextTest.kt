package com.appactor.ui

import android.graphics.Bitmap
import android.media.ExifInterface
import android.provider.Settings
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.sp
import androidx.core.graphics.PathParser
import androidx.core.view.allViews
import androidx.test.core.app.ApplicationProvider
import com.appactor.screens.FlowStateStore
import com.appactor.screens.ResolvedFlowDecoder
import com.appactor.screens.ScreenNode
import com.appactor.screens.ScreenTextDirection
import com.appactor.screens.StoreWordForms
import com.appactor.screens.StoreWords
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import android.os.Looper
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Pattern
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppActorUiMediaAndTextTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        resetStaleAndroidUiDispatcherFlags()
        IconPathCache.clear()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        IconPathCache.clear()
    }

    @Test
    fun `all 210 Tabler glyphs from icons xml parse cleanly via AndroidX PathParser`() {
        val stream = javaClass.classLoader?.getResourceAsStream("fixtures/icons.xml")
        assertNotNull("Expected test resource fixtures/icons.xml", stream)

        val doc = stream!!.use {
            DocumentBuilderFactory.newInstance()
                .newDocumentBuilder()
                .parse(it)
        }
        val glyphs = doc.getElementsByTagName("Glyph")
        assertEquals("Expected exactly 210 Tabler glyphs in icons.xml", 210, glyphs.length)

        var parsedCount = 0
        var dotGlyphCount = 0
        var arcCommandCount = 0
        val arcPattern = Pattern.compile("[Aa]")

        for (index in 0 until glyphs.length) {
            val elem = glyphs.item(index) as org.w3c.dom.Element
            val name = elem.getAttribute("name")
            val pathData = elem.getAttribute("path")
            assertTrue("Glyph '$name' has empty path", pathData.isNotBlank())
            if (pathData.contains(".01")) dotGlyphCount += 1
            val matcher = arcPattern.matcher(pathData)
            while (matcher.find()) arcCommandCount += 1

            val androidPath = PathParser.createPathFromPathData(pathData)
            assertNotNull("PathParser returned null path for '$name'", androidPath)
            assertFalse("Android Path was empty for '$name'", androidPath!!.isEmpty)

            val cached = IconPathCache.getOrParse(pathData)
            assertNotNull("IconPathCache failed to parse '$name'", cached)
            parsedCount += 1
        }

        assertEquals(210, parsedCount)
        assertTrue("Expected dot (.01) glyphs to be tested, found $dotGlyphCount", dotGlyphCount > 0)
        assertTrue("Expected SVG arc commands to be tested, found $arcCommandCount", arcCommandCount > 0)
        println("Tabler PathParser verification: $parsedCount/210 glyphs parsed ($arcCommandCount arc commands, $dotGlyphCount .01-dot glyphs).")
        assertNull(IconPathCache.getOrParse(""))
    }

    @Test
    fun `text segments, StoreWords, fallbackText, locale casing, RichText spans, and TimelineItem drawnFor match contract`() {
        val trWords = StoreWords(
            plural = "one",
            digits = "0123456789",
            day = StoreWordForms(bare = "gün", one = "{count} gün", other = "{count} gün"),
            week = StoreWordForms(bare = "hafta", one = "{count} hafta", other = "{count} hafta"),
            month = StoreWordForms(bare = "ay", one = "{count} ay", other = "{count} ay"),
            year = StoreWordForms(bare = "yıl", one = "{count} yıl", other = "{count} yıl"),
            date = listOf(
                "{day} Ocak", "{day} Şubat", "{day} Mart", "{day} Nisan", "{day} Mayıs", "{day} Haziran",
                "{day} Temmuz", "{day} Ağustos", "{day} Eylül", "{day} Ekim", "{day} Kasım", "{day} Aralık",
            ),
            free = "ücretsiz",
            percent = "%{value}",
            pricePerPeriod = "{price} / {period}",
        )
        val trialPkg = ScreenPackageSummary(
            lookupKey = "annual_trial",
            displayName = "Yıllık Pro",
            priceString = "₺499,00",
            currencyCode = "TRY",
            currencySymbol = "₺",
            periodUnit = "year",
            periodCount = 1,
            pricePerMonthString = "₺41,58",
            introFreeTrialUnit = "month",
            introFreeTrialCount = 1,
            savingsPercent = 29,
            comparePriceString = "₺708,00",
            isTrial = true,
        )
        val plainPkg = ScreenPackageSummary(
            lookupKey = "annual_plain",
            displayName = "Yıllık",
            priceString = "₺499,00",
            currencyCode = "TRY",
            currencySymbol = "₺",
            periodUnit = "year",
            periodCount = 1,
            isTrial = false,
            hasIntroOffer = false,
        )
        val packages = mapOf("annual_trial" to trialPkg, "annual_plain" to plainPkg)
        val jan31 = LocalDate.of(2026, 1, 31)

        // Month-end clamp matches offerEndOf: Jan 31 + 1 month -> Feb 28.
        val textNode = ScreenNode(
            type = "Text",
            properties = Json.parseToJsonElement(
                """
                {
                  "text": [
                    { "type": "variable", "name": "offerPeriod", "package": null },
                    { "type": "literal", "value": " " },
                    { "type": "variable", "name": "offerPrice", "package": null },
                    { "type": "literal", "value": " · bitiş " },
                    { "type": "variable", "name": "offerEndDate", "package": null },
                    { "type": "literal", "value": " · " },
                    { "type": "variable", "name": "discount", "package": null },
                    { "type": "literal", "value": " · " },
                    { "type": "variable", "name": "pricePerPeriod", "package": null }
                  ],
                  "fallbackText": [
                    { "type": "literal", "value": "Satın al: " },
                    { "type": "variable", "name": "price", "package": null }
                  ]
                }
                """.trimIndent(),
            ).jsonObject,
        )

        val trialResult = TextSegmentResolver.resolveDrawnText(
            node = textNode,
            storeWords = trWords,
            packages = packages,
            selectedPackageKey = "annual_trial",
            fieldLookup = { null },
            today = jan31,
        )
        assertNotNull(trialResult)
        assertFalse(trialResult!!.usedFallback)
        assertEquals("1 ay ücretsiz · bitiş 28 Şubat · %29 · ₺499,00 / yıl", trialResult.value)

        // Without offer -> fallbackText draws cleanly.
        val plainResult = TextSegmentResolver.resolveDrawnText(
            node = textNode,
            storeWords = trWords,
            packages = packages,
            selectedPackageKey = "annual_plain",
            fieldLookup = { null },
            today = jan31,
        )
        assertNotNull(plainResult)
        assertTrue(plainResult!!.usedFallback)
        assertEquals("Satın al: ₺499,00", plainResult.value)

        // Locale-specific casing uses screen language ("tr"), NOT device default.
        assertEquals("İNDİRİM", TextSegmentResolver.applyTextCase("indirim", "uppercase", "tr"))
        assertEquals("ısparta", TextSegmentResolver.applyTextCase("ISPARTA", "lowercase", "tr"))
        assertEquals("TRIAL", TextSegmentResolver.applyTextCase("trial", "uppercase", "en-US"))

        // RichText skipMissingFields keeps literal spans when {field.name} is empty; HTTPS check rejects http/javascript.
        val spanResolved = TextSegmentResolver.resolveSegments(
            segmentsElement = Json.parseToJsonElement(
                """[{ "type": "literal", "value": "Merhaba " }, { "type": "field", "name": "isim" }, { "type": "literal", "value": "!" }]""",
            ),
            storeWords = trWords,
            packages = packages,
            selectedPackageKey = null,
            fieldLookup = { "   " },
            skipMissingFields = true,
        )
        assertEquals("Merhaba !", spanResolved)
        assertTrue(TextSegmentResolver.isSafeHttpsUrl("https://appactor.io/terms"))
        assertFalse(TextSegmentResolver.isSafeHttpsUrl("http://appactor.io/terms"))
        assertFalse(TextSegmentResolver.isSafeHttpsUrl("javascript:alert(1)"))

        // TimelineItem.drawnFor: null selectedPackage hides BOTH offer and noOffer items.
        val timelineItems = listOf(
            ScreenNode(type = "TimelineItem", child = ScreenNode(type = "Text"), properties = Json.parseToJsonElement("""{"drawnFor":null}""").jsonObject),
            ScreenNode(type = "TimelineItem", child = ScreenNode(type = "Text"), properties = Json.parseToJsonElement("""{"drawnFor":"offer"}""").jsonObject),
            ScreenNode(type = "TimelineItem", child = ScreenNode(type = "Text"), properties = Json.parseToJsonElement("""{"drawnFor":"noOffer"}""").jsonObject),
        )
        assertEquals(listOf(0), filterVisibleTimelineItems(timelineItems, selectedPackage = null, storeWords = trWords).map { it.first })
        assertEquals(listOf(0, 1), filterVisibleTimelineItems(timelineItems, selectedPackage = trialPkg, storeWords = trWords).map { it.first })
        assertEquals(listOf(0, 2), filterVisibleTimelineItems(timelineItems, selectedPackage = plainPkg, storeWords = trWords).map { it.first })
        assertFalse(PackageVariableResolver.isTimelineItemVisible("unknownValue", trialPkg, trWords))
    }

    @Test
    fun `image loader rejects GIF by extension MIME and magic bytes, computes inSampleSize, caches and deduplicates`() = runBlocking {
        val requests = AtomicInteger(0)
        val slowStartLatch = CountDownLatch(1)
        val pngBytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D,
        )
        val gif89aBytes = "GIF89a\u0001\u0000\u0001\u0000".toByteArray(Charsets.ISO_8859_1)
        val gif87aBytes = "GIF87a\u0001\u0000\u0001\u0000".toByteArray(Charsets.ISO_8859_1)
        assertTrue(ScreenImageLoader.isGifMagicBytes(gif89aBytes))
        assertTrue(ScreenImageLoader.isGifMagicBytes(gif87aBytes))
        assertFalse(ScreenImageLoader.isGifMagicBytes(pngBytes))
        assertTrue(ScreenImageLoader.hasGifExtension("https://cdn.example.com/hero.GIF?v=2#top"))
        assertTrue(ScreenImageLoader.isGifMimeType("image/gif; charset=binary"))

        // Downsampling math: 2048x1024 -> 512x256 => inSampleSize 4; 4000x3000 -> 400x300 => 8.
        assertEquals(4, ScreenImageLoader.computeInSampleSize(2048, 1024, 512, 256))
        assertEquals(8, ScreenImageLoader.computeInSampleSize(4000, 3000, 400, 300))
        assertEquals(1, ScreenImageLoader.computeInSampleSize(300, 200, 600, 400))
        // Pixel ceiling: 8064x6048 (~48.8M px) with huge target still caps below 4M px (inSampleSize 4 -> 2016x1512).
        assertEquals(4, ScreenImageLoader.computeInSampleSize(8064, 6048, 8064, 6048))
        // Unbounded scroll height/width scales from the bounded dimension instead of staying at 1.
        assertEquals(2, ScreenImageLoader.computeInSampleSize(4000, 1200, 1080, 0))
        assertEquals(2, ScreenImageLoader.computeInSampleSize(1200, 4000, 0, 1080))
        assertEquals(4, ScreenImageLoader.computeInSampleSize(8064, 6048, 1080, 0))

        val decodedCount = AtomicInteger(0)
        val fakeBitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.incrementAndGet()
                return when (request.path) {
                    "/mime-gif" -> MockResponse()
                        .setHeader("Content-Type", "image/gif")
                        .setBody(Buffer().write(pngBytes))
                    "/magic-gif" -> MockResponse()
                        .setHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(gif89aBytes))
                    "/valid.png" -> {
                        slowStartLatch.countDown()
                        Thread.sleep(300)
                        MockResponse()
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(pngBytes))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val loader = ScreenImageLoader(
            httpClient = OkHttpClient(),
            allowInsecureLocalhost = true,
            bitmapDecoder = { _, _, _ ->
                decodedCount.incrementAndGet()
                fakeBitmap
            },
        )
        val baseUrl = server.url("/").toString().trimEnd('/')

        // 1. .gif extension rejected before network call.
        assertNull(loader.load("$baseUrl/anim.gif"))
        assertEquals(0, requests.get())

        // 2. image/gif MIME rejected without decoding.
        assertNull(loader.load("$baseUrl/mime-gif"))
        assertEquals(0, decodedCount.get())

        // 3. GIF89a magic bytes disguised as image/png rejected without decoding.
        assertNull(loader.load("$baseUrl/magic-gif"))
        assertEquals(0, decodedCount.get())

        // 4. Concurrent in-flight deduplication + cancelling one waiter keeps the other alive.
        val requestsBeforeValid = requests.get()
        val waiterA = async(Dispatchers.Default) { loader.load("$baseUrl/valid.png", 128, 128) }
        assertTrue(slowStartLatch.await(2, TimeUnit.SECONDS))
        val waiterB = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { loader.load("$baseUrl/valid.png", 128, 128) }
        delay(50)
        waiterA.cancel()
        val bmpB = waiterB.await()
        assertNotNull(bmpB)
        assertEquals(requestsBeforeValid + 1, requests.get())
        assertEquals(1, decodedCount.get())

        // 5. Subsequent call hits memory cache (0 new HTTP calls).
        val cached = loader.load("$baseUrl/valid.png", 128, 128)
        assertNotNull(cached)
        assertEquals(requestsBeforeValid + 1, requests.get())
        assertEquals(1, decodedCount.get())
    }

    @Test
    fun `image loader returns null on mid-body IOException and validates redirect hops`() = runBlocking {
        val pngBytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D,
        )
        val gifHits = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/disconnect.png" -> MockResponse()
                    .setHeader("Content-Type", "image/png")
                    .setHeader("Content-Length", "4096")
                    .setBody(Buffer().write(pngBytes))
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                "/redir-gif" -> MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "/target.gif")
                "/target.gif" -> {
                    gifHits.incrementAndGet()
                    MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(pngBytes))
                }
                "/redir-bad-host" -> MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "http://169.254.169.254/latest.png")
                "/redir-ok" -> MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "/ok.png")
                "/ok.png" -> MockResponse()
                    .setHeader("Content-Type", "image/png")
                    .setBody(Buffer().write(pngBytes))
                else -> MockResponse().setResponseCode(404)
            }
        }

        val client = ScreenImageLoader.createImageOkHttpClient(cache = null, allowInsecureLocalhost = true)
        assertFalse(client.followSslRedirects)
        val fakeBitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val loader = ScreenImageLoader(
            httpClient = client,
            allowInsecureLocalhost = true,
            bitmapDecoder = { _, _, _ -> fakeBitmap },
        )
        val baseUrl = server.url("/").toString().trimEnd('/')

        assertNull(loader.load("$baseUrl/disconnect.png", 128, 128))
        assertNull(loader.load("$baseUrl/redir-gif", 128, 128))
        assertEquals(0, gifHits.get())
        assertNull(loader.load("$baseUrl/redir-bad-host", 128, 128))
        assertNotNull(loader.load("$baseUrl/redir-ok", 128, 128))
    }

    @Test
    fun `stretch Grid containing Image without fixed height or aspectRatio renders without crash`() {
        val gridNode = ScreenNode(
            type = "Grid",
            properties = Json.parseToJsonElement(
                """
                {
                  "columns": 2,
                  "crossAxisAlignment": "stretch",
                  "cornerRadius": 12,
                  "background": { "image": { "source": "https://cdn.appactor.io/bg.png", "contentMode": "cover" } }
                }
                """.trimIndent(),
            ).jsonObject,
            children = listOf(
                ScreenNode(
                    type = "Image",
                    properties = Json.parseToJsonElement(
                        """{ "source": "https://cdn.appactor.io/photo.png", "contentMode": "cover" }""",
                    ).jsonObject,
                ),
                ScreenNode(
                    type = "Icon",
                    properties = Json.parseToJsonElement(
                        """{ "path": "M5 12l5 5l10 -10", "offset": { "x": 4, "y": -2 } }""",
                    ).jsonObject,
                ),
            ),
        )

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            StandaloneNodePreview(
                node = gridNode,
                direction = ScreenTextDirection.LTR,
                isDark = false,
                stateStore = FlowStateStore(),
                actionRouter = null,
                reduceMotionOverride = true,
            )
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val decor = controller.get().window.decorView
        val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.AT_MOST)
        decor.measure(wSpec, hSpec)
        decor.layout(0, 0, 1080, decor.measuredHeight)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals(FontFamily.Serif, resolveFontFamily("Georgia", null))
        assertEquals(FontFamily.Monospace, resolveFontFamily(null, "monospaced"))
        assertTrue(isRectVisibleInViewport(Rect(0f, 100f, 400f, 300f), 1080, 1920))
        assertFalse(isRectVisibleInViewport(Rect(0f, 0f, 400f, 0f), 1080, 1920))
        assertFalse(isRectVisibleInViewport(Rect(0f, 2000f, 400f, 2200f), 1080, 1920))
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, java.util.concurrent.TimeUnit.MILLISECONDS)
        controller.pause().stop().destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    @Test
    fun `inactive and offscreen videos release their texture player`() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val source = "https://example.com/clip.mp4"
        val cache = activity.cacheDir.resolve(ScreenVideoCache.CACHE_DIR_NAME).apply { mkdirs() }
        val file = cache.resolve(ScreenVideoCache.fileNameFor(source))
        file.writeBytes(byteArrayOf(1))
        val active = androidx.compose.runtime.mutableStateOf(true)
        val visible = androidx.compose.runtime.mutableStateOf(true)
        val node = ScreenNode(type = "Video", properties = Json.parseToJsonElement(
            """{"source":"$source","width":100,"height":100}""",
        ).jsonObject)
        val decor = activity.window.decorView
        fun playerCount(): Int {
            Snapshot.sendApplyNotifications()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(64, TimeUnit.MILLISECONDS)
            return decor.allViews.count { it is android.view.TextureView }
        }
        try {
            activity.setContent {
                CompositionLocalProvider(LocalContentActive provides active.value) {
                    AppActorUI.AppActorNodePreview(
                        node, modifier = Modifier.offset(x = if (visible.value) 0.dp else 5000.dp), reduceMotion = false,
                    )
                }
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (playerCount() == 0 && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals(1, playerCount())
            active.value = false
            assertEquals(0, playerCount())
            active.value = true
            assertEquals(1, playerCount())
            visible.value = false
            assertEquals(0, playerCount())
        } finally {
            controller.pause().stop().destroy()
            file.delete()
        }
    }

    @Test
    fun `reduce motion suppresses video player creation so only poster renders`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        assertTrue(isReduceMotionEnabled(context))
        assertFalse(
            shouldCreateVideoPlayer(
                sourceUrl = "https://cdn.appactor.io/videos/demo.mp4",
                reduceMotion = isReduceMotionEnabled(context),
            ),
        )

        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        assertFalse(isReduceMotionEnabled(context))
        assertTrue(
            shouldCreateVideoPlayer(
                sourceUrl = "https://cdn.appactor.io/videos/demo.mp4",
                reduceMotion = isReduceMotionEnabled(context),
            ),
        )
        assertFalse(
            shouldCreateVideoPlayer(
                sourceUrl = "https://cdn.appactor.io/videos/animated.gif",
                reduceMotion = false,
            ),
        )
    }

    @Test
    fun `ScreenPresentationSession exposes read-only selectedPackageSummary`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b2",
              "minSdkVersion": "0.0.1",
              "id": "pkg_flow",
              "language": "tr",
              "direction": "ltr",
              "entry": "main",
              "screens": [{ "type": "Screen", "id": "main", "defaultPackage": "annual" }]
            }
            """.trimIndent(),
        )
        val summary = ScreenPackageSummary(lookupKey = "annual", priceString = "₺499,00")
        val session = ScreenPresentationSession.local(
            flow = flow,
            packages = mapOf("annual" to summary),
        )
        assertEquals(summary, session.selectedPackageSummary())
        session.selectPackage("missing")
        assertNull(session.selectedPackageSummary())
    }

    @Test
    fun `computeIntrinsicImageSize preserves aspect ratio for single-axis and unconstrained images`() {
        // Both axes explicit: fill constraints.
        assertEquals(
            IntSize(400, 300),
            computeIntrinsicImageSize(
                constraints = Constraints.fixed(400, 300),
                bitmapWidth = 800,
                bitmapHeight = 400,
                hasWidthConstraint = true,
                hasHeightConstraint = true,
                hasAspectRatio = false,
            ),
        )
        // Width-only (800x400 bitmap at 200px wide -> 200x100).
        assertEquals(
            IntSize(200, 100),
            computeIntrinsicImageSize(
                constraints = Constraints(minWidth = 200, maxWidth = 200, minHeight = 0, maxHeight = 1920),
                bitmapWidth = 800,
                bitmapHeight = 400,
                hasWidthConstraint = true,
                hasHeightConstraint = false,
                hasAspectRatio = false,
            ),
        )
        // Height-only (800x400 bitmap at 120px tall -> 240x120).
        assertEquals(
            IntSize(240, 120),
            computeIntrinsicImageSize(
                constraints = Constraints(minWidth = 0, maxWidth = 1080, minHeight = 120, maxHeight = 120),
                bitmapWidth = 800,
                bitmapHeight = 400,
                hasWidthConstraint = false,
                hasHeightConstraint = true,
                hasAspectRatio = false,
            ),
        )
        // Unconstrained clamps down proportionally instead of stretching to maxHeight.
        assertEquals(
            IntSize(500, 250),
            computeIntrinsicImageSize(
                constraints = Constraints(minWidth = 0, maxWidth = 500, minHeight = 0, maxHeight = 1920),
                bitmapWidth = 1000,
                bitmapHeight = 500,
                hasWidthConstraint = false,
                hasHeightConstraint = false,
                hasAspectRatio = false,
            ),
        )
    }

    @Test
    fun `ScreenImageLoader latestKeyByUrl serves immediate RAM cache hit across buckets and applies EXIF rotation`() = runBlocking {
        val pngBytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D,
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setHeader("Content-Type", "image/png")
                    .setBody(Buffer().write(pngBytes))
        }
        val decoded = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        val loader = ScreenImageLoader(
            httpClient = OkHttpClient(),
            allowInsecureLocalhost = true,
            bitmapDecoder = { _, _, _ -> decoded },
        )
        val url = "${server.url("/").toString().trimEnd('/')}/hero.png"
        assertNotNull(loader.load(url, 320, 320))

        // Different bucket (0x0 before onSizeChanged) hits latestKeyByUrl synchronously.
        val crossBucket = loader.cachedSync(url, 0, 0)
        assertNotNull(crossBucket)
        assertEquals(decoded, crossBucket!!.first)

        // Smaller target bucket marks hit sufficient without refetching.
        val smallerHit = loader.cachedSync(url, 128, 128)
        assertNotNull(smallerHit)
        assertTrue(smallerHit!!.second)

        // Larger target bucket renders cached bitmap immediately while signaling upgrade needed.
        val largerHit = loader.cachedSync(url, 800, 800)
        assertNotNull(largerHit)
        assertFalse(largerHit!!.second)

        loader.clearMemoryCache()
        assertNull(loader.cachedSync(url, 0, 0))

        // EXIF 90-degree rotation swaps dimensions cleanly.
        assertTrue(ScreenImageLoader.isSwappedExifOrientation(ExifInterface.ORIENTATION_ROTATE_90))
        assertFalse(ScreenImageLoader.isSwappedExifOrientation(ExifInterface.ORIENTATION_ROTATE_180))
        val landscape = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888)
        val rotated = ScreenImageLoader.applyExifOrientation(landscape, ExifInterface.ORIENTATION_ROTATE_90)
        assertEquals(20, rotated.width)
        assertEquals(40, rotated.height)
    }

    @Test
    fun `Text and RichText treat lines=0 as unlimited, scale RichText lineHeight to tallest span, and route live links via session`() {
        assertNull(resolveMaxLines(Json.parseToJsonElement("""{"lines":0}""").jsonObject))
        assertNull(resolveMaxLines(Json.parseToJsonElement("""{"lines":-3}""").jsonObject))
        assertEquals(2, resolveMaxLines(Json.parseToJsonElement("""{"lines":2}""").jsonObject))

        // Taller 30sp span drives lineHeightMultiplier=1.15 -> 34.5sp instead of 17 * 1.15 = 19.55sp.
        val computedLh = resolveRichTextLineHeight(
            props = Json.parseToJsonElement("""{"lineHeightMultiplier":1.15}""").jsonObject,
            baseFontSize = 17f,
            resolvedSpanFontSizes = listOf(14f, 30f),
        )
        assertEquals((30f * 1.15f).sp.value, computedLh.value, 1e-3f)

        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "d3-2-link",
              "minSdkVersion": "0.0.1",
              "id": "rt_link_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "main",
              "screens": [{
                "type": "Screen",
                "id": "main",
                "body": {
                  "type": "ScreenBody",
                  "child": {
                    "type": "RichText",
                    "lines": 0,
                    "lineHeightMultiplier": 1.15,
                    "spans": [
                      { "text": [{ "type": "literal", "value": "Read " }], "fontSize": 30 },
                      { "text": [{ "type": "literal", "value": "Terms" }], "link": "https://appactor.io/terms" }
                    ]
                  }
                }
              }]
            }
            """.trimIndent(),
        )
        var openedUrl: String? = null
        val registry = ScreenActionRegistry().apply {
            registerUrlOpener(
                ScreenUrlOpener { url, _, _ ->
                    openedUrl = url
                    true
                },
            )
        }
        val session = ScreenPresentationSession(
            presentationId = "rt-link",
            flow = flow,
            prepared = null,
            ownerApiKey = null,
            actionRouter = null,
            actionRegistry = registry,
        )
        val rtNode = flow.screenById("main")!!.body!!.child!!
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                RenderRichText(
                    node = rtNode,
                    context = NodeRenderContext(
                        screenId = "main",
                        path = "body.rt",
                        isDark = false,
                        stateStore = session.stateStore,
                        session = session,
                        actionRouter = null,
                    ),
                    nodeKey = "rt_1",
                    extra = Modifier,
                )
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val decor = controller.get().window.decorView
            decor.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.AT_MOST),
            )
            decor.layout(0, 0, 1080, decor.measuredHeight)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val root = findRootForTest(decor)!!
            val nodes = collectSemanticsNodes(root.semanticsOwner.unmergedRootSemanticsNode)
            val textNode = nodes.first { it.config.contains(SemanticsProperties.Text) }
            val annotated = textNode.config[SemanticsProperties.Text].first()
            val linkAnnotation = annotated.getLinkAnnotations(0, annotated.length).single().item as androidx.compose.ui.text.LinkAnnotation.Url
            linkAnnotation.linkInteractionListener!!.onClick(linkAnnotation)
            Snapshot.sendApplyNotifications()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(80, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertEquals("https://appactor.io/terms", openedUrl)
        } finally {
            Snapshot.sendApplyNotifications()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, java.util.concurrent.TimeUnit.MILLISECONDS)
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun `RichText skips LinkAnnotation when LocalNodeInteractive is false`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "d3-2-inert-link",
              "minSdkVersion": "0.0.1",
              "id": "rt_inert_link_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "main",
              "screens": [{
                "type": "Screen",
                "id": "main",
                "body": {
                  "type": "ScreenBody",
                  "child": {
                    "type": "RichText",
                    "spans": [
                      { "text": [{ "type": "literal", "value": "Read " }] },
                      { "text": [{ "type": "literal", "value": "Terms" }], "link": "https://appactor.io/terms" }
                    ]
                  }
                }
              }]
            }
            """.trimIndent(),
        )
        var openedUrl: String? = null
        val registry = ScreenActionRegistry().apply {
            registerUrlOpener(
                ScreenUrlOpener { url, _, _ ->
                    openedUrl = url
                    true
                },
            )
        }
        val session = ScreenPresentationSession(
            presentationId = "rt-inert-link",
            flow = flow,
            prepared = null,
            ownerApiKey = null,
            actionRouter = null,
            actionRegistry = registry,
        )
        val rtNode = flow.screenById("main")!!.body!!.child!!
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                CompositionLocalProvider(LocalNodeInteractive provides false) {
                    RenderRichText(
                        node = rtNode,
                        context = NodeRenderContext(
                            screenId = "main",
                            path = "body.rt",
                            isDark = false,
                            stateStore = session.stateStore,
                            session = session,
                            actionRouter = null,
                        ),
                        nodeKey = "rt_inert",
                        extra = Modifier,
                    )
                }
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val decor = controller.get().window.decorView
            decor.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.AT_MOST),
            )
            decor.layout(0, 0, 1080, decor.measuredHeight)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val root = findRootForTest(decor)!!
            val nodes = collectSemanticsNodes(root.semanticsOwner.unmergedRootSemanticsNode)
            val textNode = nodes.first { it.config.contains(SemanticsProperties.Text) }
            val annotated = textNode.config[SemanticsProperties.Text].first()
            assertEquals("Read Terms", annotated.text)
            assertTrue(annotated.getLinkAnnotations(0, annotated.length).isEmpty())
            assertNull(openedUrl)
        } finally {
            Snapshot.sendApplyNotifications()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, java.util.concurrent.TimeUnit.MILLISECONDS)
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun `stretch preserves image bounds and announces image and video poster labels once`() {
        val appContext = ApplicationProvider.getApplicationContext<android.content.Context>()
        AppActorUI.configureForTesting(context = appContext, allowInsecureLocalhost = true)
        val loader = ScreenImageLoader.shared(appContext, allowInsecureLocalhost = true)
        val squareOut = java.io.ByteArrayOutputStream()
        Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, squareOut)
        val squarePng = squareOut.toByteArray()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setHeader("Content-Type", "image/png")
                    .setBody(Buffer().write(squarePng))
        }
        val imageUrl = "${server.url("/").toString().trimEnd('/')}/square-hero.png"
        val loaded = runBlocking { loader.load(imageUrl, 0, 0) }
        assertNotNull("Expected square PNG to decode into ScreenImageLoader", loaded)

        val columnNode = ScreenNode(
            type = "Column",
            properties = Json.parseToJsonElement(
                """{ "crossAxisAlignment": "stretch" }""",
            ).jsonObject,
            children = listOf(
                ScreenNode(
                    type = "Image",
                    properties = Json.parseToJsonElement(
                        """{ "source": "$imageUrl", "height": 180, "contentMode": "cover", "accessibilityLabel": "Hero" }""",
                    ).jsonObject,
                ),
                ScreenNode(
                    type = "Video",
                    properties = Json.parseToJsonElement(
                        """{ "poster": "$imageUrl", "height": 120, "accessibilityLabel": "Poster" }""",
                    ).jsonObject,
                ),
            ),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    StandaloneNodePreview(
                        node = columnNode,
                        direction = ScreenTextDirection.LTR,
                        isDark = false,
                        stateStore = FlowStateStore(),
                        actionRouter = null,
                        reduceMotionOverride = true,
                    )
                }
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val decor = controller.get().window.decorView
            decor.measure(
                View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.AT_MOST),
            )
            decor.layout(0, 0, 360, decor.measuredHeight)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val root = findRootForTest(decor)!!
            val heroNodes = collectSemanticsNodes(root.semanticsOwner.unmergedRootSemanticsNode).filter {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Hero") == true
            }
            val hero = heroNodes.single()
            assertEquals(360f, hero.boundsInRoot.width, 0.5f)
            assertEquals(180f, hero.boundsInRoot.height, 0.5f)
            val posters = collectSemanticsNodes(root.semanticsOwner.unmergedRootSemanticsNode).filter {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Poster") == true
            }
            assertEquals(1, posters.size)
        } finally {
            Snapshot.sendApplyNotifications()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, java.util.concurrent.TimeUnit.MILLISECONDS)
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, java.util.concurrent.TimeUnit.MILLISECONDS)
            loader.clearMemoryCache()
            AppActorUI.resetForTesting()
        }
    }

    private fun resetStaleAndroidUiDispatcherFlags() {
        runCatching {
            val disp = androidx.compose.ui.platform.AndroidUiDispatcher.Main[kotlin.coroutines.ContinuationInterceptor] ?: return@runCatching
            val cls = disp.javaClass
            val lock = cls.getDeclaredField("lock").apply { isAccessible = true }.get(disp)
            synchronized(lock) {
                cls.getDeclaredField("scheduledTrampolineDispatch").apply { isAccessible = true }.setBoolean(disp, false)
                cls.getDeclaredField("scheduledFrameDispatch").apply { isAccessible = true }.setBoolean(disp, false)
                val toRun = cls.getDeclaredField("toRunTrampolined").apply { isAccessible = true }.get(disp) as Collection<*>
                if (toRun.isNotEmpty()) {
                    val handler = cls.getDeclaredField("handler").apply { isAccessible = true }.get(disp) as android.os.Handler
                    val callback = cls.getDeclaredField("dispatchCallback").apply { isAccessible = true }.get(disp) as Runnable
                    cls.getDeclaredField("scheduledTrampolineDispatch").apply { isAccessible = true }.setBoolean(disp, true)
                    handler.post(callback)
                }
            }
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun findRootForTest(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                findRootForTest(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun collectSemanticsNodes(root: SemanticsNode): List<SemanticsNode> {
        val out = mutableListOf(root)
        for (child in root.children) out.addAll(collectSemanticsNodes(child))
        return out
    }
}
