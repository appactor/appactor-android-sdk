package com.appactor.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.annotation.RestrictTo
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.appactor.android.api.AppActor
import com.appactor.android.models.AppActorAttributeValue
import com.appactor.android.spi.AppActorScreensResetListener
import com.appactor.android.spi.AppActorScreensRuntimeSnapshot
import com.appactor.android.spi.AppActorScreensSpi
import com.appactor.android.spi.InternalAppActorScreensApi
import com.appactor.screens.FlowStateStore
import com.appactor.screens.PreparedPresentation
import com.appactor.screens.PresentationCoordinator
import com.appactor.screens.ResolvedFlow
import com.appactor.screens.ResolvedFlowDecoder
import com.appactor.screens.ScreenEnvironment as InternalScreenEnvironment
import com.appactor.screens.ScreenLocaleResolver
import com.appactor.screens.ScreenNode
import com.appactor.screens.ScreenOperationResult as InternalScreenOperationResult
import com.appactor.screens.ScreenRepository
import com.appactor.screens.ScreenTelemetryQueue
import com.appactor.screens.ScreenTextDirection
import com.appactor.screens.StoreWords
import com.appactor.screens.currentValidManifest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import okhttp3.OkHttpClient
import java.net.URI
import java.net.URLDecoder
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Internal runtime configuration backing [AppActorUI].
 */
internal class ScreenRuntimeConfiguration(
    val environment: ScreenEnvironment? = null,
    val appId: String? = null,
    val coldStartDeadlineMs: Long = ScreenRepository.DEFAULT_COLD_START_DEADLINE_MS,
    val okHttpClient: OkHttpClient? = null,
    val allowInsecureLocalhost: Boolean = false,
    val fallbackScreens: Map<String, ByteArray> = emptyMap(),
    val autoWarmIdlePlacements: Boolean = true,
    val version: Long = 0L,
)

/**
 * Internal action routing hook for dispatching screen actions.
 */
internal fun interface ScreenActionRouter {
    suspend fun dispatch(action: JsonObject, sourceNodeId: String?)
}

/**
 * Internal cross-platform plugin bridge handle for an active presented screen session.
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public class ScreenPluginPresentationHandle internal constructor(
    internal val session: ScreenPresentationSession,
) {
    /** Stable identifier for this presentation session. */
    public val id: String
        get() = session.presentationId

    /** `true` after this presentation has been dismissed or finished. */
    public val isDismissed: Boolean
        get() = session.isDismissed

    /** Requests dismissal of this screen; safe to call repeatedly. */
    public fun dismiss() {
        session.dismiss()
    }
}

/**
 * Public entry point for rendering verified AppActor screens and placements with Jetpack Compose.
 */
@OptIn(InternalAppActorScreensApi::class)
public object AppActorUI {
    internal const val EXTRA_PRESENTATION_ID: String = "com.appactor.ui.extra.PRESENTATION_ID"

    private data class RuntimeKey(
        val apiKey: String,
        val baseUrl: String,
        val environment: InternalScreenEnvironment,
        val sessionId: Long,
        val appId: String?,
        val coldStartDeadlineMs: Long,
        val allowInsecureLocalhost: Boolean,
        val configVersion: Long,
    )

    private class RuntimeHolder(
        val key: RuntimeKey,
        val repository: ScreenRepository,
        val telemetryQueue: ScreenTelemetryQueue,
        val coordinator: PresentationCoordinator,
        val flushController: ScreenTelemetryFlushController,
    ) {
        fun close() {
            repository.backgroundScope.cancel()
            flushController.close()
            telemetryQueue.close()
        }
    }

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var configuration: ScreenRuntimeConfiguration = ScreenRuntimeConfiguration()

    private val configVersionCounter = AtomicLong(0L)
    private val runtimeLock = Any()
    @Volatile
    private var runtimeHolder: RuntimeHolder? = null
    private val resetRegistered = AtomicBoolean(false)
    private val preloadScheduler = ScreenPreloadScheduler()
    internal val actionRegistry: ScreenActionRegistry = ScreenActionRegistry()

    /**
     * Global listener receiving `(placementKey, event)` for every presented or embedded screen.
     * `placementKey` is `null` for preview/local sessions. Preserved across [configure] calls.
     */
    @Volatile
    public var onEvent: ((placementKey: String?, event: ScreenEvent) -> Unit)? = null

    /** `true` while any presented or embedded screen session is active. */
    public val isPresenting: Boolean
        get() = ScreenPresentationSessionRegistry.hasActiveSessions()

    /** Dismisses all active presented or embedded screen sessions; safe to call repeatedly. */
    public fun dismiss() {
        ScreenPresentationSessionRegistry.dismissAll()
    }

    // Keep strong reference because AppActor stores reset listeners via WeakReference.
    private val resetListener = AppActorScreensResetListener { resetApiKey ->
        preloadScheduler.cancelAll()
        val previous = synchronized(runtimeLock) {
            if (runtimeHolder?.key?.apiKey == resetApiKey) {
                runtimeHolder.also { runtimeHolder = null }
            } else {
                null
            }
        }
        previous?.close()
        withContext(Dispatchers.Main.immediate) {
            ScreenPresentationSessionRegistry.dismissForApiKey(resetApiKey)
        }
    }

    /**
     * Applies optional overrides for screen resolution and offline fallbacks after
     * `AppActor.configure(context, apiKey)`. Safe to call from any thread; resets cached runtime state.
     *
     * @param environment Optional backend environment override; when `null`, inherits the active
     *   `AppActor` environment.
     * @param appId Optional application identifier override sent when resolving screens. Verifying
     *   registered offline [fallbackScreens] requires a non-empty `appId`; otherwise registered
     *   fallbacks cannot activate.
     * @param fallbackScreens Signed offline fallback payloads keyed by placement key (defensively copied).
     */
    public fun configure(
        environment: ScreenEnvironment? = null,
        appId: String? = null,
        fallbackScreens: Map<String, ByteArray> = emptyMap(),
    ) {
        ensureResetListenerRegistered()
        val copiedFallbacks = copyFallbackScreens(fallbackScreens)
        val normalizedAppId = appId?.trim()?.takeIf { it.isNotEmpty() }
        val current = configuration
        val config = ScreenRuntimeConfiguration(
            environment = environment,
            appId = normalizedAppId,
            coldStartDeadlineMs = current.coldStartDeadlineMs,
            okHttpClient = current.okHttpClient,
            allowInsecureLocalhost = current.allowInsecureLocalhost,
            fallbackScreens = copiedFallbacks,
            autoWarmIdlePlacements = true,
            version = configVersionCounter.incrementAndGet(),
        )
        configuration = config
        resetRuntimeHolder()

        val context = AppActorScreensSpi.applicationContext() ?: return
        preloadScheduler.scope.launch {
            val snapshot = AppActorScreensSpi.runtimeSnapshot() ?: return@launch
            synchronized(runtimeLock) {
                if (configuration !== config || snapshot.operationEpoch != AppActorScreensSpi.operationEpoch) return@launch
                runtimeFor(context, snapshot)
            }
        }
    }

    internal fun configureForTesting(
        context: Context,
        appId: String? = null,
        coldStartDeadlineMs: Long = ScreenRepository.DEFAULT_COLD_START_DEADLINE_MS,
        okHttpClient: OkHttpClient? = null,
        allowInsecureLocalhost: Boolean = false,
        fallbackScreens: Map<String, ByteArray> = emptyMap(),
    ) {
        ensureResetListenerRegistered()
        this.appContext = context.applicationContext
        this.configuration = ScreenRuntimeConfiguration(
            appId = appId?.trim()?.takeIf { it.isNotEmpty() },
            coldStartDeadlineMs = coldStartDeadlineMs,
            okHttpClient = okHttpClient,
            allowInsecureLocalhost = allowInsecureLocalhost,
            fallbackScreens = copyFallbackScreens(fallbackScreens),
            autoWarmIdlePlacements = false,
            version = configVersionCounter.incrementAndGet(),
        )
        ScreenImageLoader.configure(allowInsecureLocalhost)
        ScreenVideoCache.configure(allowInsecureLocalhost)
        resetRuntimeHolder()
    }

    internal fun resetForTesting() {
        appContext = null
        configuration = ScreenRuntimeConfiguration(
            autoWarmIdlePlacements = false,
            version = configVersionCounter.incrementAndGet(),
        )
        ScreenImageLoader.configure(allowInsecureLocalhost = false)
        ScreenVideoCache.configure(allowInsecureLocalhost = false)
        resetRuntimeHolder()
        actionRegistry.clearAll()
        onEvent = null
        ScreenPresentationSessionRegistry.clearAll()
    }

    internal fun repositoryForTesting(context: Context): ScreenRepository? {
        val snapshot = AppActorScreensSpi.runtimeSnapshot() ?: return null
        return runtimeFor(context.applicationContext, snapshot).repository
    }

    internal fun allowInsecureLocalhost(): Boolean = configuration.allowInsecureLocalhost

    /**
     * Registers a host [handler] for custom screen actions matching [name]. Returns an [AutoCloseable]
     * that unregisters it; handlers run under a 15-second timeout and stale results are suppressed.
     */
    public fun registerScreenAction(
        name: String,
        handler: ScreenCustomActionHandler,
    ): AutoCloseable = actionRegistry.registerCustomAction(name, handler)

    internal fun unregisterScreenAction(name: String) {
        actionRegistry.unregisterCustomAction(name)
    }

    /**
     * Registers a host [opener] for external HTTPS URLs and deep-link/OAuth handoffs. Returns an
     * [AutoCloseable] that clears it; excluded from the 15-second custom action timeout.
     */
    public fun registerUrlOpener(
        opener: ScreenUrlOpener?,
    ): AutoCloseable = actionRegistry.registerUrlOpener(opener)

    /**
     * Prefetches the verified placement decision and screen pack for [placementKey] using current
     * device locale, country, and app version metadata; does not present UI or record impressions.
     *
     * @param placementKey Placement identifier configured in AppActor.
     * @param attributes Optional targeting attributes for rule evaluation.
     * @param timeoutMs Optional deadline in milliseconds; defaults to the configured cold-start timeout.
     * @return [ScreenOperationResult.Success] when ready, or a typed [ScreenError] failure.
     */
    public suspend fun preloadPlacement(
        placementKey: String,
        attributes: Map<String, AppActorAttributeValue> = emptyMap(),
        timeoutMs: Long? = null,
    ): ScreenOperationResult<Unit> {
        ensureResetListenerRegistered()
        val context = appContext
            ?: AppActorScreensSpi.applicationContext()
            ?: return ScreenOperationResult.Failure(ScreenError.NotConfigured)
        val snapshot = AppActorScreensSpi.runtimeSnapshot()
            ?: return ScreenOperationResult.Failure(ScreenError.NotConfigured)
        val runtime = runtimeFor(context, snapshot)
        val device = DeviceContextProvider.read(context)
        val allowInsecure = configuration.allowInsecureLocalhost
        val canResumeBackground = configuration.autoWarmIdlePlacements
        val bgTask = idleBackgroundTaskIfEnabled(context)
        val startNanos = System.nanoTime()
        val opToken = preloadScheduler.beginHighPriorityOperation()
        var handedOff = false
        return try {
            when (
                val result = runtime.coordinator.preloadPlacement(
                    placementKey = placementKey,
                    preferredLocales = device.preferredLocales,
                    attributes = attributes.toJsonPrimitives(),
                    country = device.country,
                    appVersion = device.appVersion,
                    timeoutMs = timeoutMs ?: configuration.coldStartDeadlineMs,
                )
            ) {
                is InternalScreenOperationResult.Success -> {
                    val elapsedMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)
                    val remainingBudgetMs = if (timeoutMs != null) {
                        (timeoutMs - elapsedMs).coerceAtLeast(0L)
                    } else {
                        ScreenMediaPreloader.DEFAULT_WARMUP_BUDGET_MS
                    }
                    val manifestGeneration = result.value.manifestGeneration
                        ?: runtime.coordinator.cachedManifestPlacementKeysAsync()?.first
                    val continuationJob = ScreenMediaPreloader.warmPriorityFlow(
                        packBytes = result.value.jsonBytes,
                        imageLoader = ScreenImageLoader.shared(context, allowInsecure),
                        videoCache = ScreenVideoCache.shared(context, allowInsecure),
                        reduceMotion = isReduceMotionEnabled(context),
                        allowInsecureLocalhost = allowInsecure,
                        budgetMs = remainingBudgetMs,
                        continuationScope = preloadScheduler.scope,
                        onContinuationStarted = { job -> preloadScheduler.trackHighPriorityJob(opToken, job) },
                    )
                    handedOff = true
                    preloadScheduler.finishHighPriorityOperation(
                        token = opToken,
                        continuationJob = continuationJob,
                        warmedPlacementKey = if (remainingBudgetMs > 0L) placementKey else null,
                        manifestGeneration = manifestGeneration,
                        scheduleBackgroundWhenIdle = canResumeBackground,
                        backgroundTask = bgTask,
                    )
                    ScreenOperationResult.Success(Unit)
                }
                is InternalScreenOperationResult.Failure -> ScreenOperationResult.Failure(result.error.toPublicError())
            }
        } finally {
            if (!handedOff) {
                preloadScheduler.cancelHighPriorityOperation(
                    opToken,
                    scheduleBackgroundWhenIdle = canResumeBackground,
                    backgroundTask = bgTask,
                )
            }
        }
    }

    internal suspend fun preparePlacementSession(
        context: Context,
        placementKey: String,
        attributes: Map<String, AppActorAttributeValue> = emptyMap(),
        timeoutMs: Long? = null,
        dismissOnPurchase: Boolean = true,
        onEvent: ((ScreenEvent) -> Unit)? = null,
    ): ScreenOperationResult<ScreenPresentationSession> {
        val startedAt = System.nanoTime()
        ensureResetListenerRegistered()
        val resolvedContext = appContext
            ?: AppActorScreensSpi.applicationContext()
            ?: context.applicationContext
        val snapshot = AppActorScreensSpi.runtimeSnapshot()
            ?: return ScreenOperationResult.Failure(ScreenError.NotConfigured)
        val runtime = runtimeFor(resolvedContext, snapshot)
        val device = DeviceContextProvider.read(resolvedContext)
        val canResumeBackground = configuration.autoWarmIdlePlacements
        val bgTask = idleBackgroundTaskIfEnabled(resolvedContext)
        val opToken = preloadScheduler.beginHighPriorityOperation()
        var handedToSession = false
        var preparedToRelease: PreparedPresentation? = null
        try {
            val prepared = when (
                val result = runtime.coordinator.presentPlacement(
                    placementKey = placementKey,
                    preferredLocales = device.preferredLocales,
                    attributes = attributes.toJsonPrimitives(),
                    country = device.country,
                    appVersion = device.appVersion,
                    timeoutMs = timeoutMs ?: configuration.coldStartDeadlineMs,
                )
            ) {
                is InternalScreenOperationResult.Success -> result.value
                is InternalScreenOperationResult.Failure -> return ScreenOperationResult.Failure(result.error.toPublicError())
            }
            preparedToRelease = prepared

            val flow = try {
                withContext(Dispatchers.IO) {
                    ResolvedFlowDecoder.decode(prepared.pack.jsonBytes)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                return ScreenOperationResult.Failure(
                    ScreenError.Failed("Failed to decode flow JSON: ${error.message}"),
                )
            }

            if (!isCurrent(runtime, snapshot)) return staleOperation()
            val warmupJob = warmForPresentation(
                resolvedContext, flow, opToken, startedAt, timeoutMs,
            )

            val manifestGeneration = prepared.pack.manifestGeneration
                ?: runtime.coordinator.cachedManifestPlacementKeysAsync()?.first
            val userContext = buildUserConditionContext(
                device = device,
                snapshot = snapshot,
                placementAttributes = attributes,
            )
            val session = ScreenPresentationSession(
                presentationId = prepared.presentationId,
                flow = flow,
                prepared = prepared,
                ownerApiKey = snapshot.apiKey,
                userContextProvider = { userContext },
                checkoutGateway = LiveAppActorCheckoutGateway,
                onEvent = onEvent,
                placementKey = placementKey,
                dismissOnPurchase = dismissOnPurchase,
            ).also { created ->
                created.onTerminalCleanup = {
                    preloadScheduler.cancelHighPriorityOperation(
                        opToken,
                        scheduleBackgroundWhenIdle = canResumeBackground,
                        backgroundTask = bgTask,
                    )
                }
                val cached = LiveAppActorCheckoutGateway.mapCachedOfferings(null, language = flow.language)
                if (cached.isNotEmpty()) {
                    created.seedResolvedPackages(null, cached)
                }
            }
            synchronized(runtimeLock) {
                if (!isCurrent(runtime, snapshot)) return staleOperation()
                ScreenPresentationSessionRegistry.put(session)
            }
            preparedToRelease = null
            handedToSession = true
            preloadScheduler.finishHighPriorityOperation(
                token = opToken,
                continuationJob = warmupJob,
                warmedPlacementKey = placementKey,
                manifestGeneration = manifestGeneration,
                scheduleBackgroundWhenIdle = canResumeBackground,
                backgroundTask = bgTask,
            )
            return ScreenOperationResult.Success(session)
        } finally {
            if (!handedToSession) {
                preparedToRelease?.cancel()
                preloadScheduler.cancelHighPriorityOperation(
                    opToken,
                    scheduleBackgroundWhenIdle = canResumeBackground,
                    backgroundTask = bgTask,
                )
            }
        }
    }

    /**
     * Internal plugin bridge entry point presenting [placementKey] and returning a handle for
     * cross-platform wrappers. Hidden from the public API signature.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    public suspend fun presentPlacementForPlugin(
        activity: Activity,
        placementKey: String,
        attributes: Map<String, AppActorAttributeValue> = emptyMap(),
        timeoutMs: Long? = null,
        dismissOnPurchase: Boolean = false,
        onEvent: ((ScreenEvent) -> Unit)? = null,
    ): ScreenOperationResult<ScreenPluginPresentationHandle> {
        if (!isActivityPresenterReady(activity)) {
            return ScreenOperationResult.Failure(ScreenError.NoPresenter)
        }
        val session = when (
            val prepared = preparePlacementSession(
                context = activity.applicationContext,
                placementKey = placementKey,
                attributes = attributes,
                timeoutMs = timeoutMs,
                dismissOnPurchase = dismissOnPurchase,
                onEvent = onEvent,
            )
        ) {
            is ScreenOperationResult.Success -> prepared.value
            is ScreenOperationResult.Failure -> return prepared
        }
        return synchronized(runtimeLock) {
            if (session.isDismissed || ScreenPresentationSessionRegistry.get(session.presentationId) !== session) {
                return staleOperation()
            }
            launchScreenActivity(activity, session)
        }
    }

    /**
     * Evaluates, downloads, verifies, and presents [placementKey] in a modal screen activity.
     * Safe to invoke from any coroutine context; returns typed [ScreenError] values (such as
     * [ScreenError.NotConfigured], [ScreenError.NoPresenter], [ScreenError.AlreadyPresented],
     * [ScreenError.Timeout], or [ScreenError.Skipped]) without throwing on expected failures.
     *
     * @param activity Active host [Activity] used to launch the modal screen.
     * @param placementKey Placement identifier configured in AppActor.
     * @param attributes Optional targeting attributes for rule evaluation.
     * @param timeoutMs Optional deadline in milliseconds; defaults to the configured cold-start timeout.
     * @param dismissOnPurchase Automatically dismisses the screen after a successful or queued
     *   purchase, or after a restore that returns active entitlements. Defaults to `true`.
     * @param onEvent Optional callback receiving lifecycle, commerce, and action [ScreenEvent] updates.
     */
    public suspend fun presentPlacement(
        activity: Activity,
        placementKey: String,
        attributes: Map<String, AppActorAttributeValue> = emptyMap(),
        timeoutMs: Long? = null,
        dismissOnPurchase: Boolean = true,
        onEvent: ((ScreenEvent) -> Unit)? = null,
    ): ScreenOperationResult<Unit> = when (
        val result = presentPlacementForPlugin(
            activity = activity,
            placementKey = placementKey,
            attributes = attributes,
            timeoutMs = timeoutMs,
            dismissOnPurchase = dismissOnPurchase,
            onEvent = onEvent,
        )
    ) {
        is ScreenOperationResult.Success -> ScreenOperationResult.Success(Unit)
        is ScreenOperationResult.Failure -> result
    }

    /**
     * Presents [placementKey] only when [requiredEntitlement] is not currently active.
     *
     * When [requiredEntitlement] is not active in the cached customer info and the SDK is
     * configured, performs a single best-effort `AppActor.getCustomerInfo()` refresh before
     * deciding so purchases made outside the device (for example on the web) skip the paywall.
     * Returns `ScreenOperationResult.Failure(ScreenError.NoPresenter)` before refreshing when
     * [activity] is finishing or destroyed, and
     * `ScreenOperationResult.Failure(ScreenError.Skipped("entitlement_active"))` without fetching
     * or presenting the screen when the entitlement is active.
     */
    public suspend fun presentPlacementIfNeeded(
        activity: Activity,
        placementKey: String,
        requiredEntitlement: String,
        attributes: Map<String, AppActorAttributeValue> = emptyMap(),
        timeoutMs: Long? = null,
        dismissOnPurchase: Boolean = true,
        onEvent: ((ScreenEvent) -> Unit)? = null,
    ): ScreenOperationResult<Unit> {
        if (activity.isFinishing || activity.isDestroyed) {
            return ScreenOperationResult.Failure(ScreenError.NoPresenter)
        }
        var customerInfo = AppActor.customerInfo
        if (!customerInfo.hasActiveEntitlement(requiredEntitlement) &&
            AppActorScreensSpi.runtimeSnapshot() != null
        ) {
            val refreshed = try {
                AppActor.getCustomerInfo()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
            if (refreshed != null) {
                customerInfo = refreshed
            }
        }
        if (customerInfo.hasActiveEntitlement(requiredEntitlement)) {
            return ScreenOperationResult.Failure(ScreenError.Skipped("entitlement_active"))
        }
        return presentPlacement(
            activity = activity,
            placementKey = placementKey,
            attributes = attributes,
            timeoutMs = timeoutMs,
            dismissOnPurchase = dismissOnPurchase,
            onEvent = onEvent,
        )
    }

    internal fun extractPreviewToken(tokenOrUrl: String): String? {
        val trimmed = tokenOrUrl.trim()
        if (trimmed.isEmpty()) return null
        if (!trimmed.contains("://")) return trimmed
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        return extractQueryToken(uri.rawQuery) ?: extractQueryToken(uri.rawFragment)
    }

    /**
     * Internal plugin bridge entry point presenting an isolated preview screen and returning a
     * handle for cross-platform wrappers. Hidden from the public API signature.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    public suspend fun presentPreviewForPlugin(
        activity: Activity,
        tokenOrUrl: String,
        timeoutMs: Long? = null,
        dismissOnPurchase: Boolean = false,
        onEvent: ((ScreenEvent) -> Unit)? = null,
    ): ScreenOperationResult<ScreenPluginPresentationHandle> {
        val startedAt = System.nanoTime()
        ensureResetListenerRegistered()
        if (!isActivityPresenterReady(activity)) {
            return ScreenOperationResult.Failure(ScreenError.NoPresenter)
        }
        val context = appContext
            ?: AppActorScreensSpi.applicationContext()
            ?: activity.applicationContext
        val token = extractPreviewToken(tokenOrUrl)
            ?: return ScreenOperationResult.Failure(ScreenError.Failed("Invalid preview token or URL."))
        val snapshot = AppActorScreensSpi.runtimeSnapshot()
            ?: return ScreenOperationResult.Failure(ScreenError.NotConfigured)
        val runtime = runtimeFor(context, snapshot)
        val opToken = preloadScheduler.beginHighPriorityOperation()
        var handedToSession = false
        try {
            val verifiedPreview = when (
                val result = if (timeoutMs != null) {
                    if (timeoutMs <= 0L) {
                        InternalScreenOperationResult.Failure(com.appactor.screens.ScreenError.Timeout)
                    } else {
                        withTimeoutOrNull(timeoutMs) {
                            runtime.repository.resolvePreview(token)
                        } ?: InternalScreenOperationResult.Failure(com.appactor.screens.ScreenError.Timeout)
                    }
                } else {
                    runtime.repository.resolvePreview(token)
                }
            ) {
                is InternalScreenOperationResult.Success -> result.value
                is InternalScreenOperationResult.Failure -> return ScreenOperationResult.Failure(result.error.toPublicError())
            }

            if (!isActivityPresenterReady(activity)) {
                return ScreenOperationResult.Failure(ScreenError.NoPresenter)
            }

            val flow = try {
                withContext(Dispatchers.IO) {
                    ResolvedFlowDecoder.decode(verifiedPreview.jsonBytes)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                return ScreenOperationResult.Failure(
                    ScreenError.Failed("Failed to decode flow JSON: ${error.message}"),
                )
            }

            if (!isCurrent(runtime, snapshot)) return staleOperation()
            warmForPresentation(
                context, flow, opToken, startedAt, timeoutMs,
            )

            val device = DeviceContextProvider.read(context)
            val userContext = buildUserConditionContext(
                device = device,
                snapshot = snapshot,
                placementAttributes = emptyMap(),
            )
            val session = ScreenPresentationSession(
                presentationId = "preview-${UUID.randomUUID()}",
                flow = flow,
                prepared = null,
                ownerApiKey = snapshot.apiKey,
                userContextProvider = { userContext },
                checkoutGateway = LiveAppActorCheckoutGateway,
                onEvent = onEvent,
                placementKey = null,
                dismissOnPurchase = dismissOnPurchase,
            ).also { created ->
                created.onTerminalCleanup = {
                    preloadScheduler.cancelHighPriorityOperation(opToken, scheduleBackgroundWhenIdle = false)
                }
                val cached = LiveAppActorCheckoutGateway.mapCachedOfferings(null, language = flow.language)
                if (cached.isNotEmpty()) {
                    created.seedResolvedPackages(null, cached)
                }
            }
            // Serialize registration and launch with the reset listener's runtime invalidation.
            return synchronized(runtimeLock) {
                if (!isCurrent(runtime, snapshot)) return staleOperation()
                ScreenPresentationSessionRegistry.put(session)
                handedToSession = true
                launchScreenActivity(activity, session)
            }
        } finally {
            if (!handedToSession) {
                preloadScheduler.cancelHighPriorityOperation(opToken, scheduleBackgroundWhenIdle = false)
            }
        }
    }

    /**
     * Resolves and presents an isolated preview screen from a token or link in a modal screen
     * activity. Telemetry, frequency caps, and splits stay disabled. Preview purchases still invoke
     * real store checkout without placement attribution.
     *
     * @param activity Active host [Activity] used to launch the modal preview.
     * @param tokenOrUrl Preview token or URL containing a `token` query or fragment parameter.
     * @param timeoutMs Optional resolution deadline in milliseconds; non-positive values return [ScreenError.Timeout].
     * @param dismissOnPurchase Automatically dismisses the preview after a successful or queued
     *   purchase, or after a restore that returns active entitlements. Defaults to `true`.
     * @param onEvent Optional callback receiving lifecycle, commerce, and action [ScreenEvent] updates.
     */
    public suspend fun presentPreview(
        activity: Activity,
        tokenOrUrl: String,
        timeoutMs: Long? = null,
        dismissOnPurchase: Boolean = true,
        onEvent: ((ScreenEvent) -> Unit)? = null,
    ): ScreenOperationResult<Unit> = when (
        val result = presentPreviewForPlugin(
            activity = activity,
            tokenOrUrl = tokenOrUrl,
            timeoutMs = timeoutMs,
            dismissOnPurchase = dismissOnPurchase,
            onEvent = onEvent,
        )
    ) {
        is ScreenOperationResult.Success -> ScreenOperationResult.Success(Unit)
        is ScreenOperationResult.Failure -> result
    }

    internal fun presentFlow(
        activity: Activity,
        flow: ResolvedFlow,
        initialScreenId: String = flow.entry,
        underlyingScreenId: String? = null,
        isDarkOverride: Boolean? = null,
        directionOverride: ScreenTextDirection? = null,
        actionRouter: ScreenActionRouter? = null,
        packages: Map<String, ScreenPackageSummary> = emptyMap(),
        onEvent: ((ScreenEvent) -> Unit)? = null,
    ): ScreenOperationResult<String> {
        ensureResetListenerRegistered()
        if (!isActivityPresenterReady(activity)) {
            return ScreenOperationResult.Failure(ScreenError.NoPresenter)
        }
        val session = ScreenPresentationSession.local(
            flow = flow,
            initialScreenId = initialScreenId,
            underlyingScreenId = underlyingScreenId,
            actionRouter = actionRouter,
            packages = packages,
            isDarkOverride = isDarkOverride,
            directionOverride = directionOverride,
            onEvent = onEvent,
        )
        ScreenPresentationSessionRegistry.put(session)
        return when (val launched = launchScreenActivity(activity, session)) {
            is ScreenOperationResult.Success -> ScreenOperationResult.Success(launched.value.id)
            is ScreenOperationResult.Failure -> launched
        }
    }

    internal fun createPreviewSession(
        flow: ResolvedFlow,
        initialScreenId: String = flow.entry,
        isDarkOverride: Boolean? = null,
        directionOverride: ScreenTextDirection? = null,
        actionRouter: ScreenActionRouter? = null,
        packages: Map<String, ScreenPackageSummary> = emptyMap(),
        onEvent: ((ScreenEvent) -> Unit)? = null,
    ): ScreenPresentationSession = ScreenPresentationSession.local(
        flow = flow,
        initialScreenId = initialScreenId,
        actionRouter = actionRouter,
        packages = packages,
        isDarkOverride = isDarkOverride,
        directionOverride = directionOverride,
        onEvent = onEvent,
    )

    internal fun session(presentationId: String): ScreenPresentationSession? =
        ScreenPresentationSessionRegistry.get(presentationId)

    @Composable
    internal fun AppActorScreenHost(
        session: ScreenPresentationSession,
        modifier: Modifier = Modifier,
        isDarkOverride: Boolean? = session.isDarkOverride,
        directionOverride: ScreenTextDirection? = session.directionOverride,
    ) {
        FlowView(
            session = session,
            modifier = modifier,
            isDarkOverride = isDarkOverride,
            directionOverride = directionOverride,
        )
    }

    @Composable
    internal fun AppActorNodePreview(
        node: ScreenNode,
        modifier: Modifier = Modifier,
        direction: ScreenTextDirection = ScreenTextDirection.LTR,
        isDark: Boolean = isSystemInDarkTheme(),
        stateStore: FlowStateStore = remember { FlowStateStore() },
        actionRouter: ScreenActionRouter? = null,
        storeWords: StoreWords = StoreWords(),
        language: String = ScreenLocaleResolver.DEFAULT_LANGUAGE,
        packages: Map<String, ScreenPackageSummary> = emptyMap(),
        selectedPackageKey: String? = null,
        reduceMotion: Boolean? = null,
    ) {
        StandaloneNodePreview(
            node = node,
            modifier = modifier,
            direction = direction,
            isDark = isDark,
            stateStore = stateStore,
            actionRouter = actionRouter,
            storeWords = storeWords,
            language = language,
            packages = packages,
            selectedPackageKey = selectedPackageKey,
            reduceMotionOverride = reduceMotion,
        )
    }

    internal fun isActivityPresenterReady(activity: Activity): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        if (activity is LifecycleOwner &&
            !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        ) {
            return false
        }
        return true
    }

    private fun isCurrent(runtime: RuntimeHolder, snapshot: AppActorScreensRuntimeSnapshot): Boolean {
        if (runtimeHolder !== runtime) return false
        val current = AppActorScreensSpi.runtimeSnapshot() ?: return false
        return current.sessionId == snapshot.sessionId && current.operationEpoch == snapshot.operationEpoch
    }

    private fun staleOperation() = ScreenOperationResult.Failure(ScreenError.Skipped("epoch_changed"))

    private suspend fun warmForPresentation(
        context: Context,
        flow: ResolvedFlow,
        token: ScreenPreloadScheduler.OperationToken,
        startedAt: Long,
        timeoutMs: Long?,
    ): Job? {
        val allowInsecure = configuration.allowInsecureLocalhost
        val elapsed = (System.nanoTime() - startedAt).coerceAtLeast(0) / 1_000_000L
        val budget = timeoutMs?.let { (it.coerceAtLeast(0L) - elapsed).coerceAtLeast(0L) }
            ?: ScreenMediaPreloader.DEFAULT_WARMUP_BUDGET_MS
        return ScreenMediaPreloader.warmPriorityFlow(
            flow, ScreenImageLoader.shared(context, allowInsecure), ScreenVideoCache.shared(context, allowInsecure),
            isReduceMotionEnabled(context), allowInsecure, budget, preloadScheduler.scope,
        ) { job -> preloadScheduler.trackHighPriorityJob(token, job) }
    }

    private fun launchScreenActivity(
        activity: Activity,
        session: ScreenPresentationSession,
    ): ScreenOperationResult<ScreenPluginPresentationHandle> {
        if (!isActivityPresenterReady(activity)) {
            session.cancelIfUnexposed()
            return ScreenOperationResult.Failure(ScreenError.NoPresenter)
        }
        val navigation = session.navigationState
        val host = if (navigation.stack.isEmpty() && navigation.sheet != null) {
            AppActorSheetActivity::class.java
        } else {
            AppActorScreenActivity::class.java
        }
        val intent = Intent(activity, host)
            .putExtra(EXTRA_PRESENTATION_ID, session.presentationId)
        return try {
            activity.startActivity(intent)
            ScreenOperationResult.Success(ScreenPluginPresentationHandle(session))
        } catch (t: Throwable) {
            session.cancelIfUnexposed()
            ScreenOperationResult.Failure(
                ScreenError.Failed("Failed to launch AppActorScreenActivity: ${t.message}"),
            )
        }
    }

    private fun runtimeFor(
        context: Context,
        snapshot: AppActorScreensRuntimeSnapshot,
    ): RuntimeHolder {
        val config = configuration
        val env = when (config.environment) {
            ScreenEnvironment.PRODUCTION -> InternalScreenEnvironment.PRODUCTION
            ScreenEnvironment.SANDBOX -> InternalScreenEnvironment.SANDBOX
            null -> when (snapshot.environment.lowercase()) {
                "sandbox" -> InternalScreenEnvironment.SANDBOX
                "preview" -> InternalScreenEnvironment.PREVIEW
                else -> InternalScreenEnvironment.PRODUCTION
            }
        }
        val key = RuntimeKey(
            apiKey = snapshot.apiKey,
            baseUrl = snapshot.baseUrl,
            environment = env,
            sessionId = snapshot.sessionId,
            appId = config.appId,
            coldStartDeadlineMs = config.coldStartDeadlineMs,
            allowInsecureLocalhost = config.allowInsecureLocalhost,
            configVersion = config.version,
        )
        val previous: RuntimeHolder?
        val created: RuntimeHolder
        synchronized(runtimeLock) {
            runtimeHolder?.takeIf { it.key == key }?.let { return it }
            previous = runtimeHolder

            val httpClient = config.okHttpClient ?: OkHttpClient()
            val telemetryQueue = ScreenTelemetryQueue(
                noBackupFilesDir = context.noBackupFilesDir,
                apiKey = snapshot.apiKey,
                baseUrl = snapshot.baseUrl,
                environment = env,
                okHttpClient = httpClient,
                allowInsecureLocalhost = config.allowInsecureLocalhost,
            )
            val flushController = ScreenTelemetryFlushController(
                context = context.applicationContext,
                telemetryQueue = telemetryQueue,
            )
            val repository = ScreenRepository(
                noBackupFilesDir = context.noBackupFilesDir,
                apiKey = snapshot.apiKey,
                appId = key.appId,
                baseUrl = snapshot.baseUrl,
                environment = env,
                okHttpClient = httpClient,
                coldStartDeadlineMs = config.coldStartDeadlineMs,
                allowInsecureLocalhost = config.allowInsecureLocalhost,
            )
            for ((placementKey, bytes) in config.fallbackScreens) {
                repository.registerFallbackScreen(placementKey, bytes)
            }
            val coordinator = PresentationCoordinator(
                screenRepository = repository,
                countryProvider = { DeviceContextProvider.read(context).country },
                appVersionProvider = { DeviceContextProvider.read(context).appVersion },
                telemetryQueue = telemetryQueue,
            )
            created = RuntimeHolder(
                key = key,
                repository = repository,
                telemetryQueue = telemetryQueue,
                coordinator = coordinator,
                flushController = flushController,
            ).also { runtimeHolder = it }
        }
        previous?.close()
        created.flushController.start()
        created.telemetryQueue.flushAsync(bypassBackoff = false)
        if (config.autoWarmIdlePlacements && env != InternalScreenEnvironment.PREVIEW) {
            created.repository.backgroundScope.launch {
                // A valid disk manifest needs no startup work, including near-expiry pack refreshes.
                if (created.repository.currentValidManifest() == null) created.repository.loadManifest()
            }
        }
        return created
    }

    private fun idleBackgroundTaskIfEnabled(
        context: Context,
    ): ScreenPreloadScheduler.BackgroundWarmupTask? {
        if (!configuration.autoWarmIdlePlacements) return null
        val appCtx = context.applicationContext
        return ScreenPreloadScheduler.BackgroundWarmupTask(
            loadManifestKeys = {
                val config = configuration
                if (!config.autoWarmIdlePlacements) return@BackgroundWarmupTask null
                val snapshot = AppActorScreensSpi.runtimeSnapshot() ?: return@BackgroundWarmupTask null
                val runtime = runtimeFor(appCtx, snapshot)
                runtime.coordinator.cachedManifestPlacementKeys()
            },
            warmPlacement = { placementKey, dedupPacks ->
                val config = configuration
                if (!config.autoWarmIdlePlacements) return@BackgroundWarmupTask false
                val snapshot = AppActorScreensSpi.runtimeSnapshot() ?: return@BackgroundWarmupTask false
                val runtime = runtimeFor(appCtx, snapshot)
                val device = DeviceContextProvider.read(appCtx)
                when (
                    val result = runtime.coordinator.preloadPlacement(
                        placementKey = placementKey,
                        preferredLocales = device.preferredLocales,
                        attributes = emptyMap(),
                        country = device.country,
                        appVersion = device.appVersion,
                        timeoutMs = config.coldStartDeadlineMs,
                    )
                ) {
                    is InternalScreenOperationResult.Success -> {
                        val pack = result.value
                        val dedupKey = "${pack.entry.revisionId}|${pack.entry.buildId}|${pack.language}"
                        dedupPacks.runOrAwait(dedupKey) {
                            val flow = runCatching { ResolvedFlowDecoder.decode(pack.jsonBytes) }.getOrNull()
                                ?: return@runOrAwait false
                            val allowInsecure = config.allowInsecureLocalhost
                            ScreenMediaPreloader.warmFlowAllMedia(
                                flow = flow,
                                imageLoader = ScreenImageLoader.shared(appCtx, allowInsecure),
                                videoCache = ScreenVideoCache.shared(appCtx, allowInsecure),
                                reduceMotion = isReduceMotionEnabled(appCtx),
                                allowInsecureLocalhost = allowInsecure,
                                priority = ScreenVideoCache.Priority.BACKGROUND,
                            )
                            true
                        }
                    }
                    is InternalScreenOperationResult.Failure ->
                        result.error is com.appactor.screens.ScreenError.Skipped
                }
            },
        )
    }

    private fun resetRuntimeHolder() {
        preloadScheduler.cancelAll()
        val previous = synchronized(runtimeLock) {
            runtimeHolder.also { runtimeHolder = null }
        }
        previous?.close()
    }

    private fun copyFallbackScreens(source: Map<String, ByteArray>): Map<String, ByteArray> {
        if (source.isEmpty()) return emptyMap()
        val copied = LinkedHashMap<String, ByteArray>(source.size)
        for ((placementKey, bytes) in source) {
            if (placementKey.isNotBlank()) {
                copied[placementKey] = bytes.copyOf()
            }
        }
        return copied
    }

    internal fun buildUserConditionContext(
        device: AndroidDeviceContext,
        snapshot: AppActorScreensRuntimeSnapshot?,
        placementAttributes: Map<String, AppActorAttributeValue>,
    ): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        out["platform"] = "android"
        device.country?.let { out["country"] = it }
        device.appVersion?.let { out["appVersion"] = it }
        device.preferredLocales.firstOrNull()?.let { out["locale"] = it }
        if (snapshot != null) {
            out["isAnonymous"] = snapshot.isAnonymous
            snapshot.appUserId?.takeIf { it.isNotBlank() }?.let { out["appUserId"] = it }
            for ((rawKey, rawElement) in snapshot.queuedAttributes) {
                val decoded = rawElement.toConditionValue()
                if (rawKey.startsWith('$')) {
                    when (rawKey) {
                        "\$storefrontCountry" -> {
                            val country = (decoded as? String)?.trim()?.takeIf { it.isNotEmpty() }
                            if (country != null) out["country"] = country.uppercase(Locale.ROOT)
                        }
                        "\$localeCountry" -> {
                            if (!out.containsKey("country")) {
                                val country = (decoded as? String)?.trim()?.takeIf { it.isNotEmpty() }
                                if (country != null) out["country"] = country.uppercase(Locale.ROOT)
                            }
                        }
                        in safeReservedUserConditionAliases -> {
                            out[rawKey.substring(1)] = decoded
                        }
                    }
                } else {
                    out[rawKey] = decoded
                }
            }
        }
        for ((key, value) in placementAttributes) {
            out[key] = value.toConditionValue()
        }
        return out
    }

    private val safeReservedUserConditionAliases: Set<String> = setOf(
        "\$locale",
        "\$timezone",
        "\$platform",
        "\$platformFlavor",
        "\$platformVersion",
        "\$appVersion",
        "\$appBuild",
        "\$sdkVersion",
        "\$osVersion",
        "\$osApiLevel",
        "\$deviceModel",
        "\$manufacturer",
        "\$osBuild",
        "\$bundleId",
    )

    private fun JsonElement.toConditionValue(): Any? = when (this) {
        is JsonNull -> null
        is JsonPrimitive -> when {
            isString -> content
            booleanOrNull != null -> booleanOrNull
            doubleOrNull != null -> doubleOrNull?.takeIf { it.isFinite() }
            else -> content
        }
        is JsonArray -> map { it.toConditionValue() }
        is JsonObject -> {
            val valueType = (this["valueType"] as? JsonPrimitive)?.content
            val wrapped = this["value"]
            if (wrapped != null && valueType in setOf("date", "number_array", "boolean_array")) {
                wrapped.toConditionValue()
            } else {
                entries.associate { (k, v) -> k to v.toConditionValue() }
            }
        }
    }

    private fun AppActorAttributeValue.toConditionValue(): Any? = when (this) {
        is AppActorAttributeValue.StringValue -> value
        is AppActorAttributeValue.NumberValue -> value
        is AppActorAttributeValue.BooleanValue -> value
        is AppActorAttributeValue.DateValue -> iso8601Formatter.format(Instant.ofEpochMilli(value.time))
        is AppActorAttributeValue.StringArrayValue -> value.toList()
        is AppActorAttributeValue.NumberArrayValue -> value.toList()
        is AppActorAttributeValue.BooleanArrayValue -> value.toList()
    }

    private fun Map<String, AppActorAttributeValue>.toJsonPrimitives(): Map<String, JsonPrimitive> {
        if (isEmpty()) return emptyMap()
        return mapValues { (_, value) -> value.toJsonPrimitive() }
    }

    private val iso8601Formatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .withZone(ZoneOffset.UTC)

    internal fun AppActorAttributeValue.toJsonPrimitive(): JsonPrimitive = when (this) {
        is AppActorAttributeValue.StringValue -> JsonPrimitive(value)
        is AppActorAttributeValue.NumberValue -> JsonPrimitive(value)
        is AppActorAttributeValue.BooleanValue -> JsonPrimitive(value)
        is AppActorAttributeValue.DateValue ->
            JsonPrimitive(iso8601Formatter.format(Instant.ofEpochMilli(value.time)))
        is AppActorAttributeValue.StringArrayValue ->
            JsonPrimitive(JsonArray(value.map(::JsonPrimitive)).toString())
        is AppActorAttributeValue.NumberArrayValue ->
            JsonPrimitive(JsonArray(value.map(::JsonPrimitive)).toString())
        is AppActorAttributeValue.BooleanArrayValue ->
            JsonPrimitive(JsonArray(value.map(::JsonPrimitive)).toString())
    }

    private fun extractQueryToken(rawParams: String?): String? {
        if (rawParams.isNullOrEmpty()) return null
        for (pair in rawParams.split('&')) {
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) continue
            val key = decodeQueryComponent(pair.substring(0, eqIdx)) ?: continue
            if (key == "token") {
                val value = decodeQueryComponent(pair.substring(eqIdx + 1))?.trim()
                if (!value.isNullOrEmpty()) return value
            }
        }
        return null
    }

    private fun decodeQueryComponent(raw: String): String? =
        runCatching {
            URLDecoder.decode(raw.replace("+", "%2B"), Charsets.UTF_8.name())
        }.getOrNull()

    private fun ensureResetListenerRegistered() {
        if (resetRegistered.compareAndSet(false, true)) {
            AppActorScreensSpi.registerResetListener(resetListener)
        }
    }
}

/**
 * Evaluates and presents [placementKey] once per composition key if [requiredEntitlement] is not
 * currently active, unwrapping the hosting [Activity] from [LocalContext].
 */
@Composable
public fun PresentAppActorScreenIfNeeded(
    placementKey: String,
    requiredEntitlement: String,
    attributes: Map<String, AppActorAttributeValue> = emptyMap(),
    timeoutMs: Long? = null,
    dismissOnPurchase: Boolean = true,
    onEvent: ((ScreenEvent) -> Unit)? = null,
    onResult: ((ScreenOperationResult<Unit>) -> Unit)? = null,
) {
    val context = LocalContext.current
    val currentAttributes by rememberUpdatedState(attributes)
    val currentTimeoutMs by rememberUpdatedState(timeoutMs)
    val currentDismissOnPurchase by rememberUpdatedState(dismissOnPurchase)
    val currentOnEvent by rememberUpdatedState(onEvent)
    val currentOnResult by rememberUpdatedState(onResult)
    val evaluationKey = "${placementKey.length}:$placementKey:$requiredEntitlement"
    var evaluatedKey by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(evaluationKey) {
        if (evaluatedKey == evaluationKey) return@LaunchedEffect
        val activity = context.findActivity()
        if (activity == null) {
            currentOnResult?.invoke(ScreenOperationResult.Failure(ScreenError.NoPresenter))
            return@LaunchedEffect
        }
        val result = AppActorUI.presentPlacementIfNeeded(
            activity = activity,
            placementKey = placementKey,
            requiredEntitlement = requiredEntitlement,
            attributes = currentAttributes,
            timeoutMs = currentTimeoutMs,
            dismissOnPurchase = currentDismissOnPurchase,
            onEvent = if (onEvent != null) { event -> currentOnEvent?.invoke(event) } else null,
        )
        evaluatedKey = evaluationKey
        currentOnResult?.invoke(result)
    }
}
