package com.appactor.ui

import android.app.Activity
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import com.appactor.android.api.AppActor
import com.appactor.android.models.AppActorAttributeValue
import com.appactor.android.models.AppActorConfigValue
import com.appactor.android.models.AppActorRemoteConfigs
import com.appactor.android.spi.AppActorScreensScreenContext
import com.appactor.android.spi.AppActorScreensSpi
import com.appactor.android.spi.InternalAppActorScreensApi
import com.appactor.screens.ConditionContext
import com.appactor.screens.FlowDismissReason
import com.appactor.screens.FlowStateStore
import com.appactor.screens.NavigationAction
import com.appactor.screens.NavigationErrorReason
import com.appactor.screens.NavigationState
import com.appactor.screens.NavigationStateMachine
import com.appactor.screens.NavigationStepResult
import com.appactor.screens.PreparedPresentation
import com.appactor.screens.ResolvedFlow
import com.appactor.screens.ResolvedScreen
import com.appactor.screens.RouteEvaluator
import com.appactor.screens.RouteTarget
import com.appactor.screens.ScreenTextDirection
import com.appactor.screens.jsonString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(InternalAppActorScreensApi::class)
internal class ScreenPresentationSession(
    val presentationId: String,
    val flow: ResolvedFlow,
    val prepared: PreparedPresentation?,
    val ownerApiKey: String?,
    initialScreenId: String = flow.entry,
    underlyingScreenId: String? = null,
    val actionRouter: ScreenActionRouter? = null,
    packages: Map<String, ScreenPackageSummary> = emptyMap(),
    val isDarkOverride: Boolean? = null,
    val directionOverride: ScreenTextDirection? = null,
    val elapsedMsProvider: () -> Long = { safeElapsedRealtimeMs() },
    val wallClockMsProvider: () -> Long = { System.currentTimeMillis() },
    private val entitlementKeysProvider: () -> Set<String> = {
        AppActorScreensSpi.runtimeSnapshot()?.activeEntitlementKeys.orEmpty()
    },
    private val remoteConfigProvider: () -> Map<String, Any?> = {
        AppActor.cachedRemoteConfigs?.toConditionMap().orEmpty()
    },
    private val userContextProvider: () -> Map<String, Any?> = { emptyMap() },
    val actionRegistry: ScreenActionRegistry = AppActorUI.actionRegistry,
    val checkoutGateway: ScreenCheckoutGateway? = null,
    private val impressionDispatcher: CoroutineDispatcher = Dispatchers.IO,
    val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val actionDispatcher: CoroutineDispatcher = mainDispatcher,
    private val onRegistryRemove: (String) -> Unit = { ScreenPresentationSessionRegistry.remove(it) },
    private var onDismissCallback: (() -> Unit)? = null,
    internal var onEvent: ((ScreenEvent) -> Unit)? = null,
    val placementKey: String? = null,
    val dismissOnPurchase: Boolean = true,
    private val globalEventListener: () -> ((String?, ScreenEvent) -> Unit)? = { AppActorUI.onEvent },
) {
    val isOfflineFallback: Boolean = prepared?.isOfflineFallback ?: false
    val stateStore: FlowStateStore = FlowStateStore(flow.state)
    internal val answerCatalog: Map<String, AnswerCatalogEntry> = ScreenInputMath.buildAnswerCatalog(flow.screens)
    internal val includesAnswerKeys: Set<String> = ScreenInputMath.includesAnswerKeysOf(flow.screens)

    val openedAtElapsedMs: Long = elapsedMsProvider()
    val impressionScope: CoroutineScope = CoroutineScope(SupervisorJob() + impressionDispatcher)
    val mainScope: CoroutineScope = CoroutineScope(SupervisorJob() + mainDispatcher)
    val actionScope: CoroutineScope = CoroutineScope(SupervisorJob() + actionDispatcher)

    // Billing can outlive the presentation. Only the store coroutine retains its listeners.
    private val checkoutJob = SupervisorJob()
    val checkoutScope = CoroutineScope(checkoutJob + actionDispatcher)

    private val initialPresentation: String? = flow.screenById(initialScreenId)?.presentation
    // A reset to the previous screen has the same stack as back, but a different transition.
    internal var stackMotion: StackMotion = StackMotion.Dissolve
        private set

    var navigationState: NavigationState by mutableStateOf(
        NavigationStateMachine.createNavigationState(
            entryScreenId = initialScreenId,
            presentation = initialPresentation,
            underlyingScreenId = underlyingScreenId,
        ),
    )
        private set

    var selectedPackageKey: String? by mutableStateOf(
        flow.screenById(initialScreenId)?.defaultPackage,
    )

    var selectedOfferingKey: String? by mutableStateOf(null)
        private set

    var packages: Map<String, ScreenPackageSummary> by mutableStateOf(packages)
        internal set

    var busyActionKey: String? by mutableStateOf(null)
        internal set

    var pendingPriceConfirmation: PendingPriceConfirmation? by mutableStateOf(null)
        internal set

    val isStoreBusy: Boolean
        get() = busyActionKey?.startsWith("purchase:") == true ||
            busyActionKey == "restore" ||
            pendingPriceConfirmation != null

    var lastPurchaseOutcome: ScreenPurchaseOutcome? by mutableStateOf(null)
        internal set

    var lastRestoreOutcome: ScreenRestoreOutcome? by mutableStateOf(null)
        internal set

    var lastCustomActionStatus: ScreenActionDeliveryStatus? by mutableStateOf(null)
        internal set

    var lastActionMessage: String? by mutableStateOf(null)
        internal set

    // Wrappers may dismiss from a purchase/restore callback or after a later store attempt.
    @Volatile
    internal var checkoutDismissReason: FlowDismissReason? = null

    internal val suppressedLateActionCount = AtomicInteger(0)

    internal val screenGeneration = AtomicLong(0L)
    internal val storeActionInFlight = AtomicBoolean(false)
    internal val manageSubscriptionsInFlight = AtomicBoolean(false)
    internal val inFlightButtonKeys = ConcurrentHashMap.newKeySet<String>()
    private val inFlightButtonCounter = AtomicLong(0L)
    private var inFlightButtonRevision: Long by mutableLongStateOf(0L)
    internal val offeringsLoadedFor = ConcurrentHashMap.newKeySet<String>()
    internal val offeringsSettledFor = ConcurrentHashMap.newKeySet<String>()
    internal val inFlightOfferingLoads = ConcurrentHashMap<String, Job>()
    internal val resolvedOfferingPackages = ConcurrentHashMap<Pair<String?, String>, ResolvedCheckoutPackage>()
    internal val displayedTermsByKey = ConcurrentHashMap<Pair<String?, String>, ScreenPackageTerms>()
    internal val activeCustomCalls = ConcurrentHashMap<String, ActiveCallToken>()
    internal var pendingCheckoutRequest: PendingCheckoutRequest? = null
    private var savedBaseScreenSnapshot: BaseScreenSnapshot? = null

    private data class BaseScreenSnapshot(
        val screenId: String,
        val selectedPackageKey: String?,
        val selectedOfferingKey: String?,
        val displayedTerms: Map<Pair<String?, String>, ScreenPackageTerms>,
    )

    internal class ActiveCallToken(
        val presentationId: String,
        val callId: String,
        val screenGeneration: Long,
        val outcome: CompletableDeferred<ScreenActionDeliveryResult>,
        val active: AtomicBoolean = AtomicBoolean(true),
    )

    internal data class PendingCheckoutRequest(
        val packageKey: String,
        val offeringKey: String?,
        val isExplicitPackage: Boolean,
        val refreshedPackage: ResolvedCheckoutPackage,
        val refreshedMap: Map<String, ResolvedCheckoutPackage>,
        val screenContext: AppActorScreensScreenContext?,
        val screenGeneration: Long,
    )

    public var stateRevision: Long by mutableLongStateOf(0L)
        private set

    /**
     * Inline validation messages keyed by `TextField`/`ChoiceGroup` `name` for the active screen.
     * Strictly device-local and redacted from logs/telemetry; never stores typed input values.
     */
    public var fieldErrors: Map<String, String> by mutableStateOf(emptyMap())
        private set

    internal var focusRequestNonce: Long by mutableLongStateOf(0L)
        private set
    internal var requestedFocusFieldName: String? by mutableStateOf(null)
        private set

    private val localControlValues = ConcurrentHashMap<String, Any>()
    internal val carouselPages = mutableStateMapOf<String, Int>()
    internal val carouselRegistrations = ConcurrentHashMap<String, CarouselRegistration>()
    internal val activeTabs = mutableStateMapOf<String, String>()
    internal val accordionStates = mutableStateMapOf<String, Boolean>()
    internal val countdownAnchors = ConcurrentHashMap<String, CountdownAnchor>()
    internal val firedCountdowns = ConcurrentHashMap.newKeySet<String>()

    internal data class CarouselRegistration(
        val screenId: String,
        val carouselId: String?,
        val carouselKey: String,
        val pageCount: Int,
        val loop: Boolean,
        val stateVar: String?,
    )

    public var isVisible: Boolean by mutableStateOf(false)
        private set
    public var isBackgrounded: Boolean by mutableStateOf(false)
        private set
    public var isCovered: Boolean by mutableStateOf(false)
        private set
    public var hasCommittedImpression: Boolean by mutableStateOf(false)
        private set
    public var isDismissed: Boolean by mutableStateOf(false)
        private set

    private val hasRenderedContent = AtomicBoolean(false)
    private val impressionScheduled = AtomicBoolean(false)
    private val presentedEmitted = AtomicBoolean(false)
    private val dismissedEmitted = AtomicBoolean(false)
    internal val terminalFlag = AtomicBoolean(false)
    internal var onTerminalCleanup: (() -> Unit)? = null
    internal var onSessionDismissed: (() -> Unit)? = null
    private val rotationReattachLock = Any()
    private var rotationReattachCleanup: (() -> Unit)? = null

    internal fun setRotationReattachCleanup(cleanup: (() -> Unit)?) {
        val previous = synchronized(rotationReattachLock) {
            val prev = rotationReattachCleanup
            rotationReattachCleanup = cleanup
            prev
        }
        if (previous !== cleanup) {
            previous?.invoke()
        }
    }

    internal fun cancelRotationReattachCleanup() {
        val cleanup = synchronized(rotationReattachLock) {
            val prev = rotationReattachCleanup
            rotationReattachCleanup = null
            prev
        }
        cleanup?.invoke()
    }

    internal val hasEventListener: Boolean
        get() = onEvent != null || globalEventListener() != null

    internal fun emitEvent(
        event: ScreenEvent,
        listener: ((ScreenEvent) -> Unit)? = onEvent,
        global: ((String?, ScreenEvent) -> Unit)? = globalEventListener(),
    ) {
        runCatching { listener?.invoke(event) }.onFailure { if (it is CancellationException) throw it }
        runCatching { global?.invoke(placementKey, event) }.onFailure { if (it is CancellationException) throw it }
    }

    internal fun captureStoreListeners(): (ScreenEvent) -> Unit {
        val listener = onEvent
        val global = globalEventListener()
        return { event -> emitEvent(event, onEvent ?: listener, globalEventListener() ?: global) }
    }

    internal fun emitPresentedOnce() {
        if (presentedEmitted.compareAndSet(false, true)) {
            emitEvent(ScreenEvent.Presented)
        }
    }

    private fun emitDismissedOnce(answers: Map<String, AppActorAttributeValue> = emptyMap()) {
        if (!dismissedEmitted.compareAndSet(false, true)) return
        try {
            if (answers.isNotEmpty()) emitEvent(ScreenEvent.AnswersCollected(answers))
            emitEvent(ScreenEvent.Dismissed)
        } finally {
            onEvent = null
        }
    }

    // The answer scope includes displayed defaults without committing them to the store.
    internal fun collectedAnswers(): Map<String, AppActorAttributeValue> = buildMap {
        for ((name, value) in conditionContext().answer.orEmpty()) {
            when (value) {
                is Boolean -> put(name, AppActorAttributeValue.bool(value))
                is Double -> put(name, AppActorAttributeValue.number(value))
                is String -> if (value.isNotBlank()) put(name, AppActorAttributeValue.string(value))
                is List<*> -> {
                    val values = value.filterIsInstance<String>()
                    if (values.isEmpty()) continue
                    // An includes condition can wrap even a single-select answer in a list.
                    if (answerCatalog[name]?.select == "many" || values.size > 1) {
                        put(name, AppActorAttributeValue.stringArray(values))
                    } else {
                        put(name, AppActorAttributeValue.string(values.first()))
                    }
                }
            }
        }
    }

    private val hostActivityLock = Any()
    private var hostActivityRef: WeakReference<Activity>? = null
    private val consumedAutoNavigateScreens = ConcurrentHashMap.newKeySet<String>()
    private val activeAutoNavigateControllers = ConcurrentHashMap<String, AutoNavigateController>()

    init {
        stateStore.selectedPackageId = selectedPackageKey
        reconcileActiveScreenState()
    }

    /**
     * Elapsed monotonic milliseconds since this presentation session was created.
     */
    public fun elapsedDocumentMs(): Long = (elapsedMsProvider() - openedAtElapsedMs).coerceAtLeast(0L)

    /**
     * Signals that [stateStore] changed so `<Match>` branches re-evaluate reactively.
     */
    public fun notifyStateChanged() {
        stateRevision += 1L
    }

    /**
     * Device-local `ChoiceGroup` answer update that keeps `<Match>`, `stateVar`, gates, and UI reactively synced.
     */
    public fun setChoiceSelection(
        group: String,
        values: List<String>,
        stateVar: String? = null,
    ) {
        if (terminalFlag.get() || group.isEmpty()) return
        stateStore.setChoiceAnswer(group, values)
        if (values.size == 1) {
            val resolvedStateVar = stateVar?.takeIf { it.isNotEmpty() }
                ?: answerCatalog[group]?.takeIf { it.kind == "choice" && it.select == "one" }?.stateVar
            if (resolvedStateVar != null) {
                runCatching { stateStore.setVar(resolvedStateVar, values[0]) }
            }
        }
        if (fieldErrors.containsKey(group)) {
            val minAnswers = ScreenInputMath.findChoiceMinAnswers(currentScreen(), group) ?: 1
            if (values.size >= minAnswers) {
                fieldErrors = fieldErrors - group
            }
        }
        reconcileActiveScreenState()
        notifyStateChanged()
    }

    /**
     * Host-only `TextField` answer. Never emitted to telemetry or logs.
     * Clears any active inline error for [name] as soon as the edited value passes validation.
     */
    public fun setFieldValue(name: String, text: String) {
        if (terminalFlag.get() || name.isEmpty()) return
        stateStore.setFieldAnswer(name, text)
        if (fieldErrors.containsKey(name)) {
            val checks = ScreenInputMath.findFieldChecks(currentScreen(), name)
            val problem = if (checks != null) {
                ScreenInputMath.fieldProblem(checks, text)
            } else if (ScreenInputMath.trimUnicodeSpaces(text).isEmpty()) {
                TextFieldProblem.EMPTY
            } else {
                null
            }
            fieldErrors = if (problem == null) {
                fieldErrors - name
            } else {
                val message = ScreenInputMath.fieldErrorMessage(
                    checks ?: TextFieldChecks(required = problem == TextFieldProblem.EMPTY),
                    problem,
                    flow.language,
                )
                fieldErrors + (name to message)
            }
        }
        reconcileActiveScreenState()
        notifyStateChanged()
    }

    /**
     * Clears the inline validation message for [name], if present.
     */
    public fun clearFieldError(name: String) {
        if (fieldErrors.containsKey(name)) {
            fieldErrors = fieldErrors - name
        }
    }

    /**
     * Updates a `Switch` boolean binding in [stateStore] (answer `name`, `stateVar`, or local control key).
     */
    public fun setBooleanInput(name: String?, stateVar: String?, value: Boolean) {
        setBooleanInput(name = name, stateVar = stateVar, controlKey = null, value = value)
    }

    internal fun setBooleanInput(name: String?, stateVar: String?, controlKey: String?, value: Boolean) {
        if (terminalFlag.get()) return
        if (!name.isNullOrEmpty()) stateStore.setBooleanAnswer(name, value)
        if (!stateVar.isNullOrEmpty()) runCatching { stateStore.setVar(stateVar, value) }
        if (name.isNullOrEmpty() && stateVar.isNullOrEmpty() && !controlKey.isNullOrEmpty()) {
            localControlValues[controlKey] = value
        }
        reconcileActiveScreenState()
        notifyStateChanged()
    }

    /**
     * Updates a `Slider` numeric binding in [stateStore]. Rejects NaN and infinite values cleanly
     * without mutating state or bumping [stateRevision].
     */
    public fun setNumberInput(name: String?, stateVar: String?, value: Double): Boolean =
        setNumberInput(name = name, stateVar = stateVar, controlKey = null, value = value)

    internal fun setNumberInput(name: String?, stateVar: String?, controlKey: String?, value: Double): Boolean {
        if (terminalFlag.get() || !value.isFinite()) return false
        val normalized = if (value == 0.0) 0.0 else value
        if (!name.isNullOrEmpty()) stateStore.setNumberAnswer(name, normalized)
        if (!stateVar.isNullOrEmpty()) runCatching { stateStore.setVar(stateVar, normalized) }
        if (name.isNullOrEmpty() && stateVar.isNullOrEmpty() && !controlKey.isNullOrEmpty()) {
            localControlValues[controlKey] = normalized
        }
        reconcileActiveScreenState()
        notifyStateChanged()
        return true
    }

    /**
     * Updates a `Picker` selection strictly by stable option ID (`optionValue`), never display label.
     * Rejects values absent from [validValues].
     */
    public fun setPickerInput(
        name: String?,
        stateVar: String?,
        optionValue: String,
        validValues: Set<String>,
    ): Boolean = setPickerInput(
        name = name,
        stateVar = stateVar,
        controlKey = null,
        optionValue = optionValue,
        validValues = validValues,
    )

    internal fun setPickerInput(
        name: String?,
        stateVar: String?,
        controlKey: String?,
        optionValue: String,
        validValues: Set<String>,
    ): Boolean {
        if (terminalFlag.get() || optionValue !in validValues) return false
        if (!name.isNullOrEmpty()) stateStore.setChoiceAnswer(name, listOf(optionValue))
        if (!stateVar.isNullOrEmpty()) runCatching { stateStore.setVar(stateVar, optionValue) }
        if (name.isNullOrEmpty() && stateVar.isNullOrEmpty() && !controlKey.isNullOrEmpty()) {
            localControlValues[controlKey] = optionValue
        }
        reconcileActiveScreenState()
        notifyStateChanged()
        return true
    }

    internal fun getLocalControlValue(controlKey: String): Any? = localControlValues[controlKey]


    /**
     * Returns the persisted active page index for [carouselKey], defaulting to `0`.
     */
    public fun carouselPage(carouselKey: String): Int = carouselPageImpl(carouselKey)

    /**
     * Updates the persisted active page index for [carouselKey].
     */
    public fun setCarouselPage(carouselKey: String, pageIndex: Int) {
        setCarouselPageImpl(carouselKey, pageIndex)
    }

    /**
     * Routes a controlled `nextPage` or `previousPage` action to a matching `Carousel` on the
     * active screen. Clamps at `[0, pageCount - 1]` when `loop` is false, wraps when `loop` is true.
     *
     * Returns `true` if a matching carousel handled the action.
     */
    public fun handleCarouselAction(actionType: String, carouselId: String?): Boolean =
        handleCarouselActionImpl(actionType, carouselId)

    /**
     * Returns the persisted stable tab identity key for [tabsKey], if set.
     */
    public fun activeTab(tabsKey: String): String? = activeTabImpl(tabsKey)

    /**
     * Persists the selected stable tab identity key for [tabsKey].
     */
    public fun setActiveTab(tabsKey: String, tabKey: String) {
        setActiveTabImpl(tabsKey, tabKey)
    }

    /**
     * Returns the session-scoped expanded state for [accordionKey], falling back to [defaultExpanded].
     */
    public fun isAccordionExpanded(
        accordionKey: String,
        defaultExpanded: Boolean = false,
    ): Boolean = isAccordionExpandedImpl(accordionKey, defaultExpanded)

    /**
     * Persists the session-scoped expanded state for [accordionKey].
     */
    public fun setAccordionExpanded(accordionKey: String, expanded: Boolean) {
        setAccordionExpandedImpl(accordionKey, expanded)
    }


    internal fun syncActiveChoiceGroupStateVars() {
        if (terminalFlag.get()) return
        ScreenInputMath.syncActiveChoiceGroupStateVars(
            screen = currentScreen(),
            stateStore = stateStore,
            conditionContextProvider = ::conditionContext,
            isAccordionExpanded = ::isAccordionExpanded,
        )
    }

    internal fun reconcileActiveScreenState() {
        syncActiveChoiceGroupStateVars()
        reconcileSelectedPackage()
        syncActiveChoiceGroupStateVars()
    }

    internal fun persistActiveScreenDefaults(persistScalars: Boolean = false) {
        if (terminalFlag.get()) return
        ScreenInputMath.persistDisplayedDefaults(
            screen = currentScreen(),
            stateStore = stateStore,
            conditionContext = conditionContext(),
            persistScalars = persistScalars,
            isAccordionExpanded = ::isAccordionExpanded,
        )
    }

    /**
     * Evaluates active validation gates on the current screen, updating [fieldErrors] for any
     * blocking `TextField` or `ChoiceGroup` gates. Returns the ordered list of blocking issues.
     */
    public fun validateCurrentScreenGates(): List<ScreenGateIssue> {
        if (terminalFlag.get()) return emptyList()
        val screen = currentScreen()
        val issues = ScreenInputMath.evaluateScreenGates(
            screen = screen,
            stateStore = stateStore,
            conditionContext = conditionContext(),
        )
        val nextErrors = LinkedHashMap<String, String>(issues.size)
        for (issue in issues) {
            nextErrors[issue.name] = ScreenInputMath.errorMessageForGateIssue(issue, screen, flow.language)
        }
        fieldErrors = nextErrors
        return issues
    }

    internal fun passesNavigationGates(): Boolean {
        val issues = validateCurrentScreenGates()
        if (issues.isNotEmpty()) {
            requestFocusForFirstInvalidField(issues)
            return false
        }
        return true
    }

    internal fun requestFocusForFirstInvalidField(issues: List<ScreenGateIssue>) {
        val firstField = issues.firstOrNull { it.kind == "field" }?.name ?: return
        requestedFocusFieldName = firstField
        focusRequestNonce += 1L
    }

    internal fun currentScreen(): ResolvedScreen? =
        NavigationStateMachine.activeScreenOf(navigationState)?.let(flow::screenById)

    /**
     * Builds a [ConditionContext] combining in-memory [stateStore] values, live active entitlements,
     * selected `package` snapshot, and live `answer` scope (including active drawn defaults).
     */
    public fun conditionContext(): ConditionContext {
        val activeKeys = entitlementKeysProvider()
        val entitlements: Map<String, Any?> = if (activeKeys.isEmpty()) {
            emptyMap()
        } else {
            activeKeys.associateWith { true }
        }
        val pkgMap = PackageVariableResolver.packageConditionMap(
            selectedKey = selectedPackageKey,
            summary = selectedPackageSummary(),
            storeWords = flow.storeWords,
        )
        val baseContext = stateStore.toConditionContext(
            remoteConfig = remoteConfigProvider(),
            entitlement = entitlements,
            user = userContextProvider(),
            packageScope = pkgMap,
        )
        val answerMap = ScreenInputMath.buildAnswerScopeMap(
            screen = currentScreen(),
            stateStore = stateStore,
            baseContext = baseContext,
            answerCatalog = answerCatalog,
            includesAnswerKeys = includesAnswerKeys,
            isAccordionExpanded = ::isAccordionExpanded,
        )
        return baseContext.copy(answer = answerMap)
    }

    internal fun formatAnswerText(name: String): String? {
        val raw = conditionContext().answer?.get(name) ?: return null
        return ScreenInputMath.formatAnswerDisplay(
            raw = raw,
            meta = answerCatalog[name],
            language = flow.language,
        )
    }

    /**
     * Updates visibility/foreground/cover state. Triggers off-main-thread impression commit
     * strictly once when content has rendered AND is actively visible, foregrounded, and uncovered.
     */
    public fun setLifecycleState(
        visible: Boolean,
        backgrounded: Boolean,
        covered: Boolean,
    ) {
        if (terminalFlag.get()) return
        isVisible = visible
        isBackgrounded = backgrounded
        isCovered = covered
        if (visible && !backgrounded && !covered) {
            loadOfferingsIfNeeded()
            commitImpressionIfReady()
        } else {
            activeAutoNavigateControllers.values.forEach { it.pause() }
        }
    }

    internal fun attachHostActivity(activity: Activity) {
        if (terminalFlag.get()) return
        synchronized(hostActivityLock) {
            hostActivityRef = WeakReference(activity)
        }
    }

    internal fun detachHostActivity(activity: Activity) {
        synchronized(hostActivityLock) {
            if (hostActivityRef?.get() === activity) {
                hostActivityRef = null
            }
        }
    }

    internal fun currentHostActivity(): Activity? =
        synchronized(hostActivityLock) { hostActivityRef?.get() }

    /**
     * Called when the first real screen content frame is composed while visible and uncovered.
     * Executes `PreparedPresentation.commitFirstVisibleFrame()` strictly once off the main thread.
     */
    public fun onContentRendered() {
        if (terminalFlag.get()) return
        if (!isVisible || isBackgrounded || isCovered) return
        hasRenderedContent.set(true)
        commitImpressionIfReady()
    }

    private fun commitImpressionIfReady() {
        if (terminalFlag.get() || !hasRenderedContent.get() || !isVisible || isBackgrounded || isCovered) return
        val handle = prepared
        if (handle == null) {
            emitPresentedOnce()
            return
        }
        if (!impressionScheduled.compareAndSet(false, true)) return
        val firstStepId = NavigationStateMachine.activeScreenOf(navigationState)
        val visibleAt = handle.nowEpochSecondsProvider()
        impressionScope.launch {
            if (terminalFlag.get()) return@launch
            val committed = handle.commitFirstVisibleFrame(firstStepId, visibleAt)
            // Only the terminal caller closes the handle, preserving its reason if commit races dismissal.
            withContext(mainDispatcher) {
                if (terminalFlag.get()) return@withContext
                if (committed) {
                    hasCommittedImpression = true
                    emitPresentedOnce()
                } else {
                    // PreparedPresentation aborted (e.g. revision blocked or identity changed).
                    dismiss()
                }
            }
        }
    }

    /**
     * Routes a navigation action through [NavigationStateMachine], enforcing forward input gates
     * on `navigate` and `bottomSheet` max depth = 1.
     */
    public fun applyNavigationAction(action: NavigationAction): NavigationStepResult =
        applyNavigationAction(action, bypassGates = false)

    internal fun applyNavigationAction(
        action: NavigationAction,
        bypassGates: Boolean,
    ): NavigationStepResult {
        if (terminalFlag.get()) {
            return NavigationStepResult.Success(navigationState, dismissedFlow = true)
        }
        if (isStoreBusy && action.type != "close") {
            return NavigationStepResult.Failure(navigationState, NavigationErrorReason.INVALID_ACTION)
        }
        if (action.type == "navigate" && !bypassGates && !passesNavigationGates()) {
            return NavigationStepResult.Failure(navigationState, NavigationErrorReason.INVALID_ACTION)
        }
        val previousScreenId = NavigationStateMachine.activeScreenOf(navigationState)
        val previousBaseScreenId = navigationState.stack.lastOrNull()
        val previousSheetScreenId = navigationState.sheet
        val result = NavigationStateMachine.stepNavigation(navigationState, action, flow)
        if (result is NavigationStepResult.Success) {
            val nextScreenId = NavigationStateMachine.activeScreenOf(result.state)
            val nextBaseScreenId = result.state.stack.lastOrNull()
            val nextSheetScreenId = result.state.sheet
            if (previousScreenId != null && previousScreenId != nextScreenId) {
                persistActiveScreenDefaults(persistScalars = true)
                activeAutoNavigateControllers.remove(previousScreenId)?.cancel()
                consumedAutoNavigateScreens.remove(previousScreenId)
                invalidateActiveCustomCalls()
            }
            if (navigationState.stack != result.state.stack) {
                stackMotion = when {
                    action.type == "back" -> StackMotion.Back
                    action.stack == "reset" || action.stack == "replace" -> StackMotion.Dissolve
                    else -> StackMotion.Push
                }
            }
            navigationState = result.state
            if (!result.dismissedFlow && nextScreenId != null && nextScreenId != previousScreenId) {
                if (impressionScheduled.get() && action.type != null) {
                    val telemetryAction = if (
                        action.type == "back" && previousSheetScreenId != null && nextSheetScreenId == null
                    ) {
                        "dismissSheet"
                    } else {
                        action.type
                    }
                    prepared?.onStepChanged(telemetryAction, nextScreenId)
                }
                when {
                    previousSheetScreenId == null &&
                        nextSheetScreenId != null &&
                        previousBaseScreenId != null &&
                        previousBaseScreenId == nextBaseScreenId -> {
                        savedBaseScreenSnapshot = BaseScreenSnapshot(
                            screenId = previousBaseScreenId,
                            selectedPackageKey = selectedPackageKey,
                            selectedOfferingKey = selectedOfferingKey,
                            displayedTerms = HashMap(displayedTermsByKey),
                        )
                        displayedTermsByKey.clear()
                        val nextDefaultPackage = flow.screenById(nextScreenId)?.defaultPackage
                        selectPackage(nextDefaultPackage, offeringKey = null)
                    }
                    previousSheetScreenId != null &&
                        nextSheetScreenId == null &&
                        nextBaseScreenId != null &&
                        savedBaseScreenSnapshot?.screenId == nextBaseScreenId -> {
                        val snapshot = savedBaseScreenSnapshot!!
                        savedBaseScreenSnapshot = null
                        displayedTermsByKey.clear()
                        displayedTermsByKey.putAll(snapshot.displayedTerms)
                        selectPackage(snapshot.selectedPackageKey, offeringKey = snapshot.selectedOfferingKey)
                    }
                    else -> {
                        if (nextSheetScreenId == null || nextBaseScreenId != savedBaseScreenSnapshot?.screenId) {
                            savedBaseScreenSnapshot = null
                        }
                        displayedTermsByKey.clear()
                        val nextDefaultPackage = flow.screenById(nextScreenId)?.defaultPackage
                        selectPackage(nextDefaultPackage, offeringKey = null)
                    }
                }
                fieldErrors = emptyMap()
                requestedFocusFieldName = null
                reconcileActiveScreenState()
            }
            if (result.dismissedFlow) {
                dismiss(FlowDismissReason.USER_DISMISSED)
            }
        }
        return result
    }

    /**
     * Dismisses the currently open bottom sheet through [NavigationStateMachine].
     */
    public fun dismissSheet(): NavigationStepResult =
        applyNavigationAction(NavigationAction(type = "dismissSheet"))

    /**
     * Returns the read-only [ScreenPackageSummary] matching [selectedPackageKey], if available.
     */
    public fun selectedPackageSummary(): ScreenPackageSummary? =
        selectedPackageKey?.let { packageSummary(selectedOfferingKey, it) }

    internal fun packageSummary(offeringKey: String?, lookupKey: String): ScreenPackageSummary? {
        val normalizedOffering = offeringKey?.takeIf { it.isNotBlank() }
        if (normalizedOffering != null) {
            return resolvedOfferingPackages[normalizedOffering to lookupKey]?.summary
        }
        resolvedOfferingPackages[null to lookupKey]?.summary?.let { return it }
        return packages[lookupKey]
    }

    private fun bumpInFlightButtonRevision() {
        val next = inFlightButtonCounter.incrementAndGet()
        Snapshot.withMutableSnapshot {
            inFlightButtonRevision = next
        }
    }

    internal fun tryStartButton(buttonKey: String): Boolean {
        if (!inFlightButtonKeys.add(buttonKey)) return false
        bumpInFlightButtonRevision()
        return true
    }

    internal fun finishButton(buttonKey: String) {
        if (inFlightButtonKeys.remove(buttonKey)) {
            bumpInFlightButtonRevision()
        }
    }

    private fun clearInFlightButtons() {
        if (inFlightButtonKeys.isNotEmpty()) {
            inFlightButtonKeys.clear()
            bumpInFlightButtonRevision()
        }
    }

    internal fun isButtonInFlight(buttonKey: String): Boolean {
        inFlightButtonRevision
        return buttonKey in inFlightButtonKeys
    }

    internal fun resolvedPackageTerms(offeringKey: String?, lookupKey: String): ScreenPackageTerms? {
        val normalizedOffering = offeringKey?.takeIf { it.isNotBlank() }
        if (normalizedOffering != null) {
            return resolvedOfferingPackages[normalizedOffering to lookupKey]?.terms
        }
        return resolvedOfferingPackages[null to lookupKey]?.terms
    }


    /**
     * Confirms a pending price/terms change dialog and launches checkout with the refreshed
     * `expectedPricingPhases`. No-op when no confirmation is pending.
     */
    public fun confirmPendingPurchase(activity: Activity? = null) {
        confirmPendingPurchaseImpl(activity)
    }

    /**
     * Cancels a pending price/terms confirmation dialog without launching Billing.
     */
    public fun dismissPendingPurchase() {
        dismissPendingPurchaseImpl()
    }

    /**
     * Selects a package key in-memory for this session and mirrors it into [stateStore].
     */
    public fun selectPackage(packageKey: String?) {
        if (terminalFlag.get() || isStoreBusy) return
        val prevKey = selectedPackageKey
        val prevOffering = selectedOfferingKey
        selectPackage(packageKey, offeringKey = null)
        if (selectedPackageKey != prevKey || selectedOfferingKey != prevOffering) {
            syncActiveChoiceGroupStateVars()
            notifyStateChanged()
        }
    }

    internal fun selectPackage(packageKey: String?, offeringKey: String?) {
        val normalizedKey = packageKey?.takeIf { it.isNotBlank() }
        val normalizedOffering = if (normalizedKey != null) offeringKey?.takeIf { it.isNotBlank() } else null
        selectedPackageKey = normalizedKey
        selectedOfferingKey = normalizedOffering
        stateStore.selectedPackageId = normalizedKey
    }

    internal fun isPackageSelected(packageKey: String, offeringKey: String?): Boolean =
        selectedPackageKey == packageKey && selectedOfferingKey == offeringKey?.takeIf { it.isNotBlank() }


    internal fun autoNavigateControllerFor(
        screenId: String,
        delayMs: Long,
    ): AutoNavigateController? {
        if (terminalFlag.get() || screenId in consumedAutoNavigateScreens) return null
        return activeAutoNavigateControllers.getOrPut(screenId) {
            AutoNavigateController(
                totalDelayMs = delayMs,
                elapsedMsProvider = elapsedMsProvider,
            )
        }
    }

    internal fun releaseAutoNavigateController(screenId: String, cancel: Boolean) {
        val controller = if (cancel) {
            activeAutoNavigateControllers.remove(screenId)
        } else {
            activeAutoNavigateControllers[screenId]
        }
        if (cancel) {
            controller?.cancel()
        } else {
            controller?.pause()
        }
    }

    /**
     * Fires an `<AutoNavigate>` action once per visit for [screenId], evaluating its `<Route>` rules
     * against [conditionContext].
     */
    public fun handleAutoNavigateFired(screenId: String, action: JsonObject): NavigationStepResult? {
        if (terminalFlag.get() || isStoreBusy) return null
        if (NavigationStateMachine.activeScreenOf(navigationState) != screenId) return null
        if (!consumedAutoNavigateScreens.add(screenId)) return null
        activeAutoNavigateControllers.remove(screenId)?.cancel()

        val target = RouteEvaluator.routeTarget(
            navigateAction = action,
            store = stateStore,
            context = conditionContext(),
        ) ?: return null

        return when (target) {
            is RouteTarget.Screen -> {
                val rawStack = action["stack"].jsonString()
                val stack = if (rawStack == "reset") "reset" else "replace"
                applyNavigationAction(
                    NavigationAction(
                        type = "navigate",
                        screen = target.id,
                        stack = stack,
                    ),
                )
            }
            is RouteTarget.Flow -> {
                persistActiveScreenDefaults(persistScalars = true)
                emitEvent(ScreenEvent.FlowRequested(target.id))
                actionRouter?.let { router ->
                    mainScope.launch { router.dispatch(action, "$screenId:autoNavigate") }
                }
                null
            }
        }
    }

    /**
     * Aborts the presentation if no impression has been committed yet, releasing its reservation and lock
     * with zero exposure. No-op after exposure or dismissal.
     */
    public fun cancelIfUnexposed() {
        if (hasCommittedImpression) return
        if (!terminalFlag.compareAndSet(false, true)) return
        val cb = onDismissCallback
        onDismissCallback = null
        cancelTimersAndClearState()
        prepared?.let { handle ->
            if (!handle.cancelIfUnexposed()) {
                handle.dismiss(checkoutDismissReason ?: FlowDismissReason.HOST_DISMISSED)
            }
        }
        onRegistryRemove(presentationId)
        isDismissed = true
        val dismissedHook = onSessionDismissed
        onSessionDismissed = null
        dismissedHook?.invoke()
        emitDismissedOnce()
        cb?.invoke()
    }

    /**
     * Terminally closes this presentation, cancelling pending timers, clearing in-memory state,
     * removing it from the session registry, and releasing the presentation lock. Idempotent.
     */
    public fun dismiss(reason: FlowDismissReason = FlowDismissReason.HOST_DISMISSED) {
        if (!terminalFlag.compareAndSet(false, true)) return
        val cb = onDismissCallback
        onDismissCallback = null
        val answers = collectedAnswers()
        cancelTimersAndClearState()
        prepared?.dismiss(checkoutDismissReason ?: reason)
        onRegistryRemove(presentationId)
        isDismissed = true
        val dismissedHook = onSessionDismissed
        onSessionDismissed = null
        dismissedHook?.invoke()
        emitDismissedOnce(answers)
        cb?.invoke()
    }

    private fun cancelTimersAndClearState() {
        cancelRotationReattachCleanup()
        val terminalCleanup = onTerminalCleanup
        onTerminalCleanup = null
        terminalCleanup?.invoke()
        inFlightOfferingLoads.clear()
        invalidateActiveCustomCalls()
        activeAutoNavigateControllers.values.forEach { it.cancel() }
        activeAutoNavigateControllers.clear()
        pendingCheckoutRequest = null
        pendingPriceConfirmation = null
        savedBaseScreenSnapshot = null
        busyActionKey = null
        storeActionInFlight.set(false)
        manageSubscriptionsInFlight.set(false)
        clearInFlightButtons()
        checkoutJob.complete() // Let any existing store call finish.
        actionScope.cancel()
        mainScope.cancel()
        impressionScope.cancel()
        synchronized(hostActivityLock) {
            hostActivityRef = null
        }
        isVisible = false
        fieldErrors = emptyMap()
        requestedFocusFieldName = null
        localControlValues.clear()
        carouselPages.clear()
        carouselRegistrations.clear()
        activeTabs.clear()
        accordionStates.clear()
        countdownAnchors.clear()
        firedCountdowns.clear()
        displayedTermsByKey.clear()
        stateStore.clear()
    }

    internal companion object {
        fun safeElapsedRealtimeMs(): Long =
            runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }

        fun local(
            flow: ResolvedFlow,
            initialScreenId: String = flow.entry,
            underlyingScreenId: String? = null,
            actionRouter: ScreenActionRouter? = null,
            packages: Map<String, ScreenPackageSummary> = emptyMap(),
            isDarkOverride: Boolean? = null,
            directionOverride: ScreenTextDirection? = null,
            entitlementKeysProvider: () -> Set<String> = {
                AppActorScreensSpi.runtimeSnapshot()?.activeEntitlementKeys.orEmpty()
            },
            remoteConfigProvider: () -> Map<String, Any?> = {
                AppActor.cachedRemoteConfigs?.toConditionMap().orEmpty()
            },
            userContextProvider: () -> Map<String, Any?> = { emptyMap() },
            actionRegistry: ScreenActionRegistry = AppActorUI.actionRegistry,
            checkoutGateway: ScreenCheckoutGateway? = null,
            impressionDispatcher: CoroutineDispatcher = Dispatchers.IO,
            mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
            actionDispatcher: CoroutineDispatcher = mainDispatcher,
            onDismiss: (() -> Unit)? = null,
            onEvent: ((ScreenEvent) -> Unit)? = null,
            placementKey: String? = null,
            dismissOnPurchase: Boolean = true,
            globalEventListener: () -> ((String?, ScreenEvent) -> Unit)? = { AppActorUI.onEvent },
        ): ScreenPresentationSession = ScreenPresentationSession(
            presentationId = UUID.randomUUID().toString(),
            flow = flow,
            prepared = null,
            ownerApiKey = null,
            initialScreenId = initialScreenId,
            underlyingScreenId = underlyingScreenId,
            actionRouter = actionRouter,
            packages = packages,
            isDarkOverride = isDarkOverride,
            directionOverride = directionOverride,
            entitlementKeysProvider = entitlementKeysProvider,
            remoteConfigProvider = remoteConfigProvider,
            userContextProvider = userContextProvider,
            actionRegistry = actionRegistry,
            checkoutGateway = checkoutGateway,
            impressionDispatcher = impressionDispatcher,
            mainDispatcher = mainDispatcher,
            actionDispatcher = actionDispatcher,
            onDismissCallback = onDismiss,
            onEvent = onEvent,
            placementKey = placementKey,
            dismissOnPurchase = dismissOnPurchase,
            globalEventListener = globalEventListener,
        )
    }
}

/**
 * Process-local registry keyed by opaque `presentationId` so `AppActorScreenActivity` can survive
 * rotation without Intent payload serialization and safely finish after process death.
 */
internal object ScreenPresentationSessionRegistry {
    private val sessions = ConcurrentHashMap<String, ScreenPresentationSession>()

    fun put(session: ScreenPresentationSession) {
        sessions[session.presentationId] = session
    }

    fun get(presentationId: String): ScreenPresentationSession? = sessions[presentationId]

    fun remove(presentationId: String): ScreenPresentationSession? = sessions.remove(presentationId)

    fun hasActiveSessions(): Boolean = sessions.values.any { !it.isDismissed }

    fun dismissAll() {
        val all = sessions.values.toList()
        for (session in all) {
            if (session.hasCommittedImpression) {
                session.dismiss()
            } else {
                session.cancelIfUnexposed()
            }
        }
    }

    fun dismissForApiKey(apiKey: String) {
        val matching = sessions.values.filter { it.ownerApiKey == apiKey }
        for (session in matching) {
            if (session.hasCommittedImpression) {
                session.dismiss()
            } else {
                session.cancelIfUnexposed()
            }
        }
    }

    fun clearAll() {
        val all = sessions.values.toList()
        sessions.clear()
        for (session in all) {
            if (session.hasCommittedImpression) {
                session.dismiss()
            } else {
                session.cancelIfUnexposed()
            }
        }
    }
}

private fun AppActorRemoteConfigs.toConditionMap(): Map<String, Any?> {
    if (items.isEmpty()) return emptyMap()
    val out = LinkedHashMap<String, Any?>(items.size)
    for (item in items) {
        out[item.key] = item.value.toConditionValue()
    }
    return out
}

private fun AppActorConfigValue.toConditionValue(): Any? = when {
    isNull -> null
    // Check stringValue first because kotlinx.serialization numeric/bool getters parse string primitives.
    stringValue != null -> stringValue
    boolValue != null -> boolValue
    doubleValue != null -> doubleValue
    listValue != null -> listValue!!.map { it.toConditionValue() }
    mapValue != null -> mapValue!!.mapValues { (_, v) -> v.toConditionValue() }
    else -> null
}
