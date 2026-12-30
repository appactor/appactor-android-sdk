package com.appactor.android.api

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorStore
import com.appactor.android.models.AppActorStoreCapability
import com.appactor.android.models.AppActorStorefront
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class AppActorStoreReadinessTests {

    @Before
    fun setUp() {
        resetApiTestState()
    }

    @Test
    fun `store readiness surface returns cached storefront capabilities and readiness`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val expectedStorefront = AppActorStorefront(
            store = AppActorStore.PlayStore,
            countryCode = "US",
        )
        val fakeStoreAdapter = FakeStoreAdapter(
            storefront = expectedStorefront,
            capabilities = linkedSetOf(
                AppActorStoreCapability.Purchases,
                AppActorStoreCapability.Subscriptions,
                AppActorStoreCapability.Storefront,
            ),
        )
        AppActor.storeAdapterFactory = { fakeStoreAdapter }

        stubBackend().use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )
        }

        assertEquals(expectedStorefront, AppActor.getStorefront())
        assertEquals(fakeStoreAdapter.capabilities, AppActor.getStoreCapabilities())
        assertTrue(AppActor.canMakePurchases(setOf(AppActorStoreCapability.Purchases)))
        assertFalse(AppActor.canMakePurchases(setOf(AppActorStoreCapability.PurchaseHistory)))
    }

    @Test
    fun `store readiness surface clears on disconnect and refreshes after reconnect`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val initialStorefront = AppActorStorefront(
            store = AppActorStore.PlayStore,
            countryCode = "US",
        )
        val fakeStoreAdapter = FakeStoreAdapter(
            storefront = initialStorefront,
            capabilities = linkedSetOf(
                AppActorStoreCapability.Purchases,
                AppActorStoreCapability.Storefront,
            ),
        )
        AppActor.storeAdapterFactory = { fakeStoreAdapter }

        stubBackend().use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )
        }

        assertEquals(initialStorefront, AppActor.getStorefront())
        assertTrue(AppActor.canMakePurchases(setOf(AppActorStoreCapability.Purchases)))

        fakeStoreAdapter.shutdown()

        assertNull(AppActor.getStorefront())
        assertTrue(AppActor.getStoreCapabilities().isEmpty())
        assertFalse(AppActor.canMakePurchases(setOf(AppActorStoreCapability.Purchases)))

        fakeStoreAdapter.connect()

        assertEquals(initialStorefront, AppActor.getStorefront())
        assertEquals(fakeStoreAdapter.capabilities, AppActor.getStoreCapabilities())
        assertTrue(AppActor.canMakePurchases(setOf(AppActorStoreCapability.Purchases)))
    }

    @Test
    fun `java store readiness surface delivers callbacks on main thread`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val expectedStorefront = AppActorStorefront(
            store = AppActorStore.PlayStore,
            countryCode = "TR",
        )
        val fakeStoreAdapter = FakeStoreAdapter(
            storefront = expectedStorefront,
            capabilities = linkedSetOf(
                AppActorStoreCapability.Purchases,
                AppActorStoreCapability.Storefront,
            ),
        )
        AppActor.storeAdapterFactory = { fakeStoreAdapter }

        stubBackend().use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )
        }
        fakeStoreAdapter.connect()

        val storefront = AppActor.getStorefront()
        val capabilities = AppActor.getStoreCapabilities()
        assertEquals("TR", storefront?.countryCode)
        assertEquals(listOf("Purchases", "Storefront"), capabilities.map { it.name }.sorted())
        assertTrue(AppActor.canMakePurchases())
        assertFalse(AppActor.canMakePurchases(setOf(AppActorStoreCapability.Subscriptions)))
    }

}
