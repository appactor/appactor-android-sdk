package com.appactor.ui

import com.appactor.screens.MatchBranchResult
import com.appactor.screens.MatchBranchSelector
import com.appactor.screens.ResolvedScreen
import com.appactor.screens.ScreenNode
import com.appactor.screens.jsonArr
import com.appactor.screens.jsonInt
import com.appactor.screens.jsonObj
import com.appactor.screens.jsonString
import com.appactor.screens.stableIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

internal const val OFFERINGS_RETRY_TIMEOUT_MS: Long = 10_000L

/**
 * Captures the immutable pricing/terms snapshot first rendered on the current screen for
 * `(offeringKey, packageKey)`. Subsequent re-renders or cache refreshes never overwrite it.
 */
internal fun ScreenPresentationSession.recordDisplayedPackageTerms(
    offeringKey: String?,
    packageKey: String,
    terms: ScreenPackageTerms?,
) {
    if (terms == null) return
    val normalizedKey = packageKey.takeIf { it.isNotBlank() } ?: return
    val normalizedOffering = offeringKey?.takeIf { it.isNotBlank() }
    displayedTermsByKey.putIfAbsent(normalizedOffering to normalizedKey, terms)
}

internal fun ScreenPresentationSession.seedResolvedPackages(
    offeringKey: String?,
    resolved: Map<String, ResolvedCheckoutPackage>,
) {
    if (resolved.isEmpty()) return
    val normalizedOffering = offeringKey?.takeIf { it.isNotBlank() }
    if (normalizedOffering == null) {
        val summaryUpdates = LinkedHashMap<String, ScreenPackageSummary>(packages.size + resolved.size)
        summaryUpdates.putAll(packages)
        for ((key, pkg) in resolved) {
            resolvedOfferingPackages[null to key] = pkg
            summaryUpdates[key] = pkg.summary
        }
        packages = summaryUpdates
    } else {
        for ((key, pkg) in resolved) {
            resolvedOfferingPackages[normalizedOffering to key] = pkg
        }
    }
    offeringsSettledFor.add(normalizedOffering ?: "__current__")
    reconcileActiveScreenState()
    notifyStateChanged()
}

internal fun ScreenPresentationSession.loadOfferingsIfNeeded() {
    val gateway = checkoutGateway ?: return
    if (terminalFlag.get()) return
    val offeringKeys = collectReferencedOfferings()
    for (offeringKey in offeringKeys) {
        val cacheKey = offeringKey ?: "__current__"
        if (!offeringsLoadedFor.add(cacheKey)) continue
        launchOfferingLoad(gateway, offeringKey, cacheKey)
    }
}

internal suspend fun ScreenPresentationSession.awaitOfferingsRetry(
    extraOfferingKey: String? = null,
    timeoutMs: Long = OFFERINGS_RETRY_TIMEOUT_MS,
) {
    val gateway = checkoutGateway ?: return
    if (terminalFlag.get()) return
    val offeringKeys = collectReferencedOfferings().let { base ->
        val normalizedExtra = extraOfferingKey?.takeIf { it.isNotBlank() }
        if (normalizedExtra != null && normalizedExtra !in base) base + normalizedExtra else base
    }
    val jobs = ArrayList<Job>(offeringKeys.size)
    for (offeringKey in offeringKeys) {
        val cacheKey = offeringKey ?: "__current__"
        if (offeringsLoadedFor.add(cacheKey)) {
            jobs.add(launchOfferingLoad(gateway, offeringKey, cacheKey))
        } else {
            inFlightOfferingLoads[cacheKey]?.let(jobs::add)
        }
    }
    if (jobs.isEmpty()) return
    withTimeoutOrNull(timeoutMs) {
        jobs.forEach { it.join() }
    }
}

private fun ScreenPresentationSession.launchOfferingLoad(
    gateway: ScreenCheckoutGateway,
    offeringKey: String?,
    cacheKey: String,
): Job {
    val job = actionScope.launch(start = CoroutineStart.LAZY) {
        var succeeded = false
        var wasCancelled = false
        try {
            val loaded = gateway.fetchOfferings(
                forceRefresh = false,
                offeringKey = offeringKey,
                language = flow.language,
            )
            if (loaded.isNotEmpty()) {
                succeeded = true
                offeringsSettledFor.add(cacheKey)
                if (!terminalFlag.get()) {
                    withContext(mainDispatcher) {
                        if (!terminalFlag.get()) {
                            seedResolvedPackages(offeringKey, loaded)
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            wasCancelled = true
            throw cancelled
        } catch (_: Throwable) {
            // Allow a subsequent loadOfferingsIfNeeded() call to retry after transient failure.
        } finally {
            coroutineContext[Job]?.let { self -> inFlightOfferingLoads.remove(cacheKey, self) }
            if (!succeeded) {
                offeringsLoadedFor.remove(cacheKey)
            }
            if (!wasCancelled) {
                val newlySettled = offeringsSettledFor.add(cacheKey)
                if (!succeeded && newlySettled && !terminalFlag.get()) {
                    withContext(mainDispatcher) {
                        if (!terminalFlag.get()) {
                            reconcileActiveScreenState()
                            notifyStateChanged()
                        }
                    }
                }
            }
        }
    }
    inFlightOfferingLoads[cacheKey] = job
    job.start()
    return job
}

private fun ScreenPresentationSession.collectReferencedOfferings(): Set<String?> {
    val keys = LinkedHashSet<String?>()
    keys.add(null)
    fun walkJson(obj: JsonObject?) {
        if (obj == null) return
        when (obj["type"].jsonString()) {
            "Package" -> {
                obj["offering"].jsonString()?.takeIf { it.isNotBlank() }?.let(keys::add)
            }
            "Match" -> {
                obj["cases"].jsonArr()?.forEach { entry ->
                    walkJson(entry.jsonObj()?.get("child").jsonObj())
                }
                walkJson(obj["default"].jsonObj())
            }
        }
        walkJson(obj["child"].jsonObj())
        obj["children"].jsonArr()?.forEach { elem -> walkJson(elem.jsonObj()) }
    }
    fun walk(node: ScreenNode?) {
        if (node == null) return
        when (node.type) {
            "Package" -> {
                node.properties["offering"].jsonString()?.takeIf { it.isNotBlank() }?.let(keys::add)
            }
            "Match" -> {
                node.properties["cases"].jsonArr()?.forEach { entry ->
                    walkJson(entry.jsonObj()?.get("child").jsonObj())
                }
                walkJson(node.properties["default"].jsonObj())
            }
        }
        walk(node.child)
        node.children.forEach(::walk)
    }
    for (screen in flow.screens) {
        walk(screen.header?.child)
        walk(screen.body?.child)
        walk(screen.footer?.child)
    }
    return keys
}

internal fun ScreenPresentationSession.resolveSelectOfferingKey(
    action: JsonObject,
    explicitPkgKey: String?,
    localPackageKey: String?,
    localOfferingKey: String?,
): String? {
    action["offering"].jsonString()?.takeIf { it.isNotBlank() }?.let { return it }
    return if (explicitPkgKey == null || explicitPkgKey == localPackageKey) {
        localOfferingKey?.takeIf { it.isNotBlank() }
    } else {
        null
    }
}

private data class ScreenPackageInspection(
    val hasPackageNodes: Boolean,
    val eligible: List<Pair<String?, String>>,
    val referencedOfferings: Set<String?>,
    val referencedOfferingsByKey: Map<String, Set<String?>>,
)

internal fun ScreenPresentationSession.isOfferingLoadedOrSettled(offering: String?): Boolean {
    val cacheKey = offering ?: "__current__"
    if (cacheKey in offeringsSettledFor) return true
    return if (offering == null) {
        packages.isNotEmpty() || resolvedOfferingPackages.keys.any { it.first == null }
    } else {
        resolvedOfferingPackages.keys.any { it.first == offering }
    }
}

internal fun ScreenPresentationSession.hasUnsettledReferencedOfferings(
    offeringKey: String?,
    packageKey: String?,
): Boolean {
    val normalizedOffering = offeringKey?.takeIf { it.isNotBlank() }
    val normalizedKey = packageKey?.takeIf { it.isNotBlank() } ?: return false
    if (normalizedOffering != null) {
        return !isOfferingLoadedOrSettled(normalizedOffering)
    }
    val screen = currentScreen() ?: return false
    val inspection = inspectScreenPackages(screen)
    return inspection.referencedOfferingsByKey[normalizedKey]
        ?.any { !isOfferingLoadedOrSettled(it) } == true
}

internal fun ScreenPresentationSession.reconcileSelectedPackage(forceClearWhenNoEligible: Boolean = false): Pair<String?, String>? {
    val current = selectedPackageKey?.takeIf { it.isNotBlank() }?.let {
        selectedOfferingKey?.takeIf { off -> off.isNotBlank() } to it
    }
    val screen = currentScreen() ?: return current
    val inspection = inspectScreenPackages(screen)
    if (!inspection.hasPackageNodes) {
        return current
    }
    val hasLoadedForScreen = if (inspection.referencedOfferings.isEmpty()) {
        packages.isNotEmpty() || resolvedOfferingPackages.isNotEmpty()
    } else {
        inspection.referencedOfferings.any(::isOfferingLoadedOrSettled)
    }
    if (inspection.eligible.isEmpty() && !hasLoadedForScreen && !forceClearWhenNoEligible) {
        return current
    }
    // Preserve pending defaultPackage (or explicit selection) while its referenced offering is still unloaded.
    val awaitingCurrentOffering = !forceClearWhenNoEligible &&
        current != null &&
        current !in inspection.eligible &&
        (
            (current.first != null && !isOfferingLoadedOrSettled(current.first)) ||
                (
                    current.first == null &&
                        inspection.referencedOfferingsByKey[current.second]
                            ?.any { !isOfferingLoadedOrSettled(it) } == true
                    )
            )
    if (awaitingCurrentOffering) {
        return current
    }
    val resolved = when {
        current != null && current in inspection.eligible -> current
        current != null && current.first == null -> {
            // Screen defaultPackage carries no offering; match explicit-offering packages with the same key.
            inspection.eligible.firstOrNull { it.second == current.second } ?: inspection.eligible.firstOrNull()
        }
        else -> inspection.eligible.firstOrNull()
    }
    if (resolved != current) {
        selectPackage(resolved?.second, resolved?.first)
    }
    return resolved
}

private fun ScreenPresentationSession.inspectScreenPackages(screen: ResolvedScreen): ScreenPackageInspection {
    var hasPackageNodes = false
    val eligible = ArrayList<Pair<String?, String>>()
    val referencedOfferings = LinkedHashSet<String?>()
    val referencedOfferingsByKey = LinkedHashMap<String, MutableSet<String?>>()
    val condCtx by lazy(LazyThreadSafetyMode.NONE) { conditionContext() }

    fun containsPackageJson(obj: JsonObject?): Boolean {
        if (obj == null) return false
        when (obj["type"].jsonString()) {
            "Package" -> return true
            "Match" -> {
                obj["cases"].jsonArr()?.forEach { entry ->
                    if (containsPackageJson(entry.jsonObj()?.get("child").jsonObj())) return true
                }
                if (containsPackageJson(obj["default"].jsonObj())) return true
            }
        }
        if (containsPackageJson(obj["child"].jsonObj())) return true
        obj["children"].jsonArr()?.forEach { elem ->
            if (containsPackageJson(elem.jsonObj())) return true
        }
        return false
    }

    fun containsPackageNode(node: ScreenNode?): Boolean {
        if (node == null) return false
        when (node.type) {
            "Package" -> return true
            "Match" -> {
                node.properties["cases"].jsonArr()?.forEach { entry ->
                    if (containsPackageJson(entry.jsonObj()?.get("child").jsonObj())) return true
                }
                if (containsPackageJson(node.properties["default"].jsonObj())) return true
            }
        }
        if (containsPackageNode(node.child)) return true
        return node.children.any(::containsPackageNode)
    }

    fun visit(node: ScreenNode?, path: String) {
        if (node == null) return
        when (node.type) {
            "Package" -> {
                hasPackageNodes = true
                val pkgKey = node.properties["key"].jsonString()?.takeIf { it.isNotBlank() } ?: return
                val offeringKey = node.properties["offering"].jsonString()?.takeIf { it.isNotBlank() }
                referencedOfferings.add(offeringKey)
                referencedOfferingsByKey.getOrPut(pkgKey) { LinkedHashSet() }.add(offeringKey)
                val summary = packageSummary(offeringKey, pkgKey) ?: return
                val drawnFor = node.properties["drawnFor"].jsonString()
                if (isDrawnForPackage(drawnFor, summary, flow.storeWords)) {
                    eligible.add(offeringKey to pkgKey)
                }
            }
            "Match" -> {
                if (!hasPackageNodes) hasPackageNodes = containsPackageNode(node)
                val selected = MatchBranchSelector.selectMatchBranch(node, condCtx)
                val branchChild = when (selected) {
                    is MatchBranchResult.Case -> selected.child
                    is MatchBranchResult.Default -> selected.child
                    null -> null
                }
                visit(branchChild, "$path.match")
            }
            "Tabs" -> {
                if (!hasPackageNodes) hasPackageNodes = containsPackageNode(node)
                val tabs = node.children
                if (tabs.isEmpty()) return
                val tabsKey = node.stableIdentity(screen.id, path)
                val tabIds = tabs.mapIndexed { index, tab -> tabIdentityKey(tab, index) }
                val opens = (node.properties["opens"].jsonInt() ?: 0).coerceIn(0, tabs.lastIndex)
                val tabScopes = tabs.map(::collectTabPackageScopes)
                val holdsPackages = tabScopes.any { it.isNotEmpty() }
                val hasAnyLoaded = packages.isNotEmpty() || resolvedOfferingPackages.isNotEmpty()
                val isScopeAvailable: (Pair<String?, String>) -> Boolean = { scope ->
                    packageSummary(scope.first, scope.second) != null
                }
                fun isTabDisabled(index: Int): Boolean =
                    holdsPackages && hasAnyLoaded &&
                        resolveTabPackageScope(tabs[index], tabScopes[index], hasAnyLoaded, isScopeAvailable) == null
                val firstAvailableIndex = if (holdsPackages && hasAnyLoaded) {
                    tabs.indices.firstOrNull { !isTabDisabled(it) } ?: -1
                } else {
                    -1
                }
                val persistedIndex = activeTabs[tabsKey]
                    ?.let { id -> tabIds.indexOf(id).takeIf { it >= 0 && !isTabDisabled(it) } }
                val pkgHolderIndex = if (holdsPackages) {
                    findTabPackageHolderIndex(
                        tabScopes = tabScopes,
                        selectedOfferingKey = selectedOfferingKey,
                        selectedPackageKey = selectedPackageKey,
                        isTabDisabled = ::isTabDisabled,
                    )
                } else {
                    -1
                }
                val rawActiveIndex = when {
                    persistedIndex != null -> persistedIndex
                    pkgHolderIndex >= 0 -> pkgHolderIndex
                    else -> opens
                }
                val activeIndex = if (isTabDisabled(rawActiveIndex) && firstAvailableIndex >= 0) {
                    firstAvailableIndex
                } else {
                    rawActiveIndex
                }
                val activeTabNode = tabs[activeIndex]
                val activeContent = if (activeTabNode.type == "Tab") activeTabNode.child else activeTabNode
                visit(activeContent, "$path.tab[$activeIndex]")
            }
            "Button" -> visit(node.child, "$path.buttonChild")
            "Row" -> node.children.forEachIndexed { index, child -> visit(child, "$path.row[$index]") }
            "Column" -> node.children.forEachIndexed { index, child -> visit(child, "$path.col[$index]") }
            "Stack" -> node.children.forEachIndexed { index, child -> visit(child, "$path.stack[$index]") }
            "HScroll" -> node.children.forEachIndexed { index, child -> visit(child, "$path.hscroll[$index]") }
            "Grid" -> node.children.forEachIndexed { index, child -> visit(child, "$path.grid[$index]") }
            "Wrap" -> node.children.forEachIndexed { index, child -> visit(child, "$path.wrap[$index]") }
            "Carousel" -> node.children.forEachIndexed { index, child -> visit(child, "$path.page[$index]") }
            "Accordion" -> visit(node.child, "$path.accordionBody")
            else -> {
                visit(node.child, "$path.child")
                node.children.forEachIndexed { index, child -> visit(child, "$path[$index]") }
            }
        }
    }

    visit(screen.header?.child, "header")
    visit(screen.body?.child, "body")
    visit(screen.footer?.child, "footer")
    return ScreenPackageInspection(
        hasPackageNodes = hasPackageNodes,
        eligible = eligible,
        referencedOfferings = referencedOfferings,
        referencedOfferingsByKey = referencedOfferingsByKey,
    )
}

