package com.appactor.android.managers

import android.os.Build
import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorBackendHttpResponse
import com.appactor.android.backend.dto.AppActorAttributesPatchRequestDTO
import com.appactor.android.backend.dto.AppActorBackendErrorDTO
import com.appactor.android.backend.dto.AppActorCustomerEnvelopeDTO
import com.appactor.android.backend.dto.AppActorGoogleReceiptRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleReceiptResponseDTO
import com.appactor.android.backend.dto.AppActorGoogleRestoreRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleRestoreResponseDTO
import com.appactor.android.backend.dto.AppActorGoogleSyncRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleSyncResponseDTO
import com.appactor.android.backend.dto.AppActorIdentifyRequestDTO
import com.appactor.android.backend.dto.AppActorLoginRequestDTO
import com.appactor.android.backend.dto.AppActorLoginResponseDTO
import com.appactor.android.backend.dto.AppActorOfferingsEnvelopeDTO
import com.appactor.android.backend.dto.AppActorRemoteConfigsEnvelopeDTO
import com.appactor.android.models.AppActorAttributeReservedKeys
import com.appactor.android.models.AppActorAttributeValue
import com.appactor.android.models.AppActorPlatformInfo
import com.appactor.android.storage.AppActorAttributeQueueStore
import com.appactor.android.storage.AppActorIdentityStore
import com.appactor.android.storage.AppActorQueuedAttributeMutation
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Robolectric, because the paths that drop a rejected write log a warning through android.util.Log.
@RunWith(RobolectricTestRunner::class)
class AppActorAttributesManagerTests {

    @Test
    fun `receipt before identify acknowledgement owns delivery and is not replayed`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)
        manager.stageLaunch("user_a", 1)
        val launch = requireNotNull(manager.launchFor("user_a", 1))
        manager.prepareForReceipt("user_a")
        launch.queued = true
        manager.acknowledgeLaunch(launch)
        manager.flushAfterBootstrap()
        manager.prepareForReceipt("user_a")
        assertEquals(launch.fields, backend.patchRequests.single().second.attributes)
    }

    @Test
    fun `request timeout does not trigger an immediate second write`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)
        manager.stageLaunch("user_a", 1)
        val launch = requireNotNull(manager.launchFor("user_a", 1))
        manager.recordLaunchFailure(launch, com.appactor.android.models.AppActorError.Unknown(
            "timeout", AppActorBackendException.Http(408),
        ))
        manager.flushAfterBootstrap()
        assertTrue(backend.patchRequests.isEmpty())
        assertNotNull(store.load("user_a"))
        assertNull(manager.failedLaunchFor("user_a", 2))
    }

    @Test
    fun `confirmed first launch removes only sent fields and uses current values once before receipt`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)
        val user = "user_a"
        manager.stageLaunch(user, 7)
        assertNull(manager.launchFor(user, 8))
        val launch = requireNotNull(manager.launchFor(user, 7))
        assertTrue(launch.fields.containsKey(AppActorAttributeReservedKeys.osApiLevel))
        assertTrue(backend.patchRequests.isEmpty())
        val edits = mapOf(AppActorAttributeReservedKeys.localeCountry to JsonPrimitive("DE"), "tier" to JsonPrimitive("gold"))
        store.save(user, AppActorQueuedAttributeMutation(launch.fields + edits))
        store.saveKnownAttributes(user, launch.fields + edits)
        launch.queued = true
        manager.acknowledgeLaunch(launch)
        assertEquals(edits, store.load(user)?.attributes)
        assertNull(store.loadProfileContextFingerprint(user))
        manager.flushAfterBootstrap()
        manager.prepareForReceipt(user)
        assertEquals(2, backend.patchRequests.size)
        val replay = backend.patchRequests.last().second.attributes
        assertEquals(JsonPrimitive("DE"), replay[AppActorAttributeReservedKeys.localeCountry])
        assertNull(replay["tier"])
    }

    @Test
    fun `pending custom attribute does not resend a confirmed automatic profile on next launch`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)
        val user = "user_a"
        manager.stageLaunch(user, 1)
        val launch = requireNotNull(manager.launchFor(user, 1))
        val custom = mapOf("tier" to JsonPrimitive("gold"))
        store.save(user, AppActorQueuedAttributeMutation(launch.fields + custom))
        store.saveKnownAttributes(user, launch.fields + custom)
        launch.queued = true
        manager.acknowledgeLaunch(launch)
        assertEquals(custom, store.load(user)?.attributes)
        assertEquals(launch.fingerprint, store.loadProfileContextFingerprint(user))
        manager.flushAfterBootstrap()
        assertEquals(launch.fingerprint, store.loadProfileContextFingerprint(user))
        manager.collectAutomaticProfileContext(user)
        assertEquals(custom, backend.patchRequests.single().second.attributes)
    }

    @Test
    fun `accepted profile skips startup patch and only replays on first receipt`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)
        manager.stageLaunch("user_a", 1)
        val launch = requireNotNull(manager.launchFor("user_a", 1))
        launch.queued = true
        manager.acknowledgeLaunch(launch)
        manager.flushAfterBootstrap()
        assertNull(store.load("user_a"))
        assertEquals(launch.fingerprint, store.loadProfileContextFingerprint("user_a"))
        assertTrue(backend.patchRequests.isEmpty())
        manager.prepareForReceipt("user_a")
        manager.prepareForReceipt("user_a")
        assertEquals(launch.fields, backend.patchRequests.single().second.attributes)
    }

    @Test
    fun `missing acknowledgement falls back while overload defers until later flush`() = runBlocking {
        for (busy in listOf(true, false)) {
            val backend = FakeAttributesBackendClient()
            val store = InMemoryAttributeQueueStore()
            val manager = manager(backend, store)
            manager.stageLaunch("user_a", 1)
            val launch = requireNotNull(manager.launchFor("user_a", 1))
            if (busy) manager.recordLaunchFailure(launch, com.appactor.android.models.AppActorError.Network("offline"))
            manager.flushAfterBootstrap()
            if (busy) {
                assertTrue(backend.patchRequests.isEmpty())
                assertNotNull(store.load("user_a"))
                manager.flushPendingForAllUsers()
            } else {
                assertEquals(launch.fingerprint, store.loadProfileContextFingerprint("user_a"))
            }
            assertEquals(launch.fields, backend.patchRequests.single().second.attributes)
        }
    }

    @Test
    fun `queued attribute writes coalesce before a later successful flush`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.setAttribute("user_a", "tier", AppActorAttributeValue.string("gold"))
        manager.setAttribute("user_a", "tier", AppActorAttributeValue.string("platinum"))
        manager.unsetAttribute("user_a", "old_key")

        assertNotNull(store.load("user_a"))

        backend.failMutations = false
        manager.flushPending("user_a")

        assertEquals(1, backend.patchRequests.size)
        assertEquals("user_a", backend.patchRequests.single().first)
        assertEquals(JsonPrimitive("platinum"), backend.patchRequests.single().second.attributes["tier"])
        assertEquals(listOf("old_key"), backend.deleteRequests.map { it.second })
        assertNull(store.load("user_a"))
    }

    @Test
    fun `nullable custom attribute values are routed as unsets`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val manager = manager(backend, InMemoryAttributeQueueStore())

        manager.setAttributes(
            appUserId = "user_a",
            attributes = mapOf(
                "tier" to AppActorAttributeValue.string("gold"),
                "old_key" to null,
            ),
        )

        assertEquals(JsonPrimitive("gold"), backend.patchRequests.single().second.attributes["tier"])
        assertEquals(listOf("old_key"), backend.deleteRequests.map { it.second })
    }

    @Test
    fun `flushPending only sends mutations for the requested app user id`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.setAttribute("user_old", "tier", AppActorAttributeValue.string("gold"))
        manager.setAttribute("user_new", "tier", AppActorAttributeValue.string("silver"))

        backend.failMutations = false
        manager.flushPending("user_new")

        assertEquals(listOf("user_new"), backend.patchRequests.map { it.first })
        assertNotNull(store.load("user_old"))
        assertNull(store.load("user_new"))
    }

    @Test
    fun `reserved helper writes dollar key attributes`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val manager = manager(backend, InMemoryAttributeQueueStore())

        manager.setReservedString("user_a", AppActorAttributeReservedKeys.email, "hello@appactor.com")

        assertEquals(
            JsonPrimitive("hello@appactor.com"),
            backend.patchRequests.single().second.attributes["\$email"],
        )
    }

    @Test
    fun `reserved helper rejects unknown or removed dollar keys before queueing`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        for (key in listOf("\$notARealReservedKey", "\$fcmToken", "\$tcString", "\$limitAdTracking", "\$appsflyerId")) {
            val error = runCatching {
                manager.setReservedString("user_a", key, "value")
            }.exceptionOrNull()

            assertEquals(IllegalArgumentException::class.java, error?.javaClass)
        }
        assertNull(store.load("user_a"))
        assertEquals(0, backend.patchRequests.size)
    }

    @Test
    fun `collectAutomaticProfileContext writes backend canonical system keys without identifiers`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val manager = manager(backend, InMemoryAttributeQueueStore())

        manager.collectAutomaticProfileContext("user_a")

        val attributes = backend.patchRequests.single().second.attributes
        assertEquals(JsonPrimitive("4294967297"), attributes["\$appBuild"])
        assertEquals(JsonPrimitive(Build.MANUFACTURER), attributes["\$manufacturer"])
        assertEquals(JsonPrimitive(Build.ID), attributes["\$osBuild"])
        assertEquals(JsonPrimitive(Build.VERSION.SDK_INT.toString()), attributes["\$osApiLevel"])
        assertEquals(JsonPrimitive("com.appactor.test"), attributes["\$bundleId"])
        assertNotNull(attributes["\$locale"])
        assertEquals(JsonPrimitive("android"), attributes["\$platform"])
        assertEquals(JsonPrimitive("flutter"), attributes["\$platformFlavor"])
        assertEquals(JsonPrimitive("0.0.8"), attributes["\$platformVersion"])
        assertNotNull(attributes["\$timezone"])
        assertEquals(JsonPrimitive("1.2.3"), attributes["\$appVersion"])
        assertEquals(JsonPrimitive("TR"), attributes["\$localeCountry"])
        assertEquals(null, attributes["\$storefrontCountry"])
        assertEquals(null, attributes["\$appactorInstallId"])
        assertEquals(null, attributes["\$androidPackageName"])
        assertEquals(null, attributes["\$limitAdTracking"])
        assertEquals(null, attributes["\$tcString"])
        assertEquals(null, attributes["\$fcmToken"])
    }

    @Test
    fun `collectAutomaticProfileContext drops non alpha2 locale country`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val manager = manager(
            backend,
            InMemoryAttributeQueueStore(),
            countryProvider = { "419" },
        )

        manager.collectAutomaticProfileContext("user_a")

        val attributes = backend.patchRequests.single().second.attributes
        assertEquals(JsonPrimitive("android"), attributes["\$platform"])
        assertEquals(null, attributes["\$localeCountry"])
    }

    @Test
    fun `collectAutomaticProfileContext drops queued context after permanent backend failure`() = runBlocking {
        val backend = FakeAttributesBackendClient(permanentMutationStatus = 404)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.collectAutomaticProfileContext("user_a")

        assertNull(store.load("user_a"))
        assertEquals(0, backend.patchRequests.size)

        backend.permanentMutationStatus = null
        manager.setAttribute("user_a", "tier", AppActorAttributeValue.string("gold"))

        assertEquals(JsonPrimitive("gold"), backend.patchRequests.single().second.attributes["tier"])
        assertNull(store.load("user_a"))
    }

    @Test
    fun `collectAutomaticProfileContext skips redundant write when device context unchanged`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val manager = manager(backend, InMemoryAttributeQueueStore())

        manager.collectAutomaticProfileContext("user_a")
        manager.collectAutomaticProfileContext("user_a")

        // Second launch with identical device context must not issue another PATCH.
        assertEquals(1, backend.patchRequests.size)
    }

    @Test
    fun `collectAutomaticProfileContext resends when a device attribute changes`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        var country = "TR"
        val manager = manager(backend, InMemoryAttributeQueueStore(), countryProvider = { country })

        manager.collectAutomaticProfileContext("user_a")
        country = "US"
        manager.collectAutomaticProfileContext("user_a")

        assertEquals(2, backend.patchRequests.size)
        assertEquals(JsonPrimitive("US"), backend.patchRequests.last().second.attributes["\$localeCountry"])
    }

    @Test
    fun `collectAutomaticProfileContext resends after a transient failure`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val manager = manager(backend, InMemoryAttributeQueueStore())

        // First launch fails transiently: nothing delivered, so the fingerprint is not stored.
        manager.collectAutomaticProfileContext("user_a")
        assertEquals(0, backend.patchRequests.size)

        // Next launch must re-attempt (not skipped) and now succeed.
        backend.failMutations = false
        manager.collectAutomaticProfileContext("user_a")
        assertEquals(1, backend.patchRequests.size)
    }

    @Test
    fun `flushPendingForAllUsers drains previous identity buckets`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.setAttribute("user_old", "tier", AppActorAttributeValue.string("gold"))
        manager.setAttribute("user_new", "tier", AppActorAttributeValue.string("silver"))

        backend.failMutations = false
        manager.flushPendingForAllUsers()

        assertEquals(listOf("user_new", "user_old"), backend.patchRequests.map { it.first }.sorted())
        assertNull(store.load("user_old"))
        assertNull(store.load("user_new"))
    }

    @Test
    fun `a rejected attribute is dropped and the keys sent with it are delivered`() = runBlocking {
        val backend = FakeAttributesBackendClient(rejectedAttributeKeys = setOf("bad"))
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.setAttributes(
            "user_a",
            mapOf(
                "a" to AppActorAttributeValue.string("1"),
                "bad" to AppActorAttributeValue.string("2"),
                "c" to AppActorAttributeValue.string("3"),
            ),
        )

        // [a, bad, c] -> [a, bad] + [c] -> [a] + [bad]: only the bad key is lost.
        assertEquals(setOf("a", "c"), backend.patchRequests.flatMap { it.second.attributes.keys }.toSet())
        assertEquals(5, backend.patchAttempts)
        assertNull(store.load("user_a"))

        manager.setAttribute("user_a", "tier", AppActorAttributeValue.string("gold"))

        assertEquals(setOf("tier"), backend.patchRequests.last().second.attributes.keys)
    }

    @Test
    fun `an empty number array reaches the PATCH with its type`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val manager = manager(backend, InMemoryAttributeQueueStore())

        manager.setAttribute("user_a", "owned_level_ids", AppActorAttributeValue.numberArray(emptyList()))

        assertEquals(
            JsonObject(mapOf("value" to JsonArray(emptyList()), "valueType" to JsonPrimitive("number_array"))),
            backend.patchRequests.single().second.attributes["owned_level_ids"],
        )
    }

    @Test
    fun `an attribute flush failure that is not the payload keeps the queue and throws`() = runBlocking {
        val backend = FakeAttributesBackendClient(permanentMutationStatus = 401)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        val failure = runCatching {
            manager.setAttribute("user_a", "tier", AppActorAttributeValue.string("gold"))
        }.exceptionOrNull()

        assertNotNull(failure)
        assertEquals(JsonPrimitive("gold"), store.load("user_a")?.attributes?.get("tier"))
    }

    @Test
    fun `a flush that ends after a reset writes nothing back`() = runBlocking {
        val store = InMemoryAttributeQueueStore()
        lateinit var manager: AppActorAttributesManager
        val backend = FakeAttributesBackendClient(onPatchPosted = { manager.clearQueue() })
        manager = manager(backend, store)

        manager.setAttribute("user_a", "tier", AppActorAttributeValue.string("gold"))

        assertNull(store.load("user_a"))
    }

    @Test
    fun `a manager from before a reset sends nothing the next session queued`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val oldManager = manager(backend, store)
        oldManager.clearQueue()
        // The next session, configured with the same app user id, queues a write while offline.
        manager(backend, store).setAttribute("user_a", "tier", AppActorAttributeValue.string("gold"))

        backend.failMutations = false
        oldManager.flushPending("user_a")

        assertEquals(0, backend.patchRequests.size)
        assertNotNull(store.load("user_a"))
    }

    @Test
    fun `one user's failed flush does not hold back the other users`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)
        manager.setAttribute("user_a", "tier", AppActorAttributeValue.string("gold"))
        manager.setAttribute("user_b", "tier", AppActorAttributeValue.string("silver"))

        backend.failMutations = false
        backend.failingUsers = mapOf("user_a" to 404)
        val failure = runCatching { manager.flushPendingForAllUsers() }.exceptionOrNull()

        assertNotNull(failure)
        assertEquals(listOf("user_b"), backend.patchRequests.map { it.first })
        assertNotNull(store.load("user_a"))
        assertNull(store.load("user_b"))
    }

    @Test
    fun `an auth failure stops the flush of all users at once`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)
        manager.setAttribute("user_a", "tier", AppActorAttributeValue.string("gold"))
        manager.setAttribute("user_b", "tier", AppActorAttributeValue.string("silver"))

        backend.failMutations = false
        backend.failingUsers = mapOf("user_a" to 401)
        val attemptsBefore = backend.patchAttempts
        val failure = runCatching { manager.flushPendingForAllUsers() }.exceptionOrNull()

        assertNotNull(failure)
        assertEquals("user_b was not tried", attemptsBefore + 1, backend.patchAttempts)
        assertNotNull(store.load("user_b"))
    }

    @Test
    fun `unsetting an attribute of a user the server does not know yet is done`() = runBlocking {
        val backend = FakeAttributesBackendClient(deleteAttributeStatus = 404)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.unsetAttribute("user_a", "tier")

        assertNull(store.load("user_a"))
    }

    @Test
    fun `moveQueuedMutations merges attributes with folded user precedence`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.setAttribute("user_b", "tier", AppActorAttributeValue.string("gold"))
        manager.setAttribute("user_b", "remove_me", AppActorAttributeValue.string("old"))
        manager.unsetAttribute("user_b", "re_added")

        manager.setAttribute("anon_a", "tier", AppActorAttributeValue.string("platinum"))
        manager.unsetAttribute("anon_a", "remove_me")
        manager.setAttribute("anon_a", "re_added", AppActorAttributeValue.string("fresh"))

        manager.moveQueuedMutations(fromAppUserId = "anon_a", toAppUserId = "user_b")

        val merged = store.load("user_b")
        assertNotNull(merged)
        assertNull(store.load("anon_a"))
        assertEquals(JsonPrimitive("platinum"), merged?.attributes?.get("tier"))
        assertEquals(JsonPrimitive("fresh"), merged?.attributes?.get("re_added"))
        assertNull(merged?.attributes?.get("remove_me"))
        assertEquals(listOf("remove_me"), merged?.unsetAttributes)
    }

    @Test
    fun unsignedRejectionsAndVerifiedConcurrentMergePreserveEachMutationForRetry() = runBlocking {
        val failures = listOf(400, 409, 413, 422).map { AppActorBackendException.Http(it) } +
            AppActorBackendException.Http(
                409, signatureVerified = true,
                error = AppActorBackendErrorDTO(message = "CONCURRENT identity merge in progress, please retry"),
            )
        val mutations = listOf(
            AppActorQueuedAttributeMutation(attributes = mapOf("tier" to JsonPrimitive("gold"))),
            AppActorQueuedAttributeMutation(unsetAttributes = listOf("old_tier")),
        )
        for (failure in failures) {
            for (pending in mutations) {
                val backend = FakeAttributesBackendClient()
                val store = InMemoryAttributeQueueStore()
                val manager = manager(backend, store)
                store.save("u", pending)
                backend.mutationError = failure
                assertTrue(!manager.flushPending("u"))
                assertEquals(pending, store.load("u"))
                backend.mutationError = null
                assertTrue(manager.flushPending("u"))
                assertNull(store.load("u"))
            }
        }
    }

    @Test
    fun onlyVerifiedNotFoundAcknowledgesAnAttributeDelete() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)
        backend.mutationError = AppActorBackendException.Http(404)
        manager.unsetAttribute("u", "tier")
        assertEquals(listOf("tier"), store.load("u")?.unsetAttributes)
        backend.mutationError = AppActorBackendException.Http(404, signatureVerified = true)
        assertTrue(manager.flushPending("u"))
        assertNull(store.load("u"))
    }

    @Test
    fun receiptPreparationDoesNotWaitIndefinitelyForInFlightWrites() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val backend = FakeAttributesBackendClient(onPatchPosted = { started.complete(Unit); release.await() })
        val manager = manager(backend, InMemoryAttributeQueueStore())
        val active = async { manager.setAttribute("u", "tier", AppActorAttributeValue.string("gold")) }
        try {
            withTimeout(2000) { started.await() }
            withTimeout(1000) { manager.prepareForReceipt("u", timeoutMillis = 30) }
            assertTrue(active.isActive)
        } finally {
            release.complete(Unit)
        }
        active.await()
    }

    @Test
    fun `pendingAttributesSnapshot retains flushed attributes drops rejected and unsets and clears on reset`() = runBlocking {
        val backend = FakeAttributesBackendClient(rejectedAttributeKeys = setOf("bad_key"))
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.setAttributes(
            appUserId = "user_a",
            attributes = mapOf(
                "tier" to AppActorAttributeValue.string("gold"),
                "plan" to AppActorAttributeValue.string("annual"),
                "bad_key" to AppActorAttributeValue.string("conflict"),
            ),
        )

        // Upload queue is empty after flush, yet valid flushed attributes remain known locally
        // and the permanently rejected key was dropped.
        assertNull(store.load("user_a"))
        assertEquals(
            mapOf(
                "tier" to JsonPrimitive("gold"),
                "plan" to JsonPrimitive("annual"),
            ),
            manager.pendingAttributesSnapshot("user_a"),
        )

        // Unsetting removes the attribute from the local snapshot.
        manager.unsetAttribute("user_a", "plan")
        assertEquals(
            mapOf("tier" to JsonPrimitive("gold")),
            manager.pendingAttributesSnapshot("user_a"),
        )

        // Moving merges known attributes into target while preserving newer target overrides.
        manager.setAttributes(
            appUserId = "user_b",
            attributes = mapOf("tier" to AppActorAttributeValue.string("platinum")),
        )
        manager.moveQueuedMutations(fromAppUserId = "user_a", toAppUserId = "user_b")
        assertTrue(manager.pendingAttributesSnapshot("user_a").isEmpty())
        assertEquals(
            mapOf("tier" to JsonPrimitive("platinum")),
            manager.pendingAttributesSnapshot("user_b"),
        )

        // Clearing wipes persisted known attributes too.
        manager.clearQueue()
        assertTrue(manager.pendingAttributesSnapshot("user_b").isEmpty())
    }

    @Test
    fun `moveQueuedMutations preserves pending anonymous override over stale target known after flush`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.setAttribute("user_b", "tier", AppActorAttributeValue.string("platinum"))
        assertNull(store.load("user_b"))
        assertEquals(JsonPrimitive("platinum"), manager.pendingAttributesSnapshot("user_b")["tier"])

        backend.failMutations = true
        manager.setAttribute("anon_a", "tier", AppActorAttributeValue.string("gold"))
        assertNotNull(store.load("anon_a"))

        manager.moveQueuedMutations(fromAppUserId = "anon_a", toAppUserId = "user_b")
        assertTrue(store.loadKnownAttributes("anon_a").isEmpty())
        assertEquals(JsonPrimitive("gold"), manager.pendingAttributesSnapshot("user_b")["tier"])

        backend.failMutations = false
        assertTrue(manager.flushPending("user_b"))
        assertNull(store.load("user_b"))
        assertEquals(JsonPrimitive("gold"), manager.pendingAttributesSnapshot("user_b")["tier"])
    }

    private fun manager(
        backend: AppActorBackendClient,
        store: AppActorAttributeQueueStore,
        countryProvider: () -> String? = { "TR" },
    ): AppActorAttributesManager {
        val identityStore = mockk<AppActorIdentityStore>(relaxed = true)
        every { identityStore.installId } returns "appactor-install-test"
        every { identityStore.currentAppUserId } returns "user_a"
        return AppActorAttributesManager(
            backendClient = backend,
            queueStore = store,
            identityStore = identityStore,
            packageName = "com.appactor.test",
            appVersionProvider = { "1.2.3" },
            platformInfoProvider = { AppActorPlatformInfo("flutter", "0.0.8") },
            countryProvider = countryProvider,
            appBuildProvider = { "4294967297" },
        )
    }

    private class InMemoryAttributeQueueStore : AppActorAttributeQueueStore {
        private val mutations = linkedMapOf<String, AppActorQueuedAttributeMutation>()

        override fun load(appUserId: String): AppActorQueuedAttributeMutation? = mutations[appUserId]

        override fun save(
            appUserId: String,
            mutation: AppActorQueuedAttributeMutation?,
        ) {
            if (mutation == null || mutation.isEmpty()) {
                mutations.remove(appUserId)
            } else {
                mutations[appUserId] = mutation
            }
        }

        override fun pendingAppUserIds(): List<String> = mutations.keys.sorted()

        override fun loadProfileContextFingerprint(appUserId: String): String? = fingerprints[appUserId]

        override fun saveProfileContextFingerprint(appUserId: String, fingerprint: String?) {
            if (fingerprint == null) fingerprints.remove(appUserId) else fingerprints[appUserId] = fingerprint
        }

        override fun loadKnownAttributes(appUserId: String): Map<String, kotlinx.serialization.json.JsonElement> =
            known[appUserId].orEmpty()

        override fun saveKnownAttributes(
            appUserId: String,
            attributes: Map<String, kotlinx.serialization.json.JsonElement>,
        ) {
            if (attributes.isEmpty()) known.remove(appUserId) else known[appUserId] = attributes
        }

        override fun clearAll() {
            mutations.clear()
            fingerprints.clear()
            known.clear()
        }

        private val fingerprints = linkedMapOf<String, String>()
        private val known = linkedMapOf<String, Map<String, kotlinx.serialization.json.JsonElement>>()
    }

    private class FakeAttributesBackendClient(
        var failMutations: Boolean = false,
        var permanentMutationStatus: Int? = null,
        /** PATCHes carrying any of these keys fail with a 409, as a type conflict does. */
        var rejectedAttributeKeys: Set<String> = emptySet(),
        var deleteAttributeStatus: Int? = null,
        /** PATCHes for these users fail with the given status. */
        var failingUsers: Map<String, Int> = emptyMap(),
        var onPatchPosted: suspend () -> Unit = {},
    ) : AppActorBackendClient {
        var mutationError: AppActorBackendException.Http? = null
        var patchAttempts = 0
        val patchRequests = mutableListOf<Pair<String, AppActorAttributesPatchRequestDTO>>()
        val deleteRequests = mutableListOf<Pair<String, String>>()

        override suspend fun patchUserAttributes(
            appUserId: String,
            request: AppActorAttributesPatchRequestDTO,
        ): AppActorBackendHttpResponse<Unit> {
            patchAttempts += 1
            failingUsers[appUserId]?.let { throw AppActorBackendException.Http(statusCode = it, signatureVerified = true) }
            if (request.attributes.keys.any { it in rejectedAttributeKeys }) {
                throw AppActorBackendException.Http(statusCode = 409, signatureVerified = true)
            }
            return mutation { patchRequests += appUserId to request }.also { onPatchPosted() }
        }

        override suspend fun deleteUserAttribute(
            appUserId: String,
            key: String,
        ): AppActorBackendHttpResponse<Unit> = mutation {
            deleteAttributeStatus?.let { throw AppActorBackendException.Http(statusCode = it, signatureVerified = true) }
            deleteRequests += appUserId to key
        }

        private fun mutation(block: () -> Unit): AppActorBackendHttpResponse<Unit> {
            if (failMutations) {
                throw AppActorBackendException.Network("offline")
            }
            mutationError?.let { throw it }
            permanentMutationStatus?.let { status ->
                throw AppActorBackendException.Http(statusCode = status, signatureVerified = true)
            }
            block()
            return AppActorBackendHttpResponse(body = Unit, statusCode = 204)
        }

        override suspend fun identify(request: AppActorIdentifyRequestDTO): AppActorBackendHttpResponse<AppActorCustomerEnvelopeDTO> =
            unused()

        override suspend fun login(
            request: AppActorLoginRequestDTO,
        ): AppActorBackendHttpResponse<AppActorLoginResponseDTO> =
            unused()

        override suspend fun getOfferings(eTag: String?, bodySha256: String?): AppActorBackendHttpResponse<AppActorOfferingsEnvelopeDTO> =
            unused()

        override suspend fun getCustomer(
            appUserId: String,
            eTag: String?,
        ): AppActorBackendHttpResponse<AppActorCustomerEnvelopeDTO> = unused()

        override suspend fun getRemoteConfigs(
            appUserId: String?,
            appVersion: String?,
            country: String?,
            eTag: String?,
            bodySha256: String?,
        ): AppActorBackendHttpResponse<AppActorRemoteConfigsEnvelopeDTO> = unused()

        override suspend fun postGoogleReceipt(
            request: AppActorGoogleReceiptRequestDTO,
        ): AppActorBackendHttpResponse<AppActorGoogleReceiptResponseDTO> = unused()

        override suspend fun postGoogleRestore(
            request: AppActorGoogleRestoreRequestDTO,
        ): AppActorBackendHttpResponse<AppActorGoogleRestoreResponseDTO> = unused()

        override suspend fun postGoogleSync(
            request: AppActorGoogleSyncRequestDTO,
        ): AppActorBackendHttpResponse<AppActorGoogleSyncResponseDTO> = unused()

        private fun <T> unused(): AppActorBackendHttpResponse<T> {
            throw IllegalStateException("Unused in attributes manager tests.")
        }
    }
}
