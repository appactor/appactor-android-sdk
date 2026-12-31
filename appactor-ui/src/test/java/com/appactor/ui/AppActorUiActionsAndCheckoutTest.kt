package com.appactor.ui

import android.app.Activity
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorEntitlementInfo
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorOffering
import com.appactor.android.models.AppActorPackage
import com.appactor.android.models.AppActorPackageType
import com.appactor.android.models.AppActorPricingPhase
import com.appactor.android.models.AppActorPurchaseInfo
import com.appactor.android.models.AppActorPurchaseResult
import com.appactor.android.models.AppActorRecurrenceMode
import com.appactor.android.models.AppActorStore
import com.appactor.android.spi.AppActorScreensRuntimeSnapshot
import com.appactor.android.spi.AppActorScreensScreenContext
import com.appactor.android.spi.AppActorScreensSpi
import com.appactor.android.spi.InternalAppActorScreensApi
import com.appactor.screens.NavigationAction
import com.appactor.screens.PresentationCoordinator
import com.appactor.screens.PreparedPresentation
import com.appactor.screens.ResolvedFlowDecoder
import com.appactor.screens.ResolvedScreen
import com.appactor.screens.ScreenEnvironment
import com.appactor.screens.ScreenOperationResult
import com.appactor.screens.ScreenRepository
import com.appactor.screens.ScreenTelemetryQueue
import com.appactor.screens.ScreenTextDirection
import com.appactor.screens.StoreWordForms
import com.appactor.screens.StoreWords
import com.google.crypto.tink.subtle.Ed25519Sign
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

@OptIn(InternalAppActorScreensApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppActorUiActionsAndCheckoutTest {
    private lateinit var tempDir: File
    private lateinit var server: MockWebServer
    private lateinit var keyPair: Ed25519Sign.KeyPair
    private lateinit var signer: Ed25519Sign
    private lateinit var keyId: String

    private val apiKey = "pk_test_ui_actions"
    private val screenRowId = "00000000-0000-7000-8000-000000000051"
    private val buildId = "00000000-0000-7000-8000-000000000052"
    private val revisionId = "00000000-0000-7000-8000-000000000053"
    private val cdnNs = "abcdef0123456789abcdef0123456789"

    @Before
    fun setUp() {
        ShadowDialog.reset()
        tempDir = Files.createTempDirectory("appactor-ui-actions-test").toFile()
        server = MockWebServer()
        server.start()
        keyPair = Ed25519Sign.KeyPair.newKeyPair()
        signer = Ed25519Sign(keyPair.privateKey)
        keyId = AppActorScreensSpi.computeEd25519KeyId(keyPair.publicKey)
    }

    @After
    fun tearDown() {
        // Drain pending GlobalSnapshotManager / AndroidUiDispatcher callbacks before Robolectric
        // resets the main Looper between tests, preventing stuck scheduledFrameDispatch flags.
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        server.shutdown()
        tempDir.deleteRecursively()
    }

    @Test
    fun `custom action enforces 15s timeout suppresses late results and excludes oauth`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val registry = ScreenActionRegistry()
        val seenContexts = mutableListOf<ScreenActionContext>()
        val lateFinished = CompletableDeferred<Unit>()

        registry.registerCustomAction("fast") { ctx ->
            seenContexts.add(ctx)
            delay(500L)
            ScreenCustomActionResult.Completed("ok")
        }
        registry.registerCustomAction("slow_noncancellable") { ctx ->
            seenContexts.add(ctx)
            withContext(NonCancellable) {
                delay(16_500L)
            }
            lateFinished.complete(Unit)
            ScreenCustomActionResult.Completed("late_value")
        }
        registry.registerCustomAction("nav_away") {
            delay(5_000L)
            ScreenCustomActionResult.Completed("after_nav")
        }
        registry.registerUrlOpener { url, _, _ ->
            assertEquals("https://oauth.example.com/start", url)
            delay(25_000L)
            true
        }

        val session = ScreenPresentationSession.local(
            flow = twoScreenFlow(),
            actionRegistry = registry,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )

        // 1. Fast custom action correlates cleanly by (presentationId, callId).
        val fastDeferred = async {
            session.dispatchTapAction(
                buildJsonObject {
                    put("type", "customAction")
                    put("name", "fast")
                },
                sourceNodeId = "btn_fast",
            )
        }
        advanceTimeBy(500L)
        runCurrent()
        val fastResult = fastDeferred.await()
        assertEquals(ScreenActionDeliveryStatus.COMPLETED, fastResult.status)
        assertEquals("ok", fastResult.value)
        assertEquals(ScreenActionContext(name = "fast", screenId = "s1", payload = null), seenContexts.first())

        // 2. Slow ordinary custom action times out strictly at 15s and suppresses late NonCancellable return.
        val slowDeferred = async {
            session.dispatchTapAction(
                buildJsonObject {
                    put("type", "customAction")
                    put("name", "slow_noncancellable")
                    put("screen", "s2")
                },
                sourceNodeId = "btn_slow",
            )
        }
        advanceTimeBy(15_000L)
        runCurrent()
        val slowResult = slowDeferred.await()
        assertEquals(ScreenActionDeliveryStatus.TIMED_OUT, slowResult.status)
        assertEquals(ScreenActionDeliveryStatus.TIMED_OUT, session.lastCustomActionStatus)
        assertEquals(listOf("s1"), session.navigationState.stack)

        advanceTimeBy(2_000L)
        runCurrent()
        assertTrue(lateFinished.isCompleted)
        assertEquals(ScreenActionDeliveryStatus.TIMED_OUT, session.lastCustomActionStatus)
        assertEquals(listOf("s1"), session.navigationState.stack)
        assertEquals(1, session.suppressedLateActionCount.get())

        // 3. Navigating away invalidates in-flight custom action results (no second transition).
        val navActionDeferred = async {
            session.dispatchTapAction(
                buildJsonObject {
                    put("type", "customAction")
                    put("name", "nav_away")
                    put("screen", "s1")
                },
                sourceNodeId = "btn_nav_action",
            )
        }
        runCurrent()
        session.applyNavigationAction(NavigationAction(type = "navigate", screen = "s2", stack = "push"))
        val navSuppressed = navActionDeferred.await()
        assertEquals(ScreenActionDeliveryStatus.STALE_SUPPRESSED, navSuppressed.status)
        assertEquals(listOf("s1", "s2"), session.navigationState.stack)
        advanceTimeBy(6_000L)
        runCurrent()
        assertEquals(listOf("s1", "s2"), session.navigationState.stack)

        // 4. External HTTPS / OAuth return (>15s) is excluded from timeout; non-HTTPS rejected immediately.
        val badUrlResult = session.dispatchTapAction(
            buildJsonObject {
                put("type", "openUrl")
                put("url", "http://insecure.example.com")
            },
            sourceNodeId = "btn_bad_url",
        )
        assertEquals(ScreenActionDeliveryStatus.FAILED, badUrlResult.status)

        val oauthDeferred = async {
            session.dispatchTapAction(
                buildJsonObject {
                    put("type", "openUrl")
                    put("url", "https://oauth.example.com/start")
                },
                sourceNodeId = "btn_oauth",
            )
        }
        advanceTimeBy(25_000L)
        runCurrent()
        assertEquals(ScreenActionDeliveryStatus.COMPLETED, oauthDeferred.await().status)
    }

    @Test
    fun `only registered completed actions navigate to a screen or request a flow`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val outcomes = listOf(
            ScreenCustomActionResult.Completed() to ScreenActionDeliveryStatus.COMPLETED,
            ScreenCustomActionResult.Cancelled to ScreenActionDeliveryStatus.CANCELLED,
            ScreenCustomActionResult.Denied to ScreenActionDeliveryStatus.DENIED,
            ScreenCustomActionResult.Restricted to ScreenActionDeliveryStatus.RESTRICTED,
            ScreenCustomActionResult.Failed("error") to ScreenActionDeliveryStatus.FAILED,
            ScreenCustomActionResult.Unavailable to ScreenActionDeliveryStatus.UNAVAILABLE,
            ScreenCustomActionResult.Ignored to ScreenActionDeliveryStatus.IGNORED,
            null to ScreenActionDeliveryStatus.UNAVAILABLE,
        )
        for ((outcome, expected) in outcomes) {
            for (target in listOf("screen", "flow")) {
                val registry = ScreenActionRegistry()
                if (outcome != null) registry.registerCustomAction("save") { outcome }
                val events = mutableListOf<ScreenEvent>()
                val session = ScreenPresentationSession.local(
                    flow = twoScreenFlow(),
                    actionRegistry = registry,
                    mainDispatcher = dispatcher,
                    onEvent = { events.add(it) },
                )
                val action = buildJsonObject {
                    put("type", "customAction")
                    put("name", "save")
                    put(target, "s2")
                }
                val result = session.dispatchTapAction(action, sourceNodeId = "save")
                val completed = outcome is ScreenCustomActionResult.Completed
                val label = "$target / $outcome"
                assertEquals(label, expected, result.status)
                assertEquals(label, expected, session.lastCustomActionStatus)
                assertEquals(label, if (completed && target == "screen") listOf("s1", "s2") else listOf("s1"), session.navigationState.stack)
                assertEquals(label, completed && target == "flow", ScreenEvent.FlowRequested("s2") in events)
                assertEquals(label, completed, events.any { it is ScreenEvent.CustomActionCompleted })
            }
        }
    }

    @Test
    fun `customAction validates required fields and choices before invoking a handler with a target`() = runTest {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow", "schemaVersion": "1.0", "compilerDigest": "gates", "minSdkVersion": "0.0.1",
              "id": "form", "language": "en", "direction": "ltr", "entry": "s1",
              "screens": [
                { "type": "Screen", "id": "s1",
                  "gates": [{ "kind": "choice", "name": "goal", "values": ["learn"], "minAnswers": 1 }],
                  "body": { "type": "ScreenBody", "child": { "type": "Column", "children": [
                    { "type": "TextField", "name": "email", "required": true },
                    { "type": "ChoiceGroup", "name": "goal", "select": "one", "required": true,
                      "children": [{ "type": "Choice", "value": "learn" }] }
                  ] } }
                },
                { "type": "Screen", "id": "s2" }
              ]
            }
            """.trimIndent(),
        )
        var calls = 0
        val registry = ScreenActionRegistry()
        registry.registerCustomAction("save") {
            calls++
            ScreenCustomActionResult.Completed()
        }
        val events = mutableListOf<ScreenEvent>()
        val session = ScreenPresentationSession.local(
            flow = flow,
            actionRegistry = registry,
            mainDispatcher = StandardTestDispatcher(testScheduler),
            onEvent = { events.add(it) },
        )
        suspend fun save(target: String, waits: Boolean) = session.dispatchTapAction(
            buildJsonObject {
                put("type", "customAction")
                put("name", "save")
                put(target, "s2")
            },
            sourceNodeId = "save",
            waits = waits,
        ).status

        assertEquals(ScreenActionDeliveryStatus.IGNORED, save("screen", waits = true))
        assertEquals(setOf("email", "goal"), session.fieldErrors.keys)
        session.setFieldValue("email", "user@example.com")
        assertEquals(ScreenActionDeliveryStatus.IGNORED, save("flow", waits = false))
        assertEquals(setOf("goal"), session.fieldErrors.keys)
        assertEquals(0, calls)
        assertTrue(events.isEmpty())
        assertEquals(listOf("s1"), session.navigationState.stack)

        session.setChoiceSelection("goal", listOf("learn"))
        assertEquals(ScreenActionDeliveryStatus.COMPLETED, save("screen", waits = true))
        assertEquals(1, calls)
        assertEquals(listOf("s1", "s2"), session.navigationState.stack)
    }

    private fun customActionForm() = ResolvedFlowDecoder.decode(
        """
        {
          "type": "Flow", "schemaVersion": "1.0", "compilerDigest": "custom-gate", "minSdkVersion": "0.0.1",
          "id": "form", "language": "en", "direction": "ltr", "entry": "s1",
          "screens": [
            { "type": "Screen", "id": "s1", "body": { "type": "ScreenBody",
              "child": { "type": "Column", "children": [
                { "type": "TextField", "name": "email", "required": true },
                { "type": "Button", "waits": false, "accessibilityLabel": "Continue",
                  "onTap": { "type": "customAction", "name": "save", "screen": "s2" } }
              ] }
            } },
            { "type": "Screen", "id": "s2" }
          ]
        }
        """.trimIndent(),
    )

    @Test
    fun `customAction without a target runs with an empty required field`() = runTest {
        val registry = ScreenActionRegistry()
        registry.registerCustomAction("save") { ScreenCustomActionResult.Completed("saved") }
        val session = ScreenPresentationSession.local(
            flow = customActionForm(),
            actionRegistry = registry,
            mainDispatcher = StandardTestDispatcher(testScheduler),
        )
        val result = session.dispatchTapAction(
            buildJsonObject {
                put("type", "customAction")
                put("name", "save")
            },
            sourceNodeId = "save",
            waits = false,
        )
        assertEquals(ScreenActionDeliveryStatus.COMPLETED, result.status)
        assertEquals("saved", result.value)
        assertTrue(session.fieldErrors.isEmpty())
    }

    @Test
    fun `customAction button with a screen exposes the required input gate even when waits is false`() {
        val session = ScreenPresentationSession.local(flow = customActionForm())
        session.setLifecycleState(visible = true, backgrounded = false, covered = false)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent { FlowView(session = session) }
            fun gateDescription(): String? {
                measureAndLayout(controller)
                val root = findRootForTest(controller.get().window.decorView)!!
                return collectSemanticsNodes(root.semanticsOwner.unmergedRootSemanticsNode)
                    .single { it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf("Continue") }
                    .config.getOrNull(SemanticsProperties.StateDescription)
            }
            assertEquals("Complete required inputs to continue", gateDescription())
            session.setFieldValue("email", "user@example.com")
            assertNull(gateDescription())
        } finally {
            session.dismiss()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `legacy action aliases and fallback router cannot complete a custom action`() = runTest {
        val registry = ScreenActionRegistry()
        var calls = 0
        registry.registerCustomAction("save") {
            calls++
            ScreenCustomActionResult.Completed()
        }
        val session = ScreenPresentationSession.local(
            flow = twoScreenFlow(),
            mainDispatcher = StandardTestDispatcher(testScheduler),
            actionRegistry = registry,
            actionRouter = { _, _ -> calls++ },
        )
        suspend fun tap(type: String, key: String, name: String) = session.dispatchTapAction(
            buildJsonObject {
                put("type", type)
                put(key, name)
                put("screen", "s2")
            },
            sourceNodeId = "save",
        ).status

        assertEquals(ScreenActionDeliveryStatus.IGNORED, tap("action", "name", "save"))
        assertEquals(ScreenActionDeliveryStatus.IGNORED, tap("customAction", "action", "save"))
        assertEquals(ScreenActionDeliveryStatus.UNAVAILABLE, tap("customAction", "name", "missing"))
        assertEquals(0, calls)
        assertEquals(listOf("s1"), session.navigationState.stack)
    }

    @Test
    fun `customAction waits for completion and dismissal suppresses navigation`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val registry = ScreenActionRegistry()
        val customGate = CompletableDeferred<Unit>()
        val dismissGate = CompletableDeferred<Unit>()

        registry.registerCustomAction("save") {
            customGate.await()
            ScreenCustomActionResult.Completed("ok")
        }
        registry.registerCustomAction("slow_dismiss") {
            dismissGate.await()
            ScreenCustomActionResult.Completed("ok")
        }

        val saveSession = ScreenPresentationSession.local(
            flow = twoScreenFlow(),
            actionRegistry = registry,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        val saveDeferred = async {
            saveSession.dispatchTapAction(
                buildJsonObject {
                    put("type", "customAction")
                    put("name", "save")
                    put("screen", "s2")
                    put("stack", "replace")
                },
                sourceNodeId = "btn_save",
            )
        }
        runCurrent()
        assertEquals(listOf("s1"), saveSession.navigationState.stack)
        customGate.complete(Unit)
        runCurrent()
        assertEquals(ScreenActionDeliveryStatus.COMPLETED, saveDeferred.await().status)
        assertEquals(listOf("s2"), saveSession.navigationState.stack)

        val dismissSession = ScreenPresentationSession.local(
            flow = twoScreenFlow(),
            actionRegistry = registry,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        val dismissDeferred = async {
            dismissSession.dispatchTapAction(
                buildJsonObject {
                    put("type", "customAction")
                    put("name", "slow_dismiss")
                    put("screen", "s2")
                },
                sourceNodeId = "btn_dismiss_stale",
            )
        }
        runCurrent()
        dismissSession.dismiss()
        dismissGate.complete(Unit)
        runCurrent()
        assertEquals(ScreenActionDeliveryStatus.STALE_SUPPRESSED, dismissDeferred.await().status)
        assertTrue(dismissSession.isDismissed)
        assertEquals(listOf("s1"), dismissSession.navigationState.stack)
    }

    @Test
    fun `screen_shown impression fires strictly once across backgrounding checkout and browser return`() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor()
        val ioExecutor = Executors.newSingleThreadExecutor()
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        try {
            val impressions = AtomicInteger(0)
            val firstCommit = CountDownLatch(1)
            val prepared = prepareSignedPresentation(ScreenEnvironment.PRODUCTION) {
                impressions.incrementAndGet()
                firstCommit.countDown()
            }
            val session = ScreenPresentationSession(
                presentationId = prepared.presentationId,
                flow = twoScreenFlow(),
                prepared = prepared,
                ownerApiKey = apiKey,
                impressionDispatcher = ioDispatcher,
                mainDispatcher = mainDispatcher,
                actionDispatcher = mainDispatcher,
            )

            session.setLifecycleState(visible = true, backgrounded = false, covered = false)
            session.onContentRendered()
            assertTrue("Expected first screen_shown commit", firstCommit.await(5, TimeUnit.SECONDS))
            // Wait for mainDispatcher to publish hasCommittedImpression after onShown returns.
            val deadline = System.currentTimeMillis() + 2_000L
            while (!session.hasCommittedImpression && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L)
            }
            assertEquals(1, impressions.get())
            assertTrue(session.hasCommittedImpression)

            // Simulate Play Billing sheet & external browser handoff: pause -> stop -> start -> resume.
            session.setLifecycleState(visible = true, backgrounded = false, covered = true)
            session.setLifecycleState(visible = false, backgrounded = true, covered = true)
            session.setLifecycleState(visible = true, backgrounded = false, covered = true)
            session.setLifecycleState(visible = true, backgrounded = false, covered = false)
            session.onContentRendered()
            kotlinx.coroutines.withContext(ioDispatcher) {}
            kotlinx.coroutines.withContext(mainDispatcher) {}

            assertEquals(1, impressions.get())
            session.dismiss()
        } finally {
            mainExecutor.shutdownNow()
            ioExecutor.shutdownNow()
        }
    }

    @Test
    fun `fresh price gate compares full terms blocks launch on change and proceeds only after confirmation`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val initialPhase = AppActorPricingPhase(
            billingPeriod = "P1Y",
            formattedPrice = "₺499,00",
            priceAmountMicros = 499_000_000L,
            currencyCode = "TRY",
            recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
        )
        val trialPhase = AppActorPricingPhase(
            billingPeriod = "P7D",
            formattedPrice = "₺0,00",
            priceAmountMicros = 0L,
            currencyCode = "TRY",
            billingCycleCount = 1,
            recurrenceMode = AppActorRecurrenceMode.FiniteRecurring,
        )
        val higherPhase = initialPhase.copy(
            formattedPrice = "₺599,00",
            priceAmountMicros = 599_000_000L,
        )
        val usdPhase = initialPhase.copy(
            formattedPrice = "$19.99",
            priceAmountMicros = 19_990_000L,
            currencyCode = "USD",
        )

        val displayed = resolvedPkg("annual", listOf(trialPhase, initialPhase))
        var nextRefreshed = displayed
        val purchaseCalls = mutableListOf<List<AppActorPricingPhase>>()
        val gateway = object : ScreenCheckoutGateway {
            override suspend fun fetchOfferings(
                forceRefresh: Boolean,
                offeringKey: String?,
            ): Map<String, ResolvedCheckoutPackage> {
                assertTrue("Checkout must call offerings(forceRefresh = true)", forceRefresh)
                return mapOf("annual" to nextRefreshed)
            }

            override suspend fun purchase(
                activity: Activity?,
                resolved: ResolvedCheckoutPackage,
                expectedPricingPhases: List<AppActorPricingPhase>,
                screenContext: AppActorScreensScreenContext?,
            ): ScreenPurchaseOutcome {
                purchaseCalls.add(expectedPricingPhases)
                return ScreenPurchaseOutcome.Success("annual", "pro_annual", "GPA.1", setOf("pro"))
            }

            override suspend fun restore(): ScreenRestoreOutcome = ScreenRestoreOutcome.Success(setOf("pro"))
        }

        val session = ScreenPresentationSession.local(
            flow = twoScreenFlow(),
            checkoutGateway = gateway,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
            dismissOnPurchase = false,
        )
        session.seedResolvedPackages(null, mapOf("annual" to displayed))
        session.recordDisplayedPackageTerms(null, "annual", displayed.terms)

        // Unchanged terms launch directly.
        session.dispatchTapAction(
            buildJsonObject { put("type", "purchase"); put("package", "annual") },
            sourceNodeId = "buy",
        )
        assertNull(session.pendingPriceConfirmation)
        assertEquals(1, purchaseCalls.size)

        // Price change on SAME lookupKey blocks launch until confirmed.
        nextRefreshed = resolvedPkg("annual", listOf(trialPhase, higherPhase)).copy(
            appActorPackage = AppActorPackage(id = "pkg", store = AppActorStore.PlayStore, productId = "pro_annual"),
        )
        session.dispatchTapAction(
            buildJsonObject { put("type", "purchase"); put("package", "annual") },
            sourceNodeId = "buy",
        )
        assertNotNull(session.pendingPriceConfirmation)
        assertEquals(1, purchaseCalls.size)

        // Declining cancels checkout without launching Billing.
        session.dismissPendingPurchase()
        assertNull(session.pendingPriceConfirmation)
        assertEquals(ScreenPurchaseOutcome.Cancelled("annual", "pro_annual"), session.lastPurchaseOutcome)
        assertEquals(1, purchaseCalls.size)

        // Currency change on SAME lookupKey also blocks.
        nextRefreshed = resolvedPkg("annual", listOf(trialPhase, usdPhase))
        session.dispatchTapAction(
            buildJsonObject { put("type", "purchase"); put("package", "annual") },
            sourceNodeId = "buy",
        )
        assertNotNull(session.pendingPriceConfirmation)
        assertEquals(1, purchaseCalls.size)
        session.dismissPendingPurchase()

        // Trial removed (same recurring price & lookupKey!) still blocks and passes refreshed phases on confirm.
        nextRefreshed = resolvedPkg("annual", listOf(initialPhase))
        session.dispatchTapAction(
            buildJsonObject { put("type", "purchase"); put("package", "annual") },
            sourceNodeId = "buy",
        )
        assertNotNull(session.pendingPriceConfirmation)
        assertEquals(1, purchaseCalls.size)

        // Confirm pending change and verify refreshed expectedPricingPhases are passed.
        session.confirmPendingPurchase()
        runCurrent()
        assertEquals(2, purchaseCalls.size)
        assertEquals(listOf(initialPhase), purchaseCalls.last())
        assertTrue(session.lastPurchaseOutcome is ScreenPurchaseOutcome.Success)
    }

    @Test
    fun `price confirmation dialog renders previous and updated terms`() {
        val displayedTerms = ScreenPackageTerms(
            lookupKey = "annual",
            formattedPrice = "₺499,00",
            priceAmountMicros = 499_000_000L,
            currencyCode = "TRY",
            trialSummary = "7 day free trial",
        )
        val refreshedTerms = displayedTerms.copy(
            formattedPrice = "₺599,00",
            priceAmountMicros = 599_000_000L,
            trialSummary = "3 day free trial",
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                PriceChangeConfirmationBody(
                    confirmation = PendingPriceConfirmation(
                        packageKey = "annual",
                        offeringKey = null,
                        displayName = "Annual Pro",
                        displayedTerms = displayedTerms,
                        refreshedTerms = refreshedTerms,
                    ),
                )
            }
            measureAndLayout(controller)
            val texts = collectTexts(controller.get().window.decorView)
            assertTrue("Expected package name in confirmation body: $texts", texts.any { it.contains("Annual Pro") })
            assertTrue("Expected previous price & trial in body: $texts", texts.any { it.contains("₺499,00") && it.contains("7 day free trial") })
            assertTrue("Expected updated price & trial in body: $texts", texts.any { it.contains("₺599,00") && it.contains("3 day free trial") })
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `checkout maps only the Play order ID and preserves queued customer info`() {
        fun map(result: AppActorPurchaseResult) =
            LiveAppActorCheckoutGateway.mapPurchaseResult(result, packageKey = "annual", fallbackProductId = "fallback")

        val info = AppActorCustomerInfo(
            entitlements = mapOf("pro" to AppActorEntitlementInfo(identifier = "pro", isActive = true)),
        )
        val purchase = AppActorPurchaseInfo(
            store = AppActorStore.PlayStore,
            productId = "pro_annual",
            transactionId = "GPA.1",
            originalTransactionId = "purchase-token",
        )
        val noOrder = purchase.copy(transactionId = null)
        assertEquals(
            ScreenPurchaseOutcome.Success("annual", "pro_annual", "GPA.1", setOf("pro")),
            map(AppActorPurchaseResult.Success(info, purchase)),
        )
        assertEquals(
            ScreenPurchaseOutcome.Success("annual", "pro_annual", null, emptySet()),
            map(AppActorPurchaseResult.Success(AppActorCustomerInfo.empty, noOrder)),
        )
        assertEquals(
            ScreenPurchaseOutcome.Queued("annual", "pro_annual", "GPA.1", setOf("pro")),
            map(AppActorPurchaseResult.Queued(info, purchase)),
        )
        assertEquals(
            ScreenPurchaseOutcome.Queued("annual", "pro_annual", null, emptySet()),
            map(AppActorPurchaseResult.Queued(AppActorCustomerInfo.empty, noOrder)),
        )
        assertEquals(ScreenPurchaseOutcome.Queued("annual", "fallback"), map(AppActorPurchaseResult.Queued()))
        assertEquals(ScreenPurchaseOutcome.Pending("annual", "fallback"), map(AppActorPurchaseResult.Pending))
        assertEquals(ScreenPurchaseOutcome.Cancelled("annual", "fallback"), map(AppActorPurchaseResult.Cancelled))
    }

    @Test
    fun `checkout prefers the Play SKU when purchase info is missing`() = runTest {
        val base = resolvedPkg("annual", listOf(AppActorPricingPhase("P1Y", "$49.99", 49_990_000L, "USD")))
        val product = AppActorPackage(
            id = "pkg",
            store = AppActorStore.PlayStore,
            productId = "logical_annual",
            storeProductId = "pro_annual",
        )
        val pkg = base.copy(appActorPackage = product, terms = base.terms.copy(storeProductId = "terms_sku"))
        fun map(result: AppActorPurchaseResult) =
            LiveAppActorCheckoutGateway.mapPurchaseResult(result, pkg.lookupKey, pkg.productId)

        assertEquals(ScreenPurchaseOutcome.Queued("annual", "pro_annual"), map(AppActorPurchaseResult.Queued()))
        assertEquals(ScreenPurchaseOutcome.Pending("annual", "pro_annual"), map(AppActorPurchaseResult.Pending))
        assertEquals(ScreenPurchaseOutcome.Cancelled("annual", "pro_annual"), map(AppActorPurchaseResult.Cancelled))

        val noSku = product.copy(storeProductId = " ")
        assertEquals("logical_annual", pkg.copy(appActorPackage = noSku).productId)
        assertEquals("terms_sku", pkg.copy(appActorPackage = noSku.copy(productId = " ")).productId)
        assertEquals("terms_sku", pkg.copy(appActorPackage = null).productId)

        val failed = LiveAppActorCheckoutGateway.purchase(null, pkg, emptyList(), null)
        assertEquals("annual", failed.packageKey)
        assertEquals("pro_annual", failed.productId)
        assertTrue(failed is ScreenPurchaseOutcome.Failed)
        val error = AppActorError.Network("offline")
        assertEquals(
            ScreenPurchaseOutcome.Failed("annual", "pro_annual", "offline", "NETWORK"),
            pkg.purchaseFailure(error.message, error),
        )
        assertEquals(ScreenRestoreOutcome.Failed("offline", "NETWORK"), error.toRestoreFailure())
    }

    @Test
    fun `purchase outcomes stay strictly distinct and never collapse queued or pending`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var nextOutcome: ScreenPurchaseOutcome = ScreenPurchaseOutcome.Queued("annual", "pro_annual")
        val pkg = resolvedPkg(
            "annual",
            listOf(
                AppActorPricingPhase(
                    billingPeriod = "P1Y",
                    formattedPrice = "₺499,00",
                    priceAmountMicros = 499_000_000L,
                    currencyCode = "TRY",
                    recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
                ),
            ),
        )
        val session = ScreenPresentationSession.local(
            flow = twoScreenFlow(),
            checkoutGateway = object : ScreenCheckoutGateway {
                override suspend fun fetchOfferings(
                    forceRefresh: Boolean,
                    offeringKey: String?,
                ): Map<String, ResolvedCheckoutPackage> = mapOf("annual" to pkg)

                override suspend fun purchase(
                    activity: Activity?,
                    resolved: ResolvedCheckoutPackage,
                    expectedPricingPhases: List<AppActorPricingPhase>,
                    screenContext: AppActorScreensScreenContext?,
                ): ScreenPurchaseOutcome = nextOutcome

                override suspend fun restore(): ScreenRestoreOutcome = ScreenRestoreOutcome.Success()
            },
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
            dismissOnPurchase = false,
        )
        session.seedResolvedPackages(null, mapOf("annual" to pkg))
        session.recordDisplayedPackageTerms(null, "annual", pkg.terms)

        listOf(
            ScreenPurchaseOutcome.Success("annual", "pro_annual", "GPA.1", setOf("pro")),
            ScreenPurchaseOutcome.Queued("annual", "pro_annual"),
            ScreenPurchaseOutcome.Pending("annual", "pro_annual"),
            ScreenPurchaseOutcome.Cancelled("annual", "pro_annual"),
            ScreenPurchaseOutcome.Failed("annual", "pro_annual", "Network down", "NETWORK"),
        ).forEach { expected ->
            nextOutcome = expected
            session.dispatchTapAction(
                buildJsonObject { put("type", "purchase"); put("package", "annual") },
                sourceNodeId = "buy",
            )
            assertEquals(expected, session.lastPurchaseOutcome)
        }
    }

    @Test
    fun `missing displayed terms and blank currency trigger confirmation and explicit delivery statuses`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recurring = AppActorPricingPhase(
            billingPeriod = "P1Y",
            formattedPrice = "$49.99",
            priceAmountMicros = 49_990_000L,
            currencyCode = "USD",
            recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
        )
        val refreshedPkg = resolvedPkg("annual", listOf(recurring))
        var purchaseOutcome: ScreenPurchaseOutcome = ScreenPurchaseOutcome.Queued("annual", "pro_annual")
        var purchaseCalls = 0
        val gateway = object : ScreenCheckoutGateway {
            override suspend fun fetchOfferings(
                forceRefresh: Boolean,
                offeringKey: String?,
            ): Map<String, ResolvedCheckoutPackage> = mapOf("annual" to refreshedPkg)

            override suspend fun purchase(
                activity: Activity?,
                resolved: ResolvedCheckoutPackage,
                expectedPricingPhases: List<AppActorPricingPhase>,
                screenContext: AppActorScreensScreenContext?,
            ): ScreenPurchaseOutcome {
                purchaseCalls += 1
                return purchaseOutcome
            }

            override suspend fun restore(): ScreenRestoreOutcome = ScreenRestoreOutcome.Success()
        }

        // Unstructured fallback must reject blank vs non-blank currency (and mismatched currencies).
        val blankCurrency = ScreenPackageTerms(lookupKey = "annual", formattedPrice = "$49.99", currencyCode = "")
        val usdCurrency = ScreenPackageTerms(lookupKey = "annual", formattedPrice = "$49.99", currencyCode = "USD")
        val tryCurrency = ScreenPackageTerms(lookupKey = "annual", formattedPrice = "$49.99", currencyCode = "TRY")
        assertFalse(blankCurrency.matchesTerms(usdCurrency))
        assertFalse(usdCurrency.matchesTerms(blankCurrency))
        assertFalse(usdCurrency.matchesTerms(tryCurrency))
        assertTrue(usdCurrency.matchesTerms(usdCurrency.copy(currencyCode = "usd")))

        // Missing displayed terms must trigger confirmation rather than launching checkout.
        val session = ScreenPresentationSession.local(
            flow = twoScreenFlow(),
            checkoutGateway = gateway,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
            dismissOnPurchase = false,
        )
        val confirmResult = session.dispatchTapAction(
            buildJsonObject { put("type", "purchase"); put("package", "annual") },
            sourceNodeId = "buy",
        )
        assertEquals(ScreenActionDeliveryStatus.CONFIRMATION_REQUIRED, confirmResult.status)
        assertNotNull(session.pendingPriceConfirmation)
        assertNull(session.pendingPriceConfirmation!!.displayedTerms)
        assertEquals(0, purchaseCalls)

        // Dialog body handles missing previous terms cleanly.
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                PriceChangeConfirmationBody(confirmation = session.pendingPriceConfirmation!!)
            }
            measureAndLayout(controller)
            val texts = collectTexts(controller.get().window.decorView)
            assertTrue("Expected unavailable previous copy: $texts", texts.any { it.contains("Unavailable") })
        } finally {
            destroyActivity(controller)
        }
        session.dismissPendingPurchase()

        // Blank-currency unstructured summary also triggers confirmation.
        val blankSession = ScreenPresentationSession.local(
            flow = twoScreenFlow(),
            packages = mapOf("annual" to ScreenPackageSummary(lookupKey = "annual", priceString = "$49.99", currencyCode = "")),
            checkoutGateway = gateway,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        val blankResult = blankSession.dispatchTapAction(
            buildJsonObject { put("type", "purchase"); put("package", "annual") },
            sourceNodeId = "buy",
        )
        assertEquals(ScreenActionDeliveryStatus.CONFIRMATION_REQUIRED, blankResult.status)
        assertEquals(0, purchaseCalls)

        // Queued and Pending purchase outcomes use explicit non-success delivery statuses.
        session.seedResolvedPackages(null, mapOf("annual" to refreshedPkg))
        session.recordDisplayedPackageTerms(null, "annual", refreshedPkg.terms)
        purchaseOutcome = ScreenPurchaseOutcome.Queued("annual", "pro_annual")
        val queuedResult = session.dispatchTapAction(
            buildJsonObject { put("type", "purchase"); put("package", "annual") },
            sourceNodeId = "buy",
        )
        assertEquals(ScreenActionDeliveryStatus.QUEUED, queuedResult.status)

        purchaseOutcome = ScreenPurchaseOutcome.Pending("annual", "pro_annual")
        val pendingResult = session.dispatchTapAction(
            buildJsonObject { put("type", "purchase"); put("package", "annual") },
            sourceNodeId = "buy",
        )
        assertEquals(ScreenActionDeliveryStatus.PENDING, pendingResult.status)
    }

    @Test
    fun `named offering identity preserved across selection scoped summary and separate purchase button`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b5-named-offering",
              "minSdkVersion": "0.0.1",
              "id": "named_off",
              "language": "en",
              "direction": "ltr",
              "entry": "p1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "p1",
                  "defaultPackage": "annual",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "children": [
                        {
                          "type": "Package",
                          "key": "annual",
                          "child": {
                            "type": "Button",
                            "testTag": "pkg_current",
                            "onTap": { "type": "select", "package": "annual" },
                            "child": { "type": "Text", "text": [{ "type": "variable", "name": "price" }] }
                          }
                        },
                        {
                          "type": "Package",
                          "key": "annual",
                          "offering": "promo",
                          "child": {
                            "type": "Button",
                            "testTag": "pkg_promo",
                            "onTap": { "type": "select", "package": "annual" },
                            "child": { "type": "Text", "text": [{ "type": "variable", "name": "price" }] }
                          }
                        },
                        {
                          "type": "Button",
                          "testTag": "cta_buy",
                          "onTap": { "type": "purchase" },
                          "child": { "type": "Text", "text": [{ "type": "literal", "value": "Continue" }] }
                        }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val currentPhase = AppActorPricingPhase(
            billingPeriod = "P1Y",
            formattedPrice = "$99.99",
            priceAmountMicros = 99_990_000L,
            currencyCode = "USD",
            recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
        )
        val promoPhase = currentPhase.copy(
            formattedPrice = "$49.99",
            priceAmountMicros = 49_990_000L,
        )
        val currentPkg = resolvedPkg("annual", listOf(currentPhase))
        val promoPkg = resolvedPkg("annual", listOf(promoPhase)).copy(offeringKey = "promo")

        val refreshedOfferings = mutableListOf<String?>()
        val purchasedProducts = mutableListOf<Pair<String?, String>>()
        val gateway = object : ScreenCheckoutGateway {
            override suspend fun fetchOfferings(
                forceRefresh: Boolean,
                offeringKey: String?,
            ): Map<String, ResolvedCheckoutPackage> {
                if (forceRefresh) {
                    refreshedOfferings.add(offeringKey)
                }
                return mapOf("annual" to if (offeringKey == "promo") promoPkg else currentPkg)
            }

            override suspend fun purchase(
                activity: Activity?,
                resolved: ResolvedCheckoutPackage,
                expectedPricingPhases: List<AppActorPricingPhase>,
                screenContext: AppActorScreensScreenContext?,
            ): ScreenPurchaseOutcome {
                purchasedProducts.add(resolved.offeringKey to resolved.lookupKey)
                return ScreenPurchaseOutcome.Success(resolved.lookupKey, resolved.offeringKey ?: "current", activeEntitlementKeys = setOf("pro"))
            }

            override suspend fun restore(): ScreenRestoreOutcome = ScreenRestoreOutcome.Success()
        }

        val session = ScreenPresentationSession.local(
            flow = flow,
            checkoutGateway = gateway,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        session.seedResolvedPackages(null, mapOf("annual" to currentPkg))
        session.seedResolvedPackages("promo", mapOf("annual" to promoPkg))

        // Global summary MUST NOT override promo card's scoped summary!
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
            }
            measureAndLayout(controller)
            val root = findRootForTest(controller.get().window.decorView)!!
            val nodes = collectSemanticsNodes(root.semanticsOwner.rootSemanticsNode)
            val currentNode = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "pkg_current" }
            val promoNode = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "pkg_promo" }
            assertEquals(true, currentNode.config.getOrNull(SemanticsProperties.Selected))
            assertEquals(false, promoNode.config.getOrNull(SemanticsProperties.Selected))

            val promoTexts = collectSemanticsNodes(promoNode)
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
            assertTrue("Expected promo scoped price \$49.99, got $promoTexts", promoTexts.any { it.contains("$49.99") })
            assertFalse("Global \$99.99 must not override promo card: $promoTexts", promoTexts.any { it.contains("$99.99") })

            // Selecting promo package and pressing a separate bare Purchase button buys promo, never current.
            promoNode.config.getOrNull(SemanticsActions.OnClick)!!.action!!.invoke()
            measureAndLayout(controller)
            assertEquals("promo", session.selectedOfferingKey)
            assertEquals("annual", session.selectedPackageKey)
            assertEquals("$49.99", session.selectedPackageSummary()?.priceString)

            val ctaNode = collectSemanticsNodes(root.semanticsOwner.rootSemanticsNode)
                .first { it.config.getOrNull(SemanticsProperties.TestTag) == "cta_buy" }
            ctaNode.config.getOrNull(SemanticsActions.OnClick)!!.action!!.invoke()
            runCurrent()

            assertEquals(listOf<String?>("promo"), refreshedOfferings)
            assertEquals(listOf("promo" to "annual"), purchasedProducts)
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `hidden drawnFor packages reconcile to visible eligible card or null before bare purchase`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val flowWithFallback = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b5-drawnfor",
              "minSdkVersion": "0.0.1",
              "id": "drawnfor_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "p1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "p1",
                  "defaultPackage": "annual_offer",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "children": [
                        {
                          "type": "Package",
                          "key": "annual_offer",
                          "drawnFor": "offer",
                          "child": { "type": "Text", "text": [{ "type": "literal", "value": "Hidden Offer" }] }
                        },
                        {
                          "type": "Package",
                          "key": "monthly",
                          "child": { "type": "Text", "text": [{ "type": "literal", "value": "Monthly" }] }
                        }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val basePhase = AppActorPricingPhase(
            billingPeriod = "P1M",
            formattedPrice = "$9.99",
            priceAmountMicros = 9_990_000L,
            currencyCode = "USD",
            recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
        )
        val annualNoOffer = resolvedPkg("annual_offer", listOf(basePhase.copy(billingPeriod = "P1Y", formattedPrice = "$49.99", priceAmountMicros = 49_990_000L)))
        val monthly = resolvedPkg("monthly", listOf(basePhase))
        val bought = mutableListOf<String>()
        val gateway = object : ScreenCheckoutGateway {
            override suspend fun fetchOfferings(
                forceRefresh: Boolean,
                offeringKey: String?,
            ): Map<String, ResolvedCheckoutPackage> = mapOf("annual_offer" to annualNoOffer, "monthly" to monthly)

            override suspend fun purchase(
                activity: Activity?,
                resolved: ResolvedCheckoutPackage,
                expectedPricingPhases: List<AppActorPricingPhase>,
                screenContext: AppActorScreensScreenContext?,
            ): ScreenPurchaseOutcome {
                bought.add(resolved.lookupKey)
                return ScreenPurchaseOutcome.Success(resolved.lookupKey, resolved.productId)
            }

            override suspend fun restore(): ScreenRestoreOutcome = ScreenRestoreOutcome.Success()
        }

        val session = ScreenPresentationSession.local(
            flow = flowWithFallback,
            checkoutGateway = gateway,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        session.seedResolvedPackages(null, mapOf("annual_offer" to annualNoOffer, "monthly" to monthly))
        session.recordDisplayedPackageTerms(null, "monthly", monthly.terms)
        assertEquals("monthly", session.selectedPackageKey)

        session.dispatchTapAction(buildJsonObject { put("type", "purchase") }, sourceNodeId = "cta")
        assertEquals(listOf("monthly"), bought)

        // When ALL packages on the active screen/tab are excluded by drawnFor, bare purchase fails closed.
        val flowAllHidden = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b5-drawnfor-none",
              "minSdkVersion": "0.0.1",
              "id": "drawnfor_none",
              "language": "en",
              "direction": "ltr",
              "entry": "p1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "p1",
                  "defaultPackage": "annual_offer",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Package",
                      "key": "annual_offer",
                      "drawnFor": "offer",
                      "child": { "type": "Text", "text": [{ "type": "literal", "value": "Hidden Only" }] }
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val noneSession = ScreenPresentationSession.local(
            flow = flowAllHidden,
            checkoutGateway = gateway,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        noneSession.seedResolvedPackages(null, mapOf("annual_offer" to annualNoOffer))
        assertNull(noneSession.selectedPackageKey)
        val noneResult = noneSession.dispatchTapAction(buildJsonObject { put("type", "purchase") }, sourceNodeId = "cta")
        assertEquals(ScreenActionDeliveryStatus.FAILED, noneResult.status)
        assertEquals(listOf("monthly"), bought)
    }

    @Test
    fun `trial plus paid intro phases disclose free trial first cycle counts and renewal cadence`() {
        val pkg = AppActorPackage(
            id = "pkg_annual",
            packageType = AppActorPackageType.Annual,
            store = AppActorStore.PlayStore,
            productId = "pro_annual",
            localizedPriceString = "$49.99",
            price = 49.99,
            currencyCode = "USD",
            displayName = "Annual Pro",
            lookupKey = "annual",
            pricingPhases = listOf(
                AppActorPricingPhase(
                    billingPeriod = "P7D",
                    formattedPrice = "Free",
                    priceAmountMicros = 0L,
                    currencyCode = "USD",
                    billingCycleCount = 1,
                    recurrenceMode = AppActorRecurrenceMode.FiniteRecurring,
                ),
                AppActorPricingPhase(
                    billingPeriod = "P1M",
                    formattedPrice = "$4.99",
                    priceAmountMicros = 4_990_000L,
                    currencyCode = "USD",
                    billingCycleCount = 3,
                    recurrenceMode = AppActorRecurrenceMode.FiniteRecurring,
                ),
                AppActorPricingPhase(
                    billingPeriod = "P1Y",
                    formattedPrice = "$49.99",
                    priceAmountMicros = 49_990_000L,
                    currencyCode = "USD",
                    recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
                ),
            ),
        )
        val summary = pkg.toScreenPackageSummary("annual")
        assertTrue(summary.isTrial)
        assertNull("Free trial + paid intro must not report paid intro as offerPriceString", summary.offerPriceString)
        assertEquals("day", summary.introFreeTrialUnit)
        assertEquals(7, summary.introFreeTrialCount)
        assertEquals("$4.99", summary.secondOfferPriceString)
        assertEquals("month", summary.secondOfferPeriodUnit)
        assertEquals(3, summary.secondOfferPeriodCount)

        val terms = pkg.toScreenPackageTerms("annual")
        assertTrue(terms.introSummary!!.contains("3 cycles"))
        val rendered = terms.formatTermsSummary()
        assertEquals(
            "Free trial for 7 days × 1 cycle → $4.99 (USD) for 1 month × 3 cycles → $49.99 (USD) / 1 year recurring",
            rendered,
        )

        // Fallback summary path (no pricingPhases) also displays both trial and intro when both exist.
        val fallbackTerms = ScreenPackageTerms(
            lookupKey = "annual",
            formattedPrice = "$49.99",
            currencyCode = "USD",
            trialSummary = "7 days free trial",
            introSummary = "$4.99 for 1 month × 3 cycles",
        )
        val fallbackRendered = fallbackTerms.formatTermsSummary()
        assertTrue(fallbackRendered.contains("7 days free trial"))
        assertTrue(fallbackRendered.contains("$4.99 for 1 month × 3 cycles"))
    }

    @Test
    fun `multi-cycle monthly intro phase renders 3-month duration and plus-3-month offerEndDate`() {
        val pkg = AppActorPackage(
            id = "pkg_monthly",
            packageType = AppActorPackageType.Monthly,
            store = AppActorStore.PlayStore,
            productId = "pro_monthly",
            localizedPriceString = "$9.99",
            price = 9.99,
            currencyCode = "USD",
            displayName = "Monthly Pro",
            lookupKey = "monthly",
            pricingPhases = listOf(
                AppActorPricingPhase(
                    billingPeriod = "P1M",
                    formattedPrice = "$4.99",
                    priceAmountMicros = 4_990_000L,
                    currencyCode = "USD",
                    billingCycleCount = 3,
                    recurrenceMode = AppActorRecurrenceMode.FiniteRecurring,
                ),
                AppActorPricingPhase(
                    billingPeriod = "P1M",
                    formattedPrice = "$9.99",
                    priceAmountMicros = 9_990_000L,
                    currencyCode = "USD",
                    recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
                ),
            ),
        )
        val words = StoreWords(
            month = StoreWordForms(bare = "month", one = "{count} month", other = "{count} months"),
            date = listOf(
                "Jan {day}", "Feb {day}", "Mar {day}", "Apr {day}", "May {day}", "Jun {day}",
                "Jul {day}", "Aug {day}", "Sep {day}", "Oct {day}", "Nov {day}", "Dec {day}",
            ),
        )
        val summary = pkg.toScreenPackageSummary("monthly")
        assertFalse(summary.isTrial)
        assertTrue(summary.hasIntroOffer)
        assertEquals("month", summary.introFreeTrialUnit)
        assertEquals(3, summary.introFreeTrialCount)
        assertEquals("3 months", PackageVariableResolver.resolveVariable(summary, "offerPeriod", words))
        assertEquals("90", PackageVariableResolver.resolveVariable(summary, "offerDays", words))
        assertEquals(
            "Apr 15",
            PackageVariableResolver.resolveVariable(summary, "offerEndDate", words, today = LocalDate.of(2026, 1, 15)),
        )
        assertEquals(
            "$4.99 (USD) for 1 month × 3 cycles → $9.99 (USD) / 1 month recurring",
            pkg.toScreenPackageTerms("monthly").formatTermsSummary(),
        )
    }

    @Test
    fun `rotation during forced offerings refresh launches purchase with new resumed Activity`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val oldController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val newController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val oldActivity = oldController.get()
        val newActivity = newController.get()
        val refreshGate = CompletableDeferred<Unit>()
        var capturedActivity: Activity? = null
        val pkg = resolvedPkg(
            "annual",
            listOf(
                AppActorPricingPhase(
                    billingPeriod = "P1Y",
                    formattedPrice = "$49.99",
                    priceAmountMicros = 49_990_000L,
                    currencyCode = "USD",
                    recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
                ),
            ),
        )
        val gateway = object : ScreenCheckoutGateway {
            override suspend fun fetchOfferings(
                forceRefresh: Boolean,
                offeringKey: String?,
            ): Map<String, ResolvedCheckoutPackage> {
                if (forceRefresh) refreshGate.await()
                return mapOf("annual" to pkg)
            }

            override suspend fun purchase(
                activity: Activity?,
                resolved: ResolvedCheckoutPackage,
                expectedPricingPhases: List<AppActorPricingPhase>,
                screenContext: AppActorScreensScreenContext?,
            ): ScreenPurchaseOutcome {
                capturedActivity = activity
                return ScreenPurchaseOutcome.Success("annual", "pro_annual", "GPA.1", setOf("pro"))
            }

            override suspend fun restore(): ScreenRestoreOutcome = ScreenRestoreOutcome.Success()
        }
        val session = ScreenPresentationSession.local(
            flow = twoScreenFlow(),
            checkoutGateway = gateway,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
            dismissOnPurchase = false,
        )
        session.attachHostActivity(oldActivity)
        session.seedResolvedPackages(null, mapOf("annual" to pkg))
        session.recordDisplayedPackageTerms(null, "annual", pkg.terms)

        val deferred = async {
            session.dispatchTapAction(
                buildJsonObject { put("type", "purchase"); put("package", "annual") },
                sourceNodeId = "buy",
                activity = oldActivity,
            )
        }
        runCurrent()
        assertNull(capturedActivity)

        // Simulate Activity rotation while forced refresh is suspended.
        session.attachHostActivity(newActivity)
        session.detachHostActivity(oldActivity)
        oldController.pause().stop().destroy()

        refreshGate.complete(Unit)
        runCurrent()
        val result = deferred.await()
        assertEquals(ScreenActionDeliveryStatus.COMPLETED, result.status)
        assertTrue("Expected new resumed Activity, got $capturedActivity", capturedActivity === newActivity)

        // With no active replacement attached, passing a destroyed Activity fails cleanly without launching Billing.
        capturedActivity = null
        session.detachHostActivity(newActivity)
        val destroyedResult = session.dispatchTapAction(
            buildJsonObject { put("type", "purchase"); put("package", "annual") },
            sourceNodeId = "buy",
            activity = oldActivity,
        )
        assertEquals(ScreenActionDeliveryStatus.FAILED, destroyedResult.status)
        assertNull(capturedActivity)

        newController.pause().stop().destroy()
    }

    @Test
    fun `loadOfferingsIfNeeded discovers named offerings referenced solely inside Match branches`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val requestedOfferings = mutableListOf<String?>()
        val gateway = object : ScreenCheckoutGateway {
            override suspend fun fetchOfferings(
                forceRefresh: Boolean,
                offeringKey: String?,
            ): Map<String, ResolvedCheckoutPackage> {
                requestedOfferings.add(offeringKey)
                return emptyMap()
            }

            override suspend fun purchase(
                activity: Activity?,
                resolved: ResolvedCheckoutPackage,
                expectedPricingPhases: List<AppActorPricingPhase>,
                screenContext: AppActorScreensScreenContext?,
            ): ScreenPurchaseOutcome = ScreenPurchaseOutcome.Cancelled(resolved.lookupKey, resolved.productId)

            override suspend fun restore(): ScreenRestoreOutcome = ScreenRestoreOutcome.Success()
        }
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "p2-match-offerings",
              "minSdkVersion": "0.0.1",
              "id": "match_offerings",
              "language": "en",
              "direction": "ltr",
              "state": [{ "name": "isVip", "type": "boolean", "default": false }],
              "entry": "p1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "p1",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Match",
                      "cases": [
                        {
                          "when": "state.isVip == true",
                          "child": {
                            "type": "Column",
                            "children": [
                              { "type": "Package", "offering": "vip_case", "key": "annual" }
                            ]
                          }
                        }
                      ],
                      "default": { "type": "Package", "offering": "vip_default", "key": "monthly" }
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession.local(
            flow = flow,
            checkoutGateway = gateway,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        session.loadOfferingsIfNeeded()
        runCurrent()
        assertEquals(setOf(null, "vip_case", "vip_default"), requestedOfferings.toSet())
    }

    @Test
    fun `checkout survives Activity recreation and delivers to the new listeners`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val purchaseStarted = CompletableDeferred<Unit>()
        val releasePurchase = CompletableDeferred<ScreenPurchaseOutcome>()
        var wasCancelled = false
        val pkg = resolvedPkg(
            "annual",
            listOf(
                AppActorPricingPhase(
                    billingPeriod = "P1Y",
                    formattedPrice = "$49.99",
                    priceAmountMicros = 49_990_000L,
                    currencyCode = "USD",
                    recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
                ),
            ),
        )
        val gateway = object : ScreenCheckoutGateway {
            override suspend fun fetchOfferings(
                forceRefresh: Boolean,
                offeringKey: String?,
            ): Map<String, ResolvedCheckoutPackage> = mapOf("annual" to pkg)

            override suspend fun purchase(
                activity: Activity?,
                resolved: ResolvedCheckoutPackage,
                expectedPricingPhases: List<AppActorPricingPhase>,
                screenContext: AppActorScreensScreenContext?,
            ): ScreenPurchaseOutcome {
                purchaseStarted.complete(Unit)
                return try {
                    releasePurchase.await()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    wasCancelled = true
                    throw e
                }
            }

            override suspend fun restore(): ScreenRestoreOutcome = ScreenRestoreOutcome.Success()
        }
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b5-rotation",
              "minSdkVersion": "0.0.1",
              "id": "rotation_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "p1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "p1",
                  "defaultPackage": "annual",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Button",
                      "testTag": "cta_buy",
                      "onTap": { "type": "purchase", "package": "annual" },
                      "child": { "type": "Text", "text": [{ "type": "literal", "value": "Buy" }] }
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val oldEvents = mutableListOf<ScreenEvent>()
        val newEvents = mutableListOf<ScreenEvent>()
        val globalEvents = mutableListOf<ScreenEvent>()
        var global: (String?, ScreenEvent) -> Unit = { _, event -> oldEvents.add(event) }
        val session = ScreenPresentationSession.local(
            onEvent = { oldEvents.add(it) },
            globalEventListener = { global },
            flow = flow,
            checkoutGateway = gateway,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        session.seedResolvedPackages(null, mapOf("annual" to pkg))
        session.recordDisplayedPackageTerms(null, "annual", pkg.terms)

        val firstActivity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        firstActivity.get().setContent {
            FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
        }
        measureAndLayout(firstActivity)
        val root = findRootForTest(firstActivity.get().window.decorView)!!
        val ctaNode = collectSemanticsNodes(root.semanticsOwner.rootSemanticsNode)
            .first { it.config.getOrNull(SemanticsProperties.TestTag) == "cta_buy" }
        ctaNode.config.getOrNull(SemanticsActions.OnClick)!!.action!!.invoke()
        runCurrent()
        assertTrue(purchaseStarted.isCompleted)
        assertTrue(session.isStoreBusy)

        // Simulate Activity teardown on configuration change / rotation.
        destroyActivity(firstActivity)
        runCurrent()
        assertFalse("Rotation must not cancel in-flight checkout", wasCancelled)
        assertTrue(session.isStoreBusy)

        // Complete purchase after rotation completes.
        session.onEvent = { newEvents.add(it) }
        global = { _, event -> globalEvents.add(event) }
        val outcome = ScreenPurchaseOutcome.Success("annual", "pro_annual", "GPA.1", setOf("pro"))
        releasePurchase.complete(outcome)
        runCurrent()
        assertEquals(outcome, session.lastPurchaseOutcome)
        assertFalse(oldEvents.any { it is ScreenEvent.Purchase })
        assertEquals(ScreenEvent.Purchase(outcome), newEvents.filterIsInstance<ScreenEvent.Purchase>().single())
        assertEquals(newEvents, globalEvents)
        assertFalse(session.isStoreBusy)
    }

    @Test
    fun `store work blocks back and sheet dismissal but delivers to captured listeners after explicit close`() = runTest {
        val pkg = resolvedPkg("annual", listOf(AppActorPricingPhase("P1Y", "$49.99", 49_990_000L, "USD")))
        val purchase = ScreenPurchaseOutcome.Success("annual", "pro_annual")
        val restore = ScreenRestoreOutcome.Success(setOf("pro"))
        for (type in listOf("purchase", "restore")) {
            val release = CompletableDeferred<Unit>()
            val gateway = object : ScreenCheckoutGateway {
                override suspend fun fetchOfferings(forceRefresh: Boolean, offeringKey: String?) = mapOf("annual" to pkg)
                override suspend fun purchase(
                    activity: Activity?,
                    resolved: ResolvedCheckoutPackage,
                    expectedPricingPhases: List<AppActorPricingPhase>,
                    screenContext: AppActorScreensScreenContext?,
                ): ScreenPurchaseOutcome {
                    release.await()
                    return purchase
                }
                override suspend fun restore(): ScreenRestoreOutcome {
                    release.await()
                    return restore
                }
            }
            val events = mutableListOf<ScreenEvent>()
            val global = mutableListOf<ScreenEvent>()
            var listener: ((String?, ScreenEvent) -> Unit)? = { _, event -> global.add(event) }
            val flow = twoScreenFlow()
            val session = ScreenPresentationSession.local(
                flow = flow.copy(screens = flow.screens + ResolvedScreen(id = "sheet", presentation = "bottomSheet")),
                checkoutGateway = gateway,
                mainDispatcher = StandardTestDispatcher(testScheduler),
                onEvent = { events.add(it) },
                globalEventListener = { listener },
            )
            session.applyNavigationAction(NavigationAction("openSheet", "sheet"))
            session.seedResolvedPackages(null, mapOf("annual" to pkg))
            session.recordDisplayedPackageTerms(null, "annual", pkg.terms)
            session.launchTapAction(buildJsonObject { put("type", type); put("package", "annual") }, type)
            runCurrent()
            assertTrue(session.isStoreBusy)
            session.applyNavigationAction(NavigationAction("back"))
            session.dismissSheet()
            assertEquals("sheet", session.navigationState.sheet)
            assertFalse(session.isDismissed)
            session.dispatchSyncTapAction(buildJsonObject { put("type", "close") }, "close")
            assertTrue(session.isDismissed)
            listener = null
            release.complete(Unit)
            runCurrent()
            val outcome = if (type == "purchase") ScreenEvent.Purchase(purchase) else ScreenEvent.Restore(restore)
            assertEquals(listOf(ScreenEvent.Dismissed, outcome), events)
            assertEquals(events, global)
            assertFalse(session.checkoutScope.isActive)
            assertNull(session.onEvent)
        }
    }

    @Test
    fun `haptic button fires strictly once`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val hapticFlow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b5-haptic",
              "minSdkVersion": "0.0.1",
              "id": "haptic_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "p1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "p1",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Button",
                      "testTag": "btn_haptic",
                      "onTap": { "type": "haptic", "haptic": "heavy" },
                      "child": { "type": "Text", "text": [{ "type": "literal", "value": "Buzz" }] }
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val hapticEvents = mutableListOf<HapticFeedbackType>()
        val fakeHaptics = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                hapticEvents.add(hapticFeedbackType)
            }
        }
        val hapticSession = ScreenPresentationSession.local(
            flow = hapticFlow,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                CompositionLocalProvider(LocalHapticFeedback provides fakeHaptics) {
                    FlowView(session = hapticSession, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
                }
            }
            measureAndLayout(controller)
            val root = findRootForTest(controller.get().window.decorView)!!
            val btn = collectSemanticsNodes(root.semanticsOwner.rootSemanticsNode)
                .first { it.config.getOrNull(SemanticsProperties.TestTag) == "btn_haptic" }
            btn.config.getOrNull(SemanticsActions.OnClick)!!.action!!.invoke()
            runCurrent()
            assertEquals(listOf(HapticFeedbackType.LongPress), hapticEvents)
        } finally {
            destroyActivity(controller)
        }
    }

    private fun pausedQueue() = ScreenTelemetryQueue(
        noBackupFilesDir = tempDir,
        apiKey = apiKey,
        baseUrl = server.url("/").toString(),
        environment = ScreenEnvironment.PRODUCTION,
        scope = TestScope(StandardTestDispatcher()),
        allowInsecureLocalhost = true,
    )

    private suspend fun funnelSession(
        queue: ScreenTelemetryQueue,
        gateway: ScreenCheckoutGateway? = null,
        clock: () -> Double = { AppActorScreensSpi.calibratedNowSeconds() },
    ): ScreenPresentationSession {
        val prepared = prepareSignedPresentation(ScreenEnvironment.PRODUCTION, queue, clock)
        val flow = twoScreenFlow()
        return ScreenPresentationSession(
            presentationId = prepared.presentationId,
            flow = flow.copy(screens = flow.screens + ResolvedScreen(id = "s3") +
                ResolvedScreen(id = "sheet", presentation = "bottomSheet")),
            prepared = prepared,
            ownerApiKey = apiKey,
            checkoutGateway = gateway,
            impressionDispatcher = Dispatchers.Unconfined,
            mainDispatcher = Dispatchers.Unconfined,
            dismissOnPurchase = false,
        )
    }

    private fun ScreenPresentationSession.showFrame() {
        setLifecycleState(visible = true, backgrounded = false, covered = false)
        onContentRendered()
        assertTrue(hasCommittedImpression)
    }

    @Test
    fun `collected answers never enter the telemetry batch`() = runBlocking {
        val queue = pausedQueue()
        val session = funnelSession(queue)
        val events = mutableListOf<ScreenEvent>()
        session.onEvent = { events.add(it) }
        session.showFrame()
        session.setFieldValue("private_answer", "private@example.test")
        session.dismiss()
        assertTrue(events.any { it is ScreenEvent.AnswersCollected })
        queue.flush(force = true)
        queue.close()
        val batch = List(server.requestCount) { server.takeRequest() }
            .single { it.path == "/v1/telemetry/batch" }.body.readUtf8()
        assertTrue(batch.contains("flow_dismissed"))
        assertFalse(batch.contains("private@example.test"))
        assertFalse(batch.contains("private_answer"))
        assertFalse(batch.contains("answers_collected"))
    }

    @Test
    fun `forward back and close preserve visits and attribution across UTC midnight`() = runBlocking {
        val queue = pausedQueue()
        var now = Instant.parse("2026-12-30T23:59:59Z").epochSecond.toDouble()
        val session = funnelSession(queue) { now }
        session.showFrame()
        now += 2
        session.showFrame()
        session.applyNavigationAction(NavigationAction("navigate", "s2"))
        session.applyNavigationAction(NavigationAction("back"))
        session.applyNavigationAction(NavigationAction("navigate", "s3"))
        session.applyNavigationAction(NavigationAction("close"))
        session.dismiss()
        queue.close()

        val events = queue.events
        assertEquals(
            listOf("screen_shown", "step_viewed", "step_completed", "step_viewed", "step_viewed",
                "step_completed", "step_viewed", "flow_dismissed"),
            events.map { it.eventType },
        )
        assertEquals(listOf(null, "s1", "s1", "s2", "s1", "s1", "s3", "s3"), events.map { it.stepId })
        assertEquals(events[1].visitId, events[2].visitId)
        assertEquals(events[4].visitId, events[5].visitId)
        val views = events.filter { it.eventType == "step_viewed" }
        assertEquals(4, views.map { UUID.fromString(it.visitId) }.distinct().size)
        assertTrue(events.all { it.presentationId == session.presentationId && it.screenId == "paywall_home" })
        assertTrue(events.all { it.presentationDay == "2026-12-30" })
        assertEquals("2026-12-31T00:00:01Z", events.last().occurredAt)
        assertEquals("user_dismissed", events.last().dismissReason)
    }

    @Test
    fun `dismissing a sheet restores the base visit without a new view`() = runBlocking {
        val queue = pausedQueue()
        val session = funnelSession(queue)
        session.showFrame()
        session.applyNavigationAction(NavigationAction("openSheet", "sheet"))
        session.dismissSheet()
        session.applyNavigationAction(NavigationAction("navigate", "s2", stack = "replace"))
        session.dismiss()
        queue.close()
        val events = queue.events
        assertEquals(listOf("s1", "sheet", "s2"), events.filter { it.eventType == "step_viewed" }.map { it.stepId })
        assertEquals(events[1].visitId, events.last { it.eventType == "step_completed" }.visitId)
        assertEquals("host_dismissed", events.last().dismissReason)
        assertEquals("s2", events.last().stepId)
    }

    @Test
    fun `back from a sheet restores the original base visit without a second view`() = runBlocking {
        val queue = pausedQueue()
        val session = funnelSession(queue)
        session.showFrame()
        session.applyNavigationAction(NavigationAction("openSheet", "sheet"))
        session.applyNavigationAction(NavigationAction("back"))
        session.applyNavigationAction(NavigationAction("navigate", "s2"))
        session.dismiss()
        queue.close()

        val events = queue.events
        val views = events.filter { it.eventType == "step_viewed" }
        assertEquals(listOf("s1", "sheet", "s2"), views.map { it.stepId })
        val originalVisitId = requireNotNull(views.first().visitId)
        val baseCompletions = events.filter { it.eventType == "step_completed" && it.stepId == "s1" }
        assertEquals(listOf(originalVisitId, originalVisitId), baseCompletions.map { it.visitId })
    }

    @Test
    fun `cancel before first frame emits no funnel events`() = runBlocking {
        val queue = pausedQueue()
        val session = funnelSession(queue)
        session.cancelIfUnexposed()
        session.dismiss()
        queue.close()
        assertEquals(0, queue.queuedCount())
    }

    @Test
    fun `wrapper dismissal remembers an entitled restore`() = runBlocking {
        val queue = pausedQueue()
        val gateway = object : ScreenCheckoutGateway by LiveAppActorCheckoutGateway {
            override suspend fun restore() = ScreenRestoreOutcome.Success(setOf("pro"))
        }
        val session = funnelSession(queue, gateway)
        session.showFrame()
        session.handleRestoreTap("restore")
        assertFalse(session.isDismissed)
        session.dismiss()
        queue.close()
        assertEquals("restored", queue.events.last().dismissReason)
    }

    @Test
    fun `screenContext preserved on live purchase stripped on preview and restore delegates`() = runBlocking {
        val capturedContexts = mutableListOf<AppActorScreensScreenContext?>()
        val restoreCalls = AtomicInteger(0)
        val pkg = resolvedPkg(
            "annual_trial",
            listOf(
                AppActorPricingPhase(
                    billingPeriod = "P1Y",
                    formattedPrice = "₺499,00",
                    priceAmountMicros = 499_000_000L,
                    currencyCode = "TRY",
                    recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
                ),
            ),
        )
        val gateway = object : ScreenCheckoutGateway {
            override suspend fun fetchOfferings(
                forceRefresh: Boolean,
                offeringKey: String?,
            ): Map<String, ResolvedCheckoutPackage> = mapOf("annual_trial" to pkg)

            override suspend fun purchase(
                activity: Activity?,
                resolved: ResolvedCheckoutPackage,
                expectedPricingPhases: List<AppActorPricingPhase>,
                screenContext: AppActorScreensScreenContext?,
            ): ScreenPurchaseOutcome {
                capturedContexts.add(screenContext)
                return ScreenPurchaseOutcome.Success("annual", "pro_annual", "GPA.1", setOf("pro"))
            }

            override suspend fun restore(): ScreenRestoreOutcome {
                restoreCalls.incrementAndGet()
                return ScreenRestoreOutcome.Success(setOf("pro"))
            }
        }

        val queue = pausedQueue()
        val livePrepared = prepareSignedPresentation(ScreenEnvironment.PRODUCTION, queue)
        val liveSession = ScreenPresentationSession(
            presentationId = livePrepared.presentationId,
            flow = twoScreenFlow(),
            prepared = livePrepared,
            ownerApiKey = apiKey,
            checkoutGateway = gateway,
            impressionDispatcher = Dispatchers.Unconfined,
            mainDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            actionDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            dismissOnPurchase = false,
        )
        liveSession.showFrame()
        liveSession.applyNavigationAction(NavigationAction("navigate", "s2"))
        liveSession.seedResolvedPackages(null, mapOf("annual_trial" to pkg))
        liveSession.recordDisplayedPackageTerms(null, "annual_trial", pkg.terms)
        liveSession.dispatchTapAction(
            buildJsonObject { put("type", "purchase"); put("package", "annual_trial") },
            sourceNodeId = "buy",
        )
        assertFalse(liveSession.isDismissed)
        liveSession.applyNavigationAction(NavigationAction("back"))
        val ctx = capturedContexts.last()
        assertNotNull(ctx)
        assertEquals("paywall", ctx!!.placementId)
        assertEquals("camp_1", ctx.campaignId)
        assertEquals("var_1", ctx.variantId)
        assertEquals(3, ctx.splitVersion)
        assertEquals(livePrepared.presentationId, ctx.presentationId)
        assertEquals("paywall_home", ctx.screenId)
        assertEquals(revisionId, ctx.revisionId)
        assertEquals(buildId, ctx.buildId)
        assertEquals("production", ctx.environment)
        assertEquals("annual_trial", ctx.packageKey)
        assertEquals("s2", ctx.stepId)

        // Restore calls restorePurchases() gateway exactly once.
        liveSession.dispatchTapAction(buildJsonObject { put("type", "restore") }, sourceNodeId = "restore")
        assertEquals(1, restoreCalls.get())
        assertEquals(ScreenRestoreOutcome.Success(setOf("pro")), liveSession.lastRestoreOutcome)
        liveSession.dismiss()
        queue.close()
        assertEquals("purchased", queue.events.last().dismissReason)
        assertEquals("s1", queue.events.last().stepId)

        // Local preview session strips context cleanly to null (and ScreenTelemetryQueueTest verifies
        // PreparedPresentation(preview).screenContext() == null since preview manifests are blocked).
        val localSession = ScreenPresentationSession.local(
            flow = twoScreenFlow(),
            checkoutGateway = gateway,
            mainDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            actionDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        )
        localSession.seedResolvedPackages(null, mapOf("annual_trial" to pkg))
        localSession.recordDisplayedPackageTerms(null, "annual_trial", pkg.terms)
        localSession.dispatchTapAction(
            buildJsonObject { put("type", "purchase"); put("package", "annual_trial") },
            sourceNodeId = "buy",
        )
        assertNull(capturedContexts.last())
    }

    @Test
    fun `package and button expose Role RadioButton selected and Role Button semantics`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b5-semantics",
              "minSdkVersion": "0.0.1",
              "id": "paywall_sem",
              "language": "en",
              "direction": "ltr",
              "entry": "p1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "p1",
                  "defaultPackage": "annual",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "children": [
                        {
                          "type": "Package",
                          "key": "annual",
                          "child": {
                            "type": "Button",
                            "testTag": "pkg_annual",
                            "onTap": { "type": "select", "package": "annual" },
                            "child": { "type": "Text", "text": [{ "type": "variable", "name": "price" }] }
                          }
                        },
                        {
                          "type": "Package",
                          "key": "missing_key",
                          "child": {
                            "type": "Text",
                            "testTag": "pkg_missing",
                            "text": [{ "type": "literal", "value": "Should not render" }]
                          }
                        },
                        {
                          "type": "Button",
                          "testTag": "cta_buy",
                          "onTap": { "type": "purchase" },
                          "child": { "type": "Text", "text": [{ "type": "literal", "value": "Buy Now" }] }
                        }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession.local(
            flow = flow,
            packages = mapOf(
                "annual" to ScreenPackageSummary(lookupKey = "annual", displayName = "Annual", priceString = "$49.99"),
            ),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
            }
            measureAndLayout(controller)
            val root = findRootForTest(controller.get().window.decorView)!!
            val nodes = collectSemanticsNodes(root.semanticsOwner.rootSemanticsNode)

            val pkgNode = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "pkg_annual" }
            assertEquals(Role.RadioButton, pkgNode.config.getOrNull(SemanticsProperties.Role))
            assertEquals(true, pkgNode.config.getOrNull(SemanticsProperties.Selected))

            assertFalse(nodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == "pkg_missing" })

            val ctaNode = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "cta_buy" }
            assertEquals(Role.Button, ctaNode.config.getOrNull(SemanticsProperties.Role))
        } finally {
            destroyActivity(controller)
        }
    }

    private suspend fun prepareSignedPresentation(
        environment: ScreenEnvironment,
        queue: ScreenTelemetryQueue? = null,
        clock: () -> Double = { AppActorScreensSpi.calibratedNowSeconds() },
        onShown: () -> Unit = {},
    ): PreparedPresentation {
        val envName = if (environment == ScreenEnvironment.PREVIEW) "preview" else "production"
        val envDir = File(tempDir, envName).apply { mkdirs() }
        val flowJson = twoScreenFlowJson()
        val flowBytes = flowJson.toByteArray(Charsets.UTF_8)
        val gzOut = ByteArrayOutputStream()
        GZIPOutputStream(gzOut).use { it.write(flowBytes) }
        val gzBytes = gzOut.toByteArray()
        val jsonSha = sha256Hex(flowBytes)
        val gzSha = sha256Hex(gzBytes)
        val r2Key = "packs/v1/$cdnNs/$gzSha.json.gz"
        val baseUrl = server.url("/").toString().trimEnd('/')

        val manifestBody = """
            {"data":{"schemaVersion":1,"environment":"$envName","generation":1,"packBaseUrl":"$baseUrl","blockedRevisionIds":[],"entries":{"paywall_home":{"screenRowId":"$screenRowId","buildId":"$buildId","revisionId":"$revisionId","revisionNumber":1,"schemaVersion":"1","compilerVersion":"1.3.0","compilerDigest":"${"c".repeat(64)}","minSdkVersion":"0.0.1","capabilities":[],"sourceLanguage":"en-US","languages":["en-US"],"cdnNamespace":"$cdnNs","artifacts":{"en-US":{"language":"en-US","r2Key":"$r2Key","jsonSha256":"$jsonSha","gzipSha256":"$gzSha","jsonBytes":${flowBytes.size},"gzipBytes":${gzBytes.size},"verifiedAt":"2026-12-26T10:00:00.000Z"}},"assetIds":[],"screenRefs":[],"publishContentHash":"${"d".repeat(64)}"}},"experimentRevisions":{},"placements":[{"id":"pl_1","key":"paywall","campaigns":[{"id":"camp_1","name":"Main","priority":10,"targetScreenId":"paywall_home","targetExperimentId":null,"salt":"salt1","splitVersion":3,"variants":[{"id":"var_1","name":"A","screenId":"paywall_home","screenRowId":"$screenRowId","revisionId":"$revisionId","buildId":"$buildId","weightBp":10000,"position":0}],"startsAt":null,"endsAt":null,"targetingRules":{},"frequencyCap":null}]}]},"requestId":"req_1"}
        """.trimIndent()
        val manifestSha = sha256Hex(manifestBody.toByteArray(Charsets.UTF_8))
        val etag = "W/\"$manifestSha\""
        val nowSec = System.currentTimeMillis() / 1000L
        val expSec = nowSec + 600L
        val pkHash = sha256Hex(apiKey.toByteArray(Charsets.UTF_8))
        val targetPath = "/v1/public/catalog/$pkHash/screens/$envName/manifest"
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

        val repository = ScreenRepository(
            noBackupFilesDir = envDir,
            apiKey = apiKey,
            appId = "",
            baseUrl = baseUrl,
            environment = environment,
            keyring = mapOf(keyId to keyPair.publicKey),
            allowInsecureLocalhost = true,
            operationEpochProvider = { 1L },
        )
        val telemetryQueue = queue ?: ScreenTelemetryQueue(
            noBackupFilesDir = envDir,
            apiKey = apiKey,
            baseUrl = baseUrl,
            environment = environment,
            allowInsecureLocalhost = true,
        )
        val snap = AppActorScreensRuntimeSnapshot(
            apiKey = apiKey,
            baseUrl = baseUrl,
            headerMode = "default",
            environment = envName,
            verifyResponseSignatures = true,
            requireResponseSignatures = true,
            sessionId = 1L,
            operationEpoch = 1L,
            installId = "install-ui-actions-$envName",
            appUserId = "user_ui_actions",
            isAnonymous = false,
            activeEntitlementKeys = emptySet(),
            queuedAttributes = emptyMap(),
        )
        val coordinator = PresentationCoordinator(
            screenRepository = repository,
            runtimeSnapshotProvider = { snap },
            operationEpochProvider = { 1L },
            nowEpochSecondsProvider = clock,
            onScreenShown = { onShown() },
            telemetryQueue = telemetryQueue,
        )
        val result = coordinator.presentPlacement("paywall", preferredLocales = listOf("en-US"))
        assertTrue("Expected Success preparing $envName, got $result", result is ScreenOperationResult.Success)
        return (result as ScreenOperationResult.Success).value
    }

    private fun resolvedPkg(
        lookupKey: String,
        phases: List<AppActorPricingPhase>,
    ): ResolvedCheckoutPackage {
        val full = phases.last()
        val trial = phases.firstOrNull { it.isFreeTrial }
        val terms = ScreenPackageTerms(
            lookupKey = lookupKey,
            formattedPrice = full.formattedPrice.orEmpty(),
            priceAmountMicros = full.priceAmountMicros,
            currencyCode = full.currencyCode.orEmpty(),
            pricingPhases = phases.map {
                ScreenPricingPhaseSummary(
                    billingPeriod = it.billingPeriod,
                    formattedPrice = it.formattedPrice,
                    priceAmountMicros = it.priceAmountMicros,
                    currencyCode = it.currencyCode,
                    billingCycleCount = it.billingCycleCount,
                    recurrenceMode = it.recurrenceMode?.name,
                )
            },
            trialSummary = trial?.let { "Trial ${it.billingPeriod}" },
        )
        return ResolvedCheckoutPackage(
            lookupKey = lookupKey,
            offeringKey = null,
            summary = ScreenPackageSummary(
                lookupKey = lookupKey,
                displayName = "Annual Pro",
                priceString = full.formattedPrice.orEmpty(),
                currencyCode = full.currencyCode.orEmpty(),
                isTrial = trial != null,
                hasIntroOffer = trial != null,
            ),
            terms = terms,
            expectedPricingPhases = phases,
        )
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun twoScreenFlow() = ResolvedFlowDecoder.decode(twoScreenFlowJson())

    private fun twoScreenFlowJson(): String = """
        {
          "type": "Flow",
          "schemaVersion": "1.0",
          "compilerDigest": "b5-flow",
          "minSdkVersion": "0.0.1",
          "id": "b5_flow",
          "language": "en",
          "direction": "ltr",
          "entry": "s1",
          "screens": [
            { "type": "Screen", "id": "s1", "body": { "type": "ScreenBody", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Screen 1" }] } } },
            { "type": "Screen", "id": "s2", "body": { "type": "ScreenBody", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Screen 2" }] } } }
          ]
        }
    """.trimIndent()

    @Test
    fun `price equivalents use currency precision even when locale defaults differ`() {
        fun monthly(code: String, language: String, price: Double = 12.345) = AppActorPackage(
            id = code, productId = code, store = AppActorStore.PlayStore,
            packageType = AppActorPackageType.Monthly, price = price, currencyCode = code,
        ).toScreenPackageSummary(code, language = language).pricePerMonthString!!.filter { it.isDigit() || it == '.' }

        assertEquals("12", monthly("JPY", "en-US"))
        assertEquals("12.345", monthly("KWD", "en-US"))
        assertEquals("12.00", monthly("USD", "ja-JP", 12.0))
    }

    @Test
    fun `prepaid plans neither set the discount baseline nor receive recurring equivalents`() {
        fun plan(key: String, amount: Long, mode: AppActorRecurrenceMode) = AppActorPackage(
            id = key, productId = key, lookupKey = key, store = AppActorStore.PlayStore,
            packageType = AppActorPackageType.Monthly,
            pricingPhases = listOf(
                AppActorPricingPhase(
                    billingPeriod = "P1M", priceAmountMicros = amount * 1_000_000L,
                    currencyCode = "USD", recurrenceMode = mode, formattedPrice = "$amount USD",
                ),
            ),
        )
        val offering = AppActorOffering(
            id = "plans",
            packages = listOf(
                plan("high", 100, AppActorRecurrenceMode.NonRecurring),
                plan("monthly", 10, AppActorRecurrenceMode.InfiniteRecurring),
                plan("low", 1, AppActorRecurrenceMode.NonRecurring),
            ),
        )
        val mapped = LiveAppActorCheckoutGateway.mapOfferingPackages(offering, null)
        assertNull(mapped.getValue("monthly").summary.savingsPercent)
        val prepaid = mapped.getValue("low").summary
        assertEquals("1 USD", prepaid.priceString)
        assertNull(prepaid.pricePerMonthString)
        assertNull(prepaid.savingsPercent)
        assertNull(prepaid.comparePriceString)
    }

    @Test
    fun `live offering mapping populates normalized recurring prices savings and renders offer line`() {
        val monthly = AppActorPackage(
            id = "pkg_monthly",
            packageType = AppActorPackageType.Monthly,
            store = AppActorStore.PlayStore,
            productId = "pro_monthly",
            localizedPriceString = "₺59,00",
            price = 59.0,
            currencyCode = "TRY",
            displayName = "Aylık",
            lookupKey = "monthly",
            pricingPhases = listOf(
                AppActorPricingPhase(
                    billingPeriod = "P1M",
                    formattedPrice = "₺59,00",
                    priceAmountMicros = 59_000_000L,
                    currencyCode = "TRY",
                    recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
                ),
            ),
        )
        val annual = AppActorPackage(
            id = "pkg_annual",
            packageType = AppActorPackageType.Annual,
            store = AppActorStore.PlayStore,
            productId = "pro_annual",
            localizedPriceString = "₺499,00",
            price = 499.0,
            currencyCode = "TRY",
            displayName = "Yıllık",
            lookupKey = "annual",
            pricingPhases = listOf(
                AppActorPricingPhase(
                    billingPeriod = "P1Y",
                    formattedPrice = "₺499,00",
                    priceAmountMicros = 499_000_000L,
                    currencyCode = "TRY",
                    recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
                ),
            ),
        )
        val lifetime = AppActorPackage(
            id = "pkg_lifetime",
            packageType = AppActorPackageType.Lifetime,
            store = AppActorStore.PlayStore,
            productId = "pro_lifetime",
            localizedPriceString = "₺1.499,00",
            price = 1499.0,
            currencyCode = "TRY",
            displayName = "Ömür Boyu",
            lookupKey = "lifetime",
        )
        val offering = AppActorOffering(
            id = "off_1",
            lookupKey = "default",
            isCurrent = true,
            packages = listOf(monthly, annual, lifetime),
        )
        val mapped = LiveAppActorCheckoutGateway.mapOfferingPackages(offering, requestedOfferingKey = null, language = "tr")
        val annualSummary = mapped.getValue("annual").summary
        val monthlySummary = mapped.getValue("monthly").summary
        val lifetimeSummary = mapped.getValue("lifetime").summary

        assertNotNull(annualSummary.pricePerDayString)
        assertNotNull(annualSummary.pricePerWeekString)
        assertNotNull(annualSummary.pricePerMonthString)
        assertNotNull(annualSummary.pricePerYearString)
        assertNotNull(annualSummary.comparePriceString)
        assertEquals(29, annualSummary.savingsPercent) // floor(100 * (1 - (499/12)/59) + 1e-9) == 29
        assertTrue(annualSummary.pricePerMonthString!!.contains("41,58"))
        assertTrue(annualSummary.comparePriceString!!.contains("708,00"))

        assertNull(monthlySummary.savingsPercent)
        assertNull(monthlySummary.comparePriceString)
        assertNull(lifetimeSummary.pricePerMonthString)
        assertNull(lifetimeSummary.comparePriceString)

        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "p1-offer-line",
              "minSdkVersion": "0.0.1",
              "id": "offer_line",
              "language": "tr",
              "direction": "ltr",
              "storeWords": {
                "plural": "one",
                "digits": "0123456789",
                "day": { "bare": "gün", "one": "{count} gün", "other": "{count} gün" },
                "week": { "bare": "hafta", "one": "{count} hafta", "other": "{count} hafta" },
                "month": { "bare": "ay", "one": "{count} ay", "other": "{count} ay" },
                "year": { "bare": "yıl", "one": "{count} yıl", "other": "{count} yıl" },
                "free": "ücretsiz",
                "percent": "%{value}",
                "pricePerPeriod": "{price} / {period}",
                "date": ["{day} Oca","{day} Şub","{day} Mar","{day} Nis","{day} May","{day} Haz","{day} Tem","{day} Ağu","{day} Eyl","{day} Eki","{day} Kas","{day} Ara"]
              },
              "entry": "p1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "p1",
                  "defaultPackage": "annual",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Package",
                      "key": "annual",
                      "child": {
                        "type": "Text",
                        "text": [
                          { "type": "variable", "name": "price", "package": "annual" },
                          { "type": "literal", "value": " / " },
                          { "type": "variable", "name": "period", "package": "annual" },
                          { "type": "literal", "value": " · ayda " },
                          { "type": "variable", "name": "pricePerMonth", "package": "annual" }
                        ]
                      }
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession.local(flow = flow)
        session.seedResolvedPackages(null, mapped)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
            }
            measureAndLayout(controller)
            val texts = collectTexts(controller.get().window.decorView)
            assertTrue(
                "Expected offer line with normalized pricePerMonth, got $texts",
                texts.any { it.contains("₺499,00 / yıl · ayda ") && it.contains("41,58") },
            )
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `standalone buy CTA with warm cache and cancel retry after price change both require confirmation`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val initialPhase = AppActorPricingPhase(
            billingPeriod = "P1Y",
            formattedPrice = "$49.99",
            priceAmountMicros = 49_990_000L,
            currencyCode = "USD",
            recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
        )
        val higherPhase = AppActorPricingPhase(
            billingPeriod = "P1Y",
            formattedPrice = "$59.99",
            priceAmountMicros = 59_990_000L,
            currencyCode = "USD",
            recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
        )
        val initialPkg = resolvedPkg("annual", listOf(initialPhase))
        val higherPkg = resolvedPkg("annual", listOf(higherPhase))
        var nextRefreshed = initialPkg
        var purchaseCalls = 0
        val gateway = object : ScreenCheckoutGateway {
            override suspend fun fetchOfferings(
                forceRefresh: Boolean,
                offeringKey: String?,
            ): Map<String, ResolvedCheckoutPackage> = mapOf("annual" to nextRefreshed)

            override suspend fun purchase(
                activity: Activity?,
                resolved: ResolvedCheckoutPackage,
                expectedPricingPhases: List<AppActorPricingPhase>,
                screenContext: AppActorScreensScreenContext?,
            ): ScreenPurchaseOutcome {
                purchaseCalls += 1
                return ScreenPurchaseOutcome.Success("annual", "pro_annual", "GPA.1", setOf("pro"))
            }

            override suspend fun restore(): ScreenRestoreOutcome = ScreenRestoreOutcome.Success()
        }

        // (a) Standalone Buy CTA with warm catalog cache (nothing rendered on screen) MUST confirm.
        val standaloneSession = ScreenPresentationSession.local(
            flow = twoScreenFlow(),
            checkoutGateway = gateway,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        standaloneSession.seedResolvedPackages(null, mapOf("annual" to initialPkg))
        val firstStandalone = standaloneSession.dispatchTapAction(
            buildJsonObject { put("type", "purchase"); put("package", "annual") },
            sourceNodeId = "standalone_cta",
        )
        assertEquals(ScreenActionDeliveryStatus.CONFIRMATION_REQUIRED, firstStandalone.status)
        assertNull(standaloneSession.pendingPriceConfirmation!!.displayedTerms)
        assertEquals(0, purchaseCalls)

        // Cancel leaves displayedTerms empty so a 2nd tap STILL requires confirmation.
        standaloneSession.dismissPendingPurchase()
        val secondStandalone = standaloneSession.dispatchTapAction(
            buildJsonObject { put("type", "purchase"); put("package", "annual") },
            sourceNodeId = "standalone_cta",
        )
        assertEquals(ScreenActionDeliveryStatus.CONFIRMATION_REQUIRED, secondStandalone.status)
        assertEquals(0, purchaseCalls)

        standaloneSession.dismissPendingPurchase()
        standaloneSession.selectPackage("monthly")
        val unavailable = standaloneSession.dispatchTapAction(
            buildJsonObject { put("type", "purchase"); put("packageKey", "missing") },
            sourceNodeId = "standalone_cta",
        )
        assertEquals(ScreenActionDeliveryStatus.FAILED, unavailable.status)
        assertEquals("missing", standaloneSession.lastPurchaseOutcome?.packageKey)
        assertEquals("monthly", standaloneSession.selectedPackageKey)

        // (b) After rendered package price changes, Cancel + retry MUST still require confirmation.
        val renderedSession = ScreenPresentationSession.local(
            flow = twoScreenFlow(),
            checkoutGateway = gateway,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        renderedSession.seedResolvedPackages(null, mapOf("annual" to initialPkg))
        renderedSession.selectPackage("monthly")
        renderedSession.recordDisplayedPackageTerms(null, "annual", initialPkg.terms)
        nextRefreshed = higherPkg
        val change1 = renderedSession.dispatchTapAction(
            buildJsonObject { put("type", "purchase"); put("package", "annual") },
            sourceNodeId = "buy",
        )
        assertEquals(ScreenActionDeliveryStatus.CONFIRMATION_REQUIRED, change1.status)
        assertEquals("monthly", renderedSession.selectedPackageKey)
        assertEquals("$49.99", renderedSession.pendingPriceConfirmation!!.displayedTerms?.formattedPrice)
        assertEquals("$59.99", renderedSession.pendingPriceConfirmation!!.refreshedTerms.formattedPrice)
        assertEquals(0, purchaseCalls)

        renderedSession.dismissPendingPurchase()
        assertEquals("monthly", renderedSession.selectedPackageKey)
        // Catalog MUST remain at initialPkg until user confirms.
        assertEquals("$49.99", renderedSession.packageSummary(null, "annual")?.priceString)
        val change2 = renderedSession.dispatchTapAction(
            buildJsonObject { put("type", "purchase"); put("package", "annual") },
            sourceNodeId = "buy",
        )
        assertEquals(ScreenActionDeliveryStatus.CONFIRMATION_REQUIRED, change2.status)
        assertEquals("$49.99", renderedSession.pendingPriceConfirmation!!.displayedTerms?.formattedPrice)
        assertEquals(0, purchaseCalls)

        renderedSession.confirmPendingPurchase()
        runCurrent()
        assertEquals(1, purchaseCalls)
        assertEquals("$59.99", renderedSession.packageSummary(null, "annual")?.priceString)
        assertEquals("monthly", renderedSession.selectedPackageKey)
    }

    @Test
    fun `match branch switch reconciles selected package immediately and guards stale checkout`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val monthly = resolvedPkg(
            "monthly",
            listOf(
                AppActorPricingPhase(
                    billingPeriod = "P1M",
                    formattedPrice = "$9.99",
                    priceAmountMicros = 9_990_000L,
                    currencyCode = "USD",
                    recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
                ),
            ),
        )
        val annual = resolvedPkg(
            "annual",
            listOf(
                AppActorPricingPhase(
                    billingPeriod = "P1Y",
                    formattedPrice = "$49.99",
                    priceAmountMicros = 49_990_000L,
                    currencyCode = "USD",
                    recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
                ),
            ),
        )
        val bought = mutableListOf<String>()
        val gateway = object : ScreenCheckoutGateway {
            override suspend fun fetchOfferings(
                forceRefresh: Boolean,
                offeringKey: String?,
            ): Map<String, ResolvedCheckoutPackage> = mapOf("monthly" to monthly, "annual" to annual)

            override suspend fun purchase(
                activity: Activity?,
                resolved: ResolvedCheckoutPackage,
                expectedPricingPhases: List<AppActorPricingPhase>,
                screenContext: AppActorScreensScreenContext?,
            ): ScreenPurchaseOutcome {
                bought.add(resolved.lookupKey)
                return ScreenPurchaseOutcome.Success(resolved.lookupKey, resolved.productId, activeEntitlementKeys = setOf("pro"))
            }

            override suspend fun restore(): ScreenRestoreOutcome = ScreenRestoreOutcome.Success()
        }

        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "p1-match-sync",
              "minSdkVersion": "0.0.1",
              "id": "match_sync",
              "language": "en",
              "direction": "ltr",
              "state": [{ "name": "isAnnual", "type": "boolean", "default": false }],
              "entry": "p1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "p1",
                  "defaultPackage": "monthly",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "children": [
                        {
                          "type": "Switch",
                          "testTag": "billing_switch",
                          "stateVar": "isAnnual",
                          "defaultValue": false
                        },
                        {
                          "type": "Match",
                          "cases": [
                            {
                              "when": "state.isAnnual == true",
                              "child": {
                                "type": "Package",
                                "key": "annual",
                                "child": { "type": "Text", "text": [{ "type": "literal", "value": "Annual card" }] }
                              }
                            }
                          ],
                          "default": {
                            "type": "Package",
                            "key": "monthly",
                            "child": { "type": "Text", "text": [{ "type": "literal", "value": "Monthly card" }] }
                          }
                        },
                        {
                          "type": "Text",
                          "testTag": "selected_price",
                          "text": [{ "type": "variable", "name": "price" }]
                        },
                        {
                          "type": "Button",
                          "testTag": "cta_buy",
                          "onTap": { "type": "purchase" },
                          "child": { "type": "Text", "text": [{ "type": "literal", "value": "Buy" }] }
                        }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val session = ScreenPresentationSession.local(
            flow = flow,
            checkoutGateway = gateway,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        session.seedResolvedPackages(null, mapOf("monthly" to monthly, "annual" to annual))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
            }
            measureAndLayout(controller)
            assertEquals("monthly", session.selectedPackageKey)
            assertTrue(collectTexts(controller.get().window.decorView).contains("$9.99"))

            // Toggling the Switch immediately reconciles selectedPackageKey -> annual and updates price text.
            val root = findRootForTest(controller.get().window.decorView)!!
            val switchNode = collectSemanticsNodes(root.semanticsOwner.rootSemanticsNode)
                .first { it.config.getOrNull(SemanticsProperties.TestTag) == "billing_switch" }
            switchNode.config.getOrNull(SemanticsActions.OnClick)!!.action!!.invoke()
            assertEquals("annual", session.selectedPackageKey)
            measureAndLayout(controller)
            val afterTexts = collectTexts(controller.get().window.decorView)
            assertTrue("Expected \$49.99 after toggle, got $afterTexts", afterTexts.contains("$49.99"))

            // If underlying state drifts without pre-reconciling (simulating stale displayed selection),
            // bare purchase MUST require confirmation rather than silently charging the other plan.
            session.stateStore.setVar("isAnnual", false)
            val staleResult = session.dispatchTapAction(
                buildJsonObject { put("type", "purchase") },
                sourceNodeId = "cta_buy",
            )
            assertEquals(ScreenActionDeliveryStatus.CONFIRMATION_REQUIRED, staleResult.status)
            assertEquals("monthly", session.pendingPriceConfirmation!!.packageKey)
            assertNull(session.pendingPriceConfirmation!!.displayedTerms)
            assertTrue("Must not silently launch Billing on drifted selection", bought.isEmpty())
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `reconcileSelectedPackage clears selection when Match switches to branch without Package nodes`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b5-match-clear",
              "minSdkVersion": "0.0.1",
              "id": "match_clear_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "main",
              "state": [
                { "name": "showPlan", "type": "boolean", "default": true }
              ],
              "screens": [
                {
                  "type": "Screen",
                  "id": "main",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Match",
                      "cases": [
                        {
                          "when": "state.showPlan == true",
                          "child": { "type": "Package", "key": "annual", "offering": "promo" }
                        }
                      ],
                      "default": {
                        "type": "Text",
                        "text": [{ "type": "literal", "value": "No plans" }]
                      }
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val promoPkg = resolvedPkg(
            "annual",
            listOf(
                AppActorPricingPhase(
                    billingPeriod = "P1Y",
                    formattedPrice = "$39.99",
                    priceAmountMicros = 39_990_000L,
                    currencyCode = "USD",
                    recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
                ),
            ),
        )
        val session = ScreenPresentationSession.local(flow = flow)
        session.seedResolvedPackages("promo", mapOf("annual" to promoPkg))
        assertEquals("annual", session.selectedPackageKey)
        assertEquals("promo", session.selectedOfferingKey)

        session.stateStore.setVar("showPlan", false)
        assertNull(session.reconcileSelectedPackage())
        assertNull(session.selectedPackageKey)
        assertNull(session.selectedOfferingKey)
    }

    @Test
    fun `setActiveTab and public selectPackage are ignored while isStoreBusy is true`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pkg = resolvedPkg(
            "annual",
            listOf(
                AppActorPricingPhase(
                    billingPeriod = "P1Y",
                    formattedPrice = "$49.99",
                    priceAmountMicros = 49_990_000L,
                    currencyCode = "USD",
                    recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
                ),
            ),
        )
        val releasePurchase = CompletableDeferred<ScreenPurchaseOutcome>()
        val gateway = object : ScreenCheckoutGateway {
            override suspend fun fetchOfferings(
                forceRefresh: Boolean,
                offeringKey: String?,
            ): Map<String, ResolvedCheckoutPackage> = mapOf("annual" to pkg)

            override suspend fun purchase(
                activity: Activity?,
                resolved: ResolvedCheckoutPackage,
                expectedPricingPhases: List<AppActorPricingPhase>,
                screenContext: AppActorScreensScreenContext?,
            ): ScreenPurchaseOutcome = releasePurchase.await()

            override suspend fun restore(): ScreenRestoreOutcome = ScreenRestoreOutcome.Success()
        }
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b5-busy-lock",
              "minSdkVersion": "0.0.1",
              "id": "busy_lock_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "main",
              "screens": [
                {
                  "type": "Screen",
                  "id": "main",
                  "defaultPackage": "annual",
                  "body": {
                    "type": "ScreenBody",
                    "child": { "type": "Text", "text": [{ "type": "literal", "value": "Buy" }] }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession.local(
            flow = flow,
            checkoutGateway = gateway,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
            dismissOnPurchase = false,
        )
        session.seedResolvedPackages(null, mapOf("annual" to pkg))
        session.recordDisplayedPackageTerms(null, "annual", pkg.terms)
        session.setActiveTab("plans", "tab_a")

        val job = async {
            session.dispatchTapAction(
                buildJsonObject {
                    put("type", "purchase")
                    put("package", "annual")
                },
                sourceNodeId = "cta_buy",
            )
        }
        runCurrent()
        assertTrue(session.isStoreBusy)

        session.setActiveTab("plans", "tab_b")
        session.selectPackage("monthly")
        assertEquals("tab_a", session.activeTab("plans"))
        assertEquals("annual", session.selectedPackageKey)

        releasePurchase.complete(ScreenPurchaseOutcome.Success("annual", "pro_annual", "GPA.1", setOf("pro")))
        job.await()
        assertFalse(session.isStoreBusy)

        session.setActiveTab("plans", "tab_b")
        session.selectPackage("monthly")
        assertEquals("tab_b", session.activeTab("plans"))
        assertEquals("monthly", session.selectedPackageKey)
    }

    @Test
    fun `navigation invalidation cancels underlying custom action coroutine`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val registry = ScreenActionRegistry()
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Boolean>()

        registry.registerCustomAction("slow_cancellable") {
            started.complete(Unit)
            try {
                delay(5_000L)
                cancelled.complete(false)
                ScreenCustomActionResult.Completed("late")
            } catch (error: kotlinx.coroutines.CancellationException) {
                cancelled.complete(true)
                throw error
            }
        }

        val session = ScreenPresentationSession.local(
            flow = twoScreenFlow(),
            actionRegistry = registry,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )

        val actionDeferred = async {
            session.dispatchTapAction(
                buildJsonObject {
                    put("type", "customAction")
                    put("name", "slow_cancellable")
                },
                sourceNodeId = "btn_cancel",
            )
        }
        runCurrent()
        assertTrue(started.isCompleted)

        session.applyNavigationAction(NavigationAction(type = "navigate", screen = "s2", stack = "push"))
        runCurrent()

        assertEquals(ScreenActionDeliveryStatus.STALE_SUPPRESSED, actionDeferred.await().status)
        assertTrue(cancelled.isCompleted)
        assertTrue(cancelled.await())
    }

    private fun destroyActivity(controller: org.robolectric.android.controller.ActivityController<ComponentActivity>) {
        controller.pause().stop().destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `explicit offering defaultPackage matches eligible package even when null-offering cache exists`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "d",
              "minSdkVersion": "0.0.1",
              "id": "explicit_off_flow",
              "language": "en-US",
              "direction": "ltr",
              "entry": "main",
              "screens": [
                {
                  "type": "Screen",
                  "id": "main",
                  "defaultPackage": "annual",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "children": [
                        { "type": "Package", "key": "monthly", "offering": "promo" },
                        { "type": "Package", "key": "annual", "offering": "promo" }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession.local(flow = flow)
        // Unrelated null-offering package seeded before "promo" arrives must not wipe defaultPackage.
        session.seedResolvedPackages(
            null,
            mapOf(
                "monthly" to resolvedPkg("monthly", listOf(AppActorPricingPhase("P1M", "$9.99", 9_990_000L, "USD"))),
            ),
        )
        assertEquals("annual", session.selectedPackageKey)

        session.seedResolvedPackages(
            "promo",
            mapOf(
                "monthly" to resolvedPkg("monthly", listOf(AppActorPricingPhase("P1M", "$7.99", 7_990_000L, "USD"))),
                "annual" to resolvedPkg("annual", listOf(AppActorPricingPhase("P1Y", "$49.99", 49_990_000L, "USD"))),
            ),
        )
        assertEquals("annual", session.selectedPackageKey)
        assertEquals("promo", session.selectedOfferingKey)
    }

    @Test
    fun `loadOfferingsIfNeeded retries after transient failure`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var attempts = 0
        val gateway = object : ScreenCheckoutGateway {
            override suspend fun fetchOfferings(
                forceRefresh: Boolean,
                offeringKey: String?,
            ): Map<String, ResolvedCheckoutPackage> {
                attempts += 1
                if (attempts == 1) throw RuntimeException("transient offline")
                return mapOf(
                    "annual" to resolvedPkg("annual", listOf(AppActorPricingPhase("P1Y", "$49.99", 49_990_000L, "USD"))),
                )
            }

            override suspend fun purchase(
                activity: Activity?,
                resolved: ResolvedCheckoutPackage,
                expectedPricingPhases: List<AppActorPricingPhase>,
                screenContext: AppActorScreensScreenContext?,
            ): ScreenPurchaseOutcome = ScreenPurchaseOutcome.Cancelled(resolved.lookupKey, resolved.productId)

            override suspend fun restore(): ScreenRestoreOutcome = ScreenRestoreOutcome.Success(emptySet())
        }
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "d",
              "minSdkVersion": "0.0.1",
              "id": "retry_flow",
              "language": "en-US",
              "direction": "ltr",
              "entry": "main",
              "screens": [{ "type": "Screen", "id": "main", "defaultPackage": "annual" }]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession.local(
            flow = flow,
            checkoutGateway = gateway,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        session.loadOfferingsIfNeeded()
        runCurrent()
        assertEquals(1, attempts)
        assertTrue(session.packages.isEmpty())

        session.loadOfferingsIfNeeded()
        runCurrent()
        assertEquals(2, attempts)
        assertTrue(session.packages.containsKey("annual"))
    }

    @Test
    fun `purchase drift guard suppresses checkout and releases busy state after fetch and on confirm`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fetchGate = CompletableDeferred<Unit>()
        var purchaseCalls = 0
        val phase = AppActorPricingPhase("P1Y", "$49.99", 49_990_000L, "USD")
        val updatedPhase = AppActorPricingPhase("P1Y", "$59.99", 59_990_000L, "USD")
        var currentPhase = phase
        val gateway = object : ScreenCheckoutGateway {
            override suspend fun fetchOfferings(
                forceRefresh: Boolean,
                offeringKey: String?,
            ): Map<String, ResolvedCheckoutPackage> {
                if (forceRefresh) fetchGate.await()
                return mapOf("annual" to resolvedPkg("annual", listOf(currentPhase)))
            }

            override suspend fun purchase(
                activity: Activity?,
                resolved: ResolvedCheckoutPackage,
                expectedPricingPhases: List<AppActorPricingPhase>,
                screenContext: AppActorScreensScreenContext?,
            ): ScreenPurchaseOutcome {
                purchaseCalls += 1
                return ScreenPurchaseOutcome.Cancelled(resolved.lookupKey, resolved.productId)
            }

            override suspend fun restore(): ScreenRestoreOutcome = ScreenRestoreOutcome.Success(emptySet())
        }
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "d",
              "minSdkVersion": "0.0.1",
              "id": "drift_flow",
              "language": "en-US",
              "direction": "ltr",
              "entry": "main",
              "screens": [
                { "type": "Screen", "id": "main", "defaultPackage": "annual" },
                { "type": "Screen", "id": "other", "defaultPackage": "monthly" }
              ]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession.local(
            flow = flow,
            checkoutGateway = gateway,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        val pkg = resolvedPkg("annual", listOf(phase))
        session.seedResolvedPackages(null, mapOf("annual" to pkg))
        session.recordDisplayedPackageTerms(null, "annual", pkg.terms)

        val deferred = async {
            session.dispatchTapAction(buildJsonObject { put("type", "purchase") }, sourceNodeId = "buy")
        }
        runCurrent()
        assertTrue(session.isStoreBusy)
        // Simulate screen transition during async fresh-terms fetch.
        session.invalidateActiveCustomCalls()
        fetchGate.complete(Unit)
        val res = deferred.await()
        assertEquals(ScreenActionDeliveryStatus.STALE_SUPPRESSED, res.status)
        assertFalse(session.isStoreBusy)
        assertNull(session.busyActionKey)
        assertEquals(0, purchaseCalls)

        // Now trigger price-change confirmation, then drift screenGeneration before confirming.
        currentPhase = updatedPhase
        val confirmRes = session.dispatchTapAction(buildJsonObject { put("type", "purchase") }, sourceNodeId = "buy")
        assertEquals(ScreenActionDeliveryStatus.CONFIRMATION_REQUIRED, confirmRes.status)
        assertNotNull(session.pendingPriceConfirmation)
        session.invalidateActiveCustomCalls()
        session.confirmPendingPurchase()
        runCurrent()
        assertFalse(session.isStoreBusy)
        assertNull(session.pendingPriceConfirmation)
        assertEquals(0, purchaseCalls)
    }

    @Test
    fun `ScreenPackageTerms catches same-price storeProductId basePlanId and offerId drift`() {
        val base = ScreenPackageTerms(
            lookupKey = "annual",
            formattedPrice = "$49.99",
            priceAmountMicros = 49_990_000L,
            currencyCode = "USD",
            storeProductId = "pro_sub",
            basePlanId = "annual-v1",
            offerId = "intro-a",
        )
        assertTrue(base.matchesTerms(base.copy()))
        assertFalse(base.matchesTerms(base.copy(storeProductId = "pro_sub_v2")))
        assertFalse(base.matchesTerms(base.copy(basePlanId = "annual-v2")))
        assertFalse(base.matchesTerms(base.copy(offerId = "intro-b")))
        assertFalse(base.pricingSignature == base.copy(basePlanId = "annual-v2").pricingSignature)
    }

    @Test
    fun `multi-cycle paid intro formats offerPrice and secondOfferPrice per cycle while keeping total period`() {
        val trWords = StoreWords(
            month = StoreWordForms(bare = "ay", one = "{count} ay", other = "{count} ay"),
            pricePerPeriod = "{price} / {period}",
            free = "Ücretsiz",
        )
        val enWords = StoreWords(
            month = StoreWordForms(bare = "month", one = "{count} month", other = "{count} months"),
            pricePerPeriod = "{price} / {period}",
            free = "Free",
        )
        val multiCyclePaidPkg = AppActorPackage(
            id = "pkg_m",
            packageType = AppActorPackageType.Monthly,
            store = AppActorStore.PlayStore,
            productId = "pro_monthly",
            localizedPriceString = "₺99,99",
            price = 99.99,
            currencyCode = "TRY",
            lookupKey = "monthly",
            pricingPhases = listOf(
                AppActorPricingPhase("P1M", "₺49,99", 49_990_000L, "TRY", billingCycleCount = 3, recurrenceMode = AppActorRecurrenceMode.FiniteRecurring),
                AppActorPricingPhase("P1M", "₺99,99", 99_990_000L, "TRY", recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring),
            ),
        )
        val paidSummary = multiCyclePaidPkg.toScreenPackageSummary("monthly", language = "tr-TR")
        assertEquals("₺49,99 / ay", PackageVariableResolver.resolveVariable(paidSummary, "offerPrice", trWords))
        assertEquals("3 ay", PackageVariableResolver.resolveVariable(paidSummary, "offerPeriod", trWords))
        assertEquals("₺49,99 for 1 month × 3 cycles", paidSummary.toFallbackTerms().introSummary)

        val singleCyclePaidPkg = multiCyclePaidPkg.copy(
            pricingPhases = listOf(
                AppActorPricingPhase("P3M", "$1.99", 1_990_000L, "USD", billingCycleCount = 1, recurrenceMode = AppActorRecurrenceMode.FiniteRecurring),
                AppActorPricingPhase("P1M", "$9.99", 9_990_000L, "USD", recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring),
            ),
        )
        val singleSummary = singleCyclePaidPkg.toScreenPackageSummary("monthly")
        assertEquals("$1.99", PackageVariableResolver.resolveVariable(singleSummary, "offerPrice", enWords))

        val trialPlusMultiCycle = AppActorPackage(
            id = "pkg_a",
            packageType = AppActorPackageType.Annual,
            store = AppActorStore.PlayStore,
            productId = "pro_annual",
            localizedPriceString = "$49.99",
            price = 49.99,
            currencyCode = "USD",
            lookupKey = "annual",
            pricingPhases = listOf(
                AppActorPricingPhase("P7D", "Free", 0L, "USD", billingCycleCount = 1, recurrenceMode = AppActorRecurrenceMode.FiniteRecurring),
                AppActorPricingPhase("P1M", "$1.99", 1_990_000L, "USD", billingCycleCount = 3, recurrenceMode = AppActorRecurrenceMode.FiniteRecurring),
                AppActorPricingPhase("P1Y", "$49.99", 49_990_000L, "USD", recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring),
            ),
        )
        val comboSummary = trialPlusMultiCycle.toScreenPackageSummary("annual")
        assertEquals("Free", PackageVariableResolver.resolveVariable(comboSummary, "offerPrice", enWords))
        assertEquals("$1.99 / month", PackageVariableResolver.resolveVariable(comboSummary, "secondOfferPrice", enWords))
        assertEquals("3 months", PackageVariableResolver.resolveVariable(comboSummary, "secondOfferPeriod", enWords))
    }

    @Test
    fun `mixed offering screen preserves defaultPackage until referenced offering settles and respects manual tap`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "d",
              "minSdkVersion": "0.0.1",
              "id": "mixed_off_flow",
              "language": "en-US",
              "direction": "ltr",
              "entry": "main",
              "screens": [
                {
                  "type": "Screen",
                  "id": "main",
                  "defaultPackage": "annual",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "children": [
                        { "type": "Package", "key": "monthly" },
                        { "type": "Package", "key": "annual", "offering": "promo" }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val monthly = resolvedPkg("monthly", listOf(AppActorPricingPhase("P1M", "$9.99", 9_990_000L, "USD")))
        val annual = resolvedPkg("annual", listOf(AppActorPricingPhase("P1Y", "$49.99", 49_990_000L, "USD")))

        // Case 1: current offering pre-seeded before "promo" loads keeps pending defaultPackage "annual".
        val session = ScreenPresentationSession.local(flow = flow)
        session.seedResolvedPackages(null, mapOf("monthly" to monthly))
        assertEquals("annual", session.selectedPackageKey)
        assertNull(session.selectedOfferingKey)

        session.seedResolvedPackages("promo", mapOf("annual" to annual))
        assertEquals("annual", session.selectedPackageKey)
        assertEquals("promo", session.selectedOfferingKey)

        // Case 2: manual tap on "monthly" while "promo" is unloaded is preserved.
        val manualSession = ScreenPresentationSession.local(flow = flow)
        manualSession.seedResolvedPackages(null, mapOf("monthly" to monthly))
        manualSession.selectPackage("monthly", offeringKey = null)
        manualSession.seedResolvedPackages("promo", mapOf("annual" to annual))
        assertEquals("monthly", manualSession.selectedPackageKey)
        assertNull(manualSession.selectedOfferingKey)

        // Case 3: once "promo" settles without "annual", selection falls back to "monthly".
        val fallbackSession = ScreenPresentationSession.local(flow = flow)
        fallbackSession.seedResolvedPackages(null, mapOf("monthly" to monthly))
        assertEquals("annual", fallbackSession.selectedPackageKey)
        fallbackSession.seedResolvedPackages("promo", mapOf("other" to monthly))
        assertEquals("monthly", fallbackSession.selectedPackageKey)
        assertNull(fallbackSession.selectedOfferingKey)
    }

    @Test
    fun `offerings retry runs on resume and purchase tap requires confirmation on reload selection switch`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "d",
              "minSdkVersion": "0.0.1",
              "id": "live_retry_flow",
              "language": "en-US",
              "direction": "ltr",
              "entry": "main",
              "screens": [
                {
                  "type": "Screen",
                  "id": "main",
                  "defaultPackage": "annual",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "children": [
                        { "type": "Package", "key": "monthly" },
                        { "type": "Package", "key": "annual" }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val monthly = resolvedPkg("monthly", listOf(AppActorPricingPhase("P1M", "$9.99", 9_990_000L, "USD")))
        val annual = resolvedPkg("annual", listOf(AppActorPricingPhase("P1Y", "$49.99", 49_990_000L, "USD")))

        // Part A: resume (setLifecycleState active) retries after transient failure.
        var resumeAttempts = 0
        val resumeSession = ScreenPresentationSession.local(
            flow = flow,
            checkoutGateway = object : ScreenCheckoutGateway {
                override suspend fun fetchOfferings(
                    forceRefresh: Boolean,
                    offeringKey: String?,
                ): Map<String, ResolvedCheckoutPackage> {
                    resumeAttempts += 1
                    if (resumeAttempts == 1) throw RuntimeException("offline")
                    return mapOf("annual" to annual)
                }

                override suspend fun purchase(
                    activity: Activity?,
                    resolved: ResolvedCheckoutPackage,
                    expectedPricingPhases: List<AppActorPricingPhase>,
                    screenContext: AppActorScreensScreenContext?,
                ): ScreenPurchaseOutcome = ScreenPurchaseOutcome.Cancelled(resolved.lookupKey, resolved.productId)

                override suspend fun restore(): ScreenRestoreOutcome = ScreenRestoreOutcome.Success(emptySet())
            },
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        resumeSession.loadOfferingsIfNeeded()
        runCurrent()
        assertEquals(1, resumeAttempts)
        assertNull(resumeSession.selectedPackageKey)

        resumeSession.setLifecycleState(visible = true, backgrounded = false, covered = false)
        runCurrent()
        assertEquals(2, resumeAttempts)
        assertEquals("annual", resumeSession.selectedPackageKey)

        // Part B: purchase tap awaits reload and requires confirmation when reload switches from previousSelection.
        var tapAttempts = 0
        var purchaseCalls = 0
        val tapSession = ScreenPresentationSession.local(
            flow = flow,
            checkoutGateway = object : ScreenCheckoutGateway {
                override suspend fun fetchOfferings(
                    forceRefresh: Boolean,
                    offeringKey: String?,
                ): Map<String, ResolvedCheckoutPackage> {
                    if (!forceRefresh) {
                        tapAttempts += 1
                    }
                    // Reload returns only "monthly" — switching away from pending default "annual".
                    return mapOf("monthly" to monthly)
                }

                override suspend fun purchase(
                    activity: Activity?,
                    resolved: ResolvedCheckoutPackage,
                    expectedPricingPhases: List<AppActorPricingPhase>,
                    screenContext: AppActorScreensScreenContext?,
                ): ScreenPurchaseOutcome {
                    purchaseCalls += 1
                    return ScreenPurchaseOutcome.Cancelled(resolved.lookupKey, resolved.productId)
                }

                override suspend fun restore(): ScreenRestoreOutcome = ScreenRestoreOutcome.Success(emptySet())
            },
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        // Seed monthly terms to verify confirmation triggers strictly from previousSelection drift.
        tapSession.recordDisplayedPackageTerms(null, "monthly", monthly.terms)
        assertEquals("annual", tapSession.selectedPackageKey)

        val res = tapSession.dispatchTapAction(buildJsonObject { put("type", "purchase") }, sourceNodeId = "buy")
        assertEquals(1, tapAttempts)
        assertEquals(ScreenActionDeliveryStatus.CONFIRMATION_REQUIRED, res.status)
        assertEquals("monthly", tapSession.pendingPriceConfirmation?.packageKey)
        assertNull(tapSession.pendingPriceConfirmation?.displayedTerms)
        assertEquals(0, purchaseCalls)

        // Part C: purchase tap after transient failure (selectedPackageKey == null) retries instead of failing immediately.
        var failedAttempts = 0
        val failedTapSession = ScreenPresentationSession.local(
            flow = flow,
            checkoutGateway = object : ScreenCheckoutGateway {
                override suspend fun fetchOfferings(
                    forceRefresh: Boolean,
                    offeringKey: String?,
                ): Map<String, ResolvedCheckoutPackage> {
                    if (!forceRefresh) {
                        failedAttempts += 1
                        if (failedAttempts == 1) throw RuntimeException("offline")
                    }
                    return mapOf("annual" to annual)
                }

                override suspend fun purchase(
                    activity: Activity?,
                    resolved: ResolvedCheckoutPackage,
                    expectedPricingPhases: List<AppActorPricingPhase>,
                    screenContext: AppActorScreensScreenContext?,
                ): ScreenPurchaseOutcome = ScreenPurchaseOutcome.Cancelled(resolved.lookupKey, resolved.productId)

                override suspend fun restore(): ScreenRestoreOutcome = ScreenRestoreOutcome.Success(emptySet())
            },
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        failedTapSession.loadOfferingsIfNeeded()
        runCurrent()
        assertEquals(1, failedAttempts)
        assertNull(failedTapSession.selectedPackageKey)

        val retryRes = failedTapSession.dispatchTapAction(buildJsonObject { put("type", "purchase") }, sourceNodeId = "buy")
        assertEquals(2, failedAttempts)
        assertEquals(ScreenActionDeliveryStatus.CONFIRMATION_REQUIRED, retryRes.status)
        assertEquals("annual", failedTapSession.pendingPriceConfirmation?.packageKey)
    }

    @Test
    fun `mixed offering purchase awaits unsettled explicit offering without default summary bleed`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "d2-2-mixed-offering",
              "minSdkVersion": "0.0.1",
              "id": "mixed_retry_flow",
              "language": "en-US",
              "direction": "ltr",
              "entry": "main",
              "screens": [
                {
                  "type": "Screen",
                  "id": "main",
                  "defaultPackage": "annual",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "children": [
                        { "type": "Package", "key": "monthly" },
                        { "type": "Package", "key": "annual", "offering": "promo" }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val defaultAnnual = resolvedPkg("annual", listOf(AppActorPricingPhase("P1Y", "$99.99", 99_990_000L, "USD")))
        val promoAnnual = resolvedPkg("annual", listOf(AppActorPricingPhase("P1Y", "$49.99", 49_990_000L, "USD")))
            .copy(offeringKey = "promo")
        val promoOnly = resolvedPkg("promo_only", listOf(AppActorPricingPhase("P1Y", "$39.99", 39_990_000L, "USD")))
            .copy(offeringKey = "promo")

        val retryOfferings = mutableListOf<String?>()
        val refreshedOfferings = mutableListOf<String?>()
        val session = ScreenPresentationSession.local(
            flow = flow,
            checkoutGateway = object : ScreenCheckoutGateway {
                override suspend fun fetchOfferings(
                    forceRefresh: Boolean,
                    offeringKey: String?,
                ): Map<String, ResolvedCheckoutPackage> {
                    if (forceRefresh) {
                        refreshedOfferings.add(offeringKey)
                    } else {
                        retryOfferings.add(offeringKey)
                    }
                    return if (offeringKey == "promo") {
                        mapOf("annual" to promoAnnual, "promo_only" to promoOnly)
                    } else {
                        mapOf("annual" to defaultAnnual)
                    }
                }

                override suspend fun purchase(
                    activity: Activity?,
                    resolved: ResolvedCheckoutPackage,
                    expectedPricingPhases: List<AppActorPricingPhase>,
                    screenContext: AppActorScreensScreenContext?,
                ): ScreenPurchaseOutcome = ScreenPurchaseOutcome.Cancelled(resolved.lookupKey, resolved.productId)

                override suspend fun restore(): ScreenRestoreOutcome = ScreenRestoreOutcome.Success(emptySet())
            },
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        // Default offering already contains "annual", while "promo" is NOT settled yet.
        session.seedResolvedPackages(null, mapOf("annual" to defaultAnnual))
        val res = session.dispatchTapAction(
            buildJsonObject { put("type", "purchase") },
            sourceNodeId = "cta_buy",
        )
        assertTrue("Expected awaitOfferingsRetry to fetch promo", "promo" in retryOfferings)
        assertEquals(listOf("promo"), refreshedOfferings)
        assertEquals(ScreenActionDeliveryStatus.CONFIRMATION_REQUIRED, res.status)
        assertEquals("promo", session.pendingPriceConfirmation?.offeringKey)
        assertEquals("$49.99", session.pendingPriceConfirmation?.refreshedTerms?.formattedPrice)
        // Explicit-offering package summary must NOT bleed into null/default offering.
        assertNull(session.packageSummary(null, "promo_only"))
        assertEquals("$39.99", session.packageSummary("promo", "promo_only")?.priceString)
    }

    @Test
    fun `mixed offering Tabs recomposes when explicit offering loads, stays clickable, selects scope, and avoids bleed`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "d2-2-tabs-offering",
              "minSdkVersion": "0.0.1",
              "id": "mixed_tabs_flow",
              "language": "en-US",
              "direction": "ltr",
              "entry": "main",
              "screens": [
                {
                  "type": "Screen",
                  "id": "main",
                  "defaultPackage": "monthly",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Tabs",
                      "id": "plan_tabs",
                      "nodeId": "plan_tabs_node",
                      "children": [
                        {
                          "type": "Tab",
                          "id": "tab_default_id",
                          "title": "Standard",
                          "testTag": "tab_default",
                          "defaultPackage": "monthly",
                          "packages": ["monthly"],
                          "child": { "type": "Package", "key": "monthly" }
                        },
                        {
                          "type": "Tab",
                          "id": "tab_promo_id",
                          "title": "Promo",
                          "testTag": "tab_promo",
                          "defaultPackage": "promo_annual",
                          "packages": ["promo_annual"],
                          "child": { "type": "Package", "offering": "promo", "key": "promo_annual" }
                        }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val monthlyPkg = resolvedPkg("monthly", listOf(AppActorPricingPhase("P1M", "$9.99", 9_990_000L, "USD")))
        val promoAnnualPkg = resolvedPkg("promo_annual", listOf(AppActorPricingPhase("P1Y", "$49.99", 49_990_000L, "USD")))
            .copy(offeringKey = "promo")
        val session = ScreenPresentationSession.local(flow = flow)
        session.setLifecycleState(visible = true, backgrounded = false, covered = false)
        session.seedResolvedPackages(null, mapOf("monthly" to monthlyPkg))

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                FlowView(
                    session = session,
                    isDarkOverride = false,
                    directionOverride = ScreenTextDirection.LTR,
                )
            }
            measureAndLayout(controller)
            val root = findRootForTest(controller.get().window.decorView)!!

            fun promoTabNode(): SemanticsNode =
                collectSemanticsNodes(root.semanticsOwner.unmergedRootSemanticsNode)
                    .first { it.config.getOrNull(SemanticsProperties.TestTag) == "tab_promo" }

            // Before explicit "promo" loads, Tab 1 is disabled because only default "monthly" is available.
            assertNotNull(promoTabNode().config.getOrNull(SemanticsProperties.Disabled))

            // Seed explicit "promo" offering; stateRevision recomposes Tabs and enables Tab 1 without bleed.
            session.seedResolvedPackages("promo", mapOf("promo_annual" to promoAnnualPkg))
            measureAndLayout(controller)
            assertFalse(session.packages.containsKey("promo_annual"))
            assertNull(session.packageSummary(null, "promo_annual"))
            val enabledPromoTab = promoTabNode()
            assertNull(enabledPromoTab.config.getOrNull(SemanticsProperties.Disabled))

            // Tapping Tab 1 selects ("promo", "promo_annual") and keeps session.packages free of "promo_annual".
            enabledPromoTab.config.getOrNull(SemanticsActions.OnClick)!!.action!!.invoke()
            measureAndLayout(controller)
            assertEquals("promo_annual", session.selectedPackageKey)
            assertEquals("promo", session.selectedOfferingKey)
            assertFalse(session.packages.containsKey("promo_annual"))
        } finally {
            session.dismiss()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `manageSubscriptions falls back to the host event when the opener throws`() = runTest {
        val registry = ScreenActionRegistry()
        registry.registerUrlOpener { _, _, _ -> error("no browser") }
        val events = mutableListOf<ScreenEvent>()
        val session = ScreenPresentationSession.local(
            flow = twoScreenFlow(), actionRegistry = registry, onEvent = { events.add(it) },
        )
        val result = session.dispatchTapAction(buildJsonObject { put("type", "manageSubscriptions") }, "manage")
        assertEquals(ScreenActionDeliveryStatus.COMPLETED, result.status)
        assertEquals(listOf(ScreenEvent.ManageSubscriptionsRequested), events)
    }

    @Test
    fun `manageSubscriptions single-flight lock drops concurrent duplicate taps`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val registry = ScreenActionRegistry()
        val openerGate = CompletableDeferred<Unit>()
        val openCalls = AtomicInteger(0)
        registry.registerUrlOpener { _, _, _ ->
            openCalls.incrementAndGet()
            openerGate.await()
            true
        }
        val session = ScreenPresentationSession.local(
            flow = twoScreenFlow(),
            actionRegistry = registry,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        val first = async {
            session.dispatchTapAction(
                buildJsonObject { put("type", "manageSubscriptions") },
                sourceNodeId = "btn_1",
            )
        }
        runCurrent()
        val duplicate = session.dispatchTapAction(
            buildJsonObject { put("type", "manageSubscriptions") },
            sourceNodeId = "btn_2",
        )
        assertEquals(ScreenActionDeliveryStatus.IGNORED, duplicate.status)
        assertEquals(1, openCalls.get())

        openerGate.complete(Unit)
        runCurrent()
        assertEquals(ScreenActionDeliveryStatus.COMPLETED, first.await().status)

        // After completion, a subsequent tap is allowed again.
        val subsequent = session.dispatchTapAction(
            buildJsonObject { put("type", "manageSubscriptions") },
            sourceNodeId = "btn_1",
        )
        assertEquals(ScreenActionDeliveryStatus.COMPLETED, subsequent.status)
        assertEquals(2, openCalls.get())
    }

    @Test
    fun `AppActorError toWireCode uses canonical bridge codes`() {
        assertEquals("PURCHASE_FAILED", AppActorError.PurchaseFailed("declined").toWireCode())
        assertEquals("VALIDATION", AppActorError.InvalidConfiguration("invalid").toWireCode())
        assertEquals("PURCHASE_ALREADY_IN_PROGRESS", AppActorError.PurchaseAlreadyInProgress.toWireCode())
        assertEquals("INVALID_OFFER", AppActorError.InvalidOffer("bad").toWireCode())
        assertEquals("SIGNATURE_VERIFICATION_FAILED", AppActorError.SignatureTimestampOutOfRange("skew").toWireCode())
        assertEquals("SERVER", AppActorError.Server("err", statusCode = 500).toWireCode())
        assertEquals("NETWORK", AppActorError.Network("offline").toWireCode())
    }

    private fun measureAndLayout(controller: org.robolectric.android.controller.ActivityController<ComponentActivity>) {
        val decor = controller.get().window.decorView
        val wSpec = android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY)
        val hSpec = android.view.View.MeasureSpec.makeMeasureSpec(2400, android.view.View.MeasureSpec.EXACTLY)
        repeat(4) {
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
        }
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

    private fun collectSemanticsNodes(node: SemanticsNode): List<SemanticsNode> {
        val out = mutableListOf(node)
        for (child in node.children) {
            out.addAll(collectSemanticsNodes(child))
        }
        return out
    }

    private fun collectTexts(decor: android.view.View): List<String> {
        val out = LinkedHashSet<String>()
        fun walk(node: SemanticsNode) {
            node.config.getOrNull(SemanticsProperties.Text)?.forEach { out.add(it.text) }
            node.children.forEach(::walk)
        }
        fun walkRoot(view: android.view.View) {
            findRootForTest(view)?.semanticsOwner?.let { owner ->
                walk(owner.rootSemanticsNode)
                walk(owner.unmergedRootSemanticsNode)
            }
            if (view is android.view.ViewGroup) {
                for (i in 0 until view.childCount) {
                    val child = view.getChildAt(i)
                    if (child is android.widget.TextView && !child.text.isNullOrEmpty()) {
                        out.add(child.text.toString())
                    }
                    walkRoot(child)
                }
            }
        }
        walkRoot(decor)
        ShadowDialog.getShownDialogs().forEach { dialog ->
            dialog.window?.decorView?.let(::walkRoot)
        }
        return out.toList()
    }
}
