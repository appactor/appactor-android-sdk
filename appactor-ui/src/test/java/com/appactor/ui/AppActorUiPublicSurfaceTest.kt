package com.appactor.ui

import android.app.Activity
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.api.AppActor
import com.appactor.android.models.AppActorAttributeValue
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorEntitlementInfo
import com.appactor.android.models.AppActorPricingPhase
import com.appactor.android.spi.AppActorScreensScreenContext
import com.appactor.android.spi.AppActorScreensSpi
import com.appactor.android.spi.InternalAppActorScreensApi
import com.appactor.screens.ResolvedFlowDecoder
import com.appactor.screens.ScreenError as InternalScreenError
import com.appactor.screens.ScreenOperationResult as InternalScreenOperationResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@OptIn(InternalAppActorScreensApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppActorUiPublicSurfaceTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AppActorUI.resetForTesting()
    }

    @After
    fun tearDown() {
        AppActorUI.resetForTesting()
        resetAppActorAndIdle()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
    }

    private fun resetAppActorAndIdle() {
        val done = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val worker = Thread {
            try {
                runBlocking { AppActor.reset() }
            } catch (t: Throwable) {
                failure.set(t)
            } finally {
                done.countDown()
            }
        }
        worker.start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!done.await(10, TimeUnit.MILLISECONDS)) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime() > deadline) {
                worker.interrupt()
                throw AssertionError("Timed out waiting for AppActor.reset()")
            }
        }
        failure.get()?.let { throw it }
    }

    @Test
    fun `preloadPlacement works without AppActorUI configure using core SPI applicationContext`() = runBlocking {
        // Before AppActor.configure, preloadPlacement reports NotConfigured.
        val unconfigured = AppActorUI.preloadPlacement("paywall")
        assertEquals(ScreenOperationResult.Failure(ScreenError.NotConfigured), unconfigured)

        // Configure ONLY core AppActor — never call AppActorUI.configure().
        AppActor.configure(context, "pk_test_auto_context")
        assertEquals(context.applicationContext, AppActorScreensSpi.applicationContext())

        val result = AppActorUI.preloadPlacement(
            placementKey = "paywall",
            attributes = mapOf(
                "tier" to AppActorAttributeValue.string("pro"),
                "score" to AppActorAttributeValue.number(42),
                "beta" to AppActorAttributeValue.bool(true),
                "joined" to AppActorAttributeValue.date(Date(0)),
            ),
            timeoutMs = 20L,
        )
        assertTrue(
            "Expected auto-context preload to pass NotConfigured gate, got $result",
            result != ScreenOperationResult.Failure(ScreenError.NotConfigured),
        )
    }

    @Test
    fun `configure warms the manifest without preload and reset cancels runtime work`() = runBlocking {
        AppActor.configure(context, "pk_test_manifest_warmup")
        val requested = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.encodedPath.endsWith("/screens/sandbox/manifest")) requested.countDown()
            throw java.io.IOException("offline")
        }.build()
        AppActorUI.configureForTesting(context, okHttpClient = client)
        AppActorUI.configure(environment = ScreenEnvironment.SANDBOX)
        assertTrue(requested.await(5, TimeUnit.SECONDS))
        val repo = requireNotNull(AppActorUI.repositoryForTesting(context))
        AppActorUI.resetForTesting()
        assertFalse(repo.backgroundScope.isActive)
    }

    @Test
    fun `AppActorUI configure fallbackScreens registers bytes and survives runtime rebuild`() = runBlocking {
        AppActor.configure(context, "pk_test_fallbacks")

        val rawBytes = byteArrayOf(1, 2, 3, 4)
        AppActorUI.configure(
            appId = "00000000-0000-7000-8000-000000000003",
            fallbackScreens = mapOf("paywall" to rawBytes),
        )
        // Mutating caller's array after configure must not affect registered defensive copy.
        rawBytes.fill(9)

        val repo1 = AppActorUI.repositoryForTesting(context)
        assertNotNull(repo1)
        val firstLookup = repo1!!.resolveFallbackScreen("paywall", listOf("en-US"))
        assertTrue(firstLookup is InternalScreenOperationResult.Failure)
        assertTrue(
            "Expected registered fallback to fail verification rather than Skipped(fallback_not_registered), got $firstLookup",
            (firstLookup as InternalScreenOperationResult.Failure).error is InternalScreenError.Failed,
        )
        val unregistered = repo1.resolveFallbackScreen("other_slot", listOf("en-US"))
        assertEquals(
            InternalScreenOperationResult.Failure(InternalScreenError.Skipped("fallback_not_registered")),
            unregistered,
        )

        // Rebuild runtime via AppActor reset + reconfigure; fallbackScreens remain registered.
        resetAppActorAndIdle()
        runBlocking { AppActor.configure(context, "pk_test_fallbacks") }
        val repo2 = AppActorUI.repositoryForTesting(context)
        assertNotNull(repo2)
        assertNotSame(repo1, repo2)
        val afterRebuild = repo2!!.resolveFallbackScreen("paywall", listOf("en-US"))
        assertTrue(
            "Expected fallback to survive runtime rebuild, got $afterRebuild",
            (afterRebuild as InternalScreenOperationResult.Failure).error is InternalScreenError.Failed,
        )

        // Null appId fails closed with an explicit appId-required error.
        AppActorUI.configure(appId = null, fallbackScreens = mapOf("paywall" to byteArrayOf(5, 6)))
        val repo3 = AppActorUI.repositoryForTesting(context)!!
        val noAppId = repo3.resolveFallbackScreen("paywall", listOf("en-US"))
        assertEquals(
            InternalScreenOperationResult.Failure(
                InternalScreenError.Failed("Offline fallback verification requires a configured appId."),
            ),
            noAppId,
        )
    }

    @Test
    fun `session dismiss and ScreenEvent emit expected lifecycle actions and suppress stale events`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = mutableListOf<ScreenEvent>()
        val registry = ScreenActionRegistry()
        registry.registerCustomAction("save") { ScreenCustomActionResult.Completed("saved_id") }
        registry.registerCustomAction("boom") { ScreenCustomActionResult.Failed("server_500") }
        registry.registerCustomAction("slow_stale") {
            delay(5_000L)
            ScreenCustomActionResult.Completed("stale")
        }
        registry.registerUrlOpener { _, _, _ -> false }

        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "surface-test",
              "minSdkVersion": "0.0.1",
              "id": "surface",
              "language": "en",
              "direction": "ltr",
              "entry": "s1",
              "screens": [
                { "type": "Screen", "id": "s1", "body": { "type": "ScreenBody", "child": { "type": "Text", "text": [{ "type": "literal", "value": "One" }] } } },
                { "type": "Screen", "id": "s2", "body": { "type": "ScreenBody", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Two" }] } } }
              ]
            }
            """.trimIndent(),
        )

        val session = ScreenPresentationSession.local(
            flow = flow,
            actionRegistry = registry,
            checkoutGateway = object : ScreenCheckoutGateway {
                override suspend fun fetchOfferings(
                    forceRefresh: Boolean,
                    offeringKey: String?,
                ): Map<String, ResolvedCheckoutPackage> = emptyMap()

                override suspend fun purchase(
                    activity: Activity?,
                    resolved: ResolvedCheckoutPackage,
                    expectedPricingPhases: List<AppActorPricingPhase>,
                    screenContext: AppActorScreensScreenContext?,
                ): ScreenPurchaseOutcome = ScreenPurchaseOutcome.Cancelled(resolved.lookupKey, resolved.productId)

                override suspend fun restore(): ScreenRestoreOutcome =
                    ScreenRestoreOutcome.Success(setOf("pro"))
            },
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
            onEvent = { events.add(it) },
            dismissOnPurchase = false,
        )

        // Presented fires strictly once on preview/local sessions without prepared telemetry.
        session.setLifecycleState(visible = true, backgrounded = false, covered = false)
        session.onContentRendered()
        session.setLifecycleState(visible = true, backgrounded = false, covered = true)
        session.setLifecycleState(visible = true, backgrounded = false, covered = false)
        session.onContentRendered()
        assertEquals(1, events.count { it == ScreenEvent.Presented })

        // Custom action completed / failed.
        session.dispatchTapAction(
            buildJsonObject { put("type", "customAction"); put("name", "save") },
            sourceNodeId = "b1",
        )
        session.dispatchTapAction(
            buildJsonObject { put("type", "customAction"); put("name", "boom") },
            sourceNodeId = "b2",
        )

        // Cross-flow navigation, offer code redemption, manage subscriptions fallthrough, and restore.
        session.dispatchTapAction(
            buildJsonObject { put("type", "navigate"); put("flow", "upgrade_flow") },
            sourceNodeId = "b_flow",
        )
        session.dispatchTapAction(
            buildJsonObject { put("type", "redeemOfferCode") },
            sourceNodeId = "b_redeem",
        )
        session.dispatchTapAction(
            buildJsonObject { put("type", "manageSubscriptions") },
            sourceNodeId = "b_manage",
        )
        session.dispatchTapAction(
            buildJsonObject { put("type", "restore") },
            sourceNodeId = "b_restore",
        )

        // Stale-suppressed action after navigation emits no CustomActionCompleted/Failed event.
        val staleJob = session.launchTapAction(
            buildJsonObject { put("type", "customAction"); put("name", "slow_stale") },
            sourceNodeId = "b_stale",
        )
        runCurrent()
        session.applyNavigationAction(com.appactor.screens.NavigationAction(type = "navigate", screen = "s2"))
        advanceTimeBy(6_000L)
        runCurrent()
        staleJob.join()

        assertTrue(events.contains(ScreenEvent.CustomActionCompleted("save", "saved_id")))
        assertTrue(events.contains(ScreenEvent.CustomActionFailed("boom", "server_500")))
        assertFalse(events.any { it is ScreenEvent.CustomActionCompleted && it.name == "slow_stale" })
        assertTrue(events.contains(ScreenEvent.FlowRequested("upgrade_flow")))
        assertTrue(events.contains(ScreenEvent.OfferCodeRedemptionRequested))
        assertTrue(events.contains(ScreenEvent.ManageSubscriptionsRequested))
        assertTrue(events.contains(ScreenEvent.Restore(ScreenRestoreOutcome.Success(setOf("pro")))))

        // dismiss() is idempotent and emits Dismissed strictly once.
        assertFalse(session.isDismissed)
        session.dismiss()
        session.dismiss()
        assertTrue(session.isDismissed)
        assertEquals(1, events.count { it == ScreenEvent.Dismissed })
    }

    @Test
    fun `custom actions snapshot typed params and named answers before dismissal`() = runTest {
        val events = mutableListOf<ScreenEvent>()
        val registry = ScreenActionRegistry()
        lateinit var captured: ScreenActionContext
        registry.registerCustomAction("save") {
            captured = it
            ScreenCustomActionResult.Completed()
        }
        val session = ScreenPresentationSession.local(
            flow = simpleSingleScreenFlow("answers"),
            actionRegistry = registry,
            mainDispatcher = StandardTestDispatcher(testScheduler),
            onEvent = { events.add(it) },
        )
        session.setFieldValue("email", "private@example.test")
        session.setChoiceSelection("goals", listOf("read", "write"))
        session.setBooleanInput("news", null, false)
        session.setNumberInput("amount", null, 0.0)
        session.setPickerInput("level", null, "basic", setOf("basic"))
        session.setBooleanInput(null, null, "local", true)
        session.dispatchTapAction(buildJsonObject {
            put("type", "customAction")
            put("name", "save")
            put("params", buildJsonObject {
                put("id", "007")
                put("trial", true)
                put("scores", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(2)) })
            })
        }, "save")
        assertEquals(mapOf(
            "id" to AppActorAttributeValue.string("007"),
            "trial" to AppActorAttributeValue.bool(true),
            "scores" to AppActorAttributeValue.numberArray(listOf(2.0)),
        ), captured.params)
        val answers = mapOf(
            "email" to AppActorAttributeValue.string("private@example.test"),
            "goals" to AppActorAttributeValue.stringArray(listOf("read", "write")),
            "news" to AppActorAttributeValue.bool(false),
            "amount" to AppActorAttributeValue.number(0),
            "level" to AppActorAttributeValue.string("basic"),
        )
        session.setFieldValue("email", " ")
        session.dismiss()
        session.dismiss()
        assertEquals(answers, captured.answers)
        assertEquals(listOf(
            ScreenEvent.CustomActionCompleted("save"),
            ScreenEvent.AnswersCollected(answers - "email"),
            ScreenEvent.Dismissed,
        ), events)
        assertNull(session.stateStore.getFieldAnswer("email"))
    }

    @Test
    fun `blank or cleared answers do not emit an answers event`() {
        val events = mutableListOf<ScreenEvent>()
        val session = ScreenPresentationSession.local(simpleSingleScreenFlow("empty"), onEvent = { events.add(it) })
        session.setFieldValue("name", "  ")
        session.setChoiceSelection("goal", emptyList())
        session.dismiss()
        assertEquals(listOf(ScreenEvent.Dismissed), events)
        assertTrue(ScreenActionContext("save").params.isEmpty())
        assertTrue(ScreenActionContext("save").answers.isEmpty())
    }

    @Test
    fun `unregistered customAction emits ScreenEvent CustomAction while registered handler takes precedence`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = mutableListOf<ScreenEvent>()
        val registry = ScreenActionRegistry()
        registry.registerCustomAction("registered_action") {
            ScreenCustomActionResult.Completed("from_registry")
        }
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "direct-custom",
              "minSdkVersion": "0.0.1",
              "id": "direct_custom",
              "language": "en",
              "direction": "ltr",
              "entry": "s1",
              "screens": [
                { "type": "Screen", "id": "s1", "body": { "type": "ScreenBody", "child": { "type": "Text", "text": [{ "type": "literal", "value": "One" }] } } },
                { "type": "Screen", "id": "s2", "body": { "type": "ScreenBody", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Two" }] } } }
              ]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession.local(
            flow = flow,
            actionRegistry = registry,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
            onEvent = { events.add(it) },
        )

        val loginRes = session.dispatchTapAction(
            buildJsonObject {
                put("type", "customAction")
                put("name", "login_tapped")
                put("payload", "onboarding_cta")
            },
            sourceNodeId = "b_login",
        )
        assertEquals(ScreenActionDeliveryStatus.UNAVAILABLE, loginRes.status)

        val skipRes = session.dispatchTapAction(
            buildJsonObject {
                put("type", "customAction")
                put("name", "skip_home")
            },
            sourceNodeId = "b_skip",
        )
        assertEquals(ScreenActionDeliveryStatus.UNAVAILABLE, skipRes.status)

        val blankRes = session.dispatchTapAction(
            buildJsonObject {
                put("type", "customAction")
                put("name", "   ")
            },
            sourceNodeId = "b_blank",
        )
        assertEquals(ScreenActionDeliveryStatus.IGNORED, blankRes.status)

        val regRes = session.dispatchTapAction(
            buildJsonObject {
                put("type", "customAction")
                put("name", "registered_action")
                put("payload", "ignored_for_direct")
            },
            sourceNodeId = "b_reg",
        )
        assertEquals(ScreenActionDeliveryStatus.COMPLETED, regRes.status)

        // Passive events never authorize post-action navigation.
        val navRes = session.dispatchTapAction(
            buildJsonObject {
                put("type", "customAction")
                put("name", "continue_flow")
                put("screen", "s2")
            },
            sourceNodeId = "b_nav",
        )
        assertEquals(ScreenActionDeliveryStatus.UNAVAILABLE, navRes.status)
        assertEquals(ScreenActionDeliveryStatus.UNAVAILABLE, session.lastCustomActionStatus)
        assertEquals(listOf("s1"), session.navigationState.stack)

        assertEquals(
            listOf(
                ScreenEvent.CustomAction("login_tapped", "onboarding_cta"),
                ScreenEvent.CustomAction("skip_home", null),
                ScreenEvent.CustomActionCompleted("registered_action", "from_registry"),
                ScreenEvent.CustomAction("continue_flow", null),
            ),
            events,
        )

        // Dismissed session suppresses further direct CustomAction events.
        session.dismiss()
        val countAfterDismiss = events.size
        val afterRes = session.dispatchTapAction(
            buildJsonObject {
                put("type", "customAction")
                put("name", "after_dismiss")
            },
            sourceNodeId = "b_after",
        )
        assertEquals(ScreenActionDeliveryStatus.STALE_SUPPRESSED, afterRes.status)
        assertEquals(countAfterDismiss, events.size)
    }

    @Test
    fun `cross flow navigate with waits enforces required gates before emitting FlowRequested`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = mutableListOf<ScreenEvent>()
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "flow-gate-test",
              "minSdkVersion": "0.0.1",
              "id": "gate_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "form",
              "screens": [
                {
                  "type": "Screen",
                  "id": "form",
                  "body": {
                    "type": "ScreenBody",
                    "child": { "type": "TextField", "name": "email", "inputType": "email", "required": true }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession.local(
            flow = flow,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
            onEvent = { events.add(it) },
        )
        val directFlowAction = buildJsonObject {
            put("type", "navigate")
            put("flow", "next_direct")
        }
        val routedFlowAction = buildJsonObject {
            put("type", "navigate")
            put(
                "routes",
                buildJsonArray {
                    add(buildJsonObject { put("flow", "next_routed") })
                },
            )
        }

        assertTrue(session.dispatchSyncTapAction(directFlowAction, sourceNodeId = "b1", waits = true))
        assertTrue(session.dispatchSyncTapAction(routedFlowAction, sourceNodeId = "b2", waits = true))
        assertEquals(
            ScreenActionDeliveryStatus.IGNORED,
            session.dispatchTapAction(directFlowAction, sourceNodeId = "b3", waits = true).status,
        )
        assertEquals(
            ScreenActionDeliveryStatus.IGNORED,
            session.dispatchTapAction(routedFlowAction, sourceNodeId = "b4", waits = true).status,
        )
        assertTrue(events.none { it is ScreenEvent.FlowRequested })
        assertEquals("This field is required", session.fieldErrors["email"])

        session.setFieldValue("email", "user@example.com")
        assertTrue(session.dispatchSyncTapAction(directFlowAction, sourceNodeId = "b1", waits = true))
        assertTrue(session.dispatchSyncTapAction(routedFlowAction, sourceNodeId = "b2", waits = true))
        assertEquals(
            ScreenActionDeliveryStatus.COMPLETED,
            session.dispatchTapAction(directFlowAction, sourceNodeId = "b3", waits = true).status,
        )
        assertEquals(
            ScreenActionDeliveryStatus.COMPLETED,
            session.dispatchTapAction(routedFlowAction, sourceNodeId = "b4", waits = true).status,
        )
        assertEquals(
            listOf(
                ScreenEvent.FlowRequested("next_direct"),
                ScreenEvent.FlowRequested("next_routed"),
                ScreenEvent.FlowRequested("next_direct"),
                ScreenEvent.FlowRequested("next_routed"),
            ),
            events,
        )
    }

    @Test
    fun `date attribute conversion handles java sql Date and emits zero milliseconds`() {
        val sqlDate = java.sql.Date(0L)
        val exactSecondDate = Date(1_700_000_000_000L)
        with(AppActorUI) {
            assertEquals(
                "1970-01-01T00:00:00.000Z",
                AppActorAttributeValue.date(sqlDate).toJsonPrimitive().content,
            )
            assertEquals(
                "2023-11-14T22:13:20.000Z",
                AppActorAttributeValue.date(exactSecondDate).toJsonPrimitive().content,
            )
        }
    }

    @Test
    fun `manageSubscriptions suppresses ManageSubscriptionsRequested if dismissed while opening url`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = mutableListOf<ScreenEvent>()
        lateinit var session: ScreenPresentationSession
        val registry = ScreenActionRegistry()
        registry.registerUrlOpener { _, _, _ ->
            session.dismiss()
            false
        }
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "manage-subs-test",
              "minSdkVersion": "0.0.1",
              "id": "manage_subs",
              "language": "en",
              "direction": "ltr",
              "entry": "s1",
              "screens": [{ "type": "Screen", "id": "s1" }]
            }
            """.trimIndent(),
        )
        session = ScreenPresentationSession.local(
            flow = flow,
            actionRegistry = registry,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
            onEvent = { events.add(it) },
        )

        session.dispatchTapAction(
            buildJsonObject { put("type", "manageSubscriptions") },
            sourceNodeId = "b_manage",
        )
        assertEquals(listOf<ScreenEvent>(ScreenEvent.Dismissed), events)
    }

    @Test
    fun `presentPlacementIfNeeded skips when entitlement is active and delegates when inactive`() = runBlocking {
        val activity = org.robolectric.Robolectric.buildActivity(Activity::class.java).create().get()

        // Unconfigured + inactive -> delegates to presentPlacement -> NotConfigured.
        val unconfigured = AppActorUI.presentPlacementIfNeeded(
            activity = activity,
            placementKey = "paywall",
            requiredEntitlement = "pro",
        )
        assertEquals(ScreenOperationResult.Failure(ScreenError.NotConfigured), unconfigured)

        // Configured + inactive (fresh launch with no entitlement) -> delegates to presentPlacement.
        AppActor.configure(context, "pk_test_if_needed", "user_free")
        val finishingActivity = org.robolectric.Robolectric.buildActivity(Activity::class.java).create().get()
        finishingActivity.finish()
        val delegated = AppActorUI.presentPlacementIfNeeded(
            activity = finishingActivity,
            placementKey = "paywall",
            requiredEntitlement = "pro",
        )
        assertEquals(ScreenOperationResult.Failure(ScreenError.NoPresenter), delegated)

        // Configured + active entitlement -> skips immediately without presenting.
        val runtimeField = AppActor::class.java.declaredFields.first { it.name.startsWith("runtime") }
        runtimeField.isAccessible = true
        val currentRuntime = requireNotNull(runtimeField.get(AppActor))
        val lastInfoField = currentRuntime.javaClass.getDeclaredField("lastCustomerInfo")
        lastInfoField.isAccessible = true
        lastInfoField.set(
            currentRuntime,
            AppActorCustomerInfo(
                entitlements = mapOf("pro" to AppActorEntitlementInfo(identifier = "pro", isActive = true)),
                appUserId = "user_pro",
            ),
        )
        val skipped = AppActorUI.presentPlacementIfNeeded(
            activity = activity,
            placementKey = "paywall",
            requiredEntitlement = "pro",
        )
        assertEquals(ScreenOperationResult.Failure(ScreenError.Skipped("entitlement_active")), skipped)
    }

    @Test
    fun `presentPlacementIfNeeded refreshes cached free user with appUserId and skips finishing activity without network`() = runBlocking {
        val customerRequests = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return if (path.startsWith("/v1/customers/user_free")) {
                    customerRequests.incrementAndGet()
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody(
                            """
                            {
                              "requestId": "req_cust_web_pro",
                              "appUserId": "user_free",
                              "customer": {
                                "entitlements": {
                                  "pro": { "isActive": true, "store": "stripe", "productId": "pro_monthly" }
                                },
                                "subscriptions": {},
                                "nonSubscriptions": {}
                              }
                            }
                            """.trimIndent(),
                        )
                } else {
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"requestId":"req_other","data":{"offerings":[],"productEntitlements":{}}}""")
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            AppActor.configure(context, "pk_test_if_needed_refresh", "user_free")
            val runtimeField = AppActor::class.java.declaredFields.first { it.name.startsWith("runtime") }
            runtimeField.isAccessible = true
            val currentRuntime = requireNotNull(runtimeField.get(AppActor))
            val configField = currentRuntime.javaClass.getDeclaredField("configuration").apply { isAccessible = true }
            val config = requireNotNull(configField.get(currentRuntime))
            config.javaClass.getDeclaredField("baseUrl").apply { isAccessible = true }.set(config, baseUrl)
            val optionsField = config.javaClass.getDeclaredField("options").apply { isAccessible = true }
            val currentOptions = requireNotNull(optionsField.get(config))
            val insecureOptions = currentOptions.javaClass.getMethod(
                "copy",
                currentOptions.javaClass.getDeclaredField("logLevel").type,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                currentOptions.javaClass.getDeclaredField("platformInfo").type,
                currentOptions.javaClass.getDeclaredField("identityTokenProvider").type,
            ).invoke(currentOptions, null, false, false, null, null)
            optionsField.set(config, insecureOptions)
            val eTagField = currentRuntime.javaClass.getDeclaredField("eTagManager").apply { isAccessible = true }
            val eTagManager = requireNotNull(eTagField.get(currentRuntime))
            eTagManager.javaClass.getDeclaredField("responseVerificationEnabled")
                .apply { isAccessible = true }
                .setBoolean(eTagManager, false)

            // Cached free customerInfo with non-null appUserId.
            val lastInfoField = currentRuntime.javaClass.getDeclaredField("lastCustomerInfo").apply { isAccessible = true }
            lastInfoField.set(
                currentRuntime,
                AppActorCustomerInfo(entitlements = emptyMap(), appUserId = "user_free"),
            )

            // Finishing activity must return NoPresenter without issuing any refresh.
            val finishingActivity = org.robolectric.Robolectric.buildActivity(Activity::class.java).create().get()
            finishingActivity.finish()
            val finishingResult = AppActorUI.presentPlacementIfNeeded(
                activity = finishingActivity,
                placementKey = "paywall",
                requiredEntitlement = "pro",
            )
            assertEquals(ScreenOperationResult.Failure(ScreenError.NoPresenter), finishingResult)
            assertEquals(0, customerRequests.get())

            // Active activity must refresh even when cached free customerInfo already has appUserId.
            val activeActivity = org.robolectric.Robolectric.buildActivity(Activity::class.java).create().get()
            val skipped = AppActorUI.presentPlacementIfNeeded(
                activity = activeActivity,
                placementKey = "paywall",
                requiredEntitlement = "pro",
            )
            assertEquals(ScreenOperationResult.Failure(ScreenError.Skipped("entitlement_active")), skipped)
            assertTrue("Expected at least one customer refresh", customerRequests.get() >= 1)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `global onEvent isPresenting and dismiss work across placement and preview sessions and survive configure`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val globalEvents = mutableListOf<Pair<String?, ScreenEvent>>()
        val localEvents = mutableListOf<ScreenEvent>()
        AppActorUI.onEvent = { key, event -> globalEvents.add(key to event) }

        AppActorUI.configure(environment = ScreenEnvironment.SANDBOX)
        assertNotNull(AppActorUI.onEvent)
        assertFalse(AppActorUI.isPresenting)

        val flow = simpleSingleScreenFlow("global_event_flow")
        val placementSession = ScreenPresentationSession.local(
            flow = flow,
            placementKey = "paywall",
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
            onEvent = { localEvents.add(it) },
        )
        val previewSession = ScreenPresentationSession.local(
            flow = flow,
            placementKey = null,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        ScreenPresentationSessionRegistry.put(placementSession)
        ScreenPresentationSessionRegistry.put(previewSession)
        assertTrue(AppActorUI.isPresenting)

        // A global listener receives the event without completing the action.
        val customRes = previewSession.dispatchTapAction(
            buildJsonObject { put("type", "customAction"); put("name", "open_help") },
            sourceNodeId = "b_help",
        )
        assertEquals(ScreenActionDeliveryStatus.UNAVAILABLE, customRes.status)
        placementSession.emitEvent(ScreenEvent.Presented)

        assertEquals(
            listOf<Pair<String?, ScreenEvent>>(
                null to ScreenEvent.CustomAction("open_help", null),
                "paywall" to ScreenEvent.Presented,
            ),
            globalEvents,
        )
        assertEquals(listOf<ScreenEvent>(ScreenEvent.Presented), localEvents)

        AppActorUI.dismiss()
        AppActorUI.dismiss()
        assertFalse(AppActorUI.isPresenting)
        assertTrue(placementSession.isDismissed)
        assertTrue(previewSession.isDismissed)
        assertEquals(1, globalEvents.count { it.first == "paywall" && it.second == ScreenEvent.Dismissed })
        assertEquals(1, globalEvents.count { it.first == null && it.second == ScreenEvent.Dismissed })
        assertNull(placementSession.onEvent)
    }

    @Test
    fun `dismissOnPurchase matrix auto-dismisses after releasing lock and delivering event`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val flow = simpleSingleScreenFlow("dismiss_matrix")
        val pkg = ResolvedCheckoutPackage(
            lookupKey = "annual",
            offeringKey = null,
            summary = ScreenPackageSummary(
                lookupKey = "annual",
                priceString = "$49.99",
                currencyCode = "USD",
                periodUnit = "year",
                periodCount = 1,
            ),
            terms = ScreenPackageTerms(lookupKey = "annual", formattedPrice = "$49.99", currencyCode = "USD"),
            appActorPackage = null,
            expectedPricingPhases = emptyList(),
        )

        fun createSession(
            dismissOnPurchase: Boolean,
            purchaseOutcome: ScreenPurchaseOutcome = ScreenPurchaseOutcome.Cancelled("annual", "pro_annual"),
            restoreOutcome: ScreenRestoreOutcome = ScreenRestoreOutcome.Success(emptySet()),
            onEvent: ((ScreenEvent) -> Unit)? = null,
        ): ScreenPresentationSession = ScreenPresentationSession.local(
            flow = flow,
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
                ): ScreenPurchaseOutcome = purchaseOutcome

                override suspend fun restore(): ScreenRestoreOutcome = restoreOutcome
            },
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
            dismissOnPurchase = dismissOnPurchase,
            onEvent = onEvent,
        ).also {
            it.seedResolvedPackages(null, mapOf("annual" to pkg))
            it.recordDisplayedPackageTerms(null, "annual", pkg.terms)
        }

        // Auto-dismissing outcomes: event fires BEFORE Dismissed with store lock released.
        for (outcome in listOf(
            ScreenPurchaseOutcome.Success("annual", "pro_annual", "GPA.1", setOf("pro")),
            ScreenPurchaseOutcome.Queued("annual", "pro_annual"),
            ScreenPurchaseOutcome.Queued("annual", "pro_annual", "GPA.2", emptySet()),
        )) {
            val events = mutableListOf<ScreenEvent>()
            var busyDuringEvent: Boolean? = null
            var inFlightDuringEvent: Boolean? = null
            lateinit var session: ScreenPresentationSession
            session = createSession(dismissOnPurchase = true, purchaseOutcome = outcome) { event ->
                if (event is ScreenEvent.Purchase) {
                    busyDuringEvent = session.isStoreBusy
                    inFlightDuringEvent = session.storeActionInFlight.get()
                }
                events.add(event)
            }
            session.dispatchTapAction(
                buildJsonObject { put("type", "purchase"); put("package", "annual") },
                sourceNodeId = "buy",
            )
            assertEquals(false, busyDuringEvent)
            assertEquals(false, inFlightDuringEvent)
            assertTrue(session.isDismissed)
            assertEquals(listOf(ScreenEvent.Purchase(outcome), ScreenEvent.Dismissed), events)
        }

        run {
            val events = mutableListOf<ScreenEvent>()
            var busyDuringEvent: Boolean? = null
            var inFlightDuringEvent: Boolean? = null
            val outcome = ScreenRestoreOutcome.Success(setOf("pro"))
            lateinit var session: ScreenPresentationSession
            session = createSession(dismissOnPurchase = true, restoreOutcome = outcome) { event ->
                if (event is ScreenEvent.Restore) {
                    busyDuringEvent = session.isStoreBusy
                    inFlightDuringEvent = session.storeActionInFlight.get()
                }
                events.add(event)
            }
            session.dispatchTapAction(buildJsonObject { put("type", "restore") }, sourceNodeId = "restore")
            assertEquals(false, busyDuringEvent)
            assertEquals(false, inFlightDuringEvent)
            assertTrue(session.isDismissed)
            assertEquals(listOf(ScreenEvent.Restore(outcome), ScreenEvent.Dismissed), events)
        }

        // A throwing host cannot replace a successful store result or block global delivery.
        for (type in listOf("purchase", "restore")) {
            val purchase = ScreenPurchaseOutcome.Success("annual", "pro_annual")
            val restore = ScreenRestoreOutcome.Success(setOf("pro"))
            val local = mutableListOf<ScreenEvent>()
            val global = mutableListOf<ScreenEvent>()
            AppActorUI.onEvent = { _, event -> global.add(event); error("global callback") }
            val session = createSession(true, purchase, restore) { event ->
                local.add(event)
                error("host callback")
            }
            val result = session.dispatchTapAction(buildJsonObject {
                put("type", type)
                put("package", "annual")
            }, type)
            AppActorUI.onEvent = null
            assertEquals(ScreenActionDeliveryStatus.COMPLETED, result.status)
            val expected = if (type == "purchase") ScreenEvent.Purchase(purchase) else ScreenEvent.Restore(restore)
            assertEquals(listOf(expected, ScreenEvent.Dismissed), local)
            assertEquals(local, global)
            assertTrue(session.isDismissed)
            if (type == "purchase") assertEquals(purchase, session.lastPurchaseOutcome)
            else assertEquals(restore, session.lastRestoreOutcome)
        }

        // Non-dismissing outcomes keep session open.
        for (outcome in listOf(
            ScreenPurchaseOutcome.Pending("annual", "pro_annual"),
            ScreenPurchaseOutcome.Cancelled("annual", "pro_annual"),
            ScreenPurchaseOutcome.Failed("annual", "pro_annual", "declined", "PURCHASE_FAILED"),
        )) {
            val session = createSession(dismissOnPurchase = true, purchaseOutcome = outcome)
            session.dispatchTapAction(
                buildJsonObject { put("type", "purchase"); put("package", "annual") },
                sourceNodeId = "buy",
            )
            assertFalse("Expected session to stay open for $outcome", session.isDismissed)
        }
        for (outcome in listOf(ScreenRestoreOutcome.Success(emptySet()), ScreenRestoreOutcome.Failed("offline", "NETWORK"))) {
            val events = mutableListOf<ScreenEvent>()
            val session = createSession(dismissOnPurchase = true, restoreOutcome = outcome) { events.add(it) }
            session.dispatchTapAction(buildJsonObject { put("type", "restore") }, sourceNodeId = "restore")
            assertFalse(session.isDismissed)
            assertEquals(listOf(ScreenEvent.Restore(outcome)), events)
        }

        // dismissOnPurchase = false keeps session open on Success and non-empty Restore.
        val keepOpen = createSession(
            dismissOnPurchase = false,
            purchaseOutcome = ScreenPurchaseOutcome.Success("annual", "pro_annual", "GPA.1", setOf("pro")),
            restoreOutcome = ScreenRestoreOutcome.Success(setOf("pro")),
        )
        keepOpen.dispatchTapAction(
            buildJsonObject { put("type", "purchase"); put("package", "annual") },
            sourceNodeId = "buy",
        )
        keepOpen.dispatchTapAction(buildJsonObject { put("type", "restore") }, sourceNodeId = "restore")
        assertFalse(keepOpen.isDismissed)
    }

    @Test
    fun `dismiss cancels actionScope mainScope and impressionScope and clears callbacks`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var dismissCalls = 0
        val session = ScreenPresentationSession.local(
            flow = simpleSingleScreenFlow("leak_fix"),
            impressionDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
            onDismiss = { dismissCalls += 1 },
            onEvent = { },
        )
        val callbackField = ScreenPresentationSession::class.java
            .getDeclaredField("onDismissCallback")
            .apply { isAccessible = true }

        assertTrue(session.actionScope.isActive)
        assertTrue(session.mainScope.isActive)
        assertTrue(session.impressionScope.isActive)
        assertNotNull(session.onEvent)
        assertNotNull(callbackField.get(session))

        session.dismiss()

        assertFalse(session.actionScope.isActive)
        assertFalse(session.mainScope.isActive)
        assertFalse(session.impressionScope.isActive)
        assertEquals(1, dismissCalls)
        assertNull(session.onEvent)
        assertNull(callbackField.get(session))
    }

    private fun simpleSingleScreenFlow(id: String) = ResolvedFlowDecoder.decode(
        """
        {
          "type": "Flow",
          "schemaVersion": "1.0",
          "compilerDigest": "$id",
          "minSdkVersion": "0.0.1",
          "id": "$id",
          "language": "en",
          "direction": "ltr",
          "entry": "s1",
          "screens": [
            { "type": "Screen", "id": "s1", "body": { "type": "ScreenBody", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Hi" }] } } }
          ]
        }
        """.trimIndent(),
    )
}
