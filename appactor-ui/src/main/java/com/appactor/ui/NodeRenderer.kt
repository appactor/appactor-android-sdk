package com.appactor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import com.appactor.screens.ConditionContext
import com.appactor.screens.FlowStateStore
import com.appactor.screens.MatchBranchResult
import com.appactor.screens.MatchBranchSelector
import com.appactor.screens.ScreenLocaleResolver
import com.appactor.screens.ScreenNode
import com.appactor.screens.StoreWords
import com.appactor.screens.jsonBool
import com.appactor.screens.jsonDouble
import com.appactor.screens.jsonInt
import com.appactor.screens.jsonObj
import com.appactor.screens.jsonString
import com.appactor.screens.partIndex
import com.appactor.screens.stableIdentity

internal data class NodeRenderContext(
    val screenId: String,
    val path: String,
    val isDark: Boolean,
    val stateStore: FlowStateStore,
    val session: ScreenPresentationSession?,
    val actionRouter: ScreenActionRouter?,
    val rowScope: RowScope? = null,
    val columnScope: ColumnScope? = null,
    val boxScope: BoxScope? = null,
    val rowCrossAxisBaseline: Boolean = false,
    val storeWordsOverride: StoreWords? = null,
    val languageOverride: String? = null,
    val packagesOverride: Map<String, ScreenPackageSummary>? = null,
    val selectedPackageKeyOverride: String? = null,
    val reduceMotionOverride: Boolean? = null,
    val isScreenActive: Boolean = true,
    val staggerDelayMs: Int = 0,
) {
    val storeWords: StoreWords
        get() = session?.flow?.storeWords ?: storeWordsOverride ?: StoreWords()

    val language: String
        get() = session?.flow?.language ?: languageOverride ?: ScreenLocaleResolver.DEFAULT_LANGUAGE

    val packages: Map<String, ScreenPackageSummary>
        get() = session?.packages ?: packagesOverride.orEmpty()

    fun packageSummary(offeringKey: String?, lookupKey: String): ScreenPackageSummary? =
        if (session != null) {
            session.packageSummary(offeringKey, lookupKey)
        } else {
            packagesOverride?.get(lookupKey)
        }

    val effectiveSelectedPackageKey: String?
        get() = session?.selectedPackageKey ?: selectedPackageKeyOverride

    val effectiveSelectedOfferingKey: String?
        get() = session?.selectedOfferingKey

    fun selectedPackageSummary(): ScreenPackageSummary? {
        val key = effectiveSelectedPackageKey ?: return null
        return packageSummary(effectiveSelectedOfferingKey, key)
    }

    fun isPackageSelected(offeringKey: String?, lookupKey: String): Boolean =
        if (session != null) {
            session.isPackageSelected(lookupKey, offeringKey)
        } else {
            selectedPackageKeyOverride == lookupKey
        }

    fun conditionContext(): ConditionContext {
        if (session != null) return session.conditionContext()
        val pkgMap = PackageVariableResolver.packageConditionMap(
            selectedKey = effectiveSelectedPackageKey,
            summary = selectedPackageSummary(),
            storeWords = storeWords,
        )
        val base = stateStore.toConditionContext(packageScope = pkgMap)
        val answerMap = ScreenInputMath.buildAnswerScopeMap(
            screen = null,
            stateStore = stateStore,
            baseContext = base,
            answerCatalog = emptyMap(),
            includesAnswerKeys = emptySet(),
        )
        return base.copy(answer = answerMap)
    }

    fun resolveAnswerText(name: String): String? {
        if (session != null) return session.formatAnswerText(name)
        val raw: Any? = stateStore.getChoiceAnswer(name)
            ?: stateStore.getFieldAnswer(name)
            ?: stateStore.getBooleanAnswer(name)
            ?: stateStore.getNumberAnswer(name)
        return ScreenInputMath.formatAnswerDisplay(raw = raw, meta = null, language = language)
    }
}

internal fun isStaticallyInvisible(
    node: ScreenNode,
    sequenceController: SequenceFrameController?,
): Boolean {
    val partIdx = node.partIndex
    val seqControlsOpacity = sequenceController != null && partIdx != null && sequenceController.controlsProperty(partIdx, "opacity")
    if (seqControlsOpacity) return false
    val staticOpacity = node.properties["opacity"].jsonDouble()?.toFloat() ?: return false
    return staticOpacity <= 0f
}

@Composable
internal fun RenderNode(
    node: ScreenNode,
    context: NodeRenderContext,
    outerModifier: Modifier = Modifier,
    innerInteractionModifier: ((interactive: Boolean) -> Modifier)? = null,
) {
    val nodeKey = node.stableIdentity(context.screenId, context.path)
    val cardState = LocalChoiceCardState.current
    val effectiveNode = if (
        cardState != null &&
        node.type !in setOf(
            "SelectionIndicator",
            "Choice",
            "ChoiceGroup",
            "Package",
            "TextField",
            "Switch",
            "Slider",
            "Picker",
            "Carousel",
            "Page",
            "Tabs",
            "Tab",
            "Accordion",
            "Countdown",
            "ProgressBar",
        )
    ) {
        var patched = node
        if (cardState.selected) {
            patched = ScreenInputMath.mergeStatePatch(patched, node.properties["selected"].jsonObj())
        }
        if (cardState.disabled) {
            patched = ScreenInputMath.mergeStatePatch(patched, node.properties["disabled"].jsonObj())
        }
        if (cardState.busy) {
            patched = ScreenInputMath.mergeStatePatch(patched, node.properties["busy"].jsonObj())
        }
        patched
    } else {
        node
    }
    val testTag = effectiveNode.properties["testTag"].jsonString()
    val testTagModifier = if (
        !testTag.isNullOrEmpty() &&
        !(effectiveNode.type == "SelectionIndicator" && innerInteractionModifier == null)
    ) {
        Modifier.semantics { this.testTag = testTag }
    } else {
        Modifier
    }
    val seqController = LocalSequenceFrameState.current
    val parentEntranceVisible = LocalEntranceVisible.current
    val parentInteractive = LocalNodeInteractive.current
    val isStaticInvisible = isStaticallyInvisible(effectiveNode, seqController)
    val isNodeInert = isStaticInvisible || !parentInteractive
    val inertModifier = if (isNodeInert) {
        @OptIn(ExperimentalComposeUiApi::class)
        Modifier
            .focusProperties { canFocus = false }
            .clearAndSetSemantics { invisibleToUser() }
    } else {
        Modifier
    }
    val combinedTagAndOuter = if (isNodeInert) {
        outerModifier.then(inertModifier)
    } else {
        outerModifier.then(testTagModifier)
    }

    val enter = effectiveNode.motion?.enter
    val canApplyMotion = effectiveNode.type !in setOf("Spacer", "Match", "Choice", "Package", "Page", "Tab")
    val applyStaticOffsetHere = canApplyMotion &&
        !seqController.controlsTranslation(effectiveNode) &&
        hasNonZeroStaticOffset(effectiveNode)
    // Apply static physical offset strictly OUTSIDE combinedTagAndOuter & applyNodeMotion so
    // semantics/testTag bounds, Package hit-targets, and rotation/scale pivots track the shifted box.
    val preMotionModifier = if (applyStaticOffsetHere) {
        Modifier.applyNodeStaticOffset(effectiveNode).then(combinedTagAndOuter)
    } else {
        combinedTagAndOuter
    }

    val applyInteractionHere = innerInteractionModifier != null &&
        !isNodeInert &&
        effectiveNode.type != "Match"
    val forwardedInteraction = if (effectiveNode.type == "Match") innerInteractionModifier else null

    if (canApplyMotion && enter != null) {
        val reduceMotion = rememberEffectiveReduceMotion(context.reduceMotionOverride)
        val requiresEntranceGate = !reduceMotion && (enter.delayMs + context.staggerDelayMs) > 0
        val entranceState = remember(nodeKey, enter, context.staggerDelayMs, requiresEntranceGate) {
            EntranceVisibilityState(initialVisible = !requiresEntranceGate)
        }
        val effectiveInteractive = parentInteractive && entranceState.isVisible && !isStaticInvisible
        val resolvedInteraction = if (applyInteractionHere) {
            innerInteractionModifier!!.invoke(effectiveInteractive)
        } else {
            Modifier
        }
        val motionModifier = preMotionModifier.applyNodeMotion(
            node = effectiveNode,
            context = context,
            entranceState = if (requiresEntranceGate) entranceState else null,
        ).then(resolvedInteraction)
        CompositionLocalProvider(
            LocalEntranceVisible provides (parentEntranceVisible && entranceState.isVisible),
            LocalNodeInteractive provides effectiveInteractive,
            LocalStaticOffsetApplied provides applyStaticOffsetHere,
        ) {
            DispatchNode(effectiveNode, context, nodeKey, combinedTagAndOuter, motionModifier, forwardedInteraction)
        }
    } else {
        val effectiveInteractive = parentInteractive && !isStaticInvisible
        val resolvedInteraction = if (applyInteractionHere) {
            innerInteractionModifier!!.invoke(effectiveInteractive)
        } else {
            Modifier
        }
        val motionModifier = if (canApplyMotion) {
            preMotionModifier.applyNodeMotion(effectiveNode, context)
        } else {
            preMotionModifier
        }.then(resolvedInteraction)
        CompositionLocalProvider(
            LocalNodeInteractive provides effectiveInteractive,
            LocalStaticOffsetApplied provides applyStaticOffsetHere,
        ) {
            DispatchNode(effectiveNode, context, nodeKey, combinedTagAndOuter, motionModifier, forwardedInteraction)
        }
    }
}

@Composable
private fun DispatchNode(
    effectiveNode: ScreenNode,
    context: NodeRenderContext,
    nodeKey: String,
    testTagModifier: Modifier,
    motionModifier: Modifier,
    forwardedInteraction: ((interactive: Boolean) -> Modifier)? = null,
) {
    val resetHorizontalScroll = LocalInsideHorizontalScroll.current &&
        effectiveNode.type in HORIZONTAL_BOUND_NODE_TYPES &&
        hasExplicitHorizontalUpperBound(effectiveNode)
    if (resetHorizontalScroll) {
        CompositionLocalProvider(LocalInsideHorizontalScroll provides false) {
            DispatchNodeContent(effectiveNode, context, nodeKey, testTagModifier, motionModifier, forwardedInteraction)
        }
    } else {
        DispatchNodeContent(effectiveNode, context, nodeKey, testTagModifier, motionModifier, forwardedInteraction)
    }
}

@Composable
private fun DispatchNodeContent(
    effectiveNode: ScreenNode,
    context: NodeRenderContext,
    nodeKey: String,
    testTagModifier: Modifier,
    motionModifier: Modifier,
    forwardedInteraction: ((interactive: Boolean) -> Modifier)? = null,
) {
    when (effectiveNode.type) {
        "Row" -> RenderRow(effectiveNode, context, motionModifier)
        "Column" -> RenderColumn(effectiveNode, context, motionModifier)
        "Stack" -> RenderStack(effectiveNode, context, motionModifier)
        "Container" -> RenderContainer(effectiveNode, context, motionModifier)
        "Spacer" -> RenderSpacer(effectiveNode, context)
        "Match" -> RenderMatch(effectiveNode, context, testTagModifier, forwardedInteraction)
        "HScroll" -> RenderHScroll(effectiveNode, context, motionModifier)
        "Grid" -> RenderGrid(effectiveNode, context, motionModifier)
        "Wrap" -> RenderWrap(effectiveNode, context, motionModifier)
        "Divider" -> RenderDivider(effectiveNode, context, motionModifier)
        "Text" -> RenderText(effectiveNode, context, motionModifier)
        "RichText" -> RenderRichText(effectiveNode, context, nodeKey, motionModifier)
        "Icon" -> RenderIcon(effectiveNode, context, motionModifier)
        "Image" -> RenderImage(effectiveNode, context, motionModifier)
        "Video" -> RenderVideo(effectiveNode, context, motionModifier)
        "Timeline" -> RenderTimeline(effectiveNode, context, motionModifier)
        "ChoiceGroup" -> RenderChoiceGroup(effectiveNode, context, motionModifier)
        "Choice" -> RenderChoice(effectiveNode, context)
        "SelectionIndicator" -> RenderSelectionIndicator(effectiveNode, context, motionModifier)
        "TextField" -> RenderTextField(effectiveNode, context, motionModifier)
        "Switch" -> RenderSwitch(effectiveNode, context, motionModifier)
        "Slider" -> RenderSlider(effectiveNode, context, motionModifier)
        "Picker" -> RenderPicker(effectiveNode, context, motionModifier)
        "Carousel" -> RenderCarousel(effectiveNode, context, motionModifier)
        "Page" -> RenderPage(effectiveNode, context, testTagModifier)
        "Tabs" -> RenderTabs(effectiveNode, context, motionModifier)
        "Tab" -> RenderTab(effectiveNode, context, testTagModifier)
        "Accordion" -> RenderAccordion(effectiveNode, context, motionModifier)
        "Countdown" -> RenderCountdown(effectiveNode, context, motionModifier)
        "ProgressBar" -> RenderProgressBar(effectiveNode, context, motionModifier)
        "Button" -> RenderButton(effectiveNode, context, nodeKey, motionModifier)
        "Package" -> RenderPackage(effectiveNode, context, nodeKey, testTagModifier)
        "Marquee" -> RenderMarquee(effectiveNode, context, motionModifier)
        "Sequence" -> RenderSequence(effectiveNode, context, motionModifier)
        // Graceful fallback for future blocks and unknown tags.
        else -> Spacer(modifier = Modifier.size(0.dp))
    }
}

internal fun Modifier.applyParentPlacement(
    node: ScreenNode,
    context: NodeRenderContext,
): Modifier {
    var m = this
    val props = node.properties
    val flex = props["flex"].jsonInt()
    val alignSelf = props["alignSelf"].jsonString()

    context.rowScope?.let { scope ->
        with(scope) {
            if (flex != null && flex > 0) {
                m = m.weight(flex.toFloat())
            }
            if (context.rowCrossAxisBaseline) {
                m = m.alignByBaseline()
            } else {
                when (alignSelf) {
                    "top", "start", "topLeading" -> m = m.align(Alignment.Top)
                    "center" -> m = m.align(Alignment.CenterVertically)
                    "bottom", "end", "bottomLeading" -> m = m.align(Alignment.Bottom)
                }
            }
        }
    }
    context.columnScope?.let { scope ->
        with(scope) {
            if (flex != null && flex > 0) {
                m = m.weight(flex.toFloat())
            }
            when (alignSelf) {
                "leading", "start" -> m = m.align(Alignment.Start)
                "center" -> m = m.align(Alignment.CenterHorizontally)
                "trailing", "end" -> m = m.align(Alignment.End)
            }
        }
    }
    context.boxScope?.let { scope ->
        with(scope) {
            if (alignSelf != null) {
                m = m.align(SurfaceParser.alignment(alignSelf))
            }
        }
    }
    return m
}

@Composable
private fun RenderSpacer(node: ScreenNode, context: NodeRenderContext) {
    val flex = (node.properties["flex"].jsonInt() ?: 1).coerceAtLeast(1).toFloat()
    when {
        context.rowScope != null -> with(context.rowScope) { Spacer(Modifier.weight(flex)) }
        context.columnScope != null -> with(context.columnScope) { Spacer(Modifier.weight(flex)) }
        else -> Spacer(Modifier.size(0.dp))
    }
}

private val LocalInsideHorizontalScroll = compositionLocalOf { false }

private val HORIZONTAL_BOUND_NODE_TYPES = setOf(
    "Row",
    "Column",
    "Stack",
    "Container",
    "Grid",
    "Wrap",
    "Timeline",
    "ChoiceGroup",
    "Carousel",
    "Tabs",
    "Accordion",
    "Button",
    "Sequence",
)

private fun hasExplicitHorizontalUpperBound(node: ScreenNode): Boolean {
    val props = node.properties
    return (props["width"].jsonDouble()?.let { it > 0.0 } == true) ||
        (props["maxWidth"].jsonDouble()?.let { it >= 0.0 } == true)
}

private fun isRenderedStaggerChild(
    child: ScreenNode,
    context: NodeRenderContext,
    pkgCtx: PackageVisualContext?,
    depth: Int = 0,
    includeSpacer: Boolean = false,
): Boolean {
    if (depth >= 16) return true
    return when (child.type) {
        "Spacer" -> includeSpacer
        "Container" -> {
            pkgCtx == null || isDrawnForPackage(child.properties["drawnFor"].jsonString(), pkgCtx.summary, context.storeWords)
        }
        "Package" -> {
            val key = child.properties["key"].jsonString()?.takeIf { it.isNotBlank() } ?: return false
            val offering = child.properties["offering"].jsonString()?.takeIf { it.isNotBlank() }
            val summary = context.packageSummary(offering, key) ?: return false
            if (!isDrawnForPackage(child.properties["drawnFor"].jsonString(), summary, context.storeWords)) {
                return false
            }
            val inner = child.child ?: return false
            val innerPkgCtx = PackageVisualContext(
                lookupKey = key,
                offeringKey = offering,
                summary = summary,
                isSelected = context.isPackageSelected(offering, key),
            )
            isRenderedStaggerChild(inner, context, innerPkgCtx, depth + 1, includeSpacer)
        }
        "Match" -> {
            val conditionContext = context.conditionContext()
            val selected = when (val picked = MatchBranchSelector.selectMatchBranch(child, conditionContext)) {
                is MatchBranchResult.Case -> picked.child
                is MatchBranchResult.Default -> picked.child
                null -> null
            } ?: return false
            isRenderedStaggerChild(selected, context, pkgCtx, depth + 1, includeSpacer)
        }
        else -> true
    }
}

private fun unwrapLayoutChain(
    node: ScreenNode,
    context: NodeRenderContext,
): List<ScreenNode> {
    val chain = mutableListOf<ScreenNode>()
    var current: ScreenNode? = node
    var conditionContext: ConditionContext? = null
    while (current != null && chain.size < 16) {
        chain.add(current)
        current = when (current.type) {
            "Match" -> {
                val ctx = conditionContext ?: context.conditionContext().also { conditionContext = it }
                when (val picked = MatchBranchSelector.selectMatchBranch(current, ctx)) {
                    is MatchBranchResult.Case -> picked.child
                    is MatchBranchResult.Default -> picked.child
                    null -> null
                }
            }
            "Package" -> current.child
            else -> null
        }
    }
    return chain
}

@Composable
private fun RenderRow(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    val props = node.properties
    val spacing = props["spacing"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 0f
    val main = props["mainAxisAlignment"].jsonString() ?: "start"
    val cross = props["crossAxisAlignment"].jsonString() ?: "center"
    val stretch = cross == "stretch"
    val baseline = cross == "baseline"

    val horizontalArrangement = when (main) {
        "center" -> if (spacing > 0f) Arrangement.spacedBy(spacing.dp, Alignment.CenterHorizontally) else Arrangement.Center
        "end" -> if (spacing > 0f) Arrangement.spacedBy(spacing.dp, Alignment.End) else Arrangement.End
        "spaceBetween" -> Arrangement.SpaceBetween
        "spaceAround" -> Arrangement.SpaceAround
        "spaceEvenly" -> Arrangement.SpaceEvenly
        else -> if (spacing > 0f) Arrangement.spacedBy(spacing.dp, Alignment.Start) else Arrangement.Start
    }
    val verticalAlignment = when (cross) {
        "start", "top" -> Alignment.Top
        "end", "bottom" -> Alignment.Bottom
        else -> Alignment.CenterVertically
    }

    val availableSafeArea = LocalScreenSafeAreaInsets.current
    val padding = SurfaceParser.paddingWithSafeArea(props, availableSafeArea)
    val remainingSafeArea = SurfaceParser.remainingSafeArea(props, availableSafeArea)
    val staggerMs = props["staggerMs"].jsonInt()?.coerceIn(0, 1000) ?: 0
    val pkgCtx = LocalPackageContext.current
    val isAutoHeight = props["height"].jsonDouble() == null &&
        props["fillsHeight"].jsonBool() != true &&
        props["flex"] == null
    val canIntrinsicStretch = stretch && isAutoHeight && !containsSubcomposeDescendant(node)
    val modifier = extra
        .applyParentPlacement(node, context)
        .applyNodeFrame(node, skipOffset = LocalSequenceFrameState.current.controlsTranslation(node))
        .then(if (canIntrinsicStretch) Modifier.height(IntrinsicSize.Max) else Modifier)
        .padding(padding)

    if (node.children.any { it.type == "Match" || it.type == "Package" }) {
        context.session?.stateRevision
    }
    CompositionLocalProvider(LocalScreenSafeAreaInsets provides remainingSafeArea) {
        Row(
            modifier = modifier,
            horizontalArrangement = horizontalArrangement,
            verticalAlignment = verticalAlignment,
        ) {
            var staggerIndex = 0
            node.children.forEachIndexed { index, child ->
                val rendered = isRenderedStaggerChild(child, context, pkgCtx)
                if (stretch && !rendered && (child.type == "Match" || child.type == "Container" || child.type == "Package") &&
                    !isRenderedStaggerChild(child, context, pkgCtx, includeSpacer = true)
                ) {
                    return@forEachIndexed
                }
                val childStagger = if (staggerMs > 0 && rendered) staggerIndex * staggerMs else 0
                if (rendered) staggerIndex += 1
                val layoutChain = unwrapLayoutChain(child, context)
                val stretchTarget = layoutChain.last()
                val childFlex = layoutChain.firstNotNullOfOrNull { it.properties["flex"].jsonInt()?.takeIf { f -> f > 0 } }
                val shouldStretchChild = stretch &&
                    stretchTarget.type != "Spacer" &&
                    layoutChain.none { it.properties["height"].jsonDouble() != null } &&
                    layoutChain.none { it.properties["alignSelf"].jsonString() != null }
                if (shouldStretchChild) {
                    val maxH = layoutChain.firstNotNullOfOrNull { it.properties["maxHeight"].jsonDouble()?.toFloat() }
                    val wrapper = Modifier
                        .then(if (maxH != null) Modifier.heightIn(max = maxH.dp) else Modifier)
                        .fillMaxHeight()
                        .then(if (childFlex != null) Modifier.weight(childFlex.toFloat()) else Modifier)
                    Box(modifier = wrapper, propagateMinConstraints = true) {
                        RenderNode(
                            node = child,
                            context = context.copy(
                                path = "${context.path}.row[$index]",
                                rowScope = null,
                                columnScope = null,
                                boxScope = this,
                                rowCrossAxisBaseline = false,
                                staggerDelayMs = childStagger,
                            ),
                        )
                    }
                } else {
                    RenderNode(
                        node = child,
                        context = context.copy(
                            path = "${context.path}.row[$index]",
                            rowScope = this@Row,
                            columnScope = null,
                            boxScope = null,
                            rowCrossAxisBaseline = baseline,
                            staggerDelayMs = childStagger,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun RenderColumn(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    val props = node.properties
    val spacing = props["spacing"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 0f
    val main = props["mainAxisAlignment"].jsonString() ?: "start"
    val cross = props["crossAxisAlignment"].jsonString() ?: "start"
    val stretch = cross == "stretch"

    val verticalArrangement = when (main) {
        "center" -> if (spacing > 0f) Arrangement.spacedBy(spacing.dp, Alignment.CenterVertically) else Arrangement.Center
        "end" -> if (spacing > 0f) Arrangement.spacedBy(spacing.dp, Alignment.Bottom) else Arrangement.Bottom
        "spaceBetween" -> Arrangement.SpaceBetween
        "spaceAround" -> Arrangement.SpaceAround
        "spaceEvenly" -> Arrangement.SpaceEvenly
        else -> if (spacing > 0f) Arrangement.spacedBy(spacing.dp, Alignment.Top) else Arrangement.Top
    }
    val horizontalAlignment = when (cross) {
        "center" -> Alignment.CenterHorizontally
        "end", "trailing" -> Alignment.End
        else -> Alignment.Start
    }

    val availableSafeArea = LocalScreenSafeAreaInsets.current
    val padding = SurfaceParser.paddingWithSafeArea(props, availableSafeArea)
    val remainingSafeArea = SurfaceParser.remainingSafeArea(props, availableSafeArea)
    val staggerMs = props["staggerMs"].jsonInt()?.coerceIn(0, 1000) ?: 0
    val pkgCtx = LocalPackageContext.current
    val modifier = extra
        .applyParentPlacement(node, context)
        .applyNodeFrame(node, skipOffset = LocalSequenceFrameState.current.controlsTranslation(node))
        .padding(padding)

    if (node.children.any { it.type == "Match" || it.type == "Package" }) {
        context.session?.stateRevision
    }
    CompositionLocalProvider(LocalScreenSafeAreaInsets provides remainingSafeArea) {
        Column(
            modifier = modifier,
            verticalArrangement = verticalArrangement,
            horizontalAlignment = horizontalAlignment,
        ) {
            var staggerIndex = 0
            node.children.forEachIndexed { index, child ->
                val rendered = isRenderedStaggerChild(child, context, pkgCtx)
                if (stretch && !rendered && (child.type == "Match" || child.type == "Container" || child.type == "Package") &&
                    !isRenderedStaggerChild(child, context, pkgCtx, includeSpacer = true)
                ) {
                    return@forEachIndexed
                }
                val childStagger = if (staggerMs > 0 && rendered) staggerIndex * staggerMs else 0
                if (rendered) staggerIndex += 1
                val layoutChain = unwrapLayoutChain(child, context)
                val stretchTarget = layoutChain.last()
                val childFlex = layoutChain.firstNotNullOfOrNull { it.properties["flex"].jsonInt()?.takeIf { f -> f > 0 } }
                val shouldStretchChild = stretch &&
                    stretchTarget.type != "Spacer" &&
                    layoutChain.none { it.properties["width"].jsonDouble() != null } &&
                    layoutChain.none { it.properties["alignSelf"].jsonString() != null }
                if (shouldStretchChild) {
                    val maxW = layoutChain.firstNotNullOfOrNull { it.properties["maxWidth"].jsonDouble()?.toFloat() }
                    val wrapper = Modifier
                        .then(if (maxW != null) Modifier.widthIn(max = maxW.dp) else Modifier)
                        .fillMaxWidth()
                        .then(if (childFlex != null) Modifier.weight(childFlex.toFloat()) else Modifier)
                    Box(modifier = wrapper, propagateMinConstraints = true) {
                        RenderNode(
                            node = child,
                            context = context.copy(
                                path = "${context.path}.col[$index]",
                                rowScope = null,
                                columnScope = null,
                                boxScope = this,
                                rowCrossAxisBaseline = false,
                                staggerDelayMs = childStagger,
                            ),
                        )
                    }
                } else {
                    RenderNode(
                        node = child,
                        context = context.copy(
                            path = "${context.path}.col[$index]",
                            rowScope = null,
                            columnScope = this@Column,
                            boxScope = null,
                            rowCrossAxisBaseline = false,
                            staggerDelayMs = childStagger,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun RenderStack(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    val props = node.properties
    val alignment = SurfaceParser.alignment(props["alignment"].jsonString(), Alignment.TopStart)
    val availableSafeArea = LocalScreenSafeAreaInsets.current
    val padding = SurfaceParser.paddingWithSafeArea(props, availableSafeArea)
    val remainingSafeArea = SurfaceParser.remainingSafeArea(props, availableSafeArea)
    val staggerMs = props["staggerMs"].jsonInt()?.coerceIn(0, 1000) ?: 0
    val pkgCtx = LocalPackageContext.current

    CompositionLocalProvider(LocalScreenSafeAreaInsets provides remainingSafeArea) {
        Box(
            modifier = extra
                .applyParentPlacement(node, context)
                .applyNodeFrame(node, skipOffset = LocalSequenceFrameState.current.controlsTranslation(node))
                .padding(padding),
            contentAlignment = alignment,
        ) {
            var staggerIndex = 0
            node.children.forEachIndexed { index, child ->
                val rendered = isRenderedStaggerChild(child, context, pkgCtx)
                val childStagger = if (staggerMs > 0 && rendered) staggerIndex * staggerMs else 0
                if (rendered) staggerIndex += 1
                RenderNode(
                    node = child,
                    context = context.copy(
                        path = "${context.path}.stack[$index]",
                        rowScope = null,
                        columnScope = null,
                        boxScope = this,
                        rowCrossAxisBaseline = false,
                        staggerDelayMs = childStagger,
                    ),
                )
            }
        }
    }
}

@Composable
private fun RenderContainer(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    val pkgCtx = LocalPackageContext.current
    val drawnFor = node.properties["drawnFor"].jsonString()
    if (pkgCtx != null && !isDrawnForPackage(drawnFor, pkgCtx.summary, context.storeWords)) {
        return
    }
    val seqController = LocalSequenceFrameState.current
    val outerModifier = extra
        .applyParentPlacement(node, context)
        .applyNodeFrame(node, skipOffset = seqController.controlsTranslation(node))
    val bgImage = backgroundImageSpec(node.properties["background"])
    val bgClipShape = resolveNodeClipShape(node)
    val partIdx = node.partIndex
    val controlsOpacity = seqController != null && partIdx != null && seqController.controlsProperty(partIdx, "opacity")
    val controlsSurfaceMorph = seqController != null && partIdx != null && seqController.controlsSurfaceMorph(partIdx)
    val morphModifier = if (controlsSurfaceMorph) {
        Modifier.drawSequenceMorphSurface(node, seqController!!, context.isDark)
    } else {
        Modifier
    }
    val availableSafeArea = LocalScreenSafeAreaInsets.current
    val remainingSafeArea = SurfaceParser.remainingSafeArea(node.properties, availableSafeArea)
    val innerPaddingModifier = if (bgImage == null) {
        Modifier.padding(SurfaceParser.paddingWithSafeArea(node.properties, availableSafeArea))
    } else {
        Modifier
    }

    CompositionLocalProvider(LocalScreenSafeAreaInsets provides remainingSafeArea) {
        Box(
            modifier = outerModifier
                .applyBoxDecoration(
                    node = node,
                    isDark = context.isDark,
                    applyInnerPadding = false,
                    skipOpacity = controlsOpacity,
                    skipBackgroundAndBorder = controlsSurfaceMorph,
                )
                .then(morphModifier)
                .then(innerPaddingModifier),
            contentAlignment = Alignment.TopStart,
            propagateMinConstraints = bgImage != null,
        ) {
            if (bgImage != null) {
                ScreenBackgroundImageLayer(
                    imageSpec = bgImage,
                    clipShape = bgClipShape,
                    modifier = Modifier.matchParentSize(),
                )
                Box(
                    modifier = Modifier.padding(SurfaceParser.paddingWithSafeArea(node.properties, availableSafeArea)),
                    contentAlignment = Alignment.TopStart,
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
                                staggerDelayMs = 0,
                            ),
                        )
                    }
                }
            } else {
                node.child?.let { child ->
                    RenderNode(
                        node = child,
                        context = context.copy(
                            path = "${context.path}.child",
                            rowScope = null,
                            columnScope = null,
                            boxScope = this,
                            rowCrossAxisBaseline = false,
                            staggerDelayMs = 0,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun RenderMatch(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier = Modifier,
    innerInteractionModifier: ((interactive: Boolean) -> Modifier)? = null,
) {
    // Observe reactive stateRevision and selected package so Match branches re-evaluate live.
    context.session?.stateRevision
    val conditionContext = context.conditionContext()
    val selected = MatchBranchSelector.selectMatchBranch(
        matchNode = node,
        context = conditionContext,
    )
    val child = when (selected) {
        is MatchBranchResult.Case -> selected.child
        is MatchBranchResult.Default -> selected.child
        null -> null
    } ?: return
    RenderNode(
        node = child,
        context = context.copy(path = "${context.path}.match"),
        outerModifier = extra,
        innerInteractionModifier = innerInteractionModifier,
    )
}

internal fun Modifier.containerAccessibilityLabel(node: ScreenNode): Modifier {
    val label = node.properties["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() } ?: return this
    return semantics { contentDescription = label }
}

@Composable
private fun RenderHScroll(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    val props = node.properties
    val spacing = props["spacing"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 0f
    val cross = props["crossAxisAlignment"].jsonString() ?: "center"
    val stretch = cross == "stretch"
    val baseline = cross == "baseline"
    val verticalAlignment = when (cross) {
        "start", "top" -> Alignment.Top
        "end", "bottom" -> Alignment.Bottom
        else -> Alignment.CenterVertically
    }
    val scrollState = rememberScrollState()
    val nodeInteractive = LocalNodeInteractive.current
    val disableNestedScroll = LocalInsideHorizontalScroll.current && !hasExplicitHorizontalUpperBound(node)
    val bgImage = backgroundImageSpec(props["background"])
    val innerPadding = SurfaceParser.padding(props["padding"]).toPaddingValues()
    val canStretch = stretch && node.children.none(::containsSubcomposeDescendant)
    val outerModifier = extra
        .applyParentPlacement(node, context)
        .applyNodeFrame(node)
        .containerAccessibilityLabel(node)
    val horizontalArrangement = if (spacing > 0f) Arrangement.spacedBy(spacing.dp) else Arrangement.Start
    val pkgCtx = LocalPackageContext.current
    if (node.children.any { it.type == "Match" || it.type == "Package" }) {
        context.session?.stateRevision
    }
    val renderChildren: @Composable RowScope.() -> Unit = {
        node.children.forEachIndexed { index, child ->
            val rendered = isRenderedStaggerChild(child, context, pkgCtx)
            if (stretch && !rendered && (child.type == "Match" || child.type == "Container" || child.type == "Package") &&
                !isRenderedStaggerChild(child, context, pkgCtx, includeSpacer = true)
            ) {
                return@forEachIndexed
            }
            val effectiveChild = if (child.type == "Match") {
                when (val picked = MatchBranchSelector.selectMatchBranch(child, context.conditionContext())) {
                    is MatchBranchResult.Case -> picked.child
                    is MatchBranchResult.Default -> picked.child
                    null -> null
                }
            } else {
                child
            }
            val stretchTarget = effectiveChild ?: child
            val shouldStretchChild = canStretch &&
                stretchTarget.type != "Spacer" &&
                stretchTarget.properties["height"].jsonDouble() == null &&
                stretchTarget.properties["alignSelf"].jsonString() == null
            if (shouldStretchChild) {
                val maxH = stretchTarget.properties["maxHeight"].jsonDouble()?.toFloat()
                Box(
                    modifier = Modifier
                        .then(if (maxH != null) Modifier.heightIn(max = maxH.dp) else Modifier)
                        .fillMaxHeight(),
                    propagateMinConstraints = true,
                ) {
                    RenderNode(
                        node = child,
                        context = context.copy(
                            path = "${context.path}.hscroll[$index]",
                            rowScope = null,
                            columnScope = null,
                            boxScope = this,
                            rowCrossAxisBaseline = false,
                        ),
                    )
                }
            } else {
                RenderNode(
                    node = child,
                    context = context.copy(
                        path = "${context.path}.hscroll[$index]",
                        rowScope = this,
                        columnScope = null,
                        boxScope = null,
                        rowCrossAxisBaseline = baseline,
                    ),
                )
            }
        }
    }

    // Apply inner padding AFTER horizontalScroll so scrolling cards flow edge-to-edge behind padding.
    val scrollContentModifier = Modifier
        .then(if (disableNestedScroll) Modifier else Modifier.horizontalScroll(scrollState, enabled = nodeInteractive))
        .then(if (canStretch) Modifier.height(IntrinsicSize.Max) else Modifier)
        .padding(innerPadding)

    CompositionLocalProvider(LocalInsideHorizontalScroll provides true) {
        if (bgImage != null) {
            val bgClipShape = resolveNodeClipShape(node)
            Box(
                modifier = outerModifier.applyBoxDecoration(node, context.isDark, applyInnerPadding = false),
                propagateMinConstraints = true,
            ) {
                ScreenBackgroundImageLayer(
                    imageSpec = bgImage,
                    clipShape = bgClipShape,
                    modifier = Modifier.matchParentSize(),
                )
                Row(
                    modifier = scrollContentModifier,
                    horizontalArrangement = horizontalArrangement,
                    verticalAlignment = verticalAlignment,
                    content = renderChildren,
                )
            }
        } else {
            Row(
                modifier = outerModifier
                    .applyBoxDecoration(node, context.isDark, applyInnerPadding = false)
                    .then(scrollContentModifier),
                horizontalArrangement = horizontalArrangement,
                verticalAlignment = verticalAlignment,
                content = renderChildren,
            )
        }
    }
}

@Composable
private fun RenderDivider(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    val props = node.properties
    val orientation = props["orientation"].jsonString() ?: "horizontal"
    val thickness = props["thickness"].jsonDouble()?.toFloat()?.coerceAtLeast(0.5f) ?: 1f
    val staticColor = SurfaceParser.resolveColor(props["color"], context.isDark)
        ?: if (context.isDark) Color(0xFF3A3A3C) else Color(0xFFD1D1D6)
    val seqController = LocalSequenceFrameState.current
    val partIdx = node.partIndex
    val color = if (seqController != null && partIdx != null && seqController.controlsProperty(partIdx, "color")) {
        seqController.partColor(partIdx, "color") ?: staticColor
    } else {
        staticColor
    }
    val insetLeading = props["insetLeading"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 0f
    val insetTrailing = props["insetTrailing"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 0f
    val dashed = props["dashed"].jsonBool() == true

    val isHorizontal = orientation != "vertical"
    val modifier = extra
        .applyParentPlacement(node, context)
        .clearAndSetSemantics {}
        .then(
            if (isHorizontal) {
                Modifier
                    .fillMaxWidth()
                    .padding(start = insetLeading.dp, end = insetTrailing.dp)
                    .height(thickness.dp)
            } else {
                Modifier
                    .fillMaxHeight()
                    .padding(top = insetLeading.dp, bottom = insetTrailing.dp)
                    .width(thickness.dp)
            },
        )

    Canvas(modifier = modifier) {
        val strokePx = if (isHorizontal) size.height else size.width
        val pathEffect = if (dashed) {
            PathEffect.dashPathEffect(floatArrayOf(strokePx * 4f, strokePx * 3f), 0f)
        } else {
            null
        }
        if (isHorizontal) {
            val cy = size.height / 2f
            drawLine(
                color = color,
                start = Offset(0f, cy),
                end = Offset(size.width, cy),
                strokeWidth = strokePx,
                pathEffect = pathEffect,
            )
        } else {
            val cx = size.width / 2f
            drawLine(
                color = color,
                start = Offset(cx, 0f),
                end = Offset(cx, size.height),
                strokeWidth = strokePx,
                pathEffect = pathEffect,
            )
        }
    }
}
