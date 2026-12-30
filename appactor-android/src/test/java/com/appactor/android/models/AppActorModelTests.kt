package com.appactor.android.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class AppActorModelTests {

    @Test
    fun `grace period honors the later expiry and trusts active status without a deadline`() {
        val past = Instant.EPOCH
        val future = Instant.parse("2099-01-01T00:00:00Z")
        fun check(expiry: Instant, grace: Instant?, active: Boolean, expected: Boolean) {
            val entitlement = AppActorEntitlementInfo(
                "premium", active, expirationDate = expiry, gracePeriodExpiresAt = grace,
                subscriptionStatus = AppActorSubscriptionStatus.GracePeriod,
            )
            val subscription = AppActorSubscriptionInfo(
                "monthly", "pro", isActive = active, expiresDate = expiry,
                gracePeriodExpiresAt = grace, status = "grace",
            )
            assertEquals(expected, entitlement.isActive)
            assertEquals(expected, subscription.isActive)
        }
        check(past, future, true, true)
        check(past, past, true, false)
        check(future, past, true, true)
        check(past, null, true, true)
        check(past, null, false, false)
    }

    @Test
    fun `store maps known wire value`() {
        assertEquals(AppActorStore.PlayStore, AppActorStore.fromWireValue("play_store"))
        assertEquals(AppActorStore.Unknown, AppActorStore.fromWireValue("something_else"))
    }

    @Test
    fun `package type accepts backend variants`() {
        assertEquals(AppActorPackageType.TwoMonth, AppActorPackageType.fromServerValue("twoMonth"))
        assertEquals(AppActorPackageType.TwoMonth, AppActorPackageType.fromServerValue("two_month"))
        assertEquals(AppActorPackageType.Consumable, AppActorPackageType.fromServerValue("consumable"))
        assertEquals(AppActorPackageType.Custom, AppActorPackageType.fromServerValue("not_real"))
    }

    @Test
    fun `package identifier uses semantic package key when custom identifier is missing`() {
        val defaultPackage = AppActorPackage(
            id = "pkg_123e4567-e89b-12d3-a456-426614174000",
            packageType = AppActorPackageType.Monthly,
            store = AppActorStore.PlayStore,
            productId = "premium_monthly",
        )
        val customPackage = AppActorPackage(
            id = "pkg_custom",
            packageType = AppActorPackageType.Custom,
            customTypeIdentifier = "hero_offer",
            store = AppActorStore.PlayStore,
            productId = "premium_custom",
        )

        assertEquals("monthly", defaultPackage.identifier)
        assertEquals("hero_offer", customPackage.identifier)
        assertNull(defaultPackage.lookupKey)
        assertNull(customPackage.lookupKey)
    }

    @Test
    fun `offering packageForLookupKey uses strict exact match and never falls back`() {
        val monthly = AppActorPackage(
            id = "pkg_uuid_monthly",
            packageType = AppActorPackageType.Monthly,
            store = AppActorStore.PlayStore,
            productId = "com.appactor.pro.monthly",
            lookupKey = "pro_monthly",
        )
        val custom = AppActorPackage(
            id = "pkg_uuid_custom",
            packageType = AppActorPackageType.Custom,
            customTypeIdentifier = "hero_custom",
            store = AppActorStore.PlayStore,
            productId = "com.appactor.pro.custom",
            lookupKey = null,
        )
        val blankKeyPackage = AppActorPackage(
            id = "pkg_uuid_blank",
            packageType = AppActorPackageType.Annual,
            store = AppActorStore.PlayStore,
            productId = "com.appactor.pro.annual",
            lookupKey = "   ",
        )
        val offering = AppActorOffering(
            id = "off_main",
            lookupKey = "main",
            packages = listOf(monthly, custom, blankKeyPackage),
        )

        assertEquals(monthly, offering.packageForLookupKey("pro_monthly"))
        // Blank, empty, padded, or unmatched keys must never match or fall back to another package.
        assertNull(offering.packageForLookupKey(""))
        assertNull(offering.packageForLookupKey("   "))
        assertNull(offering.packageForLookupKey(" pro_monthly "))
        assertNull(offering.packageForLookupKey("PRO_MONTHLY"))
        assertNull(offering.packageForLookupKey("missing_key"))
        // Must never fall back to id, identifier, packageType, customTypeIdentifier, or productId.
        assertNull(offering.packageForLookupKey("pkg_uuid_monthly"))
        assertNull(offering.packageForLookupKey("pkg_uuid_custom"))
        assertNull(offering.packageForLookupKey("monthly"))
        assertNull(offering.packageForLookupKey("hero_custom"))
        assertNull(offering.packageForLookupKey("com.appactor.pro.monthly"))
        assertNull(offering.packageForLookupKey("annual"))
    }

    @Test
    fun `customer info exposes active entitlement helpers`() {
        val active = AppActorEntitlementInfo(identifier = "premium", isActive = true)
        val inactive = AppActorEntitlementInfo(identifier = "pro", isActive = false)
        val customerInfo = AppActorCustomerInfo(
            entitlements = mapOf(
                "premium" to active,
                "pro" to inactive,
            )
        )

        assertEquals(setOf("premium"), customerInfo.activeEntitlementKeys)
        assertTrue(customerInfo.hasActiveEntitlement("premium"))
        assertFalse(customerInfo.hasActiveEntitlement("pro"))
    }

    @Test
    fun `subscription status exposes entitlement state`() {
        assertTrue(AppActorSubscriptionStatus.Active.isEntitled)
        assertTrue(AppActorSubscriptionStatus.GracePeriod.isEntitled)
        assertFalse(AppActorSubscriptionStatus.Expired.isEntitled)
    }
}
