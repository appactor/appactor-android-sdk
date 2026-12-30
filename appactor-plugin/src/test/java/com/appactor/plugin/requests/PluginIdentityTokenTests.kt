package com.appactor.plugin.requests

import com.appactor.android.api.AppActor
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorIdentityTokenProvider
import com.appactor.plugin.AppActorPlugin
import com.appactor.plugin.encoding.CustomerInfoSurrogate
import com.appactor.plugin.infrastructure.PluginCoder
import com.appactor.plugin.infrastructure.PluginError
import com.appactor.plugin.infrastructure.PluginIdentityTokenBridge
import com.appactor.plugin.infrastructure.PluginRequestRouter
import com.appactor.plugin.infrastructure.PluginResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.Locale

class PluginIdentityTokenTests {

    @Before
    fun setUp() {
        PluginRequestRouter.registerDefaults()
        PluginIdentityTokenBridge.timeoutMs = PluginIdentityTokenBridge.DEFAULT_TIMEOUT_MS
        AppActorPlugin.eventListener = null
    }

    @After
    fun tearDown() {
        PluginIdentityTokenBridge.cancelAll()
        PluginIdentityTokenBridge.timeoutMs = PluginIdentityTokenBridge.DEFAULT_TIMEOUT_MS
        AppActorPlugin.eventListener = null
    }

    @Test
    fun `identity token methods are registered and reject invalid params with 1002`() = runBlocking {
        val methods = PluginRequestRouter.availableMethods
        assertTrue(methods.contains("set_identity_token_provider_enabled"))
        assertTrue(methods.contains("complete_identity_token_request"))
        assertTrue(methods.contains("log_in_with_identity_token"))

        for (bad in listOf("{}", """{"enabled":"true"}""", """{"enabled":1}""", """{"enabled":null}""", "[]")) {
            val result = PluginRequestRouter.route("set_identity_token_provider_enabled", bad)
            assertEquals("set_enabled:$bad", PluginError.DECODING_FAILED, (result as PluginResult.Error).error.code)
        }

        for (bad in listOf(
            "{}",
            """{"call_id":""}""",
            """{"call_id":"   "}""",
            """{"call_id":"abc","token":123}""",
            """{"call_id":"abc","error":456}""",
        )) {
            val result = PluginRequestRouter.route("complete_identity_token_request", bad)
            assertEquals("complete:$bad", PluginError.DECODING_FAILED, (result as PluginResult.Error).error.code)
        }
    }

    @Test
    fun `round trip emits identity_token_requested resolves token and rejects duplicate completion`() = runBlocking {
        mockkObject(AppActor)
        try {
            val providerSlot = slot<AppActorIdentityTokenProvider?>()
            every { AppActor.setIdentityTokenProvider(captureNullable(providerSlot)) } returns Unit

            val requested = CompletableDeferred<Pair<String, Boolean>>()
            AppActorPlugin.eventListener = com.appactor.plugin.events.PluginEventListener { name, json ->
                if (name == "identity_token_requested") {
                    val obj = PluginCoder.json.parseToJsonElement(json).jsonObject
                    requested.complete(
                        obj.getValue("call_id").jsonPrimitive.content to
                            obj.getValue("force_refresh").jsonPrimitive.boolean
                    )
                }
            }

            val enableResult = PluginRequestRouter.route(
                "set_identity_token_provider_enabled",
                """{"enabled":true}""",
            )
            assertEquals(PluginResult.successVoid, enableResult)

            val tokenDeferred = async { providerSlot.captured!!.getToken(forceRefresh = true) }
            val (callId, forceRefresh) = requested.await()
            assertEquals(callId.lowercase(Locale.ROOT), callId)
            assertTrue(forceRefresh)

            val completeResult = PluginRequestRouter.route(
                "complete_identity_token_request",
                """{"call_id":"$callId","token":"  jwt.header.payload  ","error":"   "}""",
            ) as PluginResult.Success
            assertEquals("""{"completed":true}""", completeResult.payload)
            assertEquals("jwt.header.payload", tokenDeferred.await())

            val duplicateResult = PluginRequestRouter.route(
                "complete_identity_token_request",
                """{"call_id":"$callId","token":"other"}""",
            ) as PluginResult.Success
            assertEquals("""{"completed":false}""", duplicateResult.payload)

            val unknownResult = PluginRequestRouter.route(
                "complete_identity_token_request",
                """{"call_id":"non-existent","token":"other"}""",
            ) as PluginResult.Success
            assertEquals("""{"completed":false}""", unknownResult.payload)
            assertEquals(0, PluginIdentityTokenBridge.activeCount())

            // Blank token normalizes to null.
            val blankRequested = CompletableDeferred<Pair<String, Boolean>>()
            AppActorPlugin.eventListener = com.appactor.plugin.events.PluginEventListener { name, json ->
                if (name == "identity_token_requested") {
                    val obj = PluginCoder.json.parseToJsonElement(json).jsonObject
                    blankRequested.complete(
                        obj.getValue("call_id").jsonPrimitive.content to
                            obj.getValue("force_refresh").jsonPrimitive.boolean
                    )
                }
            }
            val nullTokenDeferred = async { providerSlot.captured!!.getToken(forceRefresh = false) }
            val (blankCallId, blankForceRefresh) = blankRequested.await()
            assertFalse(blankForceRefresh)
            PluginRequestRouter.route(
                "complete_identity_token_request",
                """{"call_id":"$blankCallId","token":"   "}""",
            )
            assertNull(nullTokenDeferred.await())
            assertEquals(0, PluginIdentityTokenBridge.activeCount())
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `error completion disabling provider stopEventListening and reset cancel pending calls`() = runBlocking {
        mockkObject(AppActor)
        try {
            val providerSlot = slot<AppActorIdentityTokenProvider?>()
            every { AppActor.setIdentityTokenProvider(captureNullable(providerSlot)) } returns Unit
            var activeCountAtReset = -1
            coEvery { AppActor.reset() } answers {
                activeCountAtReset = PluginIdentityTokenBridge.activeCount()
            }

            var latestCallId = CompletableDeferred<String>()
            AppActorPlugin.eventListener = com.appactor.plugin.events.PluginEventListener { name, json ->
                if (name == "identity_token_requested") {
                    val obj = PluginCoder.json.parseToJsonElement(json).jsonObject
                    latestCallId.complete(obj.getValue("call_id").jsonPrimitive.content)
                }
            }

            PluginRequestRouter.route("set_identity_token_provider_enabled", """{"enabled":true}""")
            val provider = providerSlot.captured!!

            // Error completion takes precedence over token.
            val errorCall = async { runCatching { provider.getToken(false) } }
            val errorCallId = latestCallId.await()
            PluginRequestRouter.route(
                "complete_identity_token_request",
                """{"call_id":"$errorCallId","token":"ignored","error":"auth_failed"}""",
            )
            val errorFailure = errorCall.await().exceptionOrNull()
            assertTrue(errorFailure is IllegalStateException)
            assertEquals("auth_failed", errorFailure?.message)

            // Disabling clears provider and cancels pending request.
            latestCallId = CompletableDeferred()
            val disableCall = async { runCatching { provider.getToken(false) } }
            latestCallId.await()
            val disableResult = PluginRequestRouter.route("set_identity_token_provider_enabled", """{"enabled":false}""")
            assertEquals(PluginResult.successVoid, disableResult)
            assertNull(providerSlot.captured)
            val disableFailure = disableCall.await().exceptionOrNull()
            assertTrue(disableFailure is IllegalStateException)
            assertEquals("Identity token provider disabled.", disableFailure?.message)

            // stopEventListening cancels pending request.
            latestCallId = CompletableDeferred()
            val stopCall = async { runCatching { provider.getToken(false) } }
            latestCallId.await()
            AppActorPlugin.stopEventListening()
            val stopFailure = stopCall.await().exceptionOrNull()
            assertTrue(stopFailure is IllegalStateException)
            assertEquals("Identity token request cancelled.", stopFailure?.message)

            // reset cancels pending request before invoking AppActor.reset().
            latestCallId = CompletableDeferred()
            val resetCall = async { runCatching { provider.getToken(false) } }
            latestCallId.await()
            val resetResult = PluginRequestRouter.route("reset", "{}")
            assertEquals(PluginResult.successVoid, resetResult)
            val resetFailure = resetCall.await().exceptionOrNull()
            assertTrue(resetFailure is IllegalStateException)
            assertEquals("Identity token request cancelled.", resetFailure?.message)
            assertEquals(0, activeCountAtReset)
            assertEquals(0, PluginIdentityTokenBridge.activeCount())
            verify(exactly = 1) { AppActor.setIdentityTokenProvider(null) }
            coVerify(exactly = 1) { AppActor.reset() }
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `missing listener fails immediately and timeout rejects cleanly`() = runBlocking {
        mockkObject(AppActor)
        try {
            val providerSlot = slot<AppActorIdentityTokenProvider?>()
            every { AppActor.setIdentityTokenProvider(captureNullable(providerSlot)) } returns Unit

            PluginRequestRouter.route("set_identity_token_provider_enabled", """{"enabled":true}""")
            val provider = providerSlot.captured!!

            val startNoListener = System.nanoTime()
            try {
                provider.getToken(false)
                fail("Expected IllegalStateException when listener is missing")
            } catch (e: IllegalStateException) {
                assertEquals("No identity token listener is attached.", e.message)
            }
            val elapsedNoListenerMs = (System.nanoTime() - startNoListener) / 1_000_000L
            assertTrue("Expected immediate failure without waiting, took ${elapsedNoListenerMs}ms", elapsedNoListenerMs < 1_000L)

            PluginIdentityTokenBridge.timeoutMs = 50L
            AppActorPlugin.eventListener = com.appactor.plugin.events.PluginEventListener { _, _ -> }
            try {
                provider.getToken(true)
                fail("Expected IllegalStateException on timeout")
            } catch (e: IllegalStateException) {
                assertEquals("Identity token request timed out.", e.message)
            }
            assertEquals(0, PluginIdentityTokenBridge.activeCount())
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `log_in_with_identity_token encodes customer info and maps errors`() = runBlocking {
        mockkObject(AppActor)
        try {
            coEvery { AppActor.logInWithIdentityToken() } returns AppActorCustomerInfo(appUserId = "jwt_user_1")

            val success = PluginRequestRouter.route("log_in_with_identity_token", "{}") as PluginResult.Success
            val decoded = PluginCoder.json.decodeFromString(CustomerInfoSurrogate.serializer(), success.payload)
            assertEquals("jwt_user_1", decoded.appUserId)

            coEvery { AppActor.logInWithIdentityToken() } throws
                AppActorError.InvalidConfiguration("logInWithIdentityToken() requires an identityTokenProvider.")

            val failure = PluginRequestRouter.route("log_in_with_identity_token", "{}") as PluginResult.Error
            assertEquals(PluginError.SDK_VALIDATION, failure.error.code)
            coVerify(exactly = 2) { AppActor.logInWithIdentityToken() }
        } finally {
            unmockkObject(AppActor)
        }
    }
}
