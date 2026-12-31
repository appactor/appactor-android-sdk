package com.appactor.ui

import android.content.Intent
import android.os.Build
import android.os.LocaleList
import android.os.Looper
import android.telephony.TelephonyManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.models.AppActorAttributeValue
import com.appactor.android.spi.AppActorScreensRuntimeSnapshot
import com.appactor.android.spi.AppActorScreensSpi
import com.appactor.android.spi.InternalAppActorScreensApi
import com.appactor.screens.ConditionEvaluator
import com.appactor.screens.MatchBranchResult
import com.appactor.screens.MatchBranchSelector
import com.appactor.screens.NavigationAction
import com.appactor.screens.NavigationErrorReason
import com.appactor.screens.NavigationStepResult
import com.appactor.screens.PresentationCoordinator
import com.appactor.screens.PreparedPresentation
import com.appactor.screens.ResolvedFlow
import com.appactor.screens.ResolvedFlowDecoder
import com.appactor.screens.ScreenEnvironment
import com.appactor.screens.ScreenError
import com.appactor.screens.ScreenNode
import com.appactor.screens.ScreenOperationResult
import com.appactor.screens.ScreenRepository
import com.appactor.screens.ScreenShownExposure
import com.appactor.screens.ScreenTelemetryQueue
import com.appactor.screens.ScreenTextDirection
import com.appactor.screens.StoreWords
import com.google.crypto.tink.subtle.Ed25519Sign
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowDialog
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream

@OptIn(InternalAppActorScreensApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppActorUiPresentationTest {
    private lateinit var tempDir: File
    private lateinit var server: MockWebServer
    private lateinit var keyPair: Ed25519Sign.KeyPair
    private lateinit var signer: Ed25519Sign
    private lateinit var keyId: String

    private val apiKey = "pk_test_ui_presentation"
    private val appId = "00000000-0000-7000-8000-000000000010"
    private val screenRowId = "00000000-0000-7000-8000-000000000011"
    private val buildId = "00000000-0000-7000-8000-000000000012"
    private val revisionId = "00000000-0000-7000-8000-000000000013"
    private val cdnNs = "0123456789abcdef0123456789abcdef"

    @Before
    fun setUp() {
        ScreenPresentationSessionRegistry.clearAll()
        tempDir = Files.createTempDirectory("appactor-ui-presentation-test").toFile()
        server = MockWebServer()
        server.start()
        keyPair = Ed25519Sign.KeyPair.newKeyPair()
        signer = Ed25519Sign(keyPair.privateKey)
        keyId = AppActorScreensSpi.computeEd25519KeyId(keyPair.publicKey)
    }

    @After
    fun tearDown() {
        ScreenPresentationSessionRegistry.clearAll()
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        ShadowDialog.reset()
        server.shutdown()
        tempDir.deleteRecursively()
    }

    @Test
    fun `presentation lock rejects duplicate presentation and cancel releases lock with zero exposure`() = runBlocking {
        val exposureCount = AtomicInteger(0)
        val coordinator = newCoordinator { exposureCount.incrementAndGet() }

        val first = coordinator.presentPlacement("paywall", preferredLocales = listOf("en-US"))
        assertTrue("Expected Success, got $first", first is ScreenOperationResult.Success)
        val handle = (first as ScreenOperationResult.Success).value

        val duplicate = coordinator.presentPlacement("paywall", preferredLocales = listOf("en-US"))
        assertTrue(duplicate is ScreenOperationResult.Failure)
        assertEquals(ScreenError.AlreadyPresented, (duplicate as ScreenOperationResult.Failure).error)

        val session = ScreenPresentationSession(
            presentationId = handle.presentationId,
            flow = sampleFlow(),
            prepared = handle,
            ownerApiKey = apiKey,
        )
        ScreenPresentationSessionRegistry.put(session)
        session.cancelIfUnexposed()

        assertTrue(session.isDismissed)
        assertFalse(session.hasCommittedImpression)
        assertEquals(0, exposureCount.get())
        assertNull(ScreenPresentationSessionRegistry.get(handle.presentationId))

        // Lock must be free again after cancel.
        val retry = coordinator.presentPlacement("paywall", preferredLocales = listOf("en-US"))
        assertTrue(retry is ScreenOperationResult.Success)
        (retry as ScreenOperationResult.Success).value.dismiss()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `cancelIfUnexposed racing after coordinator commit still releases lock`() = runBlocking {
        val exposureCount = AtomicInteger(0)
        val coordinator = newCoordinator { exposureCount.incrementAndGet() }
        val first = coordinator.presentPlacement("paywall", preferredLocales = listOf("en-US"))
        val prepared = (first as ScreenOperationResult.Success).value

        val impressionDispatcher = StandardTestDispatcher()
        val mainDispatcher = StandardTestDispatcher()
        val session = ScreenPresentationSession(
            presentationId = prepared.presentationId,
            flow = sampleFlow(),
            prepared = prepared,
            ownerApiKey = apiKey,
            impressionDispatcher = impressionDispatcher,
            mainDispatcher = mainDispatcher,
        )
        ScreenPresentationSessionRegistry.put(session)

        // Commit runs inside PresentationCoordinator, paused before mainDispatcher sets hasCommittedImpression.
        session.setLifecycleState(visible = true, backgrounded = false, covered = false)
        session.onContentRendered()
        impressionDispatcher.scheduler.runCurrent()
        assertEquals(1, exposureCount.get())
        assertFalse(session.hasCommittedImpression)

        // cancelIfUnexposed must still release activePresentationId even though coordinator state is COMMITTED.
        session.cancelIfUnexposed()
        assertTrue(session.isDismissed)
        mainDispatcher.scheduler.runCurrent()

        val retry = coordinator.presentPlacement("paywall", preferredLocales = listOf("en-US"))
        assertTrue("Expected lock to be released, got $retry", retry is ScreenOperationResult.Success)
        (retry as ScreenOperationResult.Success).value.dismiss()
    }

    @Test
    fun `presentPlacementForPlugin rejects unstarted LifecycleOwner activity with NoPresenter`() = runBlocking {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create()
        try {
            val result = AppActorUI.presentPlacementForPlugin(
                activity = controller.get(),
                placementKey = "paywall",
            )
            assertEquals(
                com.appactor.ui.ScreenOperationResult.Failure(com.appactor.ui.ScreenError.NoPresenter),
                result,
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `sheet open and dismiss preserves base selectedPackage and displayed terms while bumping generation`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "sheet-test",
              "minSdkVersion": "0.0.1",
              "id": "sheet_flow",
              "language": "en-US",
              "direction": "ltr",
              "entry": "base",
              "screens": [
                { "type": "Screen", "id": "base", "presentation": "fullscreen", "defaultPackage": "monthly" },
                { "type": "Screen", "id": "details_sheet", "presentation": "bottomSheet" }
              ]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession.local(flow = flow)
        val terms = ScreenPackageTerms(
            lookupKey = "annual",
            formattedPrice = "$49.99",
            priceAmountMicros = 49_990_000L,
            currencyCode = "USD",
            storeProductId = "pro_sub",
            basePlanId = "annual-base",
        )
        session.selectPackage("annual", offeringKey = "promo")
        session.recordDisplayedPackageTerms("promo", "annual", terms)
        val initialGen = session.screenGeneration.get()

        assertTrue(
            session.applyNavigationAction(NavigationAction(type = "openSheet", screen = "details_sheet"))
                is NavigationStepResult.Success,
        )
        val sheetGen = session.screenGeneration.get()
        assertTrue(sheetGen > initialGen)
        assertNull(session.selectedPackageKey)
        assertTrue(session.displayedTermsByKey.isEmpty())

        assertTrue(session.dismissSheet() is NavigationStepResult.Success)
        assertTrue(session.screenGeneration.get() > sheetGen)
        assertEquals("annual", session.selectedPackageKey)
        assertEquals("promo", session.selectedOfferingKey)
        assertEquals(terms, session.displayedTermsByKey["promo" to "annual"])
    }

    @Test
    fun `remoteConfigProvider exposes live remoteConfig values to conditionContext`() {
        var configValues: Map<String, Any?> = mapOf("showOffer" to true, "tier" to "gold")
        val session = ScreenPresentationSession.local(
            flow = sampleFlow(),
            remoteConfigProvider = { configValues },
        )
        assertEquals(true, session.conditionContext().remoteConfig?.get("showOffer"))
        assertEquals("gold", session.conditionContext().remoteConfig?.get("tier"))

        configValues = mapOf("showOffer" to false)
        assertEquals(false, session.conditionContext().remoteConfig?.get("showOffer"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `embedded FlowView delays impression until non-zero visible bounds`() = runBlocking {
        val exposureCount = AtomicInteger(0)
        val coordinator = newCoordinator { exposureCount.incrementAndGet() }
        val prepared = (coordinator.presentPlacement("paywall", preferredLocales = listOf("en-US"))
            as ScreenOperationResult.Success).value
        val impressionDispatcher = StandardTestDispatcher()
        val mainDispatcher = StandardTestDispatcher()
        val session = ScreenPresentationSession(
            presentationId = prepared.presentationId,
            flow = sampleFlow(),
            prepared = prepared,
            ownerApiKey = apiKey,
            impressionDispatcher = impressionDispatcher,
            mainDispatcher = mainDispatcher,
        )
        session.setLifecycleState(visible = true, backgrounded = false, covered = false)
        val visibleBounds = mutableStateOf(false)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                FlowView(
                    session = session,
                    requireVisibleBounds = true,
                    hasVisibleBounds = visibleBounds.value,
                )
            }
            val decor = controller.get().window.decorView
            val wSpec = android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY)
            val hSpec = android.view.View.MeasureSpec.makeMeasureSpec(2400, android.view.View.MeasureSpec.EXACTLY)
            repeat(2) {
                Snapshot.sendApplyNotifications()
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                decor.measure(wSpec, hSpec)
                decor.layout(0, 0, 1080, 2400)
            }
            impressionDispatcher.scheduler.runCurrent()
            mainDispatcher.scheduler.runCurrent()
            assertEquals(0, exposureCount.get())
            assertFalse(session.hasCommittedImpression)

            visibleBounds.value = true
            repeat(2) {
                Snapshot.sendApplyNotifications()
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                decor.measure(wSpec, hSpec)
                decor.layout(0, 0, 1080, 2400)
            }
            impressionDispatcher.scheduler.runCurrent()
            mainDispatcher.scheduler.runCurrent()
            assertEquals(1, exposureCount.get())
            assertTrue(session.hasCommittedImpression)
        } finally {
            session.dismiss()
            controller.pause().stop().destroy()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `early session dismiss releases coordinator lock and suppresses Presented after Dismissed`() = runBlocking {
        val exposureCount = AtomicInteger(0)
        val coordinator = newCoordinator { exposureCount.incrementAndGet() }

        val first = coordinator.presentPlacement("paywall", preferredLocales = listOf("en-US"))
        assertTrue("Expected Success, got $first", first is ScreenOperationResult.Success)
        val prepared = (first as ScreenOperationResult.Success).value

        val impressionDispatcher = StandardTestDispatcher()
        val mainDispatcher = StandardTestDispatcher()
        val events = mutableListOf<ScreenEvent>()
        val session = ScreenPresentationSession(
            presentationId = prepared.presentationId,
            flow = sampleFlow(),
            prepared = prepared,
            ownerApiKey = apiKey,
            impressionDispatcher = impressionDispatcher,
            mainDispatcher = mainDispatcher,
            onEvent = { events.add(it) },
        )
        ScreenPresentationSessionRegistry.put(session)

        // Commit inside PresentationCoordinator, then pause before returning onto mainDispatcher.
        session.setLifecycleState(visible = true, backgrounded = false, covered = false)
        session.onContentRendered()
        impressionDispatcher.scheduler.runCurrent()
        assertEquals(1, exposureCount.get())
        assertFalse(session.hasCommittedImpression)

        // Early dismiss while mirrored hasCommittedImpression is still false must release coordinator lock.
        session.dismiss()
        assertTrue(session.isDismissed)
        assertNull(ScreenPresentationSessionRegistry.get(prepared.presentationId))

        // Resuming the returning commit callback must not flip hasCommittedImpression or emit Presented.
        mainDispatcher.scheduler.runCurrent()
        assertFalse(session.hasCommittedImpression)
        assertEquals(listOf<ScreenEvent>(ScreenEvent.Dismissed), events)

        val retry = coordinator.presentPlacement("paywall", preferredLocales = listOf("en-US"))
        assertTrue("Expected lock to be released, got $retry", retry is ScreenOperationResult.Success)
        (retry as ScreenOperationResult.Success).value.dismiss()
    }

    @Test
    fun `impression commits strictly once off main thread only when visible and uncovered`() = runBlocking {
        val latch = CountDownLatch(1)
        val exposureCount = AtomicInteger(0)
        val offMainThread = AtomicBoolean(false)
        val coordinator = newCoordinator {
            offMainThread.set(Looper.myLooper() != Looper.getMainLooper())
            exposureCount.incrementAndGet()
            latch.countDown()
        }

        val firstResult = coordinator.presentPlacement("paywall", preferredLocales = listOf("en-US"))
        assertTrue("Expected Success, got $firstResult", firstResult is ScreenOperationResult.Success)
        val handle = (firstResult as ScreenOperationResult.Success).value

        val session = ScreenPresentationSession(
            presentationId = handle.presentationId,
            flow = sampleFlow(),
            prepared = handle,
            ownerApiKey = apiKey,
            impressionDispatcher = Dispatchers.IO,
        )

        // Backgrounded/covered must NOT commit exposure.
        session.setLifecycleState(visible = false, backgrounded = true, covered = true)
        session.onContentRendered()
        session.setLifecycleState(visible = true, backgrounded = false, covered = true)
        session.onContentRendered()
        assertEquals(0, exposureCount.get())

        // Becoming visible + uncovered commits strictly once off main thread.
        session.setLifecycleState(visible = true, backgrounded = false, covered = false)
        session.onContentRendered()
        assertTrue("Expected impression callback off main thread", latch.await(3, TimeUnit.SECONDS))
        assertTrue(offMainThread.get())
        assertEquals(1, exposureCount.get())

        // Subsequent calls remain idempotent.
        session.onContentRendered()
        session.setLifecycleState(visible = true, backgrounded = false, covered = false)
        assertEquals(1, exposureCount.get())

        session.dismiss()
    }

    @Test
    fun `sheet-only entry delays impression until sheet content is rendered and commits strictly once`() = runBlocking {
        ShadowDialog.reset()
        val latch = CountDownLatch(1)
        val exposureCount = AtomicInteger(0)
        val offMainThread = AtomicBoolean(false)
        val coordinator = newCoordinator {
            offMainThread.set(Looper.myLooper() != Looper.getMainLooper())
            exposureCount.incrementAndGet()
            latch.countDown()
        }

        val firstResult = coordinator.presentPlacement("paywall", preferredLocales = listOf("en-US"))
        assertTrue("Expected Success, got $firstResult", firstResult is ScreenOperationResult.Success)
        val handle = (firstResult as ScreenOperationResult.Success).value

        val sheetOnlyFlow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "sheet-entry-test",
              "minSdkVersion": "0.0.1",
              "capabilities": [],
              "id": "sheet_only_paywall",
              "language": "en-US",
              "direction": "ltr",
              "entry": "sheet_entry",
              "screens": [
                {
                  "type": "Screen",
                  "id": "sheet_entry",
                  "presentation": "bottomSheet",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "children": [
                        { "type": "Text", "text": [{ "type": "literal", "value": "Sheet Content" }] }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession(
            presentationId = handle.presentationId,
            flow = sheetOnlyFlow,
            prepared = handle,
            ownerApiKey = apiKey,
            impressionDispatcher = Dispatchers.IO,
        )
        assertNull(session.navigationState.stack.lastOrNull())
        assertEquals("sheet_entry", session.navigationState.sheet)

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        session.setLifecycleState(visible = true, backgrounded = false, covered = false)
        activity.setContent {
            FlowView(
                session = session,
                isDarkOverride = false,
                directionOverride = ScreenTextDirection.LTR,
            )
        }
        // Immediately after outer FlowView composition (before ModalBottomSheet lays out and becomes visible),
        // NO impression may be committed.
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, exposureCount.get())
        assertFalse(session.hasCommittedImpression)

        val decor = activity.window.decorView
        val wSpec = android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY)
        val hSpec = android.view.View.MeasureSpec.makeMeasureSpec(2400, android.view.View.MeasureSpec.EXACTLY)
        // Drive layout & frame clock until ModalBottomSheet content is laid out and sheetState.isVisible flips true.
        var committed = false
        for (i in 0 until 40) {
            Snapshot.sendApplyNotifications()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
            decor.measure(wSpec, hSpec)
            decor.layout(0, 0, 1080, 2400)
            ShadowDialog.getShownDialogs().forEach { dialog ->
                dialog.window?.decorView?.let { dialogDecor ->
                    dialogDecor.measure(wSpec, hSpec)
                    dialogDecor.layout(0, 0, 1080, 2400)
                }
            }
            if (latch.await(10, TimeUnit.MILLISECONDS)) {
                committed = true
                break
            }
        }
        assertTrue(
            "Expected sheet-only impression after ModalBottomSheet became visible " +
                "(dialogs=${ShadowDialog.getShownDialogs().size}, exposure=${exposureCount.get()}, " +
                "committed=${session.hasCommittedImpression}, visible=${session.isVisible})",
            committed,
        )
        assertTrue(offMainThread.get())
        assertEquals(1, exposureCount.get())

        // Subsequent content rendered notifications stay strictly idempotent.
        session.onContentRendered()
        assertEquals(1, exposureCount.get())

        session.dismiss()
        controller.pause().stop().destroy()
        ShadowDialog.reset()
    }

    @Test
    fun `bottomSheet enforces max depth 1 and dismissSheet closes standalone sheet`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "d",
              "minSdkVersion": "0.0.1",
              "id": "sheet_flow",
              "language": "en-US",
              "direction": "ltr",
              "entry": "main",
              "screens": [
                { "type": "Screen", "id": "main", "presentation": "fullscreen" },
                { "type": "Screen", "id": "s1", "presentation": "bottomSheet" },
                { "type": "Screen", "id": "s2", "presentation": "bottomSheet" }
              ]
            }
            """.trimIndent(),
        )

        val session = ScreenPresentationSession.local(flow)
        val open1 = session.applyNavigationAction(NavigationAction(type = "openSheet", screen = "s1"))
        assertTrue(open1.ok)
        assertEquals("s1", session.navigationState.sheet)

        val open2 = session.applyNavigationAction(NavigationAction(type = "openSheet", screen = "s2"))
        assertTrue(open2 is NavigationStepResult.Failure)
        assertEquals(NavigationErrorReason.SHEET_ALREADY_OPEN, (open2 as NavigationStepResult.Failure).reason)
        assertEquals("s1", session.navigationState.sheet)

        // Standalone bottom sheet dismiss closes whole session.
        val standalone = ScreenPresentationSession.local(flow, initialScreenId = "s1")
        val dismissed = standalone.dismissSheet()
        assertTrue(dismissed.ok)
        assertTrue(standalone.isDismissed)
    }

    @Test
    fun `AutoNavigateController pauses when backgrounded cancels cleanly and fires strictly once`() {
        var nowMs = 1_000L
        val timer = AutoNavigateController(totalDelayMs = 3_000L, elapsedMsProvider = { nowMs })
        timer.resume()

        nowMs += 1_200L
        assertFalse(timer.checkAndFire())
        assertEquals(1_800L, timer.remainingDelayMs())

        timer.pause()
        nowMs += 10_000L // backgrounded time MUST NOT advance timer
        assertFalse(timer.checkAndFire())
        assertEquals(1_800L, timer.remainingDelayMs())

        timer.resume()
        nowMs += 1_799L
        assertFalse(timer.checkAndFire())
        nowMs += 1L
        assertTrue(timer.checkAndFire())
        assertFalse(timer.checkAndFire()) // strictly once

        val cancelled = AutoNavigateController(totalDelayMs = 1_000L, elapsedMsProvider = { nowMs })
        cancelled.resume()
        cancelled.cancel()
        nowMs += 5_000L
        assertFalse(cancelled.checkAndFire())
        assertTrue(cancelled.isCancelled)
    }

    @Test
    fun `AppActorScreenActivity retains session on rotation and finishes immediately on process death`() {
        // Process death: missing session in registry -> finish immediately.
        val orphanIntent = Intent(ApplicationProvider.getApplicationContext(), AppActorScreenActivity::class.java)
            .putExtra(AppActorUI.EXTRA_PRESENTATION_ID, "missing-after-process-death")
        val orphanController = Robolectric.buildActivity(AppActorScreenActivity::class.java, orphanIntent).create()
        assertTrue(orphanController.get().isFinishing)
        orphanController.destroy()

        // Rotation retention: destroying for config change keeps session alive.
        val session = ScreenPresentationSession.local(sampleFlow())
        ScreenPresentationSessionRegistry.put(session)
        val intent = Intent(ApplicationProvider.getApplicationContext(), AppActorScreenActivity::class.java)
            .putExtra(AppActorUI.EXTRA_PRESENTATION_ID, session.presentationId)

        val firstController = Robolectric.buildActivity(AppActorScreenActivity::class.java, intent).setup()
        val firstActivity = firstController.get()
        assertFalse(firstActivity.isFinishing)
        assertNotNull(ScreenPresentationSessionRegistry.get(session.presentationId))

        // Simulate configuration change (recreate keeps same presentationId & session).
        val recreated = firstController.configurationChange()
        assertNotNull(ScreenPresentationSessionRegistry.get(session.presentationId))
        assertFalse(session.isDismissed)

        // Terminal finish destroys & removes session.
        recreated.get().finish()
        recreated.pause().stop().destroy()
        assertTrue(session.isDismissed)
        assertNull(ScreenPresentationSessionRegistry.get(session.presentationId))
    }

    @Test
    fun `DeviceContextProvider reads locale list country and appVersion safely`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            context.resources.configuration.setLocales(
                LocaleList(Locale.forLanguageTag("tr-TR"), Locale.forLanguageTag("en-US")),
            )
            val telephony = context.getSystemService(TelephonyManager::class.java)
            Shadows.shadowOf(telephony).setNetworkCountryIso("de")

            val device = DeviceContextProvider.read(context)
            assertEquals(listOf("tr-TR", "en-US"), device.preferredLocales)
            assertEquals("DE", device.country)
            // PackageManager in Robolectric supplies a default package versionName or null cleanly without crashing.
            assertEquals(
                context.packageManager.getPackageInfo(context.packageName, 0).versionName?.takeIf { it.isNotBlank() },
                device.appVersion,
            )
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `surface hex parser, corner radii, blur, dual shadow, grid math, and wrap runs work accurately`() {
        // Flow color tokens use #RRGGBBAA (alpha last), not Android #AARRGGBB.
        val semiRed = SurfaceParser.parseHexColor("#FF000080")
        assertNotNull(semiRed)
        assertEquals(Color(255, 0, 0, 128), semiRed)
        assertEquals(Color(0x11, 0x22, 0x33, 0xFF), SurfaceParser.parseHexColor("#112233"))
        assertNull(SurfaceParser.parseHexColor("#XYZ"))

        val radii = SurfaceParser.cornerRadii(
            Json.parseToJsonElement("""{"topLeading":12,"topTrailing":4,"bottomLeading":0,"bottomTrailing":16}"""),
        )
        assertEquals(12f, radii.topLeading)
        assertEquals(4f, radii.topTrailing)
        assertEquals(16f, radii.bottomTrailing)
        assertFalse(radii.isZero)

        assertEquals(SurfaceBlurStyle.ULTRA_THIN, SurfaceParser.blurStyle("ultraThin"))
        assertEquals(SurfaceBlurStyle.THIN, SurfaceParser.blurStyle("thin"))
        assertEquals(SurfaceBlurStyle.REGULAR, SurfaceParser.blurStyle("regular"))
        assertEquals(SurfaceBlurStyle.THICK, SurfaceParser.blurStyle("thick"))
        assertEquals(SurfaceBlurStyle.ULTRA_THICK, SurfaceParser.blurStyle("ultraThick"))
        assertEquals(SurfaceBlurStyle.NONE, SurfaceParser.blurStyle("unknown"))

        val stateNode = ScreenNode(
            type = "Text",
            properties = mapOf(
                "text" to Json.parseToJsonElement(
                    """[
                        {"type":"literal","value":"Step "},
                        {"type":"state","name":"step"},
                        {"type":"literal","value":" · "},
                        {"type":"state","name":"enabled"}
                    ]""",
                ),
            ),
        )
        val stateResolved = TextSegmentResolver.resolveDrawnText(
            node = stateNode,
            storeWords = StoreWords(),
            packages = emptyMap(),
            selectedPackageKey = null,
            fieldLookup = { null },
            stateLookup = { name ->
                when (name) {
                    "step" -> TextSegmentResolver.stringifyStateValue(3.0)
                    "enabled" -> TextSegmentResolver.stringifyStateValue(true)
                    else -> null
                }
            },
        )
        assertEquals("Step 3 · true", stateResolved?.value)

        val s2 = SurfaceParser.shadow(
            Json.parseToJsonElement("""{"color":"#00000040","radius":0,"offset":{"x":2,"y":4}}"""),
            isDark = false,
        )
        assertNotNull(s2)
        assertEquals(0f, s2!!.radiusDp)
        assertEquals(2f, s2.offsetXDp)
        assertEquals(4f, s2.offsetYDp)

        // Grid: 5 items in 3 columns -> 2 rows, 1 trailing empty track, uniform width.
        val grid = computeGridTrackMath(availableWidthPx = 320, columns = 3, columnSpacingPx = 10, itemCount = 5)
        assertEquals(100, grid.columnWidthPx)
        assertEquals(2, grid.rowCount)
        assertEquals(1, grid.trailingEmptyTracks)

        // Wrap: breaks lines cleanly in logical order.
        val widths = mapOf("A" to 40, "B" to 50, "C" to 30, "D" to 60)
        val runs = computeWrapRuns(
            items = listOf("A", "B", "C", "D"),
            maxWidthPx = 100,
            spacingPx = 10,
            itemWidth = { widths.getValue(it) },
            itemHeight = { 20 },
        )
        assertEquals(listOf(listOf("A", "B"), listOf("C", "D")), runs.map { it.items })
    }

    @Test
    fun `grid and wrap stretch measure mixed-height children strictly once without crashing`() {
        val scope = object : MeasureScope {
            override val layoutDirection: LayoutDirection = LayoutDirection.Ltr
            override val density: Float = 1f
            override val fontScale: Float = 1f
        }

        fun singleMeasureChild(widthPx: Int, heightPx: Int, measureCalls: AtomicInteger, measuredHeights: MutableList<Int>) =
            object : Measurable {
                override val parentData: Any? = null
                override fun measure(constraints: Constraints): Placeable {
                    check(measureCalls.incrementAndGet() == 1) { "measure() was called more than once" }
                    val w = widthPx.coerceIn(constraints.minWidth, constraints.maxWidth)
                    val h = heightPx.coerceIn(constraints.minHeight, constraints.maxHeight)
                    measuredHeights.add(h)
                    return object : Placeable() {
                        init {
                            measuredSize = IntSize(w, h)
                        }
                        override fun get(alignmentLine: AlignmentLine): Int = AlignmentLine.Unspecified
                        override fun placeAt(
                            position: IntOffset,
                            zIndex: Float,
                            layerBlock: (androidx.compose.ui.graphics.GraphicsLayerScope.() -> Unit)?,
                        ) = Unit
                    }
                }
                override fun minIntrinsicWidth(height: Int): Int = widthPx
                override fun maxIntrinsicWidth(height: Int): Int = widthPx
                override fun minIntrinsicHeight(width: Int): Int = heightPx
                override fun maxIntrinsicHeight(width: Int): Int = heightPx
            }

        val gridCalls = listOf(AtomicInteger(0), AtomicInteger(0))
        val gridHeights = mutableListOf<Int>()
        val gridResult: MeasureResult = with(gridMeasurePolicy(columns = 2, rowSpacingDp = 0f, columnSpacingDp = 8f, crossAxisAlignment = "stretch")) {
            scope.measure(
                measurables = listOf(
                    singleMeasureChild(100, 24, gridCalls[0], gridHeights),
                    singleMeasureChild(100, 80, gridCalls[1], gridHeights),
                ),
                constraints = Constraints(minWidth = 0, maxWidth = 208, minHeight = 0, maxHeight = 500),
            )
        }
        assertEquals(listOf(1, 1), gridCalls.map { it.get() })
        assertEquals(listOf(80, 80), gridHeights)
        assertEquals(80, gridResult.height)

        val wrapCalls = listOf(AtomicInteger(0), AtomicInteger(0))
        val wrapHeights = mutableListOf<Int>()
        val wrapResult: MeasureResult = with(wrapMeasurePolicy(spacingDp = 8f, runSpacingDp = 0f, alignment = "start", crossAxisAlignment = "stretch")) {
            scope.measure(
                measurables = listOf(
                    singleMeasureChild(60, 24, wrapCalls[0], wrapHeights),
                    singleMeasureChild(80, 72, wrapCalls[1], wrapHeights),
                ),
                constraints = Constraints(minWidth = 0, maxWidth = 200, minHeight = 0, maxHeight = 500),
            )
        }
        assertEquals(listOf(1, 1), wrapCalls.map { it.get() })
        assertEquals(listOf(72, 72), wrapHeights)
        assertEquals(72, wrapResult.height)
    }

    @Test
    fun `onResume without onContentRendered does not emit exposure or consume frequency`() = runBlocking {
        val exposureCount = AtomicInteger(0)
        val coordinator = newCoordinator { exposureCount.incrementAndGet() }

        val first = coordinator.presentPlacement("paywall", preferredLocales = listOf("en-US"))
        assertTrue(first is ScreenOperationResult.Success)
        val handle = (first as ScreenOperationResult.Success).value

        val session = ScreenPresentationSession(
            presentationId = handle.presentationId,
            flow = sampleFlow(),
            prepared = handle,
            ownerApiKey = apiKey,
            impressionDispatcher = Dispatchers.IO,
            mainDispatcher = Dispatchers.Unconfined,
        )

        // Activity onResume sets visible+uncovered before first Compose frame renders.
        session.setLifecycleState(visible = true, backgrounded = false, covered = false)
        Thread.sleep(150)
        assertEquals(0, exposureCount.get())
        assertFalse(session.hasCommittedImpression)

        session.cancelIfUnexposed()
        assertEquals(0, exposureCount.get())
        assertTrue(session.isDismissed)
    }

    @Test
    fun `conditionContext exposes live active entitlements and stateRevision updates`() {
        var activeKeys = emptySet<String>()
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "d",
              "minSdkVersion": "0.0.1",
              "id": "ent_flow",
              "language": "en-US",
              "direction": "ltr",
              "entry": "a",
              "screens": [
                { "type": "Screen", "id": "a", "presentation": "fullscreen" },
                { "type": "Screen", "id": "pro_home", "presentation": "fullscreen" }
              ]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession.local(
            flow = flow,
            entitlementKeysProvider = { activeKeys },
        )

        val matchNode = ScreenNode(
            type = "Match",
            properties = Json.parseToJsonElement(
                """
                {
                  "cases": [
                    { "when": "entitlement.pro == true", "child": { "type": "Text", "text": "PRO" } }
                  ],
                  "default": { "type": "Text", "text": "FREE" }
                }
                """.trimIndent(),
            ).jsonObject,
        )

        assertTrue(MatchBranchSelector.selectMatchBranch(matchNode, session.conditionContext()) is MatchBranchResult.Default)
        activeKeys = setOf("pro")
        assertTrue(MatchBranchSelector.selectMatchBranch(matchNode, session.conditionContext()) is MatchBranchResult.Case)
        assertEquals(0L, session.stateRevision)
        session.notifyStateChanged()
        assertEquals(1L, session.stateRevision)

        // Navigation route condition also observes live entitlements.
        val autoAction = Json.parseToJsonElement(
            """
            {
              "type": "navigate",
              "routes": [
                { "when": [{ "kind": "expr", "when": "entitlement.pro == true" }], "screen": "pro_home" }
              ]
            }
            """.trimIndent(),
        ).jsonObject
        val step = session.handleAutoNavigateFired("a", autoAction)
        assertTrue(step is NavigationStepResult.Success)
        assertEquals("pro_home", session.navigationState.stack.last())
    }

    @Test
    fun `autoNavigate resets per visit, dispatches flow action on main dispatcher, and updates defaultPackage`() {
        val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "test-main-thread") }
        val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, "test-io-thread") }
        try {
            val routerThread = AtomicReference<String?>(null)
            val routerLatch = CountDownLatch(1)
            val router = ScreenActionRouter { _, _ ->
                routerThread.set(Thread.currentThread().name)
                routerLatch.countDown()
            }
            val flow = ResolvedFlowDecoder.decode(
                """
                {
                  "type": "Flow",
                  "schemaVersion": "1.0",
                  "compilerDigest": "d",
                  "minSdkVersion": "0.0.1",
                  "id": "visit_flow",
                  "language": "en-US",
                  "direction": "ltr",
                  "entry": "a",
                  "screens": [
                    { "type": "Screen", "id": "a", "presentation": "fullscreen", "defaultPackage": "pkg_a" },
                    { "type": "Screen", "id": "b", "presentation": "fullscreen", "defaultPackage": "pkg_b" },
                    { "type": "Screen", "id": "c", "presentation": "fullscreen" }
                  ]
                }
                """.trimIndent(),
            )
            val session = ScreenPresentationSession.local(
                flow = flow,
                actionRouter = router,
                impressionDispatcher = ioExecutor.asCoroutineDispatcher(),
                mainDispatcher = mainExecutor.asCoroutineDispatcher(),
            )
            assertEquals("pkg_a", session.selectedPackageKey)
            assertEquals("pkg_a", session.stateStore.selectedPackageId)

            val flowAction = Json.parseToJsonElement("""{ "type": "navigate", "flow": "other_flow" }""").jsonObject
            assertNull(session.handleAutoNavigateFired("a", flowAction))
            assertTrue("Expected router dispatch on main thread", routerLatch.await(3, TimeUnit.SECONDS))
            assertTrue(
                "Expected test-main-thread, got ${routerThread.get()}",
                routerThread.get()?.startsWith("test-main-thread") == true,
            )
            // Same visit (e.g. rotation) remains consumed.
            assertNull(session.autoNavigateControllerFor("a", 1_000L))

            // Navigating away updates defaultPackage unconditionally and resets previous visit consumption.
            assertTrue(session.applyNavigationAction(NavigationAction(type = "navigate", screen = "b", stack = "push")).ok)
            assertEquals("pkg_b", session.selectedPackageKey)
            assertEquals("pkg_b", session.stateStore.selectedPackageId)

            // Navigating to a screen with no defaultPackage clears selectedPackageKey.
            assertTrue(session.applyNavigationAction(NavigationAction(type = "navigate", screen = "c", stack = "push")).ok)
            assertNull(session.selectedPackageKey)
            assertNull(session.stateStore.selectedPackageId)

            // Returning to "a" starts a new visit with fresh AutoNavigate controller and pkg_a.
            assertTrue(session.applyNavigationAction(NavigationAction(type = "navigate", screen = "a", stack = "replace")).ok)
            assertEquals("pkg_a", session.selectedPackageKey)
            assertNotNull(session.autoNavigateControllerFor("a", 1_000L))
        } finally {
            mainExecutor.shutdownNow()
            ioExecutor.shutdownNow()
        }
    }

    @Test
    fun `radial gradient radius matches CSS farthest corner formula`() {
        val centered = computeRadialFarthestCornerRadius(100f, 100f, Offset(0.5f, 0.5f))
        assertEquals(70.71f, centered, 0.05f)

        val corner = computeRadialFarthestCornerRadius(200f, 100f, Offset(0f, 0f))
        assertEquals(223.61f, corner, 0.05f)
    }

    @Test
    fun `stretched column expands empty gradient container and button without fillsWidth while keeping explicit width`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "stretch-parity-test",
              "minSdkVersion": "0.0.1",
              "id": "stretch_parity",
              "language": "en-US",
              "direction": "ltr",
              "entry": "main",
              "screens": [
                {
                  "type": "Screen",
                  "id": "main",
                  "presentation": "fullscreen",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "testTag": "col",
                      "crossAxisAlignment": "stretch",
                      "children": [
                        {
                          "type": "Container",
                          "testTag": "grad_box",
                          "height": 72,
                          "background": {
                            "gradient": {
                              "type": "LinearGradient",
                              "colors": ["#00000000", "#000000FF"],
                              "direction": "vertical"
                            }
                          }
                        },
                        {
                          "type": "Button",
                          "testTag": "cta_btn",
                          "onTap": { "type": "close" },
                          "child": {
                            "type": "Text",
                            "testTag": "cta_label",
                            "text": [{ "type": "literal", "value": "Continue" }]
                          }
                        },
                        {
                          "type": "Button",
                          "testTag": "close_btn",
                          "width": 34,
                          "height": 34,
                          "clipShape": "circle",
                          "onTap": { "type": "close" },
                          "child": {
                            "type": "Text",
                            "text": [{ "type": "literal", "value": "X" }]
                          }
                        }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val session = ScreenPresentationSession.local(flow)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val density = activity.resources.displayMetrics.density
            activity.setContent {
                FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
            }
            val root = layoutAndFindRoot(controller)
            val nodesByTag = unmergedNodesByTag(root)

            val col = nodesByTag.getValue("col").boundsInRoot
            val grad = nodesByTag.getValue("grad_box").boundsInRoot
            val cta = nodesByTag.getValue("cta_btn").boundsInRoot
            val label = nodesByTag.getValue("cta_label").boundsInRoot
            val closeBtn = nodesByTag.getValue("close_btn").boundsInRoot

            assertEquals(col.width, grad.width, 1f)
            assertEquals(72f * density, grad.height, 1f)
            assertEquals(col.width, cta.width, 1f)
            assertTrue("Expected button label narrower than stretched CTA", label.width < cta.width)
            assertEquals(cta.center.x, label.center.x, 1.5f)
            assertEquals(34f * density, closeBtn.width, 1f)
            assertEquals(34f * density, closeBtn.height, 1f)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `hidden match branch inside stretched column with spacing does not add phantom gap`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "stretch-match-gap-test",
              "minSdkVersion": "0.0.1",
              "id": "stretch_gap",
              "language": "en-US",
              "direction": "ltr",
              "entry": "main",
              "screens": [
                {
                  "type": "Screen",
                  "id": "main",
                  "presentation": "fullscreen",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "crossAxisAlignment": "stretch",
                      "spacing": 20,
                      "children": [
                        {
                          "type": "Text",
                          "testTag": "top_text",
                          "text": [{ "type": "literal", "value": "Top" }]
                        },
                        {
                          "type": "Match",
                          "cases": [
                            {
                              "when": "entitlement.pro == true",
                              "child": {
                                "type": "Text",
                                "testTag": "hidden_text",
                                "text": [{ "type": "literal", "value": "Hidden" }]
                              }
                            }
                          ]
                        },
                        {
                          "type": "Text",
                          "testTag": "bottom_text",
                          "text": [{ "type": "literal", "value": "Bottom" }]
                        }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val session = ScreenPresentationSession.local(flow)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val density = activity.resources.displayMetrics.density
            activity.setContent {
                FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
            }
            val root = layoutAndFindRoot(controller)
            val nodesByTag = unmergedNodesByTag(root)

            assertFalse(nodesByTag.containsKey("hidden_text"))
            val top = nodesByTag.getValue("top_text").boundsInRoot
            val bottom = nodesByTag.getValue("bottom_text").boundsInRoot
            assertEquals(20f * density, bottom.top - top.bottom, 1f)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `orphaned rotation cleanup terminates unattached session and cancels on reattach`() {
        val orphanSession = ScreenPresentationSession.local(
            flow = sampleFlow(),
            placementKey = "onboarding",
            dismissOnPurchase = true,
        )
        val reattachedSession = ScreenPresentationSession.local(
            flow = sampleFlow(),
            placementKey = "paywall",
            dismissOnPurchase = true,
        )
        ScreenPresentationSessionRegistry.put(orphanSession)
        ScreenPresentationSessionRegistry.put(reattachedSession)
        val oldController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        var newController: org.robolectric.android.controller.ActivityController<ComponentActivity>? = null
        try {
            val oldActivity = oldController.get()
            orphanSession.scheduleRotationReattachCleanup(oldActivity)
            reattachedSession.scheduleRotationReattachCleanup(oldActivity)
            // Simulate normal rotation reattachment before the recreated Activity resumes.
            reattachedSession.cancelRotationReattachCleanup()

            newController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertTrue(orphanSession.isDismissed)
            assertNull(ScreenPresentationSessionRegistry.get(orphanSession.presentationId))
            assertFalse(reattachedSession.isDismissed)
            assertNotNull(ScreenPresentationSessionRegistry.get(reattachedSession.presentationId))
        } finally {
            reattachedSession.dismiss()
            orphanSession.dismiss()
            oldController.pause().stop().destroy()
            newController?.pause()?.stop()?.destroy()
        }
    }

    @Test
    fun `resolveRestoredEmbedSession terminates mismatched placementKey or dismissOnPurchase`() {
        val placementMismatch = ScreenPresentationSession.local(
            flow = sampleFlow(),
            placementKey = "onboarding",
            dismissOnPurchase = true,
        )
        ScreenPresentationSessionRegistry.put(placementMismatch)
        try {
            val matched = resolveRestoredEmbedSession(
                savedPresentationId = placementMismatch.presentationId,
                placementKey = "onboarding",
                dismissOnPurchase = true,
                terminateOnMismatch = true,
            )
            assertEquals(placementMismatch, matched)
            assertFalse(placementMismatch.isDismissed)

            val wrongPlacement = resolveRestoredEmbedSession(
                savedPresentationId = placementMismatch.presentationId,
                placementKey = "paywall",
                dismissOnPurchase = true,
                terminateOnMismatch = true,
            )
            assertNull(wrongPlacement)
            assertTrue(placementMismatch.isDismissed)
            assertNull(ScreenPresentationSessionRegistry.get(placementMismatch.presentationId))

            val dismissMismatch = ScreenPresentationSession.local(
                flow = sampleFlow(),
                placementKey = "onboarding",
                dismissOnPurchase = true,
            )
            ScreenPresentationSessionRegistry.put(dismissMismatch)
            val wrongDismissFlag = resolveRestoredEmbedSession(
                savedPresentationId = dismissMismatch.presentationId,
                placementKey = "onboarding",
                dismissOnPurchase = false,
                terminateOnMismatch = true,
            )
            assertNull(wrongDismissFlag)
            assertTrue(dismissMismatch.isDismissed)
            assertNull(ScreenPresentationSessionRegistry.get(dismissMismatch.presentationId))
        } finally {
            placementMismatch.dismiss()
        }
    }

    @Test
    fun `user condition context wires device snapshot and placement overrides into ConditionEvaluator`() {
        val device = AndroidDeviceContext(
            preferredLocales = listOf("en-US"),
            country = "US",
            appVersion = "1.2.3",
        )
        val snapshot = AppActorScreensRuntimeSnapshot(
            apiKey = apiKey,
            baseUrl = "https://example.com",
            headerMode = "bearer",
            environment = "production",
            verifyResponseSignatures = true,
            requireResponseSignatures = true,
            sessionId = 1L,
            operationEpoch = 1L,
            installId = "install-1",
            appUserId = "user-42",
            isAnonymous = false,
            activeEntitlementKeys = emptySet(),
            queuedAttributes = mapOf(
                "\$storefrontCountry" to Json.parseToJsonElement("\"tr\""),
                "\$locale" to Json.parseToJsonElement("\"tr-TR\""),
                "\$email" to Json.parseToJsonElement("\"secret@example.com\""),
                "tier" to Json.parseToJsonElement("\"gold\""),
                "signupDate" to Json.parseToJsonElement("""{"value":"2026-01-02T03:04:05.000Z","valueType":"date"}"""),
            ),
        )
        val userMap = AppActorUI.buildUserConditionContext(
            device = device,
            snapshot = snapshot,
            placementAttributes = mapOf("tier" to AppActorAttributeValue.string("vip")),
        )
        assertEquals("android", userMap["platform"])
        assertEquals("TR", userMap["country"])
        assertEquals("tr-TR", userMap["locale"])
        assertEquals("1.2.3", userMap["appVersion"])
        assertEquals("user-42", userMap["appUserId"])
        assertEquals(false, userMap["isAnonymous"])
        assertEquals("vip", userMap["tier"])
        assertEquals("2026-01-02T03:04:05.000Z", userMap["signupDate"])
        assertFalse(userMap.containsKey("email"))

        val session = ScreenPresentationSession.local(
            flow = sampleFlow(),
            userContextProvider = { userMap },
        )
        val eval = ConditionEvaluator.evaluateCondition(
            "user.country == 'TR' && user.platform == 'android' && user.tier == 'vip' && user.isAnonymous == false",
            session.conditionContext(),
        )
        assertTrue(eval.matched)
    }

    @Test
    fun `rotation orphan cleanup waits for decorView attach before terminating and survives reattach`() {
        val orphanSession = ScreenPresentationSession.local(
            flow = sampleFlow(),
            placementKey = "onboarding",
            dismissOnPurchase = true,
        )
        val reattachedSession = ScreenPresentationSession.local(
            flow = sampleFlow(),
            placementKey = "paywall",
            dismissOnPurchase = true,
        )
        ScreenPresentationSessionRegistry.put(orphanSession)
        ScreenPresentationSessionRegistry.put(reattachedSession)
        val oldController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        var newController: org.robolectric.android.controller.ActivityController<ComponentActivity>? = null
        try {
            val oldActivity = oldController.get()
            orphanSession.scheduleRotationReattachCleanup(oldActivity)
            reattachedSession.scheduleRotationReattachCleanup(oldActivity)

            // Match AOSP ActivityThread.handleResumeActivity: onActivityResumed runs before decorView attaches.
            newController = Robolectric.buildActivity(ComponentActivity::class.java).create().start().resume()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse(newController.get().window.decorView.isAttachedToWindow)
            assertFalse(orphanSession.isDismissed)
            assertFalse(reattachedSession.isDismissed)

            // Re-attaching composition cancels cleanup before the post-attach frames complete.
            reattachedSession.cancelRotationReattachCleanup()
            newController.visible()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertTrue(orphanSession.isDismissed)
            assertNull(ScreenPresentationSessionRegistry.get(orphanSession.presentationId))
            assertFalse(reattachedSession.isDismissed)
            assertNotNull(ScreenPresentationSessionRegistry.get(reattachedSession.presentationId))
        } finally {
            reattachedSession.dismiss()
            orphanSession.dismiss()
            oldController.pause().stop().destroy()
            newController?.pause()?.stop()?.destroy()
        }
    }

    @Test
    fun `one motion observer serves all buttons in a flow and is removed on disposal`() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val resolver = Shadows.shadowOf(activity.contentResolver)
        val uri = android.provider.Settings.Global.getUriFor(android.provider.Settings.Global.ANIMATOR_DURATION_SCALE)
        val buttons = List(8) { """{"type":"Button"}""" }.joinToString()
        val flow = ResolvedFlowDecoder.decode(sampleFlowJson().replace(""" "children": [""", """ "children": [$buttons,"""))
        val session = ScreenPresentationSession.local(flow)
        val mounted = mutableStateOf(false)
        try {
            activity.setContent { if (mounted.value) FlowView(session) }
            layoutAndFindRoot(controller)
            val baseline = resolver.getContentObservers(uri).size
            mounted.value = true
            layoutAndFindRoot(controller)
            assertEquals(baseline + 1, resolver.getContentObservers(uri).size)
            mounted.value = false
            layoutAndFindRoot(controller)
            assertEquals(baseline, resolver.getContentObservers(uri).size)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `only standalone sheet launches use a translucent activity`() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        try {
            for (sheet in listOf(false, true)) {
                val json = if (sheet) sampleFlowJson().replace("fullscreen", "bottomSheet") else sampleFlowJson()
                val result = AppActorUI.presentFlow(activity, ResolvedFlowDecoder.decode(json))
                assertTrue(result is com.appactor.ui.ScreenOperationResult.Success)
                val intent = Shadows.shadowOf(activity).nextStartedActivity
                val info = activity.packageManager.getActivityInfo(intent.component!!, 0)
                val theme = activity.resources.newTheme().apply { applyStyle(info.themeResource, true) }
                val attrs = theme.obtainStyledAttributes(intArrayOf(android.R.attr.windowIsTranslucent))
                assertEquals(sheet, attrs.getBoolean(0, false))
                attrs.recycle()
                AppActorUI.dismiss()
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `view load retries the same placement after an error`() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = AppActorScreenView(controller.get())
        var errors = 0
        try {
            controller.get().setContentView(view)
            for (attempt in 1..2) {
                view.load("paywall", onError = { errors++ })
                layoutAndFindRoot(controller)
                assertEquals(attempt, errors)
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `reloading the same placement sends terminal events only to the previous callback`() = runBlocking {
        val prepared = (newCoordinator {}.presentPlacement("paywall", preferredLocales = listOf("en-US"))
            as ScreenOperationResult.Success).value
        val dispatcher = StandardTestDispatcher()
        val first = ScreenPresentationSession(
            prepared.presentationId, sampleFlow(), prepared, apiKey,
            impressionDispatcher = dispatcher, mainDispatcher = dispatcher,
        )
        val generation = mutableStateOf(1L)
        val oldEvents = mutableListOf<ScreenEvent>()
        val newEvents = mutableListOf<ScreenEvent>()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                val load = generation.value
                val events = if (load == 1L) oldEvents else newEvents
                AppActorScreenContent(
                    placementKey = "paywall",
                    loadGeneration = load,
                    onEvent = { events.add(it) },
                    prepareSession = { _, _, _, _, _, listener ->
                        val session = if (load == 1L) first else ScreenPresentationSession.local(sampleFlow())
                        session.onEvent = listener
                        com.appactor.ui.ScreenOperationResult.Success(session)
                    },
                )
            }
            layoutAndFindRoot(controller)
            first.onContentRendered()
            dispatcher.scheduler.runCurrent()
            assertTrue(first.hasCommittedImpression)
            first.setFieldValue("name", "Ada")
            generation.value++
            layoutAndFindRoot(controller)

            assertEquals(listOf(
                ScreenEvent.AnswersCollected(mapOf("name" to AppActorAttributeValue.string("Ada"))),
                ScreenEvent.Dismissed,
            ), oldEvents.takeLast(2))
            assertFalse(newEvents.any { it is ScreenEvent.AnswersCollected || it == ScreenEvent.Dismissed })
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `embedded back handler ignores a zero sized view even during checkout`() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val session = ScreenPresentationSession.local(sampleFlow(), placementKey = "paywall")
        session.busyActionKey = "purchase:monthly"
        val visible = mutableStateOf(false)
        try {
            activity.setContent {
                AppActorScreenContent(
                    placementKey = "paywall",
                    modifier = Modifier.size(if (visible.value) 100.dp else 0.dp),
                    prepareSession = { _, _, _, _, _, _ -> com.appactor.ui.ScreenOperationResult.Success(session) },
                )
            }
            layoutAndFindRoot(controller)
            assertFalse(activity.onBackPressedDispatcher.hasEnabledCallbacks())
            visible.value = true
            layoutAndFindRoot(controller)
            assertTrue(activity.onBackPressedDispatcher.hasEnabledCallbacks())
            visible.value = false
            layoutAndFindRoot(controller)
            assertFalse(activity.onBackPressedDispatcher.hasEnabledCallbacks())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `embedded AppActorScreen persists dismissal across rotation and resets when placementKey changes`() {
        val loadCount = AtomicInteger(0)
        val loadedPlacements = mutableListOf<String>()
        lateinit var lastSession: ScreenPresentationSession
        val placementState = mutableStateOf("onboarding")
        val generation = mutableStateOf(1L)
        val prepareFake: suspend (
            android.content.Context,
            String,
            Map<String, AppActorAttributeValue>,
            Long?,
            Boolean,
            ((ScreenEvent) -> Unit)?,
        ) -> com.appactor.ui.ScreenOperationResult<ScreenPresentationSession> =
            { _, key, _, _, dismissOnPurchase, onEvent ->
                loadCount.incrementAndGet()
                loadedPlacements.add(key)
                val created = ScreenPresentationSession.local(
                    flow = sampleFlow(),
                    placementKey = key,
                    dismissOnPurchase = dismissOnPurchase,
                    onEvent = onEvent,
                )
                lastSession = created
                ScreenPresentationSessionRegistry.put(created)
                com.appactor.ui.ScreenOperationResult.Success(created)
            }

        val mount: (org.robolectric.android.controller.ActivityController<ComponentActivity>) -> Unit = { controller ->
            controller.get().setContent {
                AppActorScreenContent(
                    placementKey = placementState.value,
                    loadGeneration = generation.value,
                    prepareSession = prepareFake,
                )
            }
        }

        val controller1 = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val savedState = android.os.Bundle()
        try {
            mount(controller1)
            layoutAndFindRoot(controller1)
            assertEquals(1, loadCount.get())
            assertEquals(listOf("onboarding"), loadedPlacements)

            // Normal dismissal persists wasDismissed in rememberSaveable.
            lastSession.dismiss()
            layoutAndFindRoot(controller1)
            controller1.saveInstanceState(savedState)
        } finally {
            controller1.pause().stop().destroy()
        }

        val controller2 = Robolectric.buildActivity(ComponentActivity::class.java).setup(savedState)
        try {
            mount(controller2)
            layoutAndFindRoot(controller2)
            assertEquals(1, loadCount.get())

            // Changing placementKey resets wasDismissed and loads the new placement.
            placementState.value = "paywall"
            layoutAndFindRoot(controller2)
            assertEquals(2, loadCount.get())
            assertEquals(listOf("onboarding", "paywall"), loadedPlacements)
            lastSession.dismiss()
            layoutAndFindRoot(controller2)
            generation.value++
            layoutAndFindRoot(controller2)
            assertEquals(listOf("onboarding", "paywall", "paywall"), loadedPlacements)
            assertFalse(lastSession.isDismissed)
        } finally {
            lastSession.dismiss()
            controller2.pause().stop().destroy()
        }
    }

    @Test
    fun `embedded AppActorScreen ignores saved dismissal when placementKey or dismissOnPurchase changes across restore`() {
        val loaded = mutableListOf<Pair<String, Boolean>>()
        lateinit var lastSession: ScreenPresentationSession
        val prepareFake: suspend (
            android.content.Context,
            String,
            Map<String, AppActorAttributeValue>,
            Long?,
            Boolean,
            ((ScreenEvent) -> Unit)?,
        ) -> com.appactor.ui.ScreenOperationResult<ScreenPresentationSession> =
            { _, key, _, _, dismissOnPurchase, onEvent ->
                loaded.add(key to dismissOnPurchase)
                val created = ScreenPresentationSession.local(
                    flow = sampleFlow(),
                    placementKey = key,
                    dismissOnPurchase = dismissOnPurchase,
                    onEvent = onEvent,
                )
                lastSession = created
                ScreenPresentationSessionRegistry.put(created)
                com.appactor.ui.ScreenOperationResult.Success(created)
            }

        val controller1 = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val savedState = android.os.Bundle()
        try {
            controller1.get().setContent {
                AppActorScreenContent(
                    placementKey = "placement_a",
                    dismissOnPurchase = true,
                    prepareSession = prepareFake,
                )
            }
            layoutAndFindRoot(controller1)
            assertEquals(listOf("placement_a" to true), loaded)
            lastSession.dismiss()
            layoutAndFindRoot(controller1)
            controller1.saveInstanceState(savedState)
        } finally {
            controller1.pause().stop().destroy()
        }

        // Restoring the same slot with placement B must NOT stay dismissed.
        val controller2 = Robolectric.buildActivity(ComponentActivity::class.java).setup(savedState)
        try {
            controller2.get().setContent {
                AppActorScreenContent(
                    placementKey = "placement_b",
                    dismissOnPurchase = true,
                    prepareSession = prepareFake,
                )
            }
            layoutAndFindRoot(controller2)
            assertEquals(listOf("placement_a" to true, "placement_b" to true), loaded)
            assertFalse(lastSession.isDismissed)
        } finally {
            lastSession.dismiss()
            controller2.pause().stop().destroy()
        }

        // Restoring the same slot with placement A but different dismissOnPurchase must NOT stay dismissed.
        val controller3 = Robolectric.buildActivity(ComponentActivity::class.java).setup(savedState)
        try {
            controller3.get().setContent {
                AppActorScreenContent(
                    placementKey = "placement_a",
                    dismissOnPurchase = false,
                    prepareSession = prepareFake,
                )
            }
            layoutAndFindRoot(controller3)
            assertEquals(
                listOf("placement_a" to true, "placement_b" to true, "placement_a" to false),
                loaded,
            )
            assertFalse(lastSession.isDismissed)
        } finally {
            lastSession.dismiss()
            controller3.pause().stop().destroy()
        }
    }

    @Test
    fun `presentFlow and presentPreviewForPlugin reject unstarted LifecycleOwner with NoPresenter`() = runBlocking {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create()
        try {
            val flowResult = AppActorUI.presentFlow(controller.get(), sampleFlow())
            val previewResult = AppActorUI.presentPreviewForPlugin(controller.get(), "preview_tok")
            assertEquals(
                com.appactor.ui.ScreenOperationResult.Failure(com.appactor.ui.ScreenError.NoPresenter),
                flowResult,
            )
            assertEquals(
                com.appactor.ui.ScreenOperationResult.Failure(com.appactor.ui.ScreenError.NoPresenter),
                previewResult,
            )
            assertFalse(AppActorUI.isPresenting)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `AutoNavigate defers while the embed is hidden or the store is busy`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "timer-gate-test",
              "minSdkVersion": "0.0.1",
              "id": "timer_gate",
              "language": "en-US",
              "direction": "ltr",
              "entry": "s1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "s1",
                  "autoNavigate": { "afterMs": 200, "action": { "type": "navigate", "screen": "s2" } },
                  "body": { "type": "ScreenBody" }
                },
                {
                  "type": "Screen",
                  "id": "s2",
                  "body": { "type": "ScreenBody" }
                }
              ]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession.local(flow = flow)
        session.setLifecycleState(visible = true, backgrounded = false, covered = false)
        val hasBounds = mutableStateOf(false)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                FlowView(
                    session = session,
                    requireVisibleBounds = true,
                    hasVisibleBounds = hasBounds.value,
                )
            }
            // Keep the embed hidden beyond the AutoNavigate delay.
            layoutAndFindRoot(controller)
            Thread.sleep(220L)
            layoutAndFindRoot(controller)
            assertEquals(listOf("s1"), session.navigationState.stack)

            // Pause AutoNavigate while store work is in progress.
            hasBounds.value = true
            layoutAndFindRoot(controller)
            session.busyActionKey = "restore"
            layoutAndFindRoot(controller)
            Thread.sleep(220L)
            layoutAndFindRoot(controller)
            assertEquals(listOf("s1"), session.navigationState.stack)
            assertNull(
                session.handleAutoNavigateFired(
                    "s1",
                    flow.screenById("s1")!!.autoNavigate!!.action,
                ),
            )

            // Clearing isStoreBusy allows AutoNavigate to proceed cleanly.
            session.busyActionKey = null
            val deadline = System.currentTimeMillis() + 2_000L
            while (session.navigationState.stack != listOf("s2") && System.currentTimeMillis() < deadline) {
                layoutAndFindRoot(controller)
                Thread.sleep(25L)
            }
            assertEquals(listOf("s2"), session.navigationState.stack)
        } finally {
            session.dismiss()
            controller.pause().stop().destroy()
        }
    }

    private fun layoutAndFindRoot(
        controller: org.robolectric.android.controller.ActivityController<ComponentActivity>,
    ): RootForTest {
        val decor = controller.get().window.decorView
        val wSpec = android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY)
        val hSpec = android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.AT_MOST)
        repeat(2) {
            Snapshot.sendApplyNotifications()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
            decor.measure(wSpec, hSpec)
            decor.layout(0, 0, 1080, decor.measuredHeight)
        }
        return findRootForTest(decor)!!
    }

    private fun findRootForTest(view: android.view.View): RootForTest? {
        if (view is RootForTest) return view
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                findRootForTest(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun unmergedNodesByTag(root: RootForTest): Map<String, SemanticsNode> {
        val out = LinkedHashMap<String, SemanticsNode>()
        for (node in root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)) {
            val tag = node.config.getOrNull(SemanticsProperties.TestTag)
            if (tag != null) out[tag] = node
        }
        return out
    }

    private fun newCoordinator(onShown: (ScreenShownExposure) -> Unit): PresentationCoordinator {
        val flowJson = sampleFlowJson()
        val flowBytes = flowJson.toByteArray(Charsets.UTF_8)
        val gzOut = ByteArrayOutputStream()
        GZIPOutputStream(gzOut).use { it.write(flowBytes) }
        val gzBytes = gzOut.toByteArray()
        val jsonSha = sha256Hex(flowBytes)
        val gzSha = sha256Hex(gzBytes)
        val r2Key = "packs/v1/$cdnNs/$gzSha.json.gz"
        val baseUrl = server.url("/").toString().trimEnd('/')

        val manifestBody = """
            {"data":{"schemaVersion":1,"environment":"production","generation":1,"packBaseUrl":"$baseUrl","blockedRevisionIds":[],"entries":{"paywall_home":{"screenRowId":"$screenRowId","buildId":"$buildId","revisionId":"$revisionId","revisionNumber":1,"schemaVersion":"1","compilerVersion":"1.3.0","compilerDigest":"${"c".repeat(64)}","minSdkVersion":"0.0.1","capabilities":[],"sourceLanguage":"en-US","languages":["en-US"],"cdnNamespace":"$cdnNs","artifacts":{"en-US":{"language":"en-US","r2Key":"$r2Key","jsonSha256":"$jsonSha","gzipSha256":"$gzSha","jsonBytes":${flowBytes.size},"gzipBytes":${gzBytes.size},"verifiedAt":"2026-12-26T10:00:00.000Z"}},"assetIds":[],"screenRefs":[],"publishContentHash":"${"d".repeat(64)}"}},"experimentRevisions":{},"placements":[{"id":"pl_1","key":"paywall","campaigns":[{"id":"camp_1","name":"Main","priority":10,"targetScreenId":"paywall_home","targetExperimentId":null,"salt":"salt1","splitVersion":1,"variants":[{"id":"var_1","name":"A","screenId":"paywall_home","screenRowId":"$screenRowId","revisionId":"$revisionId","buildId":"$buildId","weightBp":10000,"position":0}],"startsAt":null,"endsAt":null,"targetingRules":{},"frequencyCap":null}]}]},"requestId":"req_1"}
        """.trimIndent()
        val manifestSha = sha256Hex(manifestBody.toByteArray(Charsets.UTF_8))
        val etag = "W/\"$manifestSha\""
        val nowSec = System.currentTimeMillis() / 1000L
        val expSec = nowSec + 600L
        val pkHash = sha256Hex(apiKey.toByteArray(Charsets.UTF_8))
        val targetPath = "/v1/public/catalog/$pkHash/screens/production/manifest"
        val sigPayload = listOf("catalog-v1", pkHash, targetPath, etag, nowSec, expSec, manifestSha).joinToString("\n")
        val sigB64 = Base64.getEncoder().encodeToString(signer.sign(sigPayload.toByteArray(Charsets.UTF_8)))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == targetPath -> MockResponse()
                    .setResponseCode(200)
                    .setHeader("ETag", etag)
                    .setHeader("X-AppActor-Body-SHA256", manifestSha)
                    .setHeader("X-AppActor-Signature-Mode", "catalog-v1")
                    .setHeader("X-AppActor-Signature-Timestamp", nowSec.toString())
                    .setHeader("X-AppActor-Signature-Expires", expSec.toString())
                    .setHeader("X-AppActor-Signature", sigB64)
                    .setHeader("X-AppActor-Key-Id", keyId)
                    .setBody(manifestBody)
                request.path == "/$r2Key" -> MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Encoding", "gzip")
                    .setBody(Buffer().write(gzBytes))
                else -> MockResponse().setResponseCode(202)
            }
        }

        // Passing empty appId verifies online manifest loading works when AppActorUIConfiguration.appId is null.
        val repository = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = apiKey,
            appId = "",
            baseUrl = baseUrl,
            environment = ScreenEnvironment.PRODUCTION,
            keyring = mapOf(keyId to keyPair.publicKey),
            allowInsecureLocalhost = true,
            operationEpochProvider = { 1L },
        )
        val telemetryQueue = ScreenTelemetryQueue(
            noBackupFilesDir = tempDir,
            apiKey = apiKey,
            baseUrl = baseUrl,
            environment = ScreenEnvironment.PRODUCTION,
            allowInsecureLocalhost = true,
        )
        val snap = AppActorScreensRuntimeSnapshot(
            apiKey = apiKey,
            baseUrl = baseUrl,
            headerMode = "default",
            environment = "production",
            verifyResponseSignatures = true,
            requireResponseSignatures = true,
            sessionId = 1L,
            operationEpoch = 1L,
            installId = "install-ui-1",
            appUserId = "user_ui_1",
            isAnonymous = false,
            activeEntitlementKeys = emptySet(),
            queuedAttributes = emptyMap(),
        )
        return PresentationCoordinator(
            screenRepository = repository,
            runtimeSnapshotProvider = { snap },
            operationEpochProvider = { 1L },
            onScreenShown = onShown,
            telemetryQueue = telemetryQueue,
        )
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun sampleFlow(): ResolvedFlow = ResolvedFlowDecoder.decode(sampleFlowJson())

    private fun sampleFlowJson(): String = """
        {
          "type": "Flow",
          "schemaVersion": "1.0",
          "compilerDigest": "ui-test",
          "minSdkVersion": "0.0.1",
          "capabilities": [],
          "id": "paywall_home",
          "language": "en-US",
          "direction": "ltr",
          "entry": "main",
          "screens": [
            {
              "type": "Screen",
              "id": "main",
              "presentation": "fullscreen",
              "body": {
                "type": "ScreenBody",
                "child": {
                  "type": "Column",
                  "children": [
                    { "type": "Text", "text": [{ "type": "literal", "value": "Hello" }] }
                  ]
                }
              }
            }
          ]
        }
    """.trimIndent()
}
