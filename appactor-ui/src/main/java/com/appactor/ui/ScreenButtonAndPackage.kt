package com.appactor.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.appactor.screens.NavigationStateMachine
import com.appactor.screens.ScreenNode
import com.appactor.screens.jsonBool
import com.appactor.screens.jsonDouble
import com.appactor.screens.jsonObj
import com.appactor.screens.jsonString
import com.appactor.screens.partIndex
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/**
 * Enclosing `<Package>` context so descendant `<Button>`, `<Container drawnFor>`, and `<Text>`
 * nodes resolve the card's package lookupKey, offeringKey, summary, and selection state.
 */
internal data class PackageVisualContext(
    val lookupKey: String,
    val offeringKey: String?,
    val summary: ScreenPackageSummary,
    val isSelected: Boolean,
)

internal val LocalPackageContext = compositionLocalOf<PackageVisualContext?> { null }

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * `Button` renderer with state patches (`base` -> `selected` -> `disabled` -> `busy`),
 * pressed feedback (`pressScale` + indication), loading indicator, `waits` soft-disable,
 * single-flight click guarding, haptics, and `Role.Button` / `Role.RadioButton` semantics.
 */
@Composable
internal fun RenderButton(
    node: ScreenNode,
    context: NodeRenderContext,
    nodeKey: String,
    extra: Modifier,
) {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val androidContext = LocalContext.current
    val activity = remember(androidContext) { androidContext.findActivity() }
    val localCarouselId = LocalCarouselId.current
    val packageCtx = LocalPackageContext.current
    val choiceCardState = LocalChoiceCardState.current
    val session = context.session

    val props = node.properties
    val enabled = props["enabled"].jsonBool() != false
    val onTap = props["onTap"].jsonObj()
    val tapType = onTap?.tapActionType()
    val customNavigation = tapType == "customAction" && onTap?.hasPostActionTarget() == true
    val waits = props["waits"].jsonBool() ?: true
    val sourceNodeId = props["id"].jsonString()?.takeIf { it.isNotBlank() } ?: nodeKey
    val a11yLabel = props["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() }
    val pressScaleTarget = (props["pressScale"].jsonDouble()?.toFloat() ?: 1f).coerceIn(0.94f, 1f)
    val shimmerEnabled = props["shimmer"].jsonBool() == true
    val shimmerMs = (props["shimmerMs"].jsonDouble()?.toInt() ?: 1800).coerceIn(400, 10_000)
    val reduceMotion = rememberEffectiveReduceMotion(context.reduceMotionOverride)
    val isSessionActive = rememberIsSessionActive(context)
    val entranceVisible = LocalEntranceVisible.current
    val parentInteractive = LocalNodeInteractive.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var isInViewport by remember(nodeKey) { mutableStateOf(true) }

    val isGatedNavigate = (tapType == "navigate" && waits) || customNavigation
    // Observe reactive revisions so gates, store busy state, and selection stay live.
    session?.stateRevision
    val pendingGateIssues = if (isGatedNavigate && session != null) {
        val currentScreen = NavigationStateMachine
            .activeScreenOf(session.navigationState)
            ?.let(session.flow::screenById)
        ScreenInputMath.evaluateScreenGates(
            screen = currentScreen,
            stateStore = context.stateStore,
            conditionContext = session.conditionContext(),
        )
    } else {
        emptyList()
    }

    val effectivePkgKey = onTap?.get("package").jsonString()
        ?: onTap?.get("packageKey").jsonString()
        ?: packageCtx?.lookupKey
        ?: context.effectiveSelectedPackageKey
    val buttonActionKey = actionBusyKey(tapType, effectivePkgKey, nodeKey)
    val isThisButtonBusy = session != null && (
        (buttonActionKey != null && session.busyActionKey == buttonActionKey) ||
            session.isButtonInFlight(nodeKey)
        )
    val isStoreBlocked = session?.isStoreBusy == true && tapType != "close" && !isThisButtonBusy
    val isSelected = packageCtx?.isSelected ?: (choiceCardState?.selected == true)
    val isVisuallyDisabled = !enabled || pendingGateIssues.isNotEmpty() || isStoreBlocked

    // Strict patch merge order: base -> selected -> disabled -> busy.
    var visualNode = node
    if (isSelected) {
        visualNode = ScreenInputMath.mergeStatePatch(visualNode, props["selected"].jsonObj())
    }
    if (isVisuallyDisabled) {
        visualNode = ScreenInputMath.mergeStatePatch(visualNode, props["disabled"].jsonObj())
    }
    if (isThisButtonBusy) {
        visualNode = ScreenInputMath.mergeStatePatch(visualNode, props["busy"].jsonObj())
    }
    val visualProps = visualNode.properties
    val bgImage = backgroundImageSpec(visualProps["background"])
    val bgClipShape = resolveNodeClipShape(visualNode)
    val indicatorColor = SurfaceParser.resolveColor(node.child?.properties?.get("color"), context.isDark)
        ?: if (context.isDark) Color.White else Color.Black

    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val animatedScale by animateFloatAsState(
        targetValue = if (isPressed && enabled && !isThisButtonBusy && !isStoreBlocked && !reduceMotion && pressScaleTarget < 1f) {
            pressScaleTarget
        } else {
            1f
        },
        animationSpec = tween(durationMillis = if (isPressed) 80 else 120),
        label = "buttonPressScale",
    )

    val shimmerModifier = Modifier.applyShimmerOverlay(
        enabled = shimmerEnabled,
        shimmerMs = shimmerMs,
        active = !reduceMotion && !isVisuallyDisabled && !isThisButtonBusy && isSessionActive && isInViewport,
        clipShape = bgClipShape,
        isRtl = isRtl,
        alpha = 0.24f,
    )

    val isPackageSelectButton = packageCtx != null && (tapType == "select" || tapType == "selectPackage")
    val buttonRole = if (isPackageSelectButton) Role.RadioButton else Role.Button

    val isNodeInteractive = entranceVisible &&
        parentInteractive &&
        !isStaticallyInvisible(visualNode, LocalSequenceFrameState.current)
    val clickAllowed = enabled && isNodeInteractive && tapType != null && !isThisButtonBusy && !isStoreBlocked
    val onActivate: () -> Unit = {
        if (clickAllowed && onTap != null) {
            if (tapType != "haptic") {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
            if (session != null) {
                val handledSync = session.dispatchSyncTapAction(
                    action = onTap,
                    sourceNodeId = sourceNodeId,
                    waits = waits,
                    localCarouselId = localCarouselId,
                    localPackageKey = packageCtx?.lookupKey,
                    localOfferingKey = packageCtx?.offeringKey,
                    haptics = haptics,
                    onCrossFlowNavigate = { flowAction ->
                        session.actionScope.launch {
                            session.actionRouter?.dispatch(flowAction, sourceNodeId)
                        }
                    },
                )
                if (!handledSync) {
                    session.launchTapAction(
                        action = onTap,
                        sourceNodeId = sourceNodeId,
                        buttonKey = nodeKey,
                        waits = waits,
                        activity = activity,
                        context = androidContext,
                        localCarouselId = localCarouselId,
                        localPackageKey = packageCtx?.lookupKey,
                        localOfferingKey = packageCtx?.offeringKey,
                        haptics = haptics,
                    )
                }
            } else {
                scope.launch {
                    dispatchStandaloneAction(
                        action = onTap,
                        sourceNodeId = sourceNodeId,
                        actionRouter = context.actionRouter,
                        androidContext = androidContext,
                        stateStore = context.stateStore,
                        haptics = haptics,
                    )
                }
            }
        }
    }

    val semanticsModifier = if (!isNodeInteractive) {
        @OptIn(ExperimentalComposeUiApi::class)
        Modifier
            .focusProperties { canFocus = false }
            .clearAndSetSemantics {
                invisibleToUser()
            }
    } else {
        val strings = ScreenLocalizedStrings.tableFor(context.language)
        Modifier.semantics(mergeDescendants = true) {
            if (a11yLabel != null) contentDescription = a11yLabel
            role = buttonRole
            if (isPackageSelectButton || (packageCtx != null && tapType == "purchase")) {
                selected = isSelected
            }
            when {
                !enabled -> disabled()
                isThisButtonBusy -> stateDescription = strings.loading
                pendingGateIssues.isNotEmpty() -> stateDescription = strings.completeRequiredInputs
                isStoreBlocked -> stateDescription = strings.waitForTransaction
            }
        }
    }

    // Omit click/select modifiers completely while invisible so taps pass through to siblings behind it.
    val interactionModifier = if (!isNodeInteractive) {
        Modifier
    } else if (isPackageSelectButton) {
        Modifier.selectable(
            selected = isSelected,
            enabled = clickAllowed,
            role = Role.RadioButton,
            interactionSource = interactionSource,
            indication = LocalIndication.current,
            onClick = onActivate,
        )
    } else {
        Modifier.clickable(
            enabled = clickAllowed,
            role = Role.Button,
            interactionSource = interactionSource,
            indication = LocalIndication.current,
            onClick = onActivate,
        )
    }

    val availableSafeArea = LocalScreenSafeAreaInsets.current
    val remainingSafeArea = SurfaceParser.remainingSafeArea(visualProps, availableSafeArea)
    val renderButtonContent: @Composable BoxScope.() -> Unit = {
        val currentBoxScope = this
        CompositionLocalProvider(LocalScreenSafeAreaInsets provides remainingSafeArea) {
            node.child?.let { child ->
                val contentModifier = if (isThisButtonBusy) {
                    Modifier.graphicsLayer { alpha = 0f }
                } else {
                    Modifier
                }
                Box(modifier = contentModifier) {
                    val childCall: @Composable () -> Unit = {
                        RenderNode(
                            node = child,
                            context = context.copy(
                                path = "${context.path}.buttonChild",
                                rowScope = null,
                                columnScope = null,
                                boxScope = currentBoxScope,
                                rowCrossAxisBaseline = false,
                            ),
                        )
                    }
                    if (isSelected || isVisuallyDisabled || isThisButtonBusy) {
                        CompositionLocalProvider(
                            LocalChoiceCardState provides ChoiceCardVisualState(
                                selected = isSelected,
                                disabled = isVisuallyDisabled,
                                busy = isThisButtonBusy,
                            ),
                            content = childCall,
                        )
                    } else {
                        childCall()
                    }
                }
            }
        }
        if (isThisButtonBusy) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = indicatorColor,
            )
        }
    }

    val shimmerViewportModifier = if (shimmerEnabled) {
        Modifier.onGloballyPositioned { coordinates ->
            if (!coordinates.isAttached) {
                isInViewport = false
                return@onGloballyPositioned
            }
            val rootSize = coordinates.findRootCoordinates().size
            isInViewport = isRectVisibleInViewport(
                boundsInRoot = coordinates.boundsInRoot(),
                viewportWidth = rootSize.width,
                viewportHeight = rootSize.height,
            )
        }
    } else {
        Modifier
    }

    // Apply inner padding strictly AFTER shimmer, semantics, and interaction modifiers so the
    // entire visual button area (including padding ring) is tappable and shimmer spans full bounds.
    val innerPadding = SurfaceParser.paddingWithSafeArea(visualProps, availableSafeArea)
    Box(
        modifier = extra
            .applyParentPlacement(visualNode, context)
            .applyNodeFrame(visualNode, skipOffset = LocalSequenceFrameState.current.controlsTranslation(node))
            .then(shimmerViewportModifier)
            .graphicsLayer {
                scaleX = animatedScale
                scaleY = animatedScale
            }
            .applyBoxDecoration(
                node = visualNode,
                isDark = context.isDark,
                applyInnerPadding = false,
                availableSafeArea = availableSafeArea,
            )
            .then(shimmerModifier)
            .then(semanticsModifier)
            .then(interactionModifier),
        contentAlignment = Alignment.Center,
        propagateMinConstraints = bgImage != null,
    ) {
        if (bgImage != null) {
            ScreenBackgroundImageLayer(
                imageSpec = bgImage,
                clipShape = bgClipShape,
                modifier = Modifier.matchParentSize(),
            )
        }
        Box(
            modifier = Modifier.padding(innerPadding),
            contentAlignment = Alignment.Center,
        ) {
            renderButtonContent()
        }
    }
}

/**
 * `Package` renderer bound to live `AppActorOfferings` (with [ScreenPackageSummary]
 * fallback for previews). Draws nothing if `key` is missing from the offering or
 * filtered out by `drawnFor`.
 */
@Composable
internal fun RenderPackage(
    node: ScreenNode,
    context: NodeRenderContext,
    nodeKey: String,
    extra: Modifier,
) {
    val session = context.session
    session?.stateRevision
    val props = node.properties
    val pkgKey = props["key"].jsonString()?.takeIf { it.isNotBlank() } ?: return
    val offeringKey = props["offering"].jsonString()?.takeIf { it.isNotBlank() }
    val summary = context.packageSummary(offeringKey, pkgKey) ?: return
    val drawnFor = props["drawnFor"].jsonString()
    if (!isDrawnForPackage(drawnFor, summary, context.storeWords)) return
    val child = node.child ?: return

    // Record the immutable render-time terms baseline once this package actually renders on screen.
    session?.recordDisplayedPackageTerms(
        offeringKey = offeringKey,
        packageKey = pkgKey,
        terms = session.resolvedPackageTerms(offeringKey, pkgKey) ?: summary.toFallbackTerms(),
    )

    val isSelected = context.isPackageSelected(offeringKey, pkgKey)
    val isStoreBusy = session?.isStoreBusy == true
    val a11yLabel = props["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() }
    val haptics = LocalHapticFeedback.current
    val childIsButton = child.type == "Button"

    val nodeHasPlacement = props["flex"] != null || props["alignSelf"].jsonString() != null
    val childContext = context.copy(
        path = "${context.path}.pkg[$pkgKey]",
        rowScope = if (nodeHasPlacement) null else context.rowScope,
        columnScope = if (nodeHasPlacement) null else context.columnScope,
        boxScope = if (nodeHasPlacement) null else context.boxScope,
    )
    val placementModifier = if (nodeHasPlacement) {
        extra.applyParentPlacement(node, context)
    } else {
        extra
    }

    CompositionLocalProvider(
        LocalPackageContext provides PackageVisualContext(
            lookupKey = pkgKey,
            offeringKey = offeringKey,
            summary = summary,
            isSelected = isSelected,
        ),
        LocalSelectionContext provides SelectionVisualContext(
            isSelected = isSelected,
            mode = "one",
            enabled = !isStoreBusy,
        ),
        LocalChoiceCardState provides ChoiceCardVisualState(
            selected = isSelected,
            disabled = isStoreBusy,
            busy = false,
        ),
    ) {
        if (childIsButton) {
            // Let the inner Button own click/ripple/semantics so there is never a nested clickable.
            RenderNode(
                node = child,
                context = childContext,
                outerModifier = placementModifier,
            )
        } else {
            val fillsWidth = props["fillsWidth"].jsonBool() == true || child.properties["fillsWidth"].jsonBool() == true
            // Keep layout placement on outerModifier so parent Row/Column/Grid weights stay intact,
            // while gating selectable/semantics inside RenderNode after child's own entrance & opacity.
            val directPlacementModifier = placementModifier
                .then(if (fillsWidth) Modifier.fillMaxWidth() else Modifier)
            RenderNode(
                node = child,
                context = childContext,
                outerModifier = directPlacementModifier,
                innerInteractionModifier = { effectiveInteractive ->
                    if (!effectiveInteractive) {
                        @OptIn(ExperimentalComposeUiApi::class)
                        Modifier
                            .focusProperties { canFocus = false }
                            .clearAndSetSemantics {
                                invisibleToUser()
                            }
                    } else {
                        Modifier
                            .selectable(
                                selected = isSelected,
                                enabled = !isStoreBusy,
                                role = Role.RadioButton,
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    if (session != null) {
                                        session.selectPackage(pkgKey, offeringKey)
                                        session.syncActiveChoiceGroupStateVars()
                                        session.notifyStateChanged()
                                    } else {
                                        context.stateStore.selectedPackageId = pkgKey
                                    }
                                },
                            )
                            .semantics(mergeDescendants = true) {
                                if (a11yLabel != null) contentDescription = a11yLabel
                                role = Role.RadioButton
                                selected = isSelected
                                if (isStoreBusy) disabled()
                            }
                    }
                },
            )
        }
    }
}

internal fun isDrawnForPackage(
    drawnFor: String?,
    summary: ScreenPackageSummary,
    storeWords: com.appactor.screens.StoreWords,
): Boolean {
    if (drawnFor.isNullOrEmpty()) return true
    val hasOffer = PackageVariableResolver.buyerHasOffer(summary, storeWords)
    return when (drawnFor) {
        "offer" -> hasOffer
        "noOffer" -> !hasOffer
        else -> true
    }
}

internal fun actionBusyKey(
    tapType: String?,
    packageKey: String?,
    nodeKey: String,
): String? = when (tapType) {
    "purchase" -> "purchase:${packageKey.orEmpty()}"
    "restore" -> "restore"
    "customAction" -> "action:$nodeKey"
    else -> null
}

internal fun triggerHapticStyle(
    haptics: androidx.compose.ui.hapticfeedback.HapticFeedback,
    style: String?,
) {
    val type = when (style) {
        "heavy", "error", "warning" -> HapticFeedbackType.LongPress
        else -> HapticFeedbackType.TextHandleMove
    }
    haptics.performHapticFeedback(type)
}

private suspend fun dispatchStandaloneAction(
    action: JsonObject,
    sourceNodeId: String,
    actionRouter: ScreenActionRouter?,
    androidContext: Context,
    stateStore: com.appactor.screens.FlowStateStore,
    haptics: androidx.compose.ui.hapticfeedback.HapticFeedback,
) {
    val type = action["type"].jsonString() ?: return
    when (type) {
        "haptic" -> {
            triggerHapticStyle(haptics, action["haptic"].jsonString())
        }
        "openUrl" -> {
            val url = action["url"].jsonString() ?: return
            if (!com.appactor.screens.ActionResultNormalizer.isHttpsUrl(url)) return
            val opener = AppActorUI.actionRegistry.urlOpener
            if (opener != null) {
                opener.open(
                    url = url,
                    isDeepLink = false,
                    context = InternalScreenActionContext(
                        presentationId = "preview",
                        callId = java.util.UUID.randomUUID().toString(),
                        name = type,
                        payload = url,
                        sourceNodeId = sourceNodeId,
                    ).toPublic(),
                )
            } else if (actionRouter != null) {
                actionRouter.dispatch(action, sourceNodeId)
            } else {
                ScreenActionRegistry.openSystemUrl(androidContext, url, isDeepLink = false)
            }
        }
        "select", "selectPackage" -> {
            val key = action["package"].jsonString() ?: action["key"].jsonString()
            stateStore.selectedPackageId = key
        }
        else -> actionRouter?.dispatch(action, sourceNodeId)
    }
}
