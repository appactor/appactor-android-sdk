package com.appactor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.appactor.screens.ScreenNode
import com.appactor.screens.StoreWords
import com.appactor.screens.jsonDouble
import com.appactor.screens.jsonInt
import com.appactor.screens.jsonObj
import com.appactor.screens.jsonString
import com.appactor.screens.stableIdentity

internal fun filterVisibleTimelineItems(
    items: List<ScreenNode>,
    selectedPackage: ScreenPackageSummary?,
    storeWords: StoreWords,
): List<Pair<Int, ScreenNode>> = items.mapIndexedNotNull { index, item ->
    val drawnFor = item.properties["drawnFor"].jsonString()
    val visible = PackageVariableResolver.isTimelineItemVisible(
        drawnFor = drawnFor,
        selectedPackage = selectedPackage,
        storeWords = storeWords,
    )
    if (visible && item.child != null) index to item else null
}

@Composable
internal fun RenderTimeline(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    val selectedPkg = context.selectedPackageSummary()
    val visibleItems = filterVisibleTimelineItems(
        items = node.children,
        selectedPackage = selectedPkg,
        storeWords = context.storeWords,
    )
    if (visibleItems.isEmpty()) return

    val props = node.properties
    val spacingDp = props["spacing"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 16f
    val staggerMs = props["staggerMs"].jsonInt()?.coerceIn(0, 1000) ?: 0
    val lineColor = SurfaceParser.resolveColor(props["lineColor"], context.isDark)
        ?: if (context.isDark) Color(0x99545458) else Color(0x4A3C3C43)

    val geometry = props["geometry"].jsonObj()
    val badgeSizeDp = geometry?.get("badgeSize").jsonDouble()?.toFloat()?.coerceAtLeast(8f) ?: 32f
    val iconSizeDp = geometry?.get("iconSize").jsonDouble()?.toFloat()?.coerceAtLeast(4f) ?: 18f
    val lineWidthDp = geometry?.get("lineWidth").jsonDouble()?.toFloat()?.coerceAtLeast(0.5f) ?: 2f
    val contentGapDp = geometry?.get("contentGap").jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 12f
    val seqController = LocalSequenceFrameState.current
    val parentEntranceVisible = LocalEntranceVisible.current
    val parentInteractive = LocalNodeInteractive.current

    Column(
        modifier = extra
            .applyParentPlacement(node, context)
            .applyNodeFrame(node, skipOffset = seqController.controlsTranslation(node)),
    ) {
        visibleItems.forEachIndexed { visibleIndex, (originalIndex, item) ->
            val isLast = visibleIndex == visibleItems.lastIndex
            val itemProps = item.properties
            val iconObj = itemProps["icon"].jsonObj()
            val iconColor = SurfaceParser.resolveColor(itemProps["iconColor"], context.isDark)
                ?: if (context.isDark) Color(0xFF0A84FF) else Color(0xFF007AFF)
            val badgeColor = SurfaceParser.resolveColor(itemProps["badgeColor"], context.isDark)
                ?: iconColor.copy(alpha = 0.12f)
            val child = item.child ?: return@forEachIndexed
            val itemPath = "${context.path}.timeline[$originalIndex]"
            val itemKey = item.stableIdentity(context.screenId, itemPath)
            val itemStagger = if (staggerMs > 0) visibleIndex * staggerMs else 0
            val itemContext = context.copy(
                path = itemPath,
                rowScope = null,
                columnScope = null,
                boxScope = null,
                rowCrossAxisBaseline = false,
                staggerDelayMs = itemStagger,
            )
            val isItemStaticInvisible = isStaticallyInvisible(item, seqController)
            val isItemInert = isItemStaticInvisible || !parentInteractive
            val itemTestTag = itemProps["testTag"].jsonString()
            val itemBaseModifier = if (isItemInert) {
                @OptIn(ExperimentalComposeUiApi::class)
                Modifier
                    .focusProperties { canFocus = false }
                    .clearAndSetSemantics { invisibleToUser() }
            } else if (!itemTestTag.isNullOrEmpty()) {
                Modifier.semantics { testTag = itemTestTag }
            } else {
                Modifier
            }
            val itemEnter = item.motion?.enter

            val renderItemRow: @Composable (Modifier) -> Unit = { rowModifier ->
                Row(
                    modifier = rowModifier
                        .fillMaxWidth()
                        .drawBehind {
                            if (!isLast) {
                                val lineW = lineWidthDp.dp.toPx()
                                val badgePx = badgeSizeDp.dp.toPx()
                                val centerX = if (layoutDirection == LayoutDirection.Rtl) {
                                    size.width - badgePx / 2f
                                } else {
                                    badgePx / 2f
                                }
                                drawRect(
                                    color = lineColor,
                                    topLeft = Offset(centerX - lineW / 2f, badgePx),
                                    size = Size(lineW, (size.height - badgePx).coerceAtLeast(0f)),
                                )
                            }
                        }
                        .padding(bottom = if (isLast) 0.dp else spacingDp.dp),
                    horizontalArrangement = Arrangement.spacedBy(contentGapDp.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Box(
                        modifier = Modifier
                            .size(badgeSizeDp.dp)
                            .clip(CircleShape)
                            .background(badgeColor)
                            .clearAndSetSemantics {},
                        contentAlignment = Alignment.Center,
                    ) {
                        if (iconObj != null) {
                            RenderTimelineIconGlyph(
                                iconObj = iconObj,
                                sizeDp = iconSizeDp,
                                tint = iconColor,
                            )
                        }
                    }
                    Box(modifier = Modifier.weight(1f)) {
                        RenderNode(
                            node = child,
                            context = itemContext.copy(
                                path = "$itemPath.child",
                                staggerDelayMs = 0,
                            ),
                        )
                    }
                }
            }

            if (itemEnter != null) {
                val reduceMotion = rememberEffectiveReduceMotion(itemContext.reduceMotionOverride)
                val requiresEntranceGate = !reduceMotion && (itemEnter.delayMs + itemStagger) > 0
                val entranceState = remember(itemKey, itemEnter, itemStagger, requiresEntranceGate) {
                    EntranceVisibilityState(initialVisible = !requiresEntranceGate)
                }
                val effectiveInteractive = parentInteractive && entranceState.isVisible && !isItemStaticInvisible
                val motionModifier = itemBaseModifier.applyNodeMotion(
                    node = item,
                    context = itemContext,
                    entranceState = if (requiresEntranceGate) entranceState else null,
                )
                CompositionLocalProvider(
                    LocalEntranceVisible provides (parentEntranceVisible && entranceState.isVisible),
                    LocalNodeInteractive provides effectiveInteractive,
                ) {
                    renderItemRow(motionModifier)
                }
            } else {
                val effectiveInteractive = parentInteractive && !isItemStaticInvisible
                val motionModifier = itemBaseModifier.applyNodeMotion(
                    node = item,
                    context = itemContext,
                )
                CompositionLocalProvider(
                    LocalNodeInteractive provides effectiveInteractive,
                ) {
                    renderItemRow(motionModifier)
                }
            }
        }
    }
}
