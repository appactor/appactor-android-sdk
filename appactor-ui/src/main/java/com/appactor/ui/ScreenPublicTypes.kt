package com.appactor.ui

import com.appactor.android.models.AppActorAttributeValue
import java.util.Objects

/**
 * Target backend environment override for [AppActorUI] screen resolution and telemetry.
 */
public enum class ScreenEnvironment {
    /** Production screen delivery and telemetry environment. */
    PRODUCTION,
    /** Sandbox screen delivery and telemetry environment. */
    SANDBOX,
}

/**
 * Typed error returned by [AppActorUI] operations.
 */
public sealed interface ScreenError {
    /** `AppActor.configure` has not been called yet. */
    public data object NotConfigured : ScreenError

    /** The operation exceeded its deadline before completing. */
    public data object Timeout : ScreenError

    /** Presentation was intentionally skipped (for example, unmatched rules or frequency cap). */
    public class Skipped(public val reason: String) : ScreenError {
        override fun equals(other: Any?): Boolean = other is Skipped && reason == other.reason
        override fun hashCode(): Int = reason.hashCode()
        override fun toString(): String = "Skipped(reason=$reason)"
    }

    /** Another screen presentation is already active. */
    public data object AlreadyPresented : ScreenError

    /** The supplied [android.app.Activity] is finishing or destroyed. */
    public data object NoPresenter : ScreenError

    /** An unexpected network, verification, decoding, or launch failure occurred. */
    public class Failed(public val message: String) : ScreenError {
        override fun equals(other: Any?): Boolean = other is Failed && message == other.message
        override fun hashCode(): Int = message.hashCode()
        override fun toString(): String = "Failed(message=$message)"
    }
}

/**
 * Typed outcome returned by [AppActorUI] preload and presentation calls.
 */
public sealed interface ScreenOperationResult<out T> {
    /** Operation succeeded with [value]. */
    public class Success<out T>(public val value: T) : ScreenOperationResult<T> {
        override fun equals(other: Any?): Boolean = other is Success<*> && value == other.value
        override fun hashCode(): Int = value?.hashCode() ?: 0
        override fun toString(): String = "Success(value=$value)"
    }

    /** Operation failed with typed [error]. */
    public class Failure(public val error: ScreenError) : ScreenOperationResult<Nothing> {
        override fun equals(other: Any?): Boolean = other is Failure && error == other.error
        override fun hashCode(): Int = error.hashCode()
        override fun toString(): String = "Failure(error=$error)"
    }
}

/**
 * Lifecycle, commerce, and action events emitted during a presented screen session.
 */
public sealed interface ScreenEvent {
    /** Emitted when the screen becomes visible for the first time. */
    public data object Presented : ScreenEvent

    /** Non-empty form answers delivered only to the host immediately before [Dismissed]. */
    public data class AnswersCollected(public val answers: Map<String, AppActorAttributeValue>) : ScreenEvent {
        override fun toString(): String = "AnswersCollected(redacted)"
    }

    /** Emitted when the screen session closes. */
    public data object Dismissed : ScreenEvent

    /** Emitted with the outcome of a store purchase initiated from the screen. */
    public class Purchase(public val outcome: ScreenPurchaseOutcome) : ScreenEvent {
        override fun equals(other: Any?): Boolean = other is Purchase && outcome == other.outcome
        override fun hashCode(): Int = outcome.hashCode()
        override fun toString(): String = "Purchase(outcome=$outcome)"
    }

    /** Emitted with the outcome of a restore-purchases action initiated from the screen. */
    public class Restore(public val outcome: ScreenRestoreOutcome) : ScreenEvent {
        override fun equals(other: Any?): Boolean = other is Restore && outcome == other.outcome
        override fun hashCode(): Int = outcome.hashCode()
        override fun toString(): String = "Restore(outcome=$outcome)"
    }

    /** Emitted when a screen control triggers a custom action with no registered [AppActorUI.registerScreenAction] handler. */
    public class CustomAction(
        public val name: String,
        public val payload: String? = null,
    ) : ScreenEvent {
        override fun equals(other: Any?): Boolean =
            other is CustomAction && name == other.name && payload == other.payload

        override fun hashCode(): Int = 31 * name.hashCode() + (payload?.hashCode() ?: 0)
        override fun toString(): String = "CustomAction(name=$name, payload=$payload)"
    }

    /** Emitted when a host custom action completes with an optional result [value]. */
    public class CustomActionCompleted(
        public val name: String,
        public val value: String? = null,
    ) : ScreenEvent {
        override fun equals(other: Any?): Boolean =
            other is CustomActionCompleted && name == other.name && value == other.value

        override fun hashCode(): Int = 31 * name.hashCode() + (value?.hashCode() ?: 0)
        override fun toString(): String = "CustomActionCompleted(name=$name, value=$value)"
    }

    /** Emitted when a host custom action fails, times out, or cannot run. */
    public class CustomActionFailed(
        public val name: String,
        public val message: String? = null,
    ) : ScreenEvent {
        override fun equals(other: Any?): Boolean =
            other is CustomActionFailed && name == other.name && message == other.message

        override fun hashCode(): Int = 31 * name.hashCode() + (message?.hashCode() ?: 0)
        override fun toString(): String = "CustomActionFailed(name=$name, message=$message)"
    }

    /** Emitted when a screen requests transitioning to another host-managed [flowId]. */
    public class FlowRequested(public val flowId: String) : ScreenEvent {
        override fun equals(other: Any?): Boolean = other is FlowRequested && flowId == other.flowId
        override fun hashCode(): Int = flowId.hashCode()
        override fun toString(): String = "FlowRequested(flowId=$flowId)"
    }

    /** Emitted when a screen requests opening offer-code redemption UI. */
    public data object OfferCodeRedemptionRequested : ScreenEvent

    /** Emitted when a screen requests opening subscription management UI. */
    public data object ManageSubscriptionsRequested : ScreenEvent
}

/**
 * Distinct outcome of a store purchase initiated from a presented screen.
 */
public sealed interface ScreenPurchaseOutcome {
    /** Package lookup key, or null if checkout failed before a package was selected. */
    public val packageKey: String?
    public val productId: String?

    /** Google Play order ID when available. A purchase token is never used here. */
    public val transactionId: String? get() = null

    /** Null without customer info. An empty set means the customer has no active entitlements. */
    public val activeEntitlementKeys: Set<String>? get() = null
    public val code: String? get() = null
    public val message: String? get() = null

    /** Purchase completed and verified with the current [activeEntitlementKeys]. */
    public class Success(
        override val packageKey: String,
        override val productId: String?,
        override val transactionId: String? = null,
        override val activeEntitlementKeys: Set<String> = emptySet(),
    ) : ScreenPurchaseOutcome {
        override fun equals(other: Any?): Boolean =
            other is Success && packageKey == other.packageKey && productId == other.productId &&
                transactionId == other.transactionId && activeEntitlementKeys == other.activeEntitlementKeys

        override fun hashCode(): Int = Objects.hash(packageKey, productId, transactionId, activeEntitlementKeys)
        override fun toString(): String =
            "Success(packageKey=$packageKey, productId=$productId, transactionId=$transactionId, " +
                "activeEntitlementKeys=$activeEntitlementKeys)"
    }

    /** Store checkout succeeded, and receipt verification is queued for retry. */
    public class Queued(
        override val packageKey: String,
        override val productId: String?,
        override val transactionId: String? = null,
        override val activeEntitlementKeys: Set<String>? = null,
    ) : ScreenPurchaseOutcome {
        override fun equals(other: Any?): Boolean =
            other is Queued && packageKey == other.packageKey && productId == other.productId &&
                transactionId == other.transactionId && activeEntitlementKeys == other.activeEntitlementKeys

        override fun hashCode(): Int = Objects.hash(packageKey, productId, transactionId, activeEntitlementKeys)
        override fun toString(): String =
            "Queued(packageKey=$packageKey, productId=$productId, transactionId=$transactionId, " +
                "activeEntitlementKeys=$activeEntitlementKeys)"
    }

    /** Purchase is awaiting deferred approval from the store. */
    public class Pending(
        override val packageKey: String,
        override val productId: String?,
    ) : ScreenPurchaseOutcome {
        override fun equals(other: Any?): Boolean =
            other is Pending && packageKey == other.packageKey && productId == other.productId

        override fun hashCode(): Int = Objects.hash(packageKey, productId)
        override fun toString(): String = "Pending(packageKey=$packageKey, productId=$productId)"
    }

    /** User cancelled checkout or dismissed a price-change confirmation dialog. */
    public class Cancelled(
        override val packageKey: String,
        override val productId: String?,
    ) : ScreenPurchaseOutcome {
        override fun equals(other: Any?): Boolean =
            other is Cancelled && packageKey == other.packageKey && productId == other.productId

        override fun hashCode(): Int = Objects.hash(packageKey, productId)
        override fun toString(): String = "Cancelled(packageKey=$packageKey, productId=$productId)"
    }

    /** Checkout or verification failed with a displayable [message] and optional [code]. */
    public class Failed(
        override val packageKey: String?,
        override val productId: String?,
        override val message: String,
        override val code: String? = null,
    ) : ScreenPurchaseOutcome {
        override fun equals(other: Any?): Boolean =
            other is Failed && packageKey == other.packageKey && productId == other.productId &&
                message == other.message && code == other.code

        override fun hashCode(): Int = Objects.hash(packageKey, productId, message, code)
        override fun toString(): String =
            "Failed(packageKey=$packageKey, productId=$productId, message=$message, code=$code)"
    }
}

/**
 * Outcome returned by a restore-purchases action via `AppActor.restorePurchases()`.
 */
public sealed interface ScreenRestoreOutcome {
    /** Restore completed with the current [activeEntitlementKeys]. */
    public class Success(
        public val activeEntitlementKeys: Set<String> = emptySet(),
    ) : ScreenRestoreOutcome {
        override fun equals(other: Any?): Boolean =
            other is Success && activeEntitlementKeys == other.activeEntitlementKeys

        override fun hashCode(): Int = activeEntitlementKeys.hashCode()
        override fun toString(): String = "Success(activeEntitlementKeys=$activeEntitlementKeys)"
    }

    /** Restore failed with a displayable [message] and optional [code]. */
    public class Failed(
        public val message: String,
        public val code: String? = null,
    ) : ScreenRestoreOutcome {
        override fun equals(other: Any?): Boolean =
            other is Failed && message == other.message && code == other.code

        override fun hashCode(): Int = Objects.hash(message, code)
        override fun toString(): String = "Failed(message=$message, code=$code)"
    }
}

/**
 * Metadata delivered to host-registered custom action and URL handlers.
 */
public class ScreenActionContext(
    public val name: String,
    public val screenId: String? = null,
    public val payload: String? = null,
    public val params: Map<String, AppActorAttributeValue> = emptyMap(),
    public val answers: Map<String, AppActorAttributeValue> = emptyMap(),
) {
    // Retain the original JVM constructor and Kotlin default-argument entry point.
    public constructor(name: String, screenId: String? = null, payload: String? = null) :
        this(name, screenId, payload, emptyMap(), emptyMap())

    override fun equals(other: Any?): Boolean =
        other is ScreenActionContext &&
            name == other.name &&
            screenId == other.screenId &&
            payload == other.payload &&
            params == other.params &&
            answers == other.answers

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + (screenId?.hashCode() ?: 0)
        result = 31 * result + (payload?.hashCode() ?: 0)
        result = 31 * result + params.hashCode()
        return 31 * result + answers.hashCode()
    }

    override fun toString(): String =
        "ScreenActionContext(name=$name, screenId=$screenId, payload=$payload)"
}

/**
 * Outcome returned by a host handler registered via [AppActorUI.registerScreenAction].
 */
public sealed interface ScreenCustomActionResult {
    /** Action completed with an optional result [value]. */
    public class Completed(public val value: String? = null) : ScreenCustomActionResult {
        override fun equals(other: Any?): Boolean = other is Completed && value == other.value
        override fun hashCode(): Int = value?.hashCode() ?: 0
        override fun toString(): String = "Completed(value=$value)"
    }

    /** User cancelled the action before completion. */
    public data object Cancelled : ScreenCustomActionResult

    /** Action failed with an optional [message]. */
    public class Failed(public val message: String? = null) : ScreenCustomActionResult {
        override fun equals(other: Any?): Boolean = other is Failed && message == other.message
        override fun hashCode(): Int = message?.hashCode() ?: 0
        override fun toString(): String = "Failed(message=$message)"
    }

    /** Handler chose not to act on the invocation. */
    public data object Ignored : ScreenCustomActionResult

    /** Action was denied by the user or host policy. */
    public data object Denied : ScreenCustomActionResult

    /** Action is restricted by device or account policy. */
    public data object Restricted : ScreenCustomActionResult

    /** Required capability or service is unavailable on this device. */
    public data object Unavailable : ScreenCustomActionResult
}

/**
 * Host callback for named custom screen actions; runs under a 15-second timeout with
 * stale-result suppression.
 */
public fun interface ScreenCustomActionHandler {
    /** Executes the custom action described by [context] and returns its [ScreenCustomActionResult]. */
    public suspend fun handle(context: ScreenActionContext): ScreenCustomActionResult
}

/**
 * Host callback for external HTTPS URLs and deep-link/OAuth handoffs, excluded from the
 * 15-second custom action timeout.
 */
public fun interface ScreenUrlOpener {
    /** Attempts to open [url] (with [isDeepLink] distinguishing app links) and returns `true` if handled. */
    public suspend fun open(
        url: String,
        isDeepLink: Boolean,
        context: ScreenActionContext,
    ): Boolean
}

internal fun com.appactor.screens.ScreenError.toPublicError(): ScreenError = when (this) {
    com.appactor.screens.ScreenError.NotConfigured -> ScreenError.NotConfigured
    com.appactor.screens.ScreenError.Timeout -> ScreenError.Timeout
    is com.appactor.screens.ScreenError.Skipped -> ScreenError.Skipped(reason)
    com.appactor.screens.ScreenError.AlreadyPresented -> ScreenError.AlreadyPresented
    com.appactor.screens.ScreenError.NoPresenter -> ScreenError.NoPresenter
    is com.appactor.screens.ScreenError.Failed -> ScreenError.Failed(reason)
}
