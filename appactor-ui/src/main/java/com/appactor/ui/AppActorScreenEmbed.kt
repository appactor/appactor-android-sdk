package com.appactor.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.appactor.android.models.AppActorAttributeValue
import com.appactor.screens.NavigationAction
import com.appactor.screens.NavigationStateMachine
import kotlinx.coroutines.isActive
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Embeddable Jetpack Compose view that resolves and renders a verified AppActor placement inline.
 *
 * Participates in [AppActorUI.isPresenting] and [AppActorUI.dismiss], binds to the host
 * [LocalLifecycleOwner], attaches the enclosing [android.app.Activity] for store checkout, and
 * handles in-flow back navigation.
 */
@Composable
public fun AppActorScreen(
    placementKey: String,
    modifier: Modifier = Modifier,
    attributes: Map<String, AppActorAttributeValue> = emptyMap(),
    timeoutMs: Long? = null,
    dismissOnPurchase: Boolean = true,
    onEvent: ((ScreenEvent) -> Unit)? = null,
    onError: ((ScreenError) -> Unit)? = null,
) {
    AppActorScreenContent(
        placementKey = placementKey,
        modifier = modifier,
        attributes = attributes,
        timeoutMs = timeoutMs,
        dismissOnPurchase = dismissOnPurchase,
        onEvent = onEvent,
        onError = onError,
        prepareSession = AppActorUI::preparePlacementSession,
    )
}

@Composable
internal fun AppActorScreenContent(
    placementKey: String,
    loadGeneration: Long = 0L,
    modifier: Modifier = Modifier,
    attributes: Map<String, AppActorAttributeValue> = emptyMap(),
    timeoutMs: Long? = null,
    dismissOnPurchase: Boolean = true,
    onEvent: ((ScreenEvent) -> Unit)? = null,
    onError: ((ScreenError) -> Unit)? = null,
    prepareSession: suspend (
        context: Context,
        placementKey: String,
        attributes: Map<String, AppActorAttributeValue>,
        timeoutMs: Long?,
        dismissOnPurchase: Boolean,
        onEvent: ((ScreenEvent) -> Unit)?,
    ) -> ScreenOperationResult<ScreenPresentationSession>,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val activity = remember(context) { context.findActivity() }
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentAttributes by rememberUpdatedState(attributes)
    val currentTimeoutMs by rememberUpdatedState(timeoutMs)
    val currentDismissOnPurchase by rememberUpdatedState(dismissOnPurchase)
    val currentOnError by rememberUpdatedState(onError)

    val currentInputKey = "$placementKey\u0000$dismissOnPurchase\u0000$loadGeneration"
    // Disposal can emit terminal events after the next load has composed.
    val currentOnEvent by key(currentInputKey) { rememberUpdatedState(onEvent) }
    var savedPresentationId by rememberSaveable(currentInputKey) {
        mutableStateOf<String?>(null)
    }
    var dismissedForKey by rememberSaveable(currentInputKey) {
        mutableStateOf<String?>(null)
    }
    val isDismissedForCurrentInput = dismissedForKey == currentInputKey
    var session by remember(currentInputKey) {
        val restored = if (isDismissedForCurrentInput) {
            null
        } else {
            resolveRestoredEmbedSession(
                savedPresentationId = savedPresentationId,
                placementKey = placementKey,
                dismissOnPurchase = currentDismissOnPurchase,
                terminateOnMismatch = false,
            )
        }
        mutableStateOf(restored)
    }
    var isLoading by remember(currentInputKey) {
        mutableStateOf(!isDismissedForCurrentInput && session == null)
    }

    LaunchedEffect(currentInputKey) {
        if (isDismissedForCurrentInput) {
            savedPresentationId = null
            session = null
            isLoading = false
            return@LaunchedEffect
        }
        if (dismissedForKey != null) {
            dismissedForKey = null
        }
        val existing = resolveRestoredEmbedSession(
            savedPresentationId = savedPresentationId,
            placementKey = placementKey,
            dismissOnPurchase = currentDismissOnPurchase,
            terminateOnMismatch = true,
        )
        if (existing != null) {
            existing.cancelRotationReattachCleanup()
            existing.onEvent = if (onEvent != null) { event -> currentOnEvent?.invoke(event) } else null
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                existing.attachHostActivity(activity)
            }
            applyLifecycleState(existing, lifecycleOwner.lifecycle.currentState)
            session = existing
            isLoading = false
            return@LaunchedEffect
        }
        // Fresh mount or process death where registry no longer contains savedPresentationId.
        savedPresentationId = null
        session = null
        isLoading = true
        val prepared = prepareSession(
            context,
            placementKey,
            currentAttributes,
            currentTimeoutMs,
            currentDismissOnPurchase,
            if (onEvent != null) { event -> currentOnEvent?.invoke(event) } else null,
        )
        when (prepared) {
            is ScreenOperationResult.Success -> {
                val created = prepared.value
                if (!isActive) {
                    created.cancelIfUnexposed()
                    return@LaunchedEffect
                }
                if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                    created.attachHostActivity(activity)
                }
                savedPresentationId = created.presentationId
                applyLifecycleState(created, lifecycleOwner.lifecycle.currentState)
                session = created
                isLoading = false
            }
            is ScreenOperationResult.Failure -> {
                isLoading = false
                currentOnError?.invoke(prepared.error)
            }
        }
    }

    val activeSession = session
    val hasOnEvent = onEvent != null
    LaunchedEffect(activeSession, hasOnEvent) {
        if (activeSession != null && !activeSession.isDismissed) {
            activeSession.onEvent = if (hasOnEvent) { event -> currentOnEvent?.invoke(event) } else null
        }
    }

    DisposableEffect(activeSession) {
        if (activeSession == null) {
            return@DisposableEffect onDispose {}
        }
        activeSession.cancelRotationReattachCleanup()
        val hookInputKey = currentInputKey
        val dismissedHook = {
            dismissedForKey = hookInputKey
            savedPresentationId = null
            isLoading = false
        }
        activeSession.onSessionDismissed = dismissedHook
        if (activeSession.isDismissed) {
            dismissedHook()
        }
        onDispose {
            if (activeSession.onSessionDismissed === dismissedHook) {
                activeSession.onSessionDismissed = null
            }
            if (activity?.isChangingConfigurations == true) {
                if (activeSession.isDismissed) {
                    dismissedHook()
                    return@onDispose
                }
                // Keep the live session intact across configuration changes; drop old callback ref
                // and terminate it if the recreated Activity does not re-mount AppActorScreen.
                activeSession.onEvent = null
                activeSession.scheduleRotationReattachCleanup(activity)
                return@onDispose
            }
            terminateSession(activeSession)
        }
    }

    DisposableEffect(activeSession, lifecycleOwner, activity) {
        if (activeSession == null) {
            return@DisposableEffect onDispose {}
        }
        if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
            activeSession.attachHostActivity(activity)
        }
        applyLifecycleState(activeSession, lifecycleOwner.lifecycle.currentState)

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    activeSession.setLifecycleState(visible = true, backgrounded = false, covered = true)
                }
                Lifecycle.Event.ON_RESUME -> {
                    if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                        activeSession.attachHostActivity(activity)
                    }
                    activeSession.setLifecycleState(visible = true, backgrounded = false, covered = false)
                }
                Lifecycle.Event.ON_PAUSE -> {
                    activeSession.setLifecycleState(visible = true, backgrounded = false, covered = true)
                }
                Lifecycle.Event.ON_STOP -> {
                    activeSession.setLifecycleState(visible = false, backgrounded = true, covered = true)
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (activity != null) {
                activeSession.detachHostActivity(activity)
            }
        }
    }

    var hasVisibleBounds by remember(activeSession) { mutableStateOf(false) }
    val canGoBack = activeSession != null &&
        !activeSession.isDismissed &&
        (activeSession.isStoreBusy || activeSession.navigationState.stack.size > 1 || activeSession.navigationState.sheet != null)
    BackHandler(enabled = hasVisibleBounds && canGoBack) {
        activeSession?.applyNavigationAction(NavigationAction(type = "back"))
    }

    if (activeSession != null && !activeSession.isDismissed && activity != null) {
        val isDark = activeSession.isDarkOverride ?: isSystemInDarkTheme()
        val activeScreenId = NavigationStateMachine.activeScreenOf(activeSession.navigationState)
        val activeScreen = activeScreenId?.let(activeSession.flow::screenById)
        val statusBarStyle = activeScreen?.statusBarStyle

        DisposableEffect(activity, activeSession) {
            val window = activity.window
            val previousLightStatusBars = window?.let {
                WindowInsetsControllerCompat(it, it.decorView).isAppearanceLightStatusBars
            }
            onDispose {
                if (window != null && previousLightStatusBars != null) {
                    WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars =
                        previousLightStatusBars
                }
            }
        }

        SideEffect {
            val window = activity.window ?: return@SideEffect
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            val lightIcons = when (statusBarStyle) {
                "light" -> true
                "dark" -> false
                else -> isDark
            }
            controller.isAppearanceLightStatusBars = !lightIcons
        }
    }

    when {
        isLoading -> Box(
            modifier = modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator()
        }
        activeSession != null && !activeSession.isDismissed -> {
            FlowView(
                session = activeSession,
                modifier = modifier.onGloballyPositioned { coordinates ->
                    val nextVisible = computeHasVisibleBounds(coordinates, view)
                    if (hasVisibleBounds != nextVisible) {
                        hasVisibleBounds = nextVisible
                    }
                },
                requireVisibleBounds = true,
                hasVisibleBounds = hasVisibleBounds,
            )
        }
        else -> Box(modifier = modifier)
    }
}

internal fun resolveRestoredEmbedSession(
    savedPresentationId: String?,
    placementKey: String,
    dismissOnPurchase: Boolean,
    terminateOnMismatch: Boolean,
): ScreenPresentationSession? {
    val existing = savedPresentationId
        ?.let(ScreenPresentationSessionRegistry::get)
        ?.takeUnless { it.isDismissed }
        ?: return null
    val matches = existing.placementKey == placementKey &&
        existing.dismissOnPurchase == dismissOnPurchase
    if (matches) return existing
    if (terminateOnMismatch) {
        terminateSession(existing)
    }
    return null
}

internal fun ScreenPresentationSession.scheduleRotationReattachCleanup(activity: Activity) {
    if (terminalFlag.get()) return
    val application = activity.application ?: (activity.applicationContext as? Application) ?: return
    val targetActivityClass = activity.javaClass
    val oldActivityId = System.identityHashCode(activity)
    val mainHandler = Handler(Looper.getMainLooper())
    val finished = AtomicBoolean(false)
    val awaitingCheck = AtomicBoolean(false)
    val sessionRef = WeakReference(this)
    val cleanupLock = Any()
    var resumedActivityId: Int? = null
    var decorViewRef: WeakReference<View>? = null
    var attachListener: View.OnAttachStateChangeListener? = null
    var pendingCheck: Runnable? = null

    lateinit var callbacks: Application.ActivityLifecycleCallbacks
    val unregister = {
        if (finished.compareAndSet(false, true)) {
            val viewToDetach: View?
            val listenerToDetach: View.OnAttachStateChangeListener?
            val runnableToCancel: Runnable?
            synchronized(cleanupLock) {
                viewToDetach = decorViewRef?.get()
                listenerToDetach = attachListener
                runnableToCancel = pendingCheck
                decorViewRef = null
                attachListener = null
                pendingCheck = null
                resumedActivityId = null
            }
            if (viewToDetach != null && listenerToDetach != null) {
                runCatching { viewToDetach.removeOnAttachStateChangeListener(listenerToDetach) }
            }
            if (runnableToCancel != null) {
                mainHandler.removeCallbacks(runnableToCancel)
                viewToDetach?.removeCallbacks(runnableToCancel)
            }
            runCatching { application.unregisterActivityLifecycleCallbacks(callbacks) }
        }
    }

    val runOrphanTermination = {
        if (!finished.get()) {
            unregister()
            sessionRef.get()?.let { orphan ->
                orphan.cancelRotationReattachCleanup()
                terminateSession(orphan)
            }
        }
    }

    // Defer until after decorView attaches and two UI passes complete so Compose has attached
    // and run initial composition (calling cancelRotationReattachCleanup) before orphan cleanup.
    val schedulePostAttachCheck: (View) -> Unit = { view ->
        val attachedRef = WeakReference(view)
        lateinit var firstPass: Runnable
        val secondPass = Runnable { runOrphanTermination() }
        firstPass = Runnable {
            if (finished.get()) return@Runnable
            val target = attachedRef.get()
            if (target == null) {
                runOrphanTermination()
                return@Runnable
            }
            synchronized(cleanupLock) {
                if (finished.get()) return@Runnable
                pendingCheck = secondPass
            }
            if (!target.post(secondPass)) {
                mainHandler.post(secondPass)
            }
        }
        synchronized(cleanupLock) {
            if (!finished.get()) {
                pendingCheck = firstPass
            }
        }
        if (!finished.get() && !view.post(firstPass)) {
            mainHandler.post(firstPass)
        }
    }

    callbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(resumed: Activity) {
            if (finished.get()) return
            if (System.identityHashCode(resumed) == oldActivityId) return
            if (resumed.javaClass != targetActivityClass) return
            if (resumed.isChangingConfigurations) return
            if (!awaitingCheck.compareAndSet(false, true)) return
            val decorView = resumed.window?.decorView
            if (decorView == null) {
                val fallback = Runnable {
                    if (finished.get()) return@Runnable
                    val second = Runnable { runOrphanTermination() }
                    synchronized(cleanupLock) {
                        if (finished.get()) return@Runnable
                        pendingCheck = second
                    }
                    mainHandler.post(second)
                }
                synchronized(cleanupLock) {
                    resumedActivityId = System.identityHashCode(resumed)
                    if (!finished.get()) pendingCheck = fallback
                }
                mainHandler.post(fallback)
                return
            }
            val weakDecor = WeakReference(decorView)
            synchronized(cleanupLock) {
                resumedActivityId = System.identityHashCode(resumed)
                decorViewRef = weakDecor
            }
            if (decorView.isAttachedToWindow) {
                schedulePostAttachCheck(decorView)
            } else {
                val listener = object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {
                        v.removeOnAttachStateChangeListener(this)
                        synchronized(cleanupLock) {
                            if (attachListener === this) {
                                attachListener = null
                            }
                        }
                        if (!finished.get()) {
                            schedulePostAttachCheck(v)
                        }
                    }

                    override fun onViewDetachedFromWindow(v: View) = Unit
                }
                synchronized(cleanupLock) {
                    if (!finished.get()) {
                        attachListener = listener
                    }
                }
                if (!finished.get()) {
                    decorView.addOnAttachStateChangeListener(listener)
                    if (decorView.isAttachedToWindow) {
                        decorView.removeOnAttachStateChangeListener(listener)
                        synchronized(cleanupLock) {
                            if (attachListener === listener) {
                                attachListener = null
                            }
                        }
                        if (!finished.get()) {
                            schedulePostAttachCheck(decorView)
                        }
                    }
                }
            }
        }
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(destroyed: Activity) {
            if (finished.get()) return
            val matchesResumed = synchronized(cleanupLock) {
                resumedActivityId == System.identityHashCode(destroyed)
            }
            if (matchesResumed) {
                runOrphanTermination()
            }
        }
    }

    setRotationReattachCleanup(unregister)
    val registered = runCatching {
        application.registerActivityLifecycleCallbacks(callbacks)
    }.isSuccess
    if (!registered || terminalFlag.get() || finished.get()) {
        cancelRotationReattachCleanup()
    }
}

private fun terminateSession(session: ScreenPresentationSession) {
    if (!session.isDismissed) {
        if (session.hasCommittedImpression) {
            session.dismiss()
        } else {
            session.cancelIfUnexposed()
        }
    }
}

internal fun computeHasVisibleBounds(coordinates: LayoutCoordinates, view: View): Boolean {
    if (!coordinates.isAttached || coordinates.size.width <= 0 || coordinates.size.height <= 0) {
        return false
    }
    val windowRect = Rect()
    if (!view.getGlobalVisibleRect(windowRect)) {
        return false
    }
    val bounds = coordinates.boundsInWindow()
    val visibleLeft = maxOf(bounds.left, windowRect.left.toFloat())
    val visibleTop = maxOf(bounds.top, windowRect.top.toFloat())
    val visibleRight = minOf(bounds.right, windowRect.right.toFloat())
    val visibleBottom = minOf(bounds.bottom, windowRect.bottom.toFloat())
    return visibleRight > visibleLeft && visibleBottom > visibleTop
}

private fun applyLifecycleState(session: ScreenPresentationSession, state: Lifecycle.State) {
    when {
        state.isAtLeast(Lifecycle.State.RESUMED) ->
            session.setLifecycleState(visible = true, backgrounded = false, covered = false)
        state.isAtLeast(Lifecycle.State.STARTED) ->
            session.setLifecycleState(visible = true, backgrounded = false, covered = true)
        else ->
            session.setLifecycleState(visible = false, backgrounded = true, covered = true)
    }
}

/**
 * Classic Android [android.view.View] wrapper rendering an embedded [AppActorScreen].
 */
public class AppActorScreenView @JvmOverloads public constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : AbstractComposeView(context, attrs, defStyleAttr) {
    private class LoadConfig(
        val loadGeneration: Long,
        val placementKey: String,
        val attributes: Map<String, AppActorAttributeValue>,
        val timeoutMs: Long?,
        val dismissOnPurchase: Boolean,
        val onEvent: ((ScreenEvent) -> Unit)?,
        val onError: ((ScreenError) -> Unit)?,
    )

    private var config: LoadConfig? by mutableStateOf(null)

    /**
     * Creates an [AppActorScreenView] and immediately begins loading [placementKey].
     */
    public constructor(
        context: Context,
        placementKey: String,
        attributes: Map<String, AppActorAttributeValue> = emptyMap(),
        timeoutMs: Long? = null,
        dismissOnPurchase: Boolean = true,
        onEvent: ((ScreenEvent) -> Unit)? = null,
        onError: ((ScreenError) -> Unit)? = null,
    ) : this(context) {
        load(
            placementKey = placementKey,
            attributes = attributes,
            timeoutMs = timeoutMs,
            dismissOnPurchase = dismissOnPurchase,
            onEvent = onEvent,
            onError = onError,
        )
    }

    /**
     * Loads or replaces the placement rendered by this view.
     */
    public fun load(
        placementKey: String,
        attributes: Map<String, AppActorAttributeValue> = emptyMap(),
        timeoutMs: Long? = null,
        dismissOnPurchase: Boolean = true,
        onEvent: ((ScreenEvent) -> Unit)? = null,
        onError: ((ScreenError) -> Unit)? = null,
    ) {
        config = LoadConfig(
            loadGeneration = (config?.loadGeneration ?: 0L) + 1L,
            placementKey = placementKey,
            attributes = attributes.toMap(),
            timeoutMs = timeoutMs,
            dismissOnPurchase = dismissOnPurchase,
            onEvent = onEvent,
            onError = onError,
        )
    }

    @Composable
    public override fun Content() {
        val active = config ?: return
        AppActorScreenContent(
            loadGeneration = active.loadGeneration,
            placementKey = active.placementKey,
            attributes = active.attributes,
            timeoutMs = active.timeoutMs,
            dismissOnPurchase = active.dismissOnPurchase,
            onEvent = active.onEvent,
            onError = active.onError,
            prepareSession = AppActorUI::preparePlacementSession,
        )
    }
}
