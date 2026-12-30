package com.appactor.ui

import com.appactor.screens.NavigationStateMachine
import com.appactor.screens.ScreenNode
import com.appactor.screens.jsonBool
import com.appactor.screens.jsonString
import com.appactor.screens.stableIdentity
import com.appactor.ui.ScreenPresentationSession.CarouselRegistration

/**
 * Returns the persisted active page index for [carouselKey], defaulting to `0`.
 */
internal fun ScreenPresentationSession.carouselPageImpl(carouselKey: String): Int = carouselPages[carouselKey] ?: 0

internal fun ScreenPresentationSession.savedCarouselPage(carouselKey: String): Int? = carouselPages[carouselKey]

/**
 * Updates the persisted active page index for [carouselKey].
 */
internal fun ScreenPresentationSession.setCarouselPageImpl(carouselKey: String, pageIndex: Int) {
    if (terminalFlag.get()) return
    val normalized = pageIndex.coerceAtLeast(0)
    carouselPages[carouselKey] = normalized
}

internal fun ScreenPresentationSession.selectCarouselPage(
    carouselKey: String,
    pageIndex: Int,
    stateVar: String?,
) {
    if (terminalFlag.get()) return
    val normalized = pageIndex.coerceAtLeast(0)
    carouselPages[carouselKey] = normalized
    if (!stateVar.isNullOrEmpty()) {
        runCatching { stateStore.setVar(stateVar, normalized.toDouble()) }
        reconcileActiveScreenState()
        notifyStateChanged()
    }
}

internal fun ScreenPresentationSession.registerCarousel(
    screenId: String,
    carouselId: String?,
    carouselKey: String,
    pageCount: Int,
    loop: Boolean,
    stateVar: String?,
) {
    if (terminalFlag.get()) return
    val regKey = if (!carouselId.isNullOrEmpty()) "$screenId:$carouselId" else carouselKey
    carouselRegistrations[regKey] = CarouselRegistration(
        screenId = screenId,
        carouselId = carouselId,
        carouselKey = carouselKey,
        pageCount = pageCount,
        loop = loop,
        stateVar = stateVar,
    )
}

/** Routes `nextPage`/`previousPage` actions to a matching carousel on the active screen. */
internal fun ScreenPresentationSession.handleCarouselActionImpl(actionType: String, carouselId: String?): Boolean {
    if (terminalFlag.get()) return false
    val delta = when (actionType) {
        "nextPage" -> 1
        "previousPage" -> -1
        else -> return false
    }
    val screenId = NavigationStateMachine.activeScreenOf(navigationState) ?: return false
    val reg = resolveCarouselRegistration(screenId, carouselId) ?: return false
    if (reg.pageCount <= 0) return false
    val current = carouselPages[reg.carouselKey] ?: initialCarouselPageFromState(reg)
    val next = normalizeCarouselPage(current + delta, reg.pageCount, reg.loop)
    selectCarouselPage(reg.carouselKey, next, reg.stateVar)
    return true
}

private fun ScreenPresentationSession.resolveCarouselRegistration(
    screenId: String,
    carouselId: String?,
): CarouselRegistration? {
    if (!carouselId.isNullOrEmpty()) {
        carouselRegistrations["$screenId:$carouselId"]?.let { return it }
        val byKey = carouselRegistrations.values.firstOrNull {
            it.screenId == screenId && it.carouselKey == carouselId
        }
        if (byKey != null) return byKey
    } else {
        val activeRegs = carouselRegistrations.values.filter { it.screenId == screenId }
        if (activeRegs.size == 1) return activeRegs.first()
    }
    // Fallback for calls before initial composition (e.g. session-level tests).
    val screen = flow.screenById(screenId) ?: return null
    val found = findCarouselOnScreen(screen.header?.child, "header", screenId, carouselId)
        ?: findCarouselOnScreen(screen.body?.child, "body", screenId, carouselId)
        ?: findCarouselOnScreen(screen.footer?.child, "footer", screenId, carouselId)
        ?: return null
    val (node, path) = found
    val reg = CarouselRegistration(
        screenId = screenId,
        carouselId = node.id?.takeIf { it.isNotEmpty() } ?: node.properties["id"].jsonString(),
        carouselKey = node.stableIdentity(screenId, path),
        pageCount = node.children.size,
        loop = node.properties["loop"].jsonBool() == true,
        stateVar = node.properties["stateVar"].jsonString(),
    )
    val regKey = if (!reg.carouselId.isNullOrEmpty()) "$screenId:${reg.carouselId}" else reg.carouselKey
    carouselRegistrations[regKey] = reg
    return reg
}

private fun ScreenPresentationSession.findCarouselOnScreen(
    node: ScreenNode?,
    path: String,
    screenId: String,
    targetId: String?,
): Pair<ScreenNode, String>? {
    if (node == null) return null
    if (node.type == "Carousel") {
        val logicalId = node.id?.takeIf { it.isNotEmpty() } ?: node.properties["id"].jsonString()
        val nodeId = node.properties["nodeId"].jsonString()
        val key = node.stableIdentity(screenId, path)
        val matches = if (targetId.isNullOrEmpty()) {
            true
        } else {
            logicalId == targetId || nodeId == targetId || key == targetId
        }
        if (matches) return node to path
    }
    findCarouselOnScreen(node.child, "$path.child", screenId, targetId)?.let { return it }
    node.children.forEachIndexed { index, child ->
        findCarouselOnScreen(child, "$path[$index]", screenId, targetId)?.let { return it }
    }
    return null
}

private fun ScreenPresentationSession.initialCarouselPageFromState(reg: CarouselRegistration): Int {
    val stateVar = reg.stateVar ?: return 0
    val raw = (stateStore.getVar(stateVar) as? Number)?.toDouble() ?: return 0
    if (!raw.isFinite()) return 0
    return normalizeCarouselPage(raw.toInt(), reg.pageCount, reg.loop)
}

/**
 * Returns the persisted stable tab identity key for [tabsKey], if set.
 */
internal fun ScreenPresentationSession.activeTabImpl(tabsKey: String): String? = activeTabs[tabsKey]

/**
 * Persists the selected stable tab identity key for [tabsKey].
 */
internal fun ScreenPresentationSession.setActiveTabImpl(tabsKey: String, tabKey: String) {
    if (terminalFlag.get() || isStoreBusy || tabKey.isEmpty()) return
    activeTabs[tabsKey] = tabKey
    reconcileActiveScreenState()
}

/**
 * Returns the session-scoped expanded state for [accordionKey], falling back to [defaultExpanded].
 */
internal fun ScreenPresentationSession.isAccordionExpandedImpl(
    accordionKey: String,
    defaultExpanded: Boolean = false,
): Boolean = accordionStates[accordionKey]
    ?: stateStore.isAccordionExpanded(accordionKey)
    ?: defaultExpanded

/**
 * Persists the session-scoped expanded state for [accordionKey].
 */
internal fun ScreenPresentationSession.setAccordionExpandedImpl(accordionKey: String, expanded: Boolean) {
    if (terminalFlag.get()) return
    accordionStates[accordionKey] = expanded
    stateStore.setAccordionExpanded(accordionKey, expanded)
}

internal fun ScreenPresentationSession.countdownAnchorFor(
    countdownKey: String,
    targetSignature: String,
    format: String,
    untilSeconds: Double?,
    durationMs: Long?,
): CountdownAnchor {
    val existing = countdownAnchors[countdownKey]
    if (existing != null && existing.targetSignature == targetSignature) {
        return existing
    }
    return countdownAnchors.compute(countdownKey) { _, current ->
        if (current != null && current.targetSignature == targetSignature) {
            current
        } else {
            if (current != null) {
                firedCountdowns.remove(countdownKey)
            }
            val initialRemainingMs = when {
                durationMs != null -> durationMs.coerceAtLeast(0L)
                untilSeconds != null && untilSeconds.isFinite() -> {
                    ((untilSeconds * 1000.0) - wallClockMsProvider().toDouble())
                        .coerceAtLeast(0.0)
                        .toLong()
                }
                else -> 0L
            }
            val initialSeconds = CountdownMath.remainingSecondsFromMs(initialRemainingMs)
            CountdownAnchor(
                targetSignature = targetSignature,
                anchorElapsedMs = elapsedMsProvider(),
                initialRemainingMs = initialRemainingMs,
                firstFieldWidth = CountdownMath.firstFieldWidth(format, initialSeconds),
            )
        }
    }!!
}

internal fun ScreenPresentationSession.remainingCountdownMs(anchor: CountdownAnchor): Long {
    val elapsed = (elapsedMsProvider() - anchor.anchorElapsedMs).coerceAtLeast(0L)
    return (anchor.initialRemainingMs - elapsed).coerceAtLeast(0L)
}

internal fun ScreenPresentationSession.markCountdownCompletedOnce(countdownKey: String): Boolean =
    !terminalFlag.get() && firedCountdowns.add(countdownKey)
