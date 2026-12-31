package com.appactor.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.appactor.screens.ScreenNode
import com.appactor.screens.jsonArr
import com.appactor.screens.jsonBool
import com.appactor.screens.jsonDouble
import com.appactor.screens.jsonInt
import com.appactor.screens.jsonObj
import com.appactor.screens.jsonString
import com.appactor.screens.stableIdentity
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put


/**
 * Locale-invariant stable identity for a `<Tab>` node. Never falls back to translated `title`.
 */
internal fun tabIdentityKey(tab: ScreenNode, index: Int): String =
    tab.properties["nodeId"].jsonString()?.takeIf { it.isNotBlank() }
        ?: tab.id?.takeIf { it.isNotBlank() }
        ?: tab.properties["defaultPackage"].jsonString()?.takeIf { it.isNotBlank() }
        ?: tab.properties["testTag"].jsonString()?.takeIf { it.isNotBlank() }
        ?: "tab_$index"

/**
 * Collects `(offeringKey, packageKey)` scopes referenced by a `<Tab>`'s descendant `<Package>`
 * nodes (including `<Match>` branches), falling back to `defaultPackage`/`packages` with
 * `offeringKey = null` when no descendant `<Package>` declares that key.
 */
internal fun collectTabPackageScopes(tab: ScreenNode): List<Pair<String?, String>> {
    val scopes = ArrayList<Pair<String?, String>>()
    val seenScopes = HashSet<Pair<String?, String>>()
    val seenPackageKeys = HashSet<String>()

    fun record(offeringKey: String?, packageKey: String?) {
        val normalizedKey = packageKey?.takeIf { it.isNotBlank() } ?: return
        val normalizedOffering = offeringKey?.takeIf { it.isNotBlank() }
        val scope = normalizedOffering to normalizedKey
        if (seenScopes.add(scope)) {
            scopes.add(scope)
            seenPackageKeys.add(normalizedKey)
        }
    }

    fun walkJson(obj: JsonObject?) {
        if (obj == null) return
        when (obj["type"].jsonString()) {
            "Package" -> {
                record(obj["offering"].jsonString(), obj["key"].jsonString())
                return
            }
            "Match" -> {
                obj["cases"].jsonArr()?.forEach { entry ->
                    walkJson(entry.jsonObj()?.get("child").jsonObj())
                }
                walkJson(obj["default"].jsonObj())
                return
            }
        }
        walkJson(obj["child"].jsonObj())
        obj["children"].jsonArr()?.forEach { elem -> walkJson(elem.jsonObj()) }
    }

    fun walk(node: ScreenNode?) {
        if (node == null) return
        when (node.type) {
            "Package" -> {
                record(node.properties["offering"].jsonString(), node.properties["key"].jsonString())
                return
            }
            "Match" -> {
                node.properties["cases"].jsonArr()?.forEach { entry ->
                    walkJson(entry.jsonObj()?.get("child").jsonObj())
                }
                walkJson(node.properties["default"].jsonObj())
                return
            }
        }
        walk(node.child)
        node.children.forEach(::walk)
    }

    walk(tab)
    tab.properties["defaultPackage"].jsonString()
        ?.takeIf { it.isNotBlank() && it !in seenPackageKeys }
        ?.let { record(null, it) }
    tab.properties["packages"].jsonArr()?.forEach { elem ->
        val key = elem.jsonString()?.takeIf { it.isNotBlank() } ?: return@forEach
        if (key !in seenPackageKeys) {
            record(null, key)
        }
    }
    return scopes
}

internal fun resolveTabPackageScope(
    tab: ScreenNode,
    scopes: List<Pair<String?, String>>,
    hasAnyLoaded: Boolean,
    isScopeAvailable: (Pair<String?, String>) -> Boolean,
): Pair<String?, String>? {
    val defaultPkg = tab.properties["defaultPackage"].jsonString()?.takeIf { it.isNotBlank() }
    val defaultCandidate: Pair<String?, String>? = if (defaultPkg != null) {
        val matching = scopes.filter { it.second == defaultPkg }
        when {
            matching.size == 1 -> matching[0]
            matching.isNotEmpty() -> matching.firstOrNull(isScopeAvailable) ?: matching.first()
            else -> null to defaultPkg
        }
    } else {
        null
    }
    if (!hasAnyLoaded) return defaultCandidate ?: scopes.firstOrNull()
    if (defaultCandidate != null && isScopeAvailable(defaultCandidate)) return defaultCandidate
    return scopes.firstOrNull(isScopeAvailable)
}

internal fun findTabPackageHolderIndex(
    tabScopes: List<List<Pair<String?, String>>>,
    selectedOfferingKey: String?,
    selectedPackageKey: String?,
    isTabDisabled: (Int) -> Boolean,
): Int {
    val normalizedPkg = selectedPackageKey?.takeIf { it.isNotBlank() } ?: return -1
    val normalizedOffering = selectedOfferingKey?.takeIf { it.isNotBlank() }
    val exactEnabled = tabScopes.indices.firstOrNull { idx ->
        !isTabDisabled(idx) && (normalizedOffering to normalizedPkg) in tabScopes[idx]
    }
    if (exactEnabled != null) return exactEnabled
    if (normalizedOffering != null) return -1
    return tabScopes.indices.firstOrNull { idx ->
        !isTabDisabled(idx) && tabScopes[idx].any { it.second == normalizedPkg }
    } ?: -1
}


@Composable
internal fun RenderTabs(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    val tabs = node.children
    if (tabs.isEmpty()) return

    val props = node.properties
    val session = context.session
    // Subscribe to stateRevision so explicit-offering loads in resolvedOfferingPackages trigger recomposition.
    session?.stateRevision
    val tabsKey = node.stableIdentity(context.screenId, context.path)
    val look = props["look"].jsonString() ?: "segment"
    val a11yLabel = props["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() }
    val opens = (props["opens"].jsonInt() ?: 0).coerceIn(0, tabs.lastIndex)

    val barObj = props["bar"].jsonObj()
    val minHeight = barObj?.get("minHeight").jsonDouble()?.toFloat()?.coerceAtLeast(24f) ?: 44f
    val inset = barObj?.get("inset").jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 2f
    val cornerRadius = barObj?.get("cornerRadius").jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 10f
    val lineWidth = barObj?.get("lineWidth").jsonDouble()?.toFloat()?.coerceAtLeast(1f) ?: 2f
    val hairlineWidth = barObj?.get("hairlineWidth").jsonDouble()?.toFloat()?.coerceAtLeast(0.5f) ?: 1f
    val gap = barObj?.get("gap").jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 12f
    val titleInsetX = barObj?.get("titleInsetX").jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 8f
    val titleInsetY = barObj?.get("titleInsetY").jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 4f
    val refusedOpacity = barObj?.get("refusedOpacity").jsonDouble()?.toFloat()?.coerceIn(0f, 1f) ?: 0.4f

    val titleObj = barObj?.get("title").jsonObj()
    val titleFontSize = titleObj?.get("fontSize").jsonDouble()?.toFloat()?.coerceAtLeast(1f) ?: 15f
    val titleFontWeight = FontWeight((titleObj?.get("fontWeight").jsonInt() ?: 600).coerceIn(100, 900))
    val titleFontFamily = resolveFontFamily(titleObj?.get("fontFamily").jsonString(), null)

    val selectedColor = SurfaceParser.resolveColor(barObj?.get("selectedColor"), context.isDark)
        ?: if (context.isDark) Color.White else Color.Black
    val unselectedColor = SurfaceParser.resolveColor(barObj?.get("unselectedColor"), context.isDark)
        ?: if (context.isDark) Color(0x99EBEBF5) else Color(0x993C3C43)
    val trackColor = SurfaceParser.resolveColor(barObj?.get("trackColor"), context.isDark)
        ?: if (context.isDark) Color(0xFF2C2C2E) else Color(0xFFE5E5EA)
    val thumbColor = SurfaceParser.resolveColor(barObj?.get("thumbColor"), context.isDark)
        ?: if (context.isDark) Color.Black else Color.White
    val hairlineColor = SurfaceParser.resolveColor(barObj?.get("hairlineColor"), context.isDark)
        ?: if (context.isDark) Color(0xFF38383A) else Color(0xFFC6C6C8)

    val tabIds = tabs.mapIndexed { index, tab -> tabIdentityKey(tab, index) }
    val tabScopes = tabs.map(::collectTabPackageScopes)
    val holdsPackages = tabScopes.any { it.isNotEmpty() }
    val selectedPkgKey = context.effectiveSelectedPackageKey
    val selectedOfferingKey = context.effectiveSelectedOfferingKey
    val hasAnyLoaded = context.packages.isNotEmpty() || session?.resolvedOfferingPackages?.isNotEmpty() == true
    val isScopeAvailable: (Pair<String?, String>) -> Boolean = { scope ->
        context.packageSummary(scope.first, scope.second) != null
    }

    fun drawableScopeFor(index: Int): Pair<String?, String>? =
        resolveTabPackageScope(tabs[index], tabScopes[index], hasAnyLoaded, isScopeAvailable)

    fun isTabDisabled(index: Int): Boolean =
        holdsPackages && hasAnyLoaded && drawableScopeFor(index) == null

    val firstAvailableIndex = if (holdsPackages && hasAnyLoaded) {
        tabs.indices.firstOrNull { !isTabDisabled(it) } ?: -1
    } else {
        -1
    }
    val initialPkgHolderIndex = if (holdsPackages) {
        findTabPackageHolderIndex(tabScopes, selectedOfferingKey, selectedPkgKey, ::isTabDisabled)
    } else {
        -1
    }

    var localTabId by remember(tabsKey) {
        val initialIdx = when {
            initialPkgHolderIndex >= 0 -> initialPkgHolderIndex
            firstAvailableIndex >= 0 && isTabDisabled(opens) -> firstAvailableIndex
            else -> opens
        }
        mutableStateOf(tabIds[initialIdx])
    }
    val persistedTabId = session?.activeTab(tabsKey) ?: localTabId
    val pkgHolderIndex = if (session != null && holdsPackages) {
        findTabPackageHolderIndex(tabScopes, selectedOfferingKey, selectedPkgKey, ::isTabDisabled)
    } else {
        -1
    }
    val rawActiveIndex = if (pkgHolderIndex >= 0) {
        pkgHolderIndex
    } else {
        tabIds.indexOf(persistedTabId).takeIf { it >= 0 } ?: opens
    }
    val activeIndex = if (isTabDisabled(rawActiveIndex) && firstAvailableIndex >= 0) {
        firstAvailableIndex
    } else {
        rawActiveIndex
    }

    val parentActive = LocalContentActive.current
    val nodeInteractive = LocalNodeInteractive.current
    val isUnderline = look == "underline"

    Column(
        modifier = extra
            .applyParentPlacement(node, context)
            .applyNodeFrame(node)
            .fillMaxWidth(),
    ) {
        val barModifier = Modifier
            .fillMaxWidth()
            .selectableGroup()
            .semantics {
                if (a11yLabel != null) contentDescription = a11yLabel
            }
            .then(
                if (isUnderline) {
                    Modifier.heightIn(min = minHeight.dp)
                } else {
                    Modifier
                        .heightIn(min = minHeight.dp)
                        .clip(RoundedCornerShape(cornerRadius.dp))
                        .background(trackColor)
                        .padding(inset.dp)
                },
            )

        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = barModifier,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val isStoreBusy = session?.isStoreBusy == true
                tabs.forEachIndexed { index, tab ->
                    val isSelected = index == activeIndex
                    val targetScope = if (holdsPackages) drawableScopeFor(index) else null
                    val isDisabled = isStoreBusy || (holdsPackages && hasAnyLoaded && targetScope == null)
                    val tabTitle = tab.properties["title"].jsonString().orEmpty()
                    val tabTestTag = tab.properties["testTag"].jsonString()

                    val cellModifier = Modifier
                        .weight(1f)
                        .heightIn(min = if (isUnderline) minHeight.dp else (minHeight - inset * 2f).coerceAtLeast(24f).dp)
                        .then(
                            if (!tabTestTag.isNullOrEmpty()) {
                                Modifier.semantics { testTag = tabTestTag }
                            } else {
                                Modifier
                            },
                        )
                        .then(
                            if (!isUnderline && isSelected) {
                                Modifier
                                    .clip(RoundedCornerShape((cornerRadius - inset).coerceAtLeast(0f).dp))
                                    .background(thumbColor)
                            } else {
                                Modifier
                            },
                        )
                        .then(
                            if (!nodeInteractive) {
                                @OptIn(ExperimentalComposeUiApi::class)
                                Modifier
                                    .focusProperties { canFocus = false }
                                    .clearAndSetSemantics { invisibleToUser() }
                            } else {
                                Modifier.selectable(
                                    selected = isSelected,
                                    enabled = !isDisabled,
                                    role = Role.Tab,
                                    onClick = {
                                        if (session?.isStoreBusy == true) return@selectable
                                        val nextId = tabIds[index]
                                        if (session != null) {
                                            session.setActiveTab(tabsKey, nextId)
                                            if (targetScope != null) {
                                                session.selectPackage(targetScope.second, targetScope.first)
                                            }
                                            session.reconcileActiveScreenState()
                                            session.notifyStateChanged()
                                        } else {
                                            localTabId = nextId
                                        }
                                    },
                                )
                            },
                        )
                        .alpha(if (isDisabled) refusedOpacity else 1f)

                    Box(
                        modifier = cellModifier,
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = tabTitle,
                            style = TextStyle(
                                color = if (isSelected) selectedColor else unselectedColor,
                                fontSize = titleFontSize.sp,
                                fontWeight = titleFontWeight,
                                fontFamily = titleFontFamily,
                                textAlign = TextAlign.Center,
                            ),
                            modifier = Modifier.padding(horizontal = titleInsetX.dp, vertical = titleInsetY.dp),
                        )
                        if (isUnderline && isSelected) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .height(lineWidth.dp)
                                    .background(selectedColor),
                            )
                        }
                    }
                }
            }
            if (isUnderline) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(hairlineWidth.dp)
                        .background(hairlineColor),
                )
            }
        }

        if (gap > 0f) {
            Spacer(modifier = Modifier.height(gap.dp))
        }

        // Measure all tab panels so unequal heights reserve the tallest tab without layout jump.
        // Only the active panel is placed; inactive panels also clear focus/semantics and set LocalContentActive=false.
        Layout(
            modifier = Modifier.fillMaxWidth(),
            content = {
                tabs.forEachIndexed { index, tabNode ->
                    val tabContent = if (tabNode.type == "Tab") tabNode.child else tabNode
                    val isActive = index == activeIndex
                    val panelModifier = if (isActive) {
                        Modifier.fillMaxWidth()
                    } else {
                        Modifier
                            .fillMaxWidth()
                            .focusProperties { canFocus = false }
                            .clearAndSetSemantics {}
                    }
                    CompositionLocalProvider(LocalContentActive provides (parentActive && isActive)) {
                        Box(modifier = panelModifier) {
                            if (tabContent != null) {
                                RenderNode(
                                    node = tabContent,
                                    context = context.copy(
                                        path = "${context.path}.tab[$index]",
                                        rowScope = null,
                                        columnScope = null,
                                        boxScope = this,
                                        rowCrossAxisBaseline = false,
                                    ),
                                )
                            }
                        }
                    }
                }
            },
        ) { measurables, constraints ->
            val childConstraints = constraints.copy(minHeight = 0)
            val placeables = measurables.map { it.measure(childConstraints) }
            val width = maxOf(constraints.minWidth, placeables.maxOfOrNull { it.width } ?: 0)
            val height = maxOf(constraints.minHeight, placeables.maxOfOrNull { it.height } ?: 0)
            layout(width, height) {
                placeables.getOrNull(activeIndex)?.placeRelative(0, 0)
            }
        }
    }
}

@Composable
internal fun RenderTab(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    Box(
        modifier = extra
            .applyParentPlacement(node, context)
            .applyNodeFrame(node),
    ) {
        node.child?.let { child ->
            RenderNode(
                node = child,
                context = context.copy(
                    path = "${context.path}.child",
                    rowScope = null,
                    columnScope = null,
                    boxScope = this,
                    rowCrossAxisBaseline = false,
                ),
            )
        }
    }
}

internal data class AccordionResolvedStyle(
    val titleFontSize: Float,
    val titleFontWeight: FontWeight,
    val titleFontFamily: FontFamily,
    val titleColor: Color,
    val iconColor: Color,
    val iconSizeDp: Float,
    val openBackgroundColor: Color?,
    val openBorderColor: Color?,
    val effectiveBorderWidthDp: Float?,
    val effectiveBorderColor: Color?,
    val decoratedNode: ScreenNode,
    val skipBaseBackgroundImage: Boolean,
)

internal fun resolveAccordionStyle(
    node: ScreenNode,
    isDark: Boolean,
    expanded: Boolean,
): AccordionResolvedStyle {
    val props = node.properties
    val titleFontSize = props["titleFontSize"].jsonDouble()?.toFloat()?.coerceAtLeast(1f) ?: 17f
    val titleFontWeight = FontWeight((props["titleFontWeight"].jsonInt() ?: 600).coerceIn(100, 900))
    val titleFontFamily = resolveFontFamily(props["titleFontFamily"].jsonString(), null)
    val titleColor = SurfaceParser.resolveColor(props["titleColor"], isDark)
        ?: if (isDark) Color.White else Color.Black
    val iconColor = SurfaceParser.resolveColor(props["iconColor"], isDark)
        ?: if (isDark) Color(0x99EBEBF5) else Color(0x993C3C43)
    val iconSizeDp = props["iconSize"].jsonDouble()?.toFloat()?.coerceAtLeast(1f) ?: 14f

    val openBgElem = props["openBackground"]
    val openBgColor = SurfaceParser.resolveColor(openBgElem, isDark)
    val openBorderElem = props["openBorderColor"]
    val openBorderColor = SurfaceParser.resolveColor(openBorderElem, isDark)

    val applyOpenBg = expanded && openBgColor != null && openBgElem != null
    val applyOpenBorder = expanded && openBorderColor != null && openBorderElem != null

    val baseBorder = SurfaceParser.border(props["border"], isDark)
    val effectiveBorderWidthDp = when {
        applyOpenBorder -> props["border"].jsonObj()?.get("width").jsonDouble()?.toFloat()?.takeIf { it > 0f } ?: 1f
        else -> baseBorder?.widthDp
    }
    val effectiveBorderColor = if (applyOpenBorder) openBorderColor else baseBorder?.color

    val decoratedNode = if (applyOpenBg || applyOpenBorder) {
        val merged = LinkedHashMap<String, JsonElement>(props.size + 2)
        merged.putAll(props)
        if (applyOpenBg) {
            merged["background"] = buildJsonObject { put("color", openBgElem!!) }
        }
        if (applyOpenBorder) {
            merged["border"] = buildJsonObject {
                put("width", effectiveBorderWidthDp!!.toDouble())
                put("color", openBorderElem!!)
            }
        }
        node.copy(properties = merged)
    } else {
        node
    }

    return AccordionResolvedStyle(
        titleFontSize = titleFontSize,
        titleFontWeight = titleFontWeight,
        titleFontFamily = titleFontFamily,
        titleColor = titleColor,
        iconColor = iconColor,
        iconSizeDp = iconSizeDp,
        openBackgroundColor = openBgColor,
        openBorderColor = openBorderColor,
        effectiveBorderWidthDp = effectiveBorderWidthDp,
        effectiveBorderColor = effectiveBorderColor,
        decoratedNode = decoratedNode,
        skipBaseBackgroundImage = applyOpenBg,
    )
}

@Composable
internal fun RenderAccordion(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    val props = node.properties
    val session = context.session
    val stateKey = node.stableIdentity(context.screenId, context.path)
    val defaultExpanded = props["defaultExpanded"].jsonBool() == true
    val enabled = props["enabled"].jsonBool() != false
    val spacing = props["spacing"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 8f
    val title = props["title"].jsonString().orEmpty()
    val a11yLabel = props["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() }

    var localExpanded by remember(stateKey) {
        mutableStateOf(context.stateStore.isAccordionExpanded(stateKey) ?: defaultExpanded)
    }
    val expanded = session?.isAccordionExpanded(stateKey, defaultExpanded) ?: localExpanded
    val parentActive = LocalContentActive.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val reduceMotion = rememberEffectiveReduceMotion(context.reduceMotionOverride)
    val targetRotation = if (expanded) (if (isRtl) -90f else 90f) else 0f
    val chevronRotation by animateFloatAsState(
        targetValue = targetRotation,
        animationSpec = tween(durationMillis = if (reduceMotion) 0 else 200),
        label = "accordionChevronRotation",
    )

    val style = resolveAccordionStyle(node = node, isDark = context.isDark, expanded = expanded)
    val bgImage = if (style.skipBaseBackgroundImage) null else backgroundImageSpec(props["background"])
    val bgClipShape = resolveNodeClipShape(style.decoratedNode)

    val nodeInteractive = LocalNodeInteractive.current
    val strings = ScreenLocalizedStrings.tableFor(context.language)
    val accordionContent: @Composable () -> Unit = {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .then(
                        if (!nodeInteractive) {
                            @OptIn(ExperimentalComposeUiApi::class)
                            Modifier
                                .focusProperties { canFocus = false }
                                .clearAndSetSemantics { invisibleToUser() }
                        } else {
                            Modifier
                                .clickable(
                                    enabled = enabled,
                                    role = Role.Button,
                                    onClick = {
                                        val next = !expanded
                                        if (session != null) {
                                            session.setAccordionExpanded(stateKey, next)
                                        } else {
                                            localExpanded = next
                                            context.stateStore.setAccordionExpanded(stateKey, next)
                                        }
                                    },
                                )
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    stateDescription = if (expanded) strings.expanded else strings.collapsed
                                    if (a11yLabel != null) contentDescription = a11yLabel
                                }
                        },
                    )
                    .alpha(if (enabled) 1f else 0.5f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = title,
                    style = TextStyle(
                        color = style.titleColor,
                        fontSize = style.titleFontSize.sp,
                        fontWeight = style.titleFontWeight,
                        fontFamily = style.titleFontFamily,
                    ),
                    modifier = Modifier.weight(1f),
                )
                Canvas(
                    modifier = Modifier
                        .size(style.iconSizeDp.dp)
                        .rotate(chevronRotation)
                        .clearAndSetSemantics {},
                ) {
                    val path = Path()
                    val stroke = (1.75f * (style.iconSizeDp / 14f)).dp.toPx()
                    if (isRtl) {
                        path.moveTo(size.width * 0.65f, size.height * 0.2f)
                        path.lineTo(size.width * 0.32f, size.height * 0.5f)
                        path.lineTo(size.width * 0.65f, size.height * 0.8f)
                    } else {
                        path.moveTo(size.width * 0.35f, size.height * 0.2f)
                        path.lineTo(size.width * 0.68f, size.height * 0.5f)
                        path.lineTo(size.width * 0.35f, size.height * 0.8f)
                    }
                    drawPath(
                        path = path,
                        color = style.iconColor,
                        style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
                    )
                }
            }

            // Collapsed content is NOT composed at all so focus/semantics/Video cannot leak.
            if (expanded && node.child != null) {
                if (spacing > 0f) {
                    Spacer(modifier = Modifier.height(spacing.dp))
                }
                CompositionLocalProvider(LocalContentActive provides parentActive) {
                    RenderNode(
                        node = node.child!!,
                        context = context.copy(
                            path = "${context.path}.accordionBody",
                            rowScope = null,
                            columnScope = null,
                            boxScope = null,
                            rowCrossAxisBaseline = false,
                        ),
                    )
                }
            }
        }
    }

    val outerModifier = extra
        .applyParentPlacement(node, context)
        .applyNodeFrame(node)
        .fillMaxWidth()

    Box(
        modifier = outerModifier.applyBoxDecoration(style.decoratedNode, context.isDark, applyInnerPadding = bgImage == null),
        propagateMinConstraints = bgImage != null,
    ) {
        if (bgImage != null) {
            ScreenBackgroundImageLayer(
                imageSpec = bgImage,
                clipShape = bgClipShape,
                modifier = Modifier.matchParentSize(),
            )
            Box(modifier = Modifier.padding(SurfaceParser.padding(props["padding"]).toPaddingValues())) {
                accordionContent()
            }
        } else {
            accordionContent()
        }
    }
}

