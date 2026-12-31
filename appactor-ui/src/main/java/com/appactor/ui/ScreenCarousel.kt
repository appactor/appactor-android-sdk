package com.appactor.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.pageLeft
import androidx.compose.ui.semantics.pageRight
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.appactor.screens.ScreenNode
import com.appactor.screens.jsonBool
import com.appactor.screens.jsonDouble
import com.appactor.screens.jsonInt
import com.appactor.screens.jsonObj
import com.appactor.screens.jsonString
import com.appactor.screens.stableIdentity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop

/**
 * Propagates whether a composed subtree is currently active/visible to the buyer.
 * Inactive `Carousel` pages, inactive `Tabs`, and collapsed `Accordion` content set this to `false`
 * so `<Video>` pauses and hidden content cannot keep media/timers spinning.
 */
internal val LocalContentActive = compositionLocalOf { true }

/**
 * Supplies the enclosing `Carousel`'s logical identifier so `nextPage`/`previousPage` actions
 * that omit `carousel`/`target` can target the enclosing carousel cleanly.
 */
internal val LocalCarouselId = compositionLocalOf<String?> { null }

private const val LOOP_VIRTUAL_PAGE_COUNT = 1_000_000

internal fun initialCarouselPage(value: Double?, count: Int, loop: Boolean): Int {
    if (count <= 0 || value == null || !value.isFinite()) return 0
    val page = if (loop) value % count else value
    return normalizeCarouselPage(page.toInt(), count, loop)
}

internal fun normalizeCarouselPage(
    page: Int,
    count: Int,
    loop: Boolean,
): Int {
    if (count <= 0) return 0
    return if (loop) {
        ((page % count) + count) % count
    } else {
        page.coerceIn(0, count - 1)
    }
}

internal fun nearestVirtualCarouselPage(
    currentVirtual: Int,
    targetLogical: Int,
    pageCount: Int,
    virtualCount: Int,
): Int {
    if (pageCount <= 0 || virtualCount <= 0) return 0
    val currentLogical = normalizeCarouselPage(currentVirtual, pageCount, loop = true)
    val normalizedTarget = normalizeCarouselPage(targetLogical, pageCount, loop = true)
    if (currentLogical == normalizedTarget) return currentVirtual
    val forward = (normalizedTarget - currentLogical + pageCount) % pageCount
    val backward = forward - pageCount
    val delta = if (forward <= -backward) forward else backward
    val candidate = currentVirtual + delta
    return if (candidate in 0 until virtualCount) {
        candidate
    } else {
        val fallback = currentVirtual + if (candidate < 0) forward else backward
        fallback.coerceIn(0, virtualCount - 1)
    }
}

@Composable
internal fun RenderCarousel(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    val pages = node.children
    if (pages.isEmpty()) return

    val props = node.properties
    val session = context.session
    val carouselKey = node.stableIdentity(context.screenId, context.path)
    val logicalId = node.id?.takeIf { it.isNotEmpty() } ?: props["id"].jsonString()?.takeIf { it.isNotEmpty() }
    val loop = props["loop"].jsonBool() == true
    val swipeEnabled = props["swipeEnabled"].jsonBool() != false
    val showIndicators = props["showIndicators"].jsonBool() != false
    val autoPlayIntervalMs = props["autoPlayIntervalMs"].jsonInt()?.takeIf { it > 0 }
    val transition = props["transition"].jsonString() ?: "slide"
    val transitionMs = (props["transitionMs"].jsonInt() ?: 320).coerceIn(150, 2000)
    val stateVar = props["stateVar"].jsonString()?.takeIf { it.isNotEmpty() }
    val fillsHeight = props["fillsHeight"].jsonBool() == true
    val a11yLabel = props["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() }

    val indicatorObj = props["indicator"].jsonObj()
    val dotSize = indicatorObj?.get("dotSize").jsonDouble()?.toFloat()?.coerceAtLeast(2f) ?: 8f
    val dotSpacing = indicatorObj?.get("spacing").jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 16f
    val indicatorHeight = indicatorObj?.get("height").jsonDouble()?.toFloat()?.coerceAtLeast(dotSize) ?: 24f
    val dotColor = SurfaceParser.resolveColor(indicatorObj?.get("color") ?: props["indicatorColor"], context.isDark)
        ?: if (context.isDark) Color(0x4DEBEBF5) else Color(0x4D3C3C43)
    val currentDotColor = SurfaceParser.resolveColor(
        indicatorObj?.get("currentColor") ?: props["currentIndicatorColor"],
        context.isDark,
    ) ?: if (context.isDark) Color.White else Color.Black

    val pageCount = pages.size
    val fallbackInitial = remember(carouselKey, stateVar, pageCount, loop) {
        val raw = stateVar?.let { context.stateStore.getVar(it) as? Number }
        initialCarouselPage(raw?.toDouble(), pageCount, loop)
    }
    val initialPage = normalizeCarouselPage(
        session?.savedCarouselPage(carouselKey) ?: fallbackInitial,
        pageCount,
        loop,
    )

    session?.registerCarousel(
        screenId = context.screenId,
        carouselId = logicalId,
        carouselKey = carouselKey,
        pageCount = pageCount,
        loop = loop,
        stateVar = stateVar,
    )

    val reduceMotion = rememberEffectiveReduceMotion(context.reduceMotionOverride)
    val isSessionActive = rememberIsSessionActive(context)
    val layoutDirection = LocalLayoutDirection.current
    val parentActive = LocalContentActive.current
    val isLooping = loop && pageCount > 1
    val virtualPageCount = if (isLooping) LOOP_VIRTUAL_PAGE_COUNT else pageCount
    val virtualStartBase = if (isLooping) {
        val half = LOOP_VIRTUAL_PAGE_COUNT / 2
        half - (half % pageCount)
    } else {
        0
    }
    val initialVirtualPage = if (isLooping) {
        (virtualStartBase + initialPage).coerceIn(0, virtualPageCount - 1)
    } else {
        initialPage
    }
    val pagerState = rememberPagerState(
        initialPage = initialVirtualPage,
        pageCount = { virtualPageCount },
    )
    var localPage by remember(carouselKey) { mutableStateOf(initialPage) }
    var programmaticScroll by remember(carouselKey) { mutableStateOf(false) }

    val targetPage = if (session != null) {
        normalizeCarouselPage(session.savedCarouselPage(carouselKey) ?: fallbackInitial, pageCount, loop)
    } else {
        normalizeCarouselPage(localPage, pageCount, loop)
    }

    fun selectPage(index: Int) {
        val next = normalizeCarouselPage(index, pageCount, loop)
        if (session != null) {
            session.selectCarouselPage(carouselKey, next, stateVar)
        } else {
            localPage = next
            if (stateVar != null) {
                runCatching { context.stateStore.setVar(stateVar, next.toDouble()) }
            }
        }
    }

    val currentTargetPage by rememberUpdatedState(targetPage)
    val currentSelectPage by rememberUpdatedState(::selectPage)
    val currentIsLooping by rememberUpdatedState(isLooping)
    val currentPageCount by rememberUpdatedState(pageCount)

    val fadeProgress = remember(carouselKey) { Animatable(1f) }
    var outgoingVirtualPage by remember(carouselKey) { mutableStateOf<Int?>(null) }
    val isFadeTransition = transition == "fade" && !reduceMotion
    var isInViewport by remember(carouselKey) { mutableStateOf(true) }

    LaunchedEffect(targetPage, reduceMotion, isLooping, pageCount, isFadeTransition, transitionMs) {
        val destVirtual = if (isLooping) {
            nearestVirtualCarouselPage(pagerState.currentPage, targetPage, pageCount, virtualPageCount)
        } else {
            targetPage
        }
        if (pagerState.currentPage != destVirtual) {
            programmaticScroll = true
            try {
                if (reduceMotion) {
                    outgoingVirtualPage = null
                    fadeProgress.snapTo(1f)
                    pagerState.scrollToPage(destVirtual)
                } else if (isFadeTransition) {
                    outgoingVirtualPage = pagerState.currentPage
                    fadeProgress.snapTo(0f)
                    pagerState.scrollToPage(destVirtual)
                    fadeProgress.animateTo(1f, animationSpec = tween(durationMillis = transitionMs))
                    outgoingVirtualPage = null
                } else {
                    outgoingVirtualPage = null
                    fadeProgress.snapTo(1f)
                    pagerState.animateScrollToPage(
                        page = destVirtual,
                        animationSpec = tween(durationMillis = transitionMs),
                    )
                }
            } finally {
                outgoingVirtualPage = null
                programmaticScroll = false
            }
        }
    }

    val autoPlayActive = AutoPlayPolicy.shouldCarouselAutoPlay(
        autoPlayIntervalMs = autoPlayIntervalMs,
        pageCount = pageCount,
        loop = loop,
        currentPage = targetPage,
        isVisible = session?.isVisible ?: true,
        isBackgrounded = session?.isBackgrounded ?: false,
        isCovered = session?.isCovered ?: false,
        isDismissed = session?.isDismissed ?: false,
        parentActive = parentActive,
        isScreenActive = isSessionActive,
        isDragging = pagerState.isScrollInProgress,
        reduceMotion = reduceMotion,
        isInViewport = isInViewport,
    )

    LaunchedEffect(autoPlayActive, autoPlayIntervalMs, targetPage, loop, pageCount) {
        if (!autoPlayActive || autoPlayIntervalMs == null) return@LaunchedEffect
        delay(autoPlayIntervalMs.toLong())
        if (session != null) {
            val handled = session.handleCarouselAction("nextPage", logicalId ?: carouselKey)
            if (!handled) {
                currentSelectPage(currentTargetPage + 1)
            }
        } else {
            currentSelectPage(currentTargetPage + 1)
        }
    }

    LaunchedEffect(pagerState, carouselKey) {
        snapshotFlow { pagerState.settledPage }
            .distinctUntilChanged()
            .drop(1)
            .collect { settled ->
                val settledLogical = if (currentIsLooping) {
                    normalizeCarouselPage(settled, currentPageCount, loop = true)
                } else {
                    settled
                }
                if (!programmaticScroll && settledLogical != currentTargetPage) {
                    currentSelectPage(settledLogical)
                }
            }
    }

    val autoPlayViewportModifier = if (autoPlayIntervalMs != null) {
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

    val containerModifier = extra
        .applyParentPlacement(node, context)
        .applyNodeFrame(node)
        .fillMaxWidth()
        .then(autoPlayViewportModifier)
        .semantics {
            if (a11yLabel != null) contentDescription = a11yLabel
        }

    val nodeInteractive = LocalNodeInteractive.current
    val activeVirtualPage = if (isLooping) {
        nearestVirtualCarouselPage(pagerState.currentPage, targetPage, pageCount, virtualPageCount)
    } else {
        targetPage
    }

    CompositionLocalProvider(LocalCarouselId provides (logicalId ?: carouselKey)) {
        Column(modifier = containerModifier) {
            val pagerWrapperModifier = if (fillsHeight) {
                Modifier.fillMaxWidth().weight(1f)
            } else {
                Modifier.fillMaxWidth()
            }
            Box(
                modifier = pagerWrapperModifier,
                propagateMinConstraints = fillsHeight,
            ) {
                val prevVirtual = outgoingVirtualPage
                if (isFadeTransition && prevVirtual != null) {
                    val prevIndex = if (isLooping) {
                        normalizeCarouselPage(prevVirtual, pageCount, loop = true)
                    } else {
                        prevVirtual.coerceIn(0, pageCount - 1)
                    }
                    val prevNode = pages[prevIndex]
                    val prevFillsHeight = fillsHeight || prevNode.properties["fillsHeight"].jsonBool() == true
                    CompositionLocalProvider(LocalContentActive provides false) {
                        Box(
                            modifier = (if (prevFillsHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth())
                                .focusProperties { canFocus = false }
                                .clearAndSetSemantics {}
                                .graphicsLayer {
                                    alpha = (1f - fadeProgress.value).coerceIn(0f, 1f)
                                },
                        ) {
                            val prevContent = if (prevNode.type == "Page") prevNode.child else prevNode
                            prevContent?.let { child ->
                                RenderNode(
                                    node = child,
                                    context = context.copy(
                                        path = "${context.path}.pageFadeOut[$prevIndex]",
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

                HorizontalPager(
                    state = pagerState,
                    beyondViewportPageCount = 1,
                    verticalAlignment = Alignment.Top,
                    userScrollEnabled = swipeEnabled && nodeInteractive,
                    modifier = if (fillsHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth(),
                ) { rawPageIndex ->
                    val pageIndex = if (isLooping) {
                        normalizeCarouselPage(rawPageIndex, pageCount, loop = true)
                    } else {
                        rawPageIndex
                    }
                    val pageNode = pages[pageIndex]
                    val isActivePage = parentActive && rawPageIndex == activeVirtualPage
                    val pageFillsHeight = fillsHeight || pageNode.properties["fillsHeight"].jsonBool() == true
                    val pageTestTag = pageNode.properties["testTag"].jsonString()
                    val pageModifier = (if (pageFillsHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth())
                        .then(
                            if (!pageTestTag.isNullOrEmpty() && isActivePage) {
                                Modifier.semantics { testTag = pageTestTag }
                            } else {
                                Modifier
                            },
                        )
                        .then(
                            if (isActivePage) {
                                Modifier
                            } else {
                                Modifier
                                    .focusProperties { canFocus = false }
                                    .clearAndSetSemantics {}
                            },
                        )

                    CompositionLocalProvider(LocalContentActive provides isActivePage) {
                        Box(
                            modifier = if (isFadeTransition && prevVirtual != null && isActivePage) {
                                pageModifier.graphicsLayer { alpha = fadeProgress.value.coerceIn(0f, 1f) }
                            } else {
                                pageModifier
                            },
                        ) {
                            val contentNode = if (pageNode.type == "Page") pageNode.child else pageNode
                            contentNode?.let { child ->
                                RenderNode(
                                    node = child,
                                    context = context.copy(
                                        path = "${context.path}.page[$pageIndex]",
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
            }

            if (showIndicators && pageCount > 1) {
                val isRtl = layoutDirection == LayoutDirection.Rtl
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = indicatorHeight.dp)
                        .semantics {
                            if (a11yLabel != null) contentDescription = a11yLabel
                            stateDescription = "${targetPage + 1} / $pageCount"
                            pageLeft {
                                val delta = if (isRtl) 1 else -1
                                val next = normalizeCarouselPage(targetPage + delta, pageCount, loop)
                                if (next == targetPage) {
                                    false
                                } else {
                                    selectPage(next)
                                    true
                                }
                            }
                            pageRight {
                                val delta = if (isRtl) -1 else 1
                                val next = normalizeCarouselPage(targetPage + delta, pageCount, loop)
                                if (next == targetPage) {
                                    false
                                } else {
                                    selectPage(next)
                                    true
                                }
                            }
                        },
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (index in 0 until pageCount) {
                        val isCurrent = index == targetPage
                        Box(
                            modifier = Modifier
                                .size(width = (dotSize + dotSpacing).dp, height = indicatorHeight.dp)
                                .then(
                                    if (!nodeInteractive) {
                                        @OptIn(ExperimentalComposeUiApi::class)
                                        Modifier
                                            .focusProperties { canFocus = false }
                                            .clearAndSetSemantics { invisibleToUser() }
                                    } else {
                                        Modifier
                                            .selectable(
                                                selected = isCurrent,
                                                role = Role.Tab,
                                                onClick = { selectPage(index) },
                                            )
                                            .semantics {
                                                contentDescription = "${index + 1} / $pageCount"
                                            }
                                    },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(dotSize.dp)
                                    .clip(CircleShape)
                                    .background(if (isCurrent) currentDotColor else dotColor),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun RenderPage(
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

