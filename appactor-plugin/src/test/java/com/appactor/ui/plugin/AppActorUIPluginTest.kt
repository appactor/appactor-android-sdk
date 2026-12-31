package com.appactor.ui.plugin

import android.app.Activity
import com.appactor.android.api.AppActor
import com.appactor.android.models.AppActorAttributeValue
import com.appactor.ui.ScreenActionContext
import com.appactor.ui.ScreenCustomActionHandler
import com.appactor.ui.ScreenCustomActionResult
import com.appactor.ui.ScreenEnvironment
import com.appactor.ui.ScreenError
import com.appactor.ui.ScreenEvent
import com.appactor.ui.ScreenOperationResult
import com.appactor.ui.ScreenPurchaseOutcome
import com.appactor.ui.ScreenRestoreOutcome
import com.appactor.ui.ScreenUrlOpener
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
class AppActorUIPluginTest {

    private class FakeHandle(
        override val id: String,
        private val onEvent: ((ScreenEvent) -> Unit)? = null,
    ) : UiPluginHandle {
        override var isDismissed: Boolean = false
            private set

        override fun dismiss() {
            if (!isDismissed) {
                isDismissed = true
                onEvent?.invoke(ScreenEvent.Dismissed)
            }
        }

        fun markDismissedWithoutEvent() {
            isDismissed = true
        }
    }

    private class FakeHost : UiPluginHost {
        var configuredEnvironment: ScreenEnvironment? = null
        var configuredAppId: String? = null
        var configuredFallbacks: Map<String, ByteArray> = emptyMap()
        var nextHandleId: Int = 1
        var lastEventSink: ((ScreenEvent) -> Unit)? = null
        var lastHandle: FakeHandle? = null
        var preloadResult: ScreenOperationResult<Unit> = ScreenOperationResult.Success(Unit)
        var presentError: ScreenError? = null

        val actionHandlers = mutableMapOf<String, ScreenCustomActionHandler>()
        var urlOpener: ScreenUrlOpener? = null

        override fun configure(
            environment: ScreenEnvironment?,
            appId: String?,
            fallbackScreens: Map<String, ByteArray>,
        ) {
            configuredEnvironment = environment
            configuredAppId = appId
            configuredFallbacks = fallbackScreens
        }

        override suspend fun preloadPlacement(
            placementKey: String,
            attributes: Map<String, AppActorAttributeValue>,
            timeoutMs: Long?,
        ): ScreenOperationResult<Unit> = preloadResult

        override suspend fun presentPlacement(
            activity: Activity,
            placementKey: String,
            attributes: Map<String, AppActorAttributeValue>,
            timeoutMs: Long?,
            onEvent: (ScreenEvent) -> Unit,
        ): ScreenOperationResult<UiPluginHandle> {
            presentError?.let { return ScreenOperationResult.Failure(it) }
            lastEventSink = onEvent
            val handle = FakeHandle("pres_${nextHandleId++}", onEvent)
            lastHandle = handle
            return ScreenOperationResult.Success(handle)
        }

        override suspend fun presentPreview(
            activity: Activity,
            tokenOrUrl: String,
            timeoutMs: Long?,
            onEvent: (ScreenEvent) -> Unit,
        ): ScreenOperationResult<UiPluginHandle> {
            presentError?.let { return ScreenOperationResult.Failure(it) }
            lastEventSink = onEvent
            val handle = FakeHandle("prev_${nextHandleId++}", onEvent)
            return ScreenOperationResult.Success(handle)
        }

        override fun registerScreenAction(name: String, handler: ScreenCustomActionHandler): AutoCloseable {
            actionHandlers[name] = handler
            return AutoCloseable {
                if (actionHandlers[name] === handler) {
                    actionHandlers.remove(name)
                }
            }
        }

        override fun registerUrlOpener(opener: ScreenUrlOpener?): AutoCloseable {
            urlOpener = opener
            return AutoCloseable {
                if (urlOpener === opener) {
                    urlOpener = null
                }
            }
        }
    }

    @After
    fun tearDown() {
        AppActorUIPlugin.setActivity(null)
        AppActorUIPlugin.eventListener = null
    }

    private fun parse(raw: String): JsonObject =
        UiPluginModels.json.parseToJsonElement(raw).jsonObject

    private fun liveActivity(): Activity =
        Robolectric.buildActivity(Activity::class.java).setup().get()

    @Test
    fun `contract matches bridge json methods capabilities events and error codes`() = runBlocking {
        val contract = parse(File("../contract/bridge.json").readText())
        assertEquals(UiPluginModels.CONTRACT_VERSION, contract.getValue("contract_version").jsonPrimitive.int)

        val uiBridge = contract.getValue("ui_bridge").jsonObject
        val contractMethods = uiBridge.getValue("methods").jsonArray.map { it.jsonPrimitive.content }.toSet()
        val contractCaps = uiBridge.getValue("capabilities").jsonArray.map { it.jsonPrimitive.content }
        val contractEvents = uiBridge.getValue("events").jsonArray.map { it.jsonPrimitive.content }.toSet()
        val contractErrors = uiBridge.getValue("error_codes").jsonObject.mapValues { it.value.jsonPrimitive.int }

        assertEquals(contractMethods, UiPluginModels.METHODS)
        assertEquals(contractCaps, UiPluginModels.CAPABILITIES)
        assertEquals(
            setOf(
                UiPluginModels.EVENT_SCREEN_EVENT,
                UiPluginModels.EVENT_SCREEN_ACTION_REQUESTED,
                UiPluginModels.EVENT_SCREEN_URL_OPEN_REQUESTED,
            ),
            contractEvents,
        )
        assertEquals(
            mapOf(
                "encoding_failed" to UiPluginModels.ERROR_ENCODING_FAILED,
                "decoding_failed" to UiPluginModels.ERROR_DECODING_FAILED,
                "unknown_method" to UiPluginModels.ERROR_UNKNOWN_METHOD,
                "missing_context" to UiPluginModels.ERROR_MISSING_CONTEXT,
                "missing_activity" to UiPluginModels.ERROR_MISSING_ACTIVITY,
                "screen_not_configured" to UiPluginModels.ERROR_SCREEN_NOT_CONFIGURED,
                "screen_timeout" to UiPluginModels.ERROR_SCREEN_TIMEOUT,
                "screen_skipped" to UiPluginModels.ERROR_SCREEN_SKIPPED,
                "screen_already_presented" to UiPluginModels.ERROR_SCREEN_ALREADY_PRESENTED,
                "screen_no_presenter" to UiPluginModels.ERROR_SCREEN_NO_PRESENTER,
                "screen_failed" to UiPluginModels.ERROR_SCREEN_FAILED,
                "unsupported_capability" to UiPluginModels.ERROR_UNSUPPORTED_CAPABILITY,
                "process_lost" to UiPluginModels.ERROR_PROCESS_LOST,
            ),
            contractErrors,
        )

        val info = parse(AppActorUIPlugin.execute("get_ui_bridge_info", "{}")).getValue("success").jsonObject
        assertEquals(1, info.getValue("contract_version").jsonPrimitive.int)
        assertEquals(AppActor.sdkVersion, info.getValue("sdk_version").jsonPrimitive.content)
        assertEquals("android", info.getValue("platform").jsonPrimitive.content)
        assertEquals(contractCaps, info.getValue("capabilities").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `capability checks and required_capabilities enforce 3007`() = runBlocking {
        val supported = parse(
            AppActorUIPlugin.execute(
                "check_ui_capabilities",
                """{"required":["modal_presentation","screen_events"]}""",
            ),
        ).getValue("success").jsonObject
        assertTrue(supported.getValue("supported").jsonPrimitive.boolean)
        assertTrue(supported.getValue("missing").jsonArray.isEmpty())

        val missing = parse(
            AppActorUIPlugin.execute(
                "check_ui_capabilities",
                """{"required":["modal_presentation","future_cap","another_cap"]}""",
            ),
        ).getValue("success").jsonObject
        assertFalse(missing.getValue("supported").jsonPrimitive.boolean)
        assertEquals(
            listOf("future_cap", "another_cap"),
            missing.getValue("missing").jsonArray.map { it.jsonPrimitive.content },
        )

        val blocked = parse(
            AppActorUIPlugin.execute(
                "get_ui_bridge_info",
                """{"required_capabilities":["modal_presentation","future_cap","another_cap"]}""",
            ),
        ).getValue("error").jsonObject
        assertEquals(3007, blocked.getValue("code").jsonPrimitive.int)
        assertEquals("future_cap, another_cap", blocked.getValue("detail").jsonPrimitive.content)
    }

    @Test
    fun `screen action bridge encodes typed params separately from form answers`() = runBlocking {
        val host = FakeHost()
        val events = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        val listener = UiPluginEventListener { name, json -> events.add(name to parse(json)) }
        val router = UiPluginRouter(activityProvider = { null }, listenerProvider = { listener }, host = host)
        router.route("register_screen_action", """{"name":"save"}""")
        val context = ScreenActionContext(
            name = "save",
            params = mapOf("step" to AppActorAttributeValue.number(2)),
            answers = mapOf("news" to AppActorAttributeValue.bool(false)),
        )
        val job = launch { host.actionHandlers.getValue("save").handle(context) }
        val request = awaitEvent(events, "screen_action_requested")
        assertEquals(parse("""{"step":2.0}"""), request["params"])
        assertEquals(parse("""{"news":false}"""), request["answers"])
        job.cancelAndJoin()
    }

    @Test
    fun `custom action bridge preserves non-completed replies`() = runBlocking {
        val host = FakeHost()
        val events = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        val listener = UiPluginEventListener { name, json -> events.add(name to parse(json)) }
        val router = UiPluginRouter(activityProvider = { null }, listenerProvider = { listener }, host = host)
        router.route("register_screen_action", """{"name":"save"}""")
        val handler = host.actionHandlers.getValue("save")
        val replies = mapOf(
            "cancelled" to ScreenCustomActionResult.Cancelled,
            "denied" to ScreenCustomActionResult.Denied,
            "restricted" to ScreenCustomActionResult.Restricted,
            "failed" to ScreenCustomActionResult.Failed(),
            "unavailable" to ScreenCustomActionResult.Unavailable,
            "ignored" to ScreenCustomActionResult.Ignored,
        )
        for ((status, expected) in replies) {
            events.clear()
            val result = async { handler.handle(com.appactor.ui.ScreenActionContext("save", "s1")) }
            val request = awaitEvent(events, "screen_action_requested")
            val callId = request.getValue("call_id").jsonPrimitive.content
            val actionId = request.getValue("action_id").jsonPrimitive.content
            val reply = router.route(
                "complete_screen_action",
                """{"call_id":"$callId","action_id":"$actionId","status":"$status"}""",
            )
            assertTrue(status, parse(reply).getValue("success").jsonObject.getValue("accepted").jsonPrimitive.boolean)
            assertEquals(status, expected, result.await())
        }
    }

    @Test
    fun `custom action single completion rejects duplicates mismatches and late replies`() = runBlocking {
        val host = FakeHost()
        val events = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        val listener = UiPluginEventListener { name, json ->
            events.add(name to parse(json))
        }
        val router = UiPluginRouter(activityProvider = { null }, listenerProvider = { listener }, host = host)

        assertEquals(
            """{"success":true}""",
            router.route("register_screen_action", """{"name":"share"}"""),
        )
        val handler = requireNotNull(host.actionHandlers["share"])

        val firstJob = async {
            handler.handle(com.appactor.ui.ScreenActionContext("share", screenId = "s1", payload = """{"channel":"mail"}"""))
        }
        val firstEvent = awaitEvent(events, "screen_action_requested")
        val firstCallId = firstEvent.getValue("call_id").jsonPrimitive.content
        val firstActionId = firstEvent.getValue("action_id").jsonPrimitive.content
        assertEquals("mail", firstEvent.getValue("params").jsonObject.getValue("channel").jsonPrimitive.content)

        val mismatch = parse(
            router.route(
                "complete_screen_action",
                """{"call_id":"$firstCallId","action_id":"wrong","status":"completed","value":"nope"}""",
            ),
        ).getValue("success").jsonObject
        assertFalse(mismatch.getValue("accepted").jsonPrimitive.boolean)

        val firstReply = parse(
            router.route(
                "complete_screen_action",
                """{"call_id":"$firstCallId","action_id":"$firstActionId","status":"completed","value":"ok"}""",
            ),
        ).getValue("success").jsonObject
        assertTrue(firstReply.getValue("accepted").jsonPrimitive.boolean)
        assertEquals(ScreenCustomActionResult.Completed("ok"), firstJob.await())

        val duplicate = parse(
            router.route(
                "complete_screen_action",
                """{"call_id":"$firstCallId","action_id":"$firstActionId","status":"completed","value":"dup"}""",
            ),
        ).getValue("success").jsonObject
        assertFalse(duplicate.getValue("accepted").jsonPrimitive.boolean)

        events.clear()
        val cancelledJob = launch {
            handler.handle(com.appactor.ui.ScreenActionContext("share", screenId = "s1", payload = "plain"))
        }
        val timedOutEvent = awaitEvent(events, "screen_action_requested")
        val timedOutCallId = timedOutEvent.getValue("call_id").jsonPrimitive.content
        val timedOutActionId = timedOutEvent.getValue("action_id").jsonPrimitive.content
        assertTrue(timedOutEvent.getValue("params").jsonObject.isEmpty())
        assertEquals("plain", timedOutEvent.getValue("payload").jsonPrimitive.content)
        cancelledJob.cancelAndJoin()

        events.clear()
        val nextJob = async {
            handler.handle(com.appactor.ui.ScreenActionContext("share", screenId = "s2", payload = null))
        }
        val nextEvent = awaitEvent(events, "screen_action_requested")
        val nextCallId = nextEvent.getValue("call_id").jsonPrimitive.content
        val nextActionId = nextEvent.getValue("action_id").jsonPrimitive.content
        assertNotEquals(timedOutCallId, nextCallId)
        assertEquals(JsonNull, nextEvent.getValue("payload"))

        val lateReply = parse(
            router.route(
                "complete_screen_action",
                """{"call_id":"$timedOutCallId","action_id":"$timedOutActionId","status":"completed","value":"late"}""",
            ),
        ).getValue("success").jsonObject
        assertFalse(lateReply.getValue("accepted").jsonPrimitive.boolean)
        assertFalse(nextJob.isCompleted)

        val paddedCallId = parse(
            router.route(
                "complete_screen_action",
                """{"call_id":" $nextCallId","action_id":"$nextActionId","status":"completed","value":"pad"}""",
            ),
        ).getValue("success").jsonObject
        assertFalse(paddedCallId.getValue("accepted").jsonPrimitive.boolean)

        val nextReply = parse(
            router.route(
                "complete_screen_action",
                """{"call_id":"$nextCallId","action_id":"$nextActionId","status":"failed","message":"boom"}""",
            ),
        ).getValue("success").jsonObject
        assertTrue(nextReply.getValue("accepted").jsonPrimitive.boolean)
        assertEquals(ScreenCustomActionResult.Failed("boom"), nextJob.await())

        events.clear()
        val unregisteredJob = async {
            handler.handle(com.appactor.ui.ScreenActionContext("share", screenId = "s3", payload = null))
        }
        val unregisteredEvent = awaitEvent(events, "screen_action_requested")
        val unregisteredCallId = unregisteredEvent.getValue("call_id").jsonPrimitive.content
        val unregisteredActionId = unregisteredEvent.getValue("action_id").jsonPrimitive.content

        assertEquals(
            """{"success":true}""",
            router.route("unregister_screen_action", """{"name":"share"}"""),
        )
        assertEquals(ScreenCustomActionResult.Unavailable, unregisteredJob.await())
        assertTrue(host.actionHandlers.isEmpty())
        val lateAfterUnregister = parse(
            router.route(
                "complete_screen_action",
                """{"call_id":"$unregisteredCallId","action_id":"$unregisteredActionId","status":"completed","value":"late"}""",
            ),
        ).getValue("success").jsonObject
        assertFalse(lateAfterUnregister.getValue("accepted").jsonPrimitive.boolean)
    }

    @Test
    fun `url handler supports single completion`() = runBlocking {
        val host = FakeHost()
        val events = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        val listener = UiPluginEventListener { name, json ->
            events.add(name to parse(json))
        }
        val router = UiPluginRouter(activityProvider = { null }, listenerProvider = { listener }, host = host)

        assertEquals("""{"success":true}""", router.route("set_url_opener_enabled", """{"enabled":true}"""))
        val opener = requireNotNull(host.urlOpener)
        val urlJob = async {
            opener.open("https://example.com", false, com.appactor.ui.ScreenActionContext("openUrl", "s1"))
        }
        val urlEvent = awaitEvent(events, "screen_url_open_requested")
        val urlCallId = urlEvent.getValue("call_id").jsonPrimitive.content
        assertEquals("https://example.com", urlEvent.getValue("url").jsonPrimitive.content)
        assertFalse(urlEvent.getValue("is_deep_link").jsonPrimitive.boolean)

        assertTrue(
            parse(router.route("complete_url_open", """{"call_id":"$urlCallId","opened":true}"""))
                .getValue("success").jsonObject.getValue("accepted").jsonPrimitive.boolean,
        )
        assertTrue(urlJob.await())
        assertFalse(
            parse(router.route("complete_url_open", """{"call_id":"$urlCallId","opened":false}"""))
                .getValue("success").jsonObject.getValue("accepted").jsonPrimitive.boolean,
        )

        events.clear()
        val cancelledUrl = async {
            opener.open("myapp://home", true, com.appactor.ui.ScreenActionContext("deepLink", "s1"))
        }
        awaitEvent(events, "screen_url_open_requested")
        assertEquals("""{"success":true}""", router.route("set_url_opener_enabled", """{"enabled":false}"""))
        assertFalse(cancelledUrl.await())
        assertEquals(null, host.urlOpener)
    }

    @Test
    fun `recover presentation tracks active dismissed cap and process lost`() = runBlocking {
        val activity = liveActivity()
        val host = FakeHost()
        val router = UiPluginRouter(activityProvider = { activity }, listenerProvider = { null }, host = host)

        val unknownState = parse(router.route("recover_presentation", """{"presentation_id":"missing"}"""))
            .getValue("success").jsonObject.getValue("state").jsonPrimitive.content
        assertEquals("process_lost", unknownState)

        val firstId = parse(router.route("present_placement", """{"placement_key":"home"}"""))
            .getValue("success").jsonObject.getValue("presentation_id").jsonPrimitive.content
        assertEquals(
            "active",
            parse(router.route("recover_presentation", """{"presentation_id":"$firstId"}"""))
                .getValue("success").jsonObject.getValue("state").jsonPrimitive.content,
        )
        assertTrue(
            parse(router.route("dismiss_screen", """{"presentation_id":"$firstId"}"""))
                .getValue("success").jsonObject.getValue("dismissed").jsonPrimitive.boolean,
        )
        assertEquals(
            "dismissed",
            parse(router.route("recover_presentation", """{"presentation_id":"$firstId"}"""))
                .getValue("success").jsonObject.getValue("state").jsonPrimitive.content,
        )

        repeat(64) {
            val id = parse(router.route("present_preview", """{"token_or_url":"tok_$it"}"""))
                .getValue("success").jsonObject.getValue("presentation_id").jsonPrimitive.content
            router.route("dismiss_screen", """{"presentation_id":"$id"}""")
        }
        assertEquals(
            "process_lost",
            parse(router.route("recover_presentation", """{"presentation_id":"$firstId"}"""))
                .getValue("success").jsonObject.getValue("state").jsonPrimitive.content,
        )
    }

    @Test
    fun `validation rejects missing activity invalid base64 and unknown methods`() = runBlocking {
        val host = FakeHost()
        val router = UiPluginRouter(activityProvider = { null }, listenerProvider = { null }, host = host)

        val missingActivity = parse(router.route("present_placement", """{"placement_key":"hero"}"""))
            .getValue("error").jsonObject
        assertEquals(1005, missingActivity.getValue("code").jsonPrimitive.int)

        val missingPreviewActivity = parse(router.route("present_preview", """{"token_or_url":"abc"}"""))
            .getValue("error").jsonObject
        assertEquals(1005, missingPreviewActivity.getValue("code").jsonPrimitive.int)

        val invalidBase64 = listOf("", "   ", "abc", "Y WJj", "not-base64!", "YWJj====")
        for (raw in invalidBase64) {
            val err = parse(
                router.route("configure_ui", """{"fallback_screens":{"hero":"$raw"}}"""),
            ).getValue("error").jsonObject
            assertEquals("raw=$raw", 1002, err.getValue("code").jsonPrimitive.int)
        }

        val rawBytes = byteArrayOf(1, 2, 3, 4)
        val encoded = Base64.getEncoder().encodeToString(rawBytes)
        val blankFallbackKey = parse(
            router.route("configure_ui", """{"fallback_screens":{"   ":"$encoded"}}"""),
        ).getValue("error").jsonObject
        assertEquals(1002, blankFallbackKey.getValue("code").jsonPrimitive.int)

        val invalidTimeouts = listOf("0", "0.0", "-1", "3600001", "3600000.1", "1500.5", "1000.0000000000000001", "\"1000\"", "true")
        for (rawTimeout in invalidTimeouts) {
            val err = parse(
                router.route("preload_placement", """{"placement_key":"hero","timeout_ms":$rawTimeout}"""),
            ).getValue("error").jsonObject
            assertEquals("timeout=$rawTimeout", 1002, err.getValue("code").jsonPrimitive.int)
        }
        for (validTimeout in listOf("1", "1000.0", "1e3", "3600000", "3600000.0")) {
            assertEquals(
                "timeout=$validTimeout",
                """{"success":true}""",
                router.route("preload_placement", """{"placement_key":"hero","timeout_ms":$validTimeout}"""),
            )
        }

        val blankIdCalls = listOf(
            "preload_placement" to """{"placement_key":"   "}""",
            "present_placement" to """{"placement_key":"   "}""",
            "present_preview" to """{"token_or_url":"   "}""",
            "register_screen_action" to """{"name":"   "}""",
            "dismiss_screen" to """{"presentation_id":"   "}""",
            "recover_presentation" to """{"presentation_id":"   "}""",
            "complete_screen_action" to """{"call_id":"   ","status":"completed"}""",
            "complete_screen_action" to """{"call_id":"c1","action_id":"","status":"completed"}""",
            "complete_screen_action" to """{"call_id":"c1","action_id":"   ","status":"completed"}""",
        )
        for ((method, payload) in blankIdCalls) {
            val err = parse(router.route(method, payload)).getValue("error").jsonObject
            assertEquals("$method $payload", 1002, err.getValue("code").jsonPrimitive.int)
        }

        val validConfig = router.route(
            "configure_ui",
            """{"environment":"sandbox","app_id":"app_1","fallback_screens":{"hero":"$encoded"}}""",
        )
        assertEquals("""{"success":true}""", validConfig)
        assertEquals(ScreenEnvironment.SANDBOX, host.configuredEnvironment)
        assertEquals("app_1", host.configuredAppId)
        assertArrayEquals(rawBytes, host.configuredFallbacks.getValue("hero"))

        assertEquals("""{"success":true}""", router.route("configure_ui", "{}"))
        assertEquals(null, host.configuredEnvironment)

        val unknown = parse(AppActorUIPlugin.execute("does_not_exist", "{}"))
            .getValue("error").jsonObject
        assertEquals(1003, unknown.getValue("code").jsonPrimitive.int)
    }

    @Test
    fun `date attributes reject extra mixed or missing keys`() = runBlocking {
        val host = FakeHost()
        val router = UiPluginRouter(activityProvider = { null }, listenerProvider = { null }, host = host)

        assertEquals(
            """{"success":true}""",
            router.route(
                "preload_placement",
                """{"placement_key":"hero","attributes":{"d1":{"valueType":"date","value":"2026-01-01T00:00:00Z"},"d2":{"value_type":"date","value":"2026-01-01T00:00:00+02:00"}}}""",
            ),
        )

        val invalidDatePayloads = listOf(
            """{"valueType":"date","value":"2026-01-01T00:00:00Z","extra":true}""",
            """{"value_type":"date","value":"2026-01-01T00:00:00Z","extra":"x"}""",
            """{"valueType":"date","value_type":"date","value":"2026-01-01T00:00:00Z"}""",
            """{"valueType":"date"}""",
            """{"valueType":"date","value":123}""",
        )
        for (dateJson in invalidDatePayloads) {
            val err = parse(
                router.route("preload_placement", """{"placement_key":"hero","attributes":{"d":$dateJson}}"""),
            ).getValue("error").jsonObject
            assertEquals("date=$dateJson", 1002, err.getValue("code").jsonPrimitive.int)
        }
    }

    @Test
    fun `custom action names are trimmed while correlation ids stay exact`() = runBlocking {
        val host = FakeHost()
        val events = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        val listener = UiPluginEventListener { name, json ->
            events.add(name to parse(json))
        }
        val router = UiPluginRouter(activityProvider = { null }, listenerProvider = { listener }, host = host)

        assertEquals(
            """{"success":true}""",
            router.route("register_screen_action", """{"name":"  share  "}"""),
        )
        val handler = requireNotNull(host.actionHandlers["share"])
        assertEquals(setOf("share"), host.actionHandlers.keys)

        val job = async { handler.handle(com.appactor.ui.ScreenActionContext("share", "s1")) }
        val event = awaitEvent(events, "screen_action_requested")
        val callId = event.getValue("call_id").jsonPrimitive.content
        val actionId = event.getValue("action_id").jsonPrimitive.content

        val paddedActionId = parse(
            router.route(
                "complete_screen_action",
                """{"call_id":"$callId","action_id":" $actionId","status":"completed"}""",
            ),
        ).getValue("success").jsonObject
        assertFalse(paddedActionId.getValue("accepted").jsonPrimitive.boolean)

        assertEquals(
            """{"success":true}""",
            router.route("unregister_screen_action", """{"name":"share   "}"""),
        )
        assertTrue(host.actionHandlers.isEmpty())
        assertEquals(ScreenCustomActionResult.Unavailable, job.await())
    }

    @Test
    fun `clearing eventListener cancels pending action and url calls`() = runBlocking {
        val host = FakeHost()
        val events = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        val originalRouter = AppActorUIPlugin.router
        val router = UiPluginRouter(
            activityProvider = { null },
            listenerProvider = { AppActorUIPlugin.eventListener },
            host = host,
        )
        AppActorUIPlugin.router = router
        AppActorUIPlugin.eventListener = UiPluginEventListener { name, json ->
            events.add(name to parse(json))
        }
        try {
            assertEquals("""{"success":true}""", router.route("register_screen_action", """{"name":"share"}"""))
            assertEquals("""{"success":true}""", router.route("set_url_opener_enabled", """{"enabled":true}"""))

            val actionJob = async {
                requireNotNull(host.actionHandlers["share"]).handle(com.appactor.ui.ScreenActionContext("share", "s1"))
            }
            val urlJob = async {
                requireNotNull(host.urlOpener).open("https://example.com", false, com.appactor.ui.ScreenActionContext("url", "s1"))
            }

            awaitEvent(events, "screen_action_requested")
            awaitEvent(events, "screen_url_open_requested")

            AppActorUIPlugin.eventListener = null

            assertEquals(ScreenCustomActionResult.Unavailable, actionJob.await())
            assertFalse(urlJob.await())
        } finally {
            AppActorUIPlugin.eventListener = null
            AppActorUIPlugin.router = originalRouter
        }
    }

    @Test
    fun `dismiss screen returns false when handle was already dismissed`() = runBlocking {
        val activity = liveActivity()
        val host = FakeHost()
        val router = UiPluginRouter(activityProvider = { activity }, listenerProvider = { null }, host = host)

        val id = parse(router.route("present_placement", """{"placement_key":"home"}"""))
            .getValue("success").jsonObject.getValue("presentation_id").jsonPrimitive.content
        requireNotNull(host.lastHandle).markDismissedWithoutEvent()

        val dismissed = parse(router.route("dismiss_screen", """{"presentation_id":"$id"}"""))
            .getValue("success").jsonObject.getValue("dismissed").jsonPrimitive.boolean
        assertFalse(dismissed)
        assertEquals(
            "dismissed",
            parse(router.route("recover_presentation", """{"presentation_id":"$id"}"""))
                .getValue("success").jsonObject.getValue("state").jsonPrimitive.content,
        )
    }

    @Test
    fun `screen events encode all lifecycle commerce action and navigation variants`() {
        val events = listOf(
            ScreenEvent.Presented to """{"presentation_id":"p1","type":"presented"}""",
            ScreenEvent.AnswersCollected(mapOf("goals" to AppActorAttributeValue.stringArray(listOf("a", "b")))) to
                """{"presentation_id":"p1","type":"answers_collected","answers":{"goals":["a","b"]}}""",
            ScreenEvent.Dismissed to """{"presentation_id":"p1","type":"dismissed"}""",
            ScreenEvent.Purchase(ScreenPurchaseOutcome.Success("annual", "sku", "GPA.123", setOf("pro", "ads"))) to
                """{"presentation_id":"p1","type":"purchase","outcome":"success","package_key":"annual","product_id":"sku","transaction_id":"GPA.123","active_entitlement_keys":["ads","pro"],"code":null,"message":null}""",
            ScreenEvent.Purchase(ScreenPurchaseOutcome.Success("annual", "sku", null, emptySet())) to
                """{"presentation_id":"p1","type":"purchase","outcome":"success","package_key":"annual","product_id":"sku","transaction_id":null,"active_entitlement_keys":[],"code":null,"message":null}""",
            ScreenEvent.Purchase(ScreenPurchaseOutcome.Queued("annual", "sku", "GPA.124")) to
                """{"presentation_id":"p1","type":"purchase","outcome":"queued","package_key":"annual","product_id":"sku","transaction_id":"GPA.124","active_entitlement_keys":null,"code":null,"message":null}""",
            ScreenEvent.Purchase(ScreenPurchaseOutcome.Queued("annual", "sku", null, emptySet())) to
                """{"presentation_id":"p1","type":"purchase","outcome":"queued","package_key":"annual","product_id":"sku","transaction_id":null,"active_entitlement_keys":[],"code":null,"message":null}""",
            ScreenEvent.Purchase(ScreenPurchaseOutcome.Queued("annual", "sku", "GPA.125", setOf("pro", "ads"))) to
                """{"presentation_id":"p1","type":"purchase","outcome":"queued","package_key":"annual","product_id":"sku","transaction_id":"GPA.125","active_entitlement_keys":["ads","pro"],"code":null,"message":null}""",
            ScreenEvent.Purchase(ScreenPurchaseOutcome.Pending("annual", "sku")) to
                """{"presentation_id":"p1","type":"purchase","outcome":"pending","package_key":"annual","product_id":"sku","transaction_id":null,"active_entitlement_keys":null,"code":null,"message":null}""",
            ScreenEvent.Purchase(ScreenPurchaseOutcome.Cancelled("annual", "sku")) to
                """{"presentation_id":"p1","type":"purchase","outcome":"cancelled","package_key":"annual","product_id":"sku","transaction_id":null,"active_entitlement_keys":null,"code":null,"message":null}""",
            ScreenEvent.Purchase(ScreenPurchaseOutcome.Failed("annual", "sku", "declined", "PURCHASE_FAILED")) to
                """{"presentation_id":"p1","type":"purchase","outcome":"failed","package_key":"annual","product_id":"sku","transaction_id":null,"active_entitlement_keys":null,"code":"PURCHASE_FAILED","message":"declined"}""",
            ScreenEvent.Purchase(ScreenPurchaseOutcome.Failed("annual", null, "unavailable")) to
                """{"presentation_id":"p1","type":"purchase","outcome":"failed","package_key":"annual","product_id":null,"transaction_id":null,"active_entitlement_keys":null,"code":null,"message":"unavailable"}""",
            ScreenEvent.Restore(ScreenRestoreOutcome.Success(setOf("pro", "ads"))) to
                """{"presentation_id":"p1","type":"restore","outcome":"success","active_entitlement_count":2,"active_entitlement_keys":["ads","pro"],"code":null,"message":null}""",
            ScreenEvent.Restore(ScreenRestoreOutcome.Success(emptySet())) to
                """{"presentation_id":"p1","type":"restore","outcome":"success","active_entitlement_count":0,"active_entitlement_keys":[],"code":null,"message":null}""",
            ScreenEvent.Restore(ScreenRestoreOutcome.Failed("offline", "NETWORK")) to
                """{"presentation_id":"p1","type":"restore","outcome":"failed","active_entitlement_count":null,"active_entitlement_keys":null,"code":"NETWORK","message":"offline"}""",
            ScreenEvent.Restore(ScreenRestoreOutcome.Failed("offline")) to
                """{"presentation_id":"p1","type":"restore","outcome":"failed","active_entitlement_count":null,"active_entitlement_keys":null,"code":null,"message":"offline"}""",
            ScreenEvent.CustomAction("login_tapped", "home") to
                """{"presentation_id":"p1","type":"custom_action","name":"login_tapped","payload":"home"}""",
            ScreenEvent.CustomAction("skip", null) to
                """{"presentation_id":"p1","type":"custom_action","name":"skip"}""",
            ScreenEvent.CustomActionCompleted("share", "done") to
                """{"presentation_id":"p1","type":"custom_action_completed","name":"share","value":"done"}""",
            ScreenEvent.CustomActionFailed("share", "err") to
                """{"presentation_id":"p1","type":"custom_action_failed","name":"share","message":"err"}""",
            ScreenEvent.FlowRequested("onboarding") to
                """{"presentation_id":"p1","type":"flow_requested","flow_id":"onboarding"}""",
            ScreenEvent.OfferCodeRedemptionRequested to
                """{"presentation_id":"p1","type":"offer_code_redemption_requested"}""",
            ScreenEvent.ManageSubscriptionsRequested to
                """{"presentation_id":"p1","type":"manage_subscriptions_requested"}""",
        )

        for ((event, expected) in events) {
            val encoded = parse(UiPluginModels.encodeScreenEvent("p1", event))
            assertEquals(parse(expected), encoded)
            when (event) {
                is ScreenEvent.Purchase -> assertEquals(9, encoded.size)
                is ScreenEvent.Restore -> assertEquals(7, encoded.size)
                else -> Unit
            }
        }
    }

    private suspend fun awaitEvent(
        events: CopyOnWriteArrayList<Pair<String, JsonObject>>,
        expectedName: String,
    ): JsonObject {
        val found = withTimeoutOrNull(2_000L) {
            var match: JsonObject? = null
            while (match == null) {
                match = events.firstOrNull { it.first == expectedName }?.second
                if (match == null) kotlinx.coroutines.yield()
            }
            match
        }
        return requireNotNull(found) { "Timed out waiting for event '$expectedName'." }
    }
}
