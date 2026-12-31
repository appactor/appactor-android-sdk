package com.appactor.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope.SlideDirection
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.onConsumedWindowInsetsChanged
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.max
import com.appactor.screens.FlowStateStore
import com.appactor.screens.NavigationAction
import com.appactor.screens.ResolvedFlow
import com.appactor.screens.ResolvedScreen
import com.appactor.screens.ScreenLocaleResolver
import com.appactor.screens.ScreenNode
import com.appactor.screens.ScreenTextDirection
import com.appactor.screens.StoreWords
import com.appactor.screens.headerLeading
import com.appactor.screens.headerTrailing
import com.appactor.screens.jsonBool
import com.appactor.screens.jsonDouble
import com.appactor.screens.jsonObj
import com.appactor.screens.jsonString
import kotlinx.coroutines.delay

internal enum class StackMotion { Push, Back, Dissolve }

private data class FlowPage(val id: String, val depth: Int, val motion: StackMotion)

private const val DISSOLVE_MS = 500

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FlowView(
    session: ScreenPresentationSession,
    modifier: Modifier = Modifier,
    isDarkOverride: Boolean? = null,
    directionOverride: ScreenTextDirection? = null,
    requireVisibleBounds: Boolean = false,
    hasVisibleBounds: Boolean = true,
) {
    val isDark = isDarkOverride ?: isSystemInDarkTheme()
    val layoutDirection = resolveLayoutDirection(session.flow, directionOverride)
    val androidContext = LocalContext.current
    val activity = remember(androidContext) { androidContext.findActivity() }
    val navState = session.navigationState
    val baseScreenId = navState.stack.lastOrNull()
    val baseScreen = baseScreenId?.let(session.flow::screenById)
    val sheetScreenId = navState.sheet
    val sheetScreen = sheetScreenId?.let(session.flow::screenById)
    val pendingConfirmation = session.pendingPriceConfirmation

    LaunchedEffect(session.presentationId) {
        session.loadOfferingsIfNeeded()
    }

    LaunchedEffect(
        baseScreenId,
        session.isVisible,
        session.isBackgrounded,
        session.isCovered,
        requireVisibleBounds,
        hasVisibleBounds,
    ) {
        if (baseScreen != null &&
            session.isVisible &&
            !session.isBackgrounded &&
            !session.isCovered &&
            (!requireVisibleBounds || hasVisibleBounds)
        ) {
            session.onContentRendered()
        }
    }

    val isBoundsVisible = !requireVisibleBounds || hasVisibleBounds

    val reduceMotion = rememberEffectiveReduceMotion(override = null)
    CompositionLocalProvider(
        LocalLayoutDirection provides layoutDirection,
        LocalReduceMotion provides reduceMotion,
    ) {
        Box(modifier = modifier.fillMaxSize()) {
            if (baseScreen != null) {
                val page = FlowPage(baseScreen.id, navState.stack.size, session.stackMotion)
                AnimatedContent(
                    targetState = page,
                    contentKey = { it.id to it.depth },
                    transitionSpec = {
                        when {
                            reduceMotion -> EnterTransition.None togetherWith ExitTransition.None
                            targetState.motion == StackMotion.Dissolve -> {
                                // Keep the old surface opaque under the incoming one to avoid a flash.
                                fadeIn(tween(DISSOLVE_MS)) togetherWith fadeOut(snap(delayMillis = DISSOLVE_MS))
                            }
                            else -> {
                                val direction = if (targetState.motion == StackMotion.Back) {
                                    SlideDirection.End
                                } else {
                                    SlideDirection.Start
                                }
                                slideIntoContainer(direction, tween(300)) togetherWith
                                    slideOutOfContainer(direction, tween(300))
                            }
                        }.using(null)
                    },
                    label = "AppActor flow navigation",
                ) { frame ->
                    val screen = session.flow.screenById(frame.id) ?: return@AnimatedContent
                    val current = frame.id == page.id && frame.depth == page.depth
                    val active = current && sheetScreen == null
                    val interaction = if (current) Modifier else Modifier
                        .clearAndSetSemantics { }
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                                }
                            }
                        }
                    Box(interaction) {
                        CompositionLocalProvider(LocalContentActive provides active) {
                            ScreenView(
                                screen = screen,
                                session = session,
                                isDark = isDark,
                                canGoBack = frame.depth > 1,
                                isSheet = false,
                                isCurrentPage = current,
                                isActiveForAutoNavigate = active &&
                                    session.isVisible &&
                                    !session.isBackgrounded &&
                                    !session.isCovered &&
                                    isBoundsVisible,
                            )
                        }
                    }
                }
            }

            if (sheetScreen != null) {
                val sheetState = rememberModalBottomSheetState(
                    skipPartiallyExpanded = true,
                    confirmValueChange = { it != SheetValue.Hidden || !session.isStoreBusy },
                )
                val sheetBg = sheetScreen.body?.properties?.get("background")
                val (bgColor, _) = SurfaceParser.resolveBackgroundBrush(sheetBg, isDark)
                val containerColor = bgColor ?: if (isDark) Color(0xFF1C1C1E) else Color.White

                // Max sheet depth = 1: ModalBottomSheet renders only the single sheet screen,
                // and NavigationStateMachine rejects any second openSheet while sheet != null.
                ModalBottomSheet(
                    onDismissRequest = {
                        if (!session.isStoreBusy && session.navigationState.sheet != null) {
                            session.dismissSheet()
                        }
                    },
                    sheetState = sheetState,
                    containerColor = containerColor,
                ) {
                    var sheetContentLaidOut by remember(sheetScreenId) { mutableStateOf(false) }
                    val isSheetSessionActive = session.isVisible &&
                        !session.isBackgrounded &&
                        !session.isCovered &&
                        isBoundsVisible
                    LaunchedEffect(
                        sheetScreenId,
                        sheetContentLaidOut,
                        sheetState.isVisible,
                        isSheetSessionActive,
                        baseScreen == null,
                        requireVisibleBounds,
                        hasVisibleBounds,
                    ) {
                        if (baseScreen == null &&
                            sheetContentLaidOut &&
                            sheetState.isVisible &&
                            isSheetSessionActive &&
                            (!requireVisibleBounds || hasVisibleBounds)
                        ) {
                            session.onContentRendered()
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .onGloballyPositioned { coordinates ->
                                val isLaidOut = coordinates.isAttached &&
                                    coordinates.size.width > 0 &&
                                    coordinates.size.height > 0
                                if (sheetContentLaidOut != isLaidOut) {
                                    sheetContentLaidOut = isLaidOut
                                }
                            },
                    ) {
                        key(sheetScreen.id) {
                            ScreenView(
                                screen = sheetScreen,
                                session = session,
                                isDark = isDark,
                                canGoBack = true,
                                isSheet = true,
                                isActiveForAutoNavigate = isSheetSessionActive,
                            )
                        }
                    }
                }
            }

            if (pendingConfirmation != null) {
                PriceChangeConfirmationDialog(
                    confirmation = pendingConfirmation,
                    onConfirm = { session.confirmPendingPurchase(activity) },
                    onDismiss = { session.dismissPendingPurchase() },
                    language = session.flow.language,
                )
            }
        }
    }
}

@Composable
internal fun PriceChangeConfirmationDialog(
    confirmation: PendingPriceConfirmation,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    language: String = "en",
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = ScreenLocalizedStrings.priceConfirmTitle(language),
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            PriceChangeConfirmationBody(
                confirmation = confirmation,
                language = language,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(text = ScreenLocalizedStrings.priceConfirmContinue(language))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = ScreenLocalizedStrings.priceConfirmCancel(language))
            }
        },
    )
}

@Composable
internal fun PriceChangeConfirmationBody(
    confirmation: PendingPriceConfirmation,
    language: String = "en",
) {
    val previousSummary = confirmation.displayedTerms?.formatTermsSummary(language)
        ?: ScreenLocalizedStrings.priceConfirmUnavailable(language)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text = ScreenLocalizedStrings.priceConfirmBody(confirmation.displayName, language))
        Text(
            text = ScreenLocalizedStrings.priceConfirmPrevious(previousSummary, language),
            fontSize = 14.sp,
        )
        Text(
            text = ScreenLocalizedStrings.priceConfirmUpdated(
                confirmation.refreshedTerms.formatTermsSummary(language),
                language,
            ),
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun ScreenView(
    screen: ResolvedScreen,
    session: ScreenPresentationSession,
    isDark: Boolean,
    canGoBack: Boolean,
    isSheet: Boolean,
    isActiveForAutoNavigate: Boolean,
    isCurrentPage: Boolean = true,
) {
    val autoNavigate = screen.autoNavigate.takeIf { isCurrentPage }
    if (autoNavigate != null) {
        val delayMs = AutoNavigateController.delayMsOf(autoNavigate)
        if (delayMs != null) {
            val isAutoNavigateActive = isActiveForAutoNavigate && !session.isStoreBusy
            DisposableEffect(screen.id, isAutoNavigateActive) {
                val controller = session.autoNavigateControllerFor(screen.id, delayMs)
                if (isAutoNavigateActive) {
                    controller?.resume()
                } else {
                    controller?.pause()
                }
                onDispose {
                    session.releaseAutoNavigateController(screen.id, cancel = false)
                }
            }
            LaunchedEffect(screen.id, isAutoNavigateActive) {
                if (!isAutoNavigateActive) return@LaunchedEffect
                val controller = session.autoNavigateControllerFor(screen.id, delayMs) ?: return@LaunchedEffect
                controller.resume()
                while (!controller.isCancelled && !controller.hasFired) {
                    if (controller.checkAndFire()) {
                        session.handleAutoNavigateFired(screen.id, autoNavigate.action)
                        break
                    }
                    val waitMs = controller.remainingDelayMs().coerceAtLeast(16L)
                    delay(waitMs)
                }
            }
        }
    }

    val body = screen.body
    val header = screen.header
    val footer = screen.footer
    val focusRegistry = remember(screen.id) { FieldFocusRegistry() }
    val requestedField = session.requestedFocusFieldName
    val focusNonce = session.focusRequestNonce
    LaunchedEffect(screen.id, focusNonce, isCurrentPage) {
        if (isCurrentPage && focusNonce > 0L && requestedField != null) {
            focusRegistry.requestFocus(requestedField)
        }
    }

    val bodyBgElem = body?.properties?.get("background")
    val (bodyBgColor, bodyBgBrush) = SurfaceParser.resolveBackgroundBrush(bodyBgElem, isDark)
    val bodyBgImage = backgroundImageSpec(bodyBgElem)
    val defaultBg = if (isDark) Color(0xFF000000) else Color(0xFFFFFFFF)

    var consumedHostInsets by remember { mutableStateOf(WindowInsets(0, 0, 0, 0)) }
    val rootModifier = Modifier
        .then(if (isSheet) Modifier.fillMaxWidth() else Modifier.fillMaxSize())
        .onConsumedWindowInsetsChanged { consumedHostInsets = it }
        .then(
            when {
                bodyBgBrush != null -> Modifier.background(bodyBgBrush)
                bodyBgColor != null -> Modifier.background(bodyBgColor)
                isSheet -> Modifier
                else -> Modifier.background(defaultBg)
            },
        )

    val hasVisibleHeader = header != null && header.properties["visible"].jsonBool() != false
    val bodySafeArea = body?.properties?.get("safeArea").jsonObj()
    val bodySafeTop = bodySafeArea?.get("top").jsonBool() != false
    val bodySafeBottom = bodySafeArea?.get("bottom").jsonBool() != false
    val avoidKeyboard = resolveAvoidsKeyboard(body)
    // Subtract already-consumed host insets so element safe-area padding is never double-counted,
    // and never let IME inflate element safeBottom.
    val unconsumedNonImeInsets = WindowInsets.systemBars
        .union(WindowInsets.displayCutout)
        .exclude(consumedHostInsets)
    val unconsumedNonImePadding = unconsumedNonImeInsets.asPaddingValues()
    val imeBottomPadding = WindowInsets.ime.exclude(consumedHostInsets).asPaddingValues().calculateBottomPadding()
    val availableElementSafeArea = computeElementSafeAreaInsets(
        isSheet = isSheet,
        hasVisibleHeader = hasVisibleHeader,
        hasFooter = footer != null,
        bodySafeTop = bodySafeTop,
        bodySafeBottom = bodySafeBottom,
        avoidKeyboard = avoidKeyboard,
        unconsumedTop = unconsumedNonImePadding.calculateTopPadding(),
        unconsumedBottom = unconsumedNonImePadding.calculateBottomPadding(),
        imeBottom = imeBottomPadding,
    )

    CompositionLocalProvider(
        LocalFieldFocusRegistry provides focusRegistry,
        LocalScreenSafeAreaInsets provides availableElementSafeArea,
    ) {
        Box(modifier = rootModifier) {
            if (bodyBgImage != null) {
                ScreenBackgroundImageLayer(
                    imageSpec = bodyBgImage,
                    modifier = Modifier.matchParentSize(),
                )
            }
            // Coordinate IME avoidance above the whole screen column so ScreenFooterView lifts flush
            // above the keyboard with no buried footer and no dead footer-height gap above IME.
            Column(
                modifier = (if (isSheet) Modifier.fillMaxWidth() else Modifier.fillMaxSize())
                    .then(if (avoidKeyboard) Modifier.imePadding() else Modifier),
            ) {
                if (hasVisibleHeader && header != null) {
                    ScreenHeaderView(
                        header = header,
                        screenId = screen.id,
                        session = session,
                        isDark = isDark,
                        canGoBack = canGoBack,
                        isSheet = isSheet,
                        isScreenActive = isActiveForAutoNavigate,
                    )
                }

                val bodyModifier = Modifier
                    .then(
                        if (isSheet) {
                            Modifier.weight(1f, fill = false).fillMaxWidth()
                        } else {
                            Modifier.weight(1f).fillMaxWidth()
                        },
                    )
                    .applyBodyInsetsAndScroll(
                        body = body,
                        hasVisibleHeader = hasVisibleHeader,
                        hasFooter = footer != null,
                        isSheet = isSheet,
                    )

                Box(modifier = bodyModifier) {
                    body?.child?.let { child ->
                        RenderNode(
                            node = child,
                            context = NodeRenderContext(
                                screenId = screen.id,
                                path = "body",
                                isDark = isDark,
                                stateStore = session.stateStore,
                                session = session,
                                actionRouter = session.actionRouter,
                                isScreenActive = isActiveForAutoNavigate,
                            ),
                        )
                    }
                }

                if (footer != null) {
                    ScreenFooterView(
                        footer = footer,
                        screenId = screen.id,
                        session = session,
                        isDark = isDark,
                        isSheet = isSheet,
                        isScreenActive = isActiveForAutoNavigate,
                    )
                }
            }
        }
    }
}

@Composable
private fun ScreenHeaderView(
    header: ScreenNode,
    screenId: String,
    session: ScreenPresentationSession,
    isDark: Boolean,
    canGoBack: Boolean,
    isSheet: Boolean,
    isScreenActive: Boolean,
) {
    val props = header.properties
    val chrome = props["chrome"].jsonObj()
    val headerBg = SurfaceParser.resolveColor(chrome?.get("background"), isDark)
        ?: if (isDark) Color(0xFF000000) else Color(0xFFFFFFFF)
    val inkColor = SurfaceParser.resolveColor(chrome?.get("ink"), isDark)
        ?: if (isDark) Color.White else Color.Black
    val separatorColor = SurfaceParser.resolveColor(chrome?.get("separator"), isDark)
        ?: if (isDark) Color(0xFF38383A) else Color(0xFFC6C6C8)

    val title = props["title"].jsonString()
    val titleAlignment = props["titleAlignment"].jsonString() ?: "center"
    val heightDp = props["height"].jsonDouble()?.toFloat()?.coerceAtLeast(36f) ?: 56f
    val leadingNode = header.headerLeading()
    val trailingNode = header.headerTrailing()
    val autoImplyLeading = props["automaticallyImplyLeading"].jsonBool() != false

    val renderContext = NodeRenderContext(
        screenId = screenId,
        path = "header",
        isDark = isDark,
        stateStore = session.stateStore,
        session = session,
        actionRouter = session.actionRouter,
        isScreenActive = isScreenActive,
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(headerBg)
            .then(
                if (isSheet) {
                    Modifier
                } else {
                    Modifier.windowInsetsPadding(
                        WindowInsets.systemBars.union(WindowInsets.displayCutout).only(
                            WindowInsetsSides.Top + WindowInsetsSides.Horizontal,
                        ),
                    )
                },
            ),
    ) {
        Layout(
            modifier = Modifier
                .fillMaxWidth()
                .height(heightDp.dp)
                .padding(horizontal = 8.dp),
            content = {
                // Slot 0: Leading
                Box(contentAlignment = Alignment.CenterStart) {
                    when {
                        leadingNode != null -> RenderNode(
                            node = leadingNode,
                            context = renderContext.copy(path = "header.leading"),
                        )
                        autoImplyLeading && canGoBack -> {
                            val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
                            val navLabel = headerNavAccessibilityLabel(
                                isSheet = isSheet,
                                language = session.flow.language,
                            )
                            val glyph = headerNavGlyph(isSheet = isSheet, isRtl = isRtl)
                            IconButton(
                                enabled = !session.isStoreBusy,
                                onClick = {
                                    val type = if (isSheet) "dismissSheet" else "back"
                                    session.applyNavigationAction(NavigationAction(type = type))
                                },
                                modifier = Modifier.semantics { contentDescription = navLabel },
                            ) {
                                Text(
                                    text = glyph,
                                    color = inkColor,
                                    fontSize = 20.sp,
                                    modifier = Modifier.clearAndSetSemantics {},
                                )
                            }
                        }
                    }
                }

                // Slot 1: Title
                Box(contentAlignment = if (titleAlignment == "leading") Alignment.CenterStart else Alignment.Center) {
                    if (!title.isNullOrEmpty()) {
                        Text(
                            text = title,
                            color = inkColor,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                // Slot 2: Trailing
                Box(contentAlignment = Alignment.CenterEnd) {
                    if (trailingNode != null) {
                        RenderNode(
                            node = trailingNode,
                            context = renderContext.copy(path = "header.trailing"),
                        )
                    }
                }
            },
        ) { measurables, constraints ->
            val totalWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else 0
            val barHeight = if (constraints.hasBoundedHeight) constraints.maxHeight else heightDp.dp.roundToPx()
            val gapPx = 8.dp.roundToPx()
            val leadingTitleInsetPx = 4.dp.roundToPx()
            val sideConstraints = Constraints(
                minWidth = 0,
                maxWidth = totalWidth,
                minHeight = 0,
                maxHeight = barHeight,
            )
            val leadingPlaceable = measurables[0].measure(sideConstraints)
            val trailingPlaceable = measurables[2].measure(sideConstraints)
            val preLayout = computeHeaderSlotLayout(
                totalWidth = totalWidth,
                leadingWidth = leadingPlaceable.width,
                trailingWidth = trailingPlaceable.width,
                titleWidth = 0,
                titleAlignment = titleAlignment,
                gapPx = gapPx,
                leadingTitleInsetPx = leadingTitleInsetPx,
            )
            val titlePlaceable = measurables[1].measure(
                Constraints(
                    minWidth = 0,
                    maxWidth = preLayout.titleMaxWidth,
                    minHeight = 0,
                    maxHeight = barHeight,
                ),
            )
            val finalLayout = computeHeaderSlotLayout(
                totalWidth = totalWidth,
                leadingWidth = leadingPlaceable.width,
                trailingWidth = trailingPlaceable.width,
                titleWidth = titlePlaceable.width,
                titleAlignment = titleAlignment,
                gapPx = gapPx,
                leadingTitleInsetPx = leadingTitleInsetPx,
            )
            layout(totalWidth, barHeight) {
                leadingPlaceable.placeRelative(
                    x = finalLayout.leadingX,
                    y = (barHeight - leadingPlaceable.height) / 2,
                )
                titlePlaceable.placeRelative(
                    x = finalLayout.titleX,
                    y = (barHeight - titlePlaceable.height) / 2,
                )
                trailingPlaceable.placeRelative(
                    x = finalLayout.trailingX,
                    y = (barHeight - trailingPlaceable.height) / 2,
                )
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = separatorColor)
    }
}

@Composable
private fun ScreenFooterView(
    footer: ScreenNode,
    screenId: String,
    session: ScreenPresentationSession,
    isDark: Boolean,
    isSheet: Boolean,
    isScreenActive: Boolean,
) {
    val footerBgElem = footer.properties["background"]
    val (bgColor, bgBrush) = SurfaceParser.resolveBackgroundBrush(footerBgElem, isDark)
    val footerBgImage = backgroundImageSpec(footerBgElem)
    val padding = SurfaceParser.padding(footer.properties["padding"]).toPaddingValues()
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                when {
                    bgBrush != null -> Modifier.background(bgBrush)
                    bgColor != null -> Modifier.background(bgColor)
                    else -> Modifier
                },
            ),
    ) {
        if (footerBgImage != null) {
            ScreenBackgroundImageLayer(
                imageSpec = footerBgImage,
                modifier = Modifier.matchParentSize(),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (isSheet) {
                        Modifier.padding(bottom = 12.dp)
                    } else {
                        Modifier.windowInsetsPadding(
                            WindowInsets.systemBars.union(WindowInsets.displayCutout).only(
                                WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal,
                            ),
                        )
                    },
                )
                .padding(padding),
        ) {
            footer.child?.let { child ->
                RenderNode(
                    node = child,
                    context = NodeRenderContext(
                        screenId = screenId,
                        path = "footer",
                        isDark = isDark,
                        stateStore = session.stateStore,
                        session = session,
                        actionRouter = session.actionRouter,
                        isScreenActive = isScreenActive,
                    ),
                )
            }
        }
    }
}

internal fun resolveAvoidsKeyboard(body: ScreenNode?): Boolean =
    body?.properties?.get("keyboardAvoidance").jsonString() != "none"

internal fun computeElementSafeAreaInsets(
    isSheet: Boolean,
    hasVisibleHeader: Boolean,
    hasFooter: Boolean,
    bodySafeTop: Boolean,
    bodySafeBottom: Boolean,
    avoidKeyboard: Boolean,
    unconsumedTop: Dp,
    unconsumedBottom: Dp,
    imeBottom: Dp,
): ScreenSafeAreaInsets {
    val top = if (!isSheet && !hasVisibleHeader && !bodySafeTop) unconsumedTop else 0.dp
    val effectiveBottom = if (avoidKeyboard) (unconsumedBottom - imeBottom).coerceAtLeast(0.dp) else unconsumedBottom
    val bottom = if (!isSheet && !hasFooter && !bodySafeBottom) effectiveBottom else 0.dp
    return ScreenSafeAreaInsets(top = top, bottom = bottom)
}

internal data class HeaderSlotLayout(
    val leadingX: Int,
    val titleMaxWidth: Int,
    val titleX: Int,
    val trailingX: Int,
)

internal fun computeHeaderSlotLayout(
    totalWidth: Int,
    leadingWidth: Int,
    trailingWidth: Int,
    titleWidth: Int,
    titleAlignment: String,
    gapPx: Int,
    leadingTitleInsetPx: Int,
): HeaderSlotLayout {
    val safeTotal = totalWidth.coerceAtLeast(0)
    val safeLeading = leadingWidth.coerceAtLeast(0)
    val safeTrailing = trailingWidth.coerceAtLeast(0)
    val safeGap = gapPx.coerceAtLeast(0)
    val trailingX = (safeTotal - safeTrailing).coerceAtLeast(0)

    if (titleAlignment == "leading") {
        val startInset = if (safeLeading > 0) safeLeading + safeGap else leadingTitleInsetPx.coerceAtLeast(0)
        val endInset = if (safeTrailing > 0) safeTrailing + safeGap else 0
        val titleMaxWidth = (safeTotal - startInset - endInset).coerceAtLeast(0)
        return HeaderSlotLayout(
            leadingX = 0,
            titleMaxWidth = titleMaxWidth,
            titleX = startInset,
            trailingX = trailingX,
        )
    }

    val symmetricSide = max(safeLeading, safeTrailing)
    val symmetricGap = if (symmetricSide > 0) safeGap else 0
    val titleMaxWidth = (safeTotal - symmetricSide * 2 - symmetricGap * 2).coerceAtLeast(0)
    val clampedTitleWidth = titleWidth.coerceIn(0, titleMaxWidth)
    val titleX = ((safeTotal - clampedTitleWidth) / 2).coerceAtLeast(symmetricSide + symmetricGap)
    return HeaderSlotLayout(
        leadingX = 0,
        titleMaxWidth = titleMaxWidth,
        titleX = titleX,
        trailingX = trailingX,
    )
}

@Composable
private fun Modifier.applyBodyInsetsAndScroll(
    body: ScreenNode?,
    hasVisibleHeader: Boolean,
    hasFooter: Boolean,
    isSheet: Boolean,
): Modifier {
    if (body == null) return this
    val props = body.properties
    val safeArea = props["safeArea"].jsonObj()
    val safeTop = !isSheet && !hasVisibleHeader && (safeArea?.get("top").jsonBool() != false)
    val safeBottom = !isSheet && !hasFooter && (safeArea?.get("bottom").jsonBool() != false)
    val safeStart = !isSheet && (safeArea?.get("leading").jsonBool() != false)
    val safeEnd = !isSheet && (safeArea?.get("trailing").jsonBool() != false)

    var m = this
    var sides: WindowInsetsSides? = null
    fun addSide(side: WindowInsetsSides) {
        sides = sides?.let { it + side } ?: side
    }
    if (safeTop) addSide(WindowInsetsSides.Top)
    if (safeBottom) addSide(WindowInsetsSides.Bottom)
    if (safeStart) addSide(WindowInsetsSides.Start)
    if (safeEnd) addSide(WindowInsetsSides.End)
    // Use systemBars + displayCutout (never safeDrawing/IME) so keyboardAvoidance="none" truly disables IME insets.
    sides?.let { m = m.windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout).only(it)) }

    if (props["scrollable"].jsonBool() == true) {
        m = m.verticalScroll(rememberScrollState())
    }
    return m.padding(SurfaceParser.padding(props["padding"]).toPaddingValues())
}

internal fun headerNavAccessibilityLabel(isSheet: Boolean, language: String): String =
    if (isSheet) ScreenLocalizedStrings.close(language) else ScreenLocalizedStrings.back(language)

internal fun headerNavGlyph(isSheet: Boolean, isRtl: Boolean): String =
    if (isSheet) "✕" else if (isRtl) "→" else "←"

internal fun resolveLayoutDirection(
    flow: ResolvedFlow,
    override: ScreenTextDirection?,
): LayoutDirection {
    val direction = override
        ?: ScreenLocaleResolver.directionOf(flow.language)
        ?: when (flow.direction.lowercase()) {
            "rtl" -> ScreenTextDirection.RTL
            else -> ScreenTextDirection.LTR
        }
    return if (direction == ScreenTextDirection.RTL) LayoutDirection.Rtl else LayoutDirection.Ltr
}

@Composable
internal fun StandaloneNodePreview(
    node: ScreenNode,
    modifier: Modifier = Modifier,
    direction: ScreenTextDirection,
    isDark: Boolean,
    stateStore: FlowStateStore,
    actionRouter: ScreenActionRouter?,
    storeWords: StoreWords = StoreWords(),
    language: String = ScreenLocaleResolver.DEFAULT_LANGUAGE,
    packages: Map<String, ScreenPackageSummary> = emptyMap(),
    selectedPackageKey: String? = null,
    reduceMotionOverride: Boolean? = null,
) {
    val layoutDirection = if (direction == ScreenTextDirection.RTL) LayoutDirection.Rtl else LayoutDirection.Ltr
    CompositionLocalProvider(
        LocalLayoutDirection provides layoutDirection,
        LocalReduceMotion provides reduceMotionOverride,
    ) {
        Box(modifier = modifier) {
            RenderNode(
                node = node,
                context = NodeRenderContext(
                    screenId = "preview",
                    path = "root",
                    isDark = isDark,
                    stateStore = stateStore,
                    session = null,
                    actionRouter = actionRouter,
                    storeWordsOverride = storeWords,
                    languageOverride = language,
                    packagesOverride = packages,
                    selectedPackageKeyOverride = selectedPackageKey,
                    reduceMotionOverride = reduceMotionOverride,
                ),
            )
        }
    }
}
