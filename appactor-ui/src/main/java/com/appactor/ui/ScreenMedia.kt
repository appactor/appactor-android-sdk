package com.appactor.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.provider.Settings
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.appactor.screens.ScreenNode
import com.appactor.screens.jsonBool
import com.appactor.screens.jsonDouble
import com.appactor.screens.jsonObj
import com.appactor.screens.jsonString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

internal object MediaPlayerReleaseDispatcher {
    private val defaultExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "appactor-video-release").apply {
            isDaemon = true
        }
    }

    @Volatile
    internal var executorOverride: Executor? = null

    internal fun dispatch(task: () -> Unit): Boolean {
        val target: Executor = executorOverride ?: defaultExecutor
        return try {
            target.execute {
                runCatching(task)
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }
}

internal fun isReduceMotionEnabled(
    context: Context,
    override: Boolean? = null,
): Boolean {
    if (override != null) return override
    return runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }.getOrDefault(false)
}

internal fun shouldCreateVideoPlayer(
    sourceUrl: String?,
    reduceMotion: Boolean,
    allowInsecureLocalhost: Boolean = false,
): Boolean {
    if (reduceMotion) return false
    val trimmed = sourceUrl?.trim() ?: return false
    if (ScreenImageLoader.hasGifExtension(trimmed)) return false
    return ScreenImageLoader.isAllowedImageUrl(trimmed, allowInsecureLocalhost)
}

internal fun resolveContentScale(contentMode: String?): ContentScale = when (contentMode) {
    "contain" -> ContentScale.Fit
    "stretch" -> ContentScale.FillBounds
    else -> ContentScale.Crop
}

internal fun resolveBackgroundPositionAlignment(position: String?): Alignment = when (position) {
    "top" -> Alignment.TopCenter
    "bottom" -> Alignment.BottomCenter
    "leading" -> Alignment.CenterStart
    "trailing" -> Alignment.CenterEnd
    else -> Alignment.Center
}

/**
 * Resolves an image focal point: either one of the 5 RTL-aware string presets or a physical
 * `{ x, y }` unit coordinate in `0..1` (no RTL flip, matching CSS `object-position` and iOS).
 */
internal fun resolveImagePositionAlignment(position: JsonElement?): Alignment {
    val obj = position.jsonObj()
    if (obj != null) {
        val x = obj["x"].jsonDouble()?.toFloat()
        val y = obj["y"].jsonDouble()?.toFloat()
        if (x != null && y != null && x.isFinite() && y.isFinite()) {
            return BiasAbsoluteAlignment(
                horizontalBias = (2f * x - 1f).coerceIn(-1f, 1f),
                verticalBias = (2f * y - 1f).coerceIn(-1f, 1f),
            )
        }
    }
    return resolveBackgroundPositionAlignment(position.jsonString())
}

internal fun backgroundImageSpec(backgroundElement: JsonElement?): JsonObject? =
    backgroundElement.jsonObj()?.get("image")?.jsonObj()

internal fun isRectVisibleInViewport(
    boundsInRoot: Rect,
    viewportWidth: Int,
    viewportHeight: Int,
): Boolean {
    if (boundsInRoot.isEmpty || boundsInRoot.width <= 0f || boundsInRoot.height <= 0f) {
        return false
    }
    if (boundsInRoot.right <= 0f || boundsInRoot.bottom <= 0f) {
        return false
    }
    if (viewportWidth > 0 && boundsInRoot.left >= viewportWidth.toFloat()) {
        return false
    }
    if (viewportHeight > 0 && boundsInRoot.top >= viewportHeight.toFloat()) {
        return false
    }
    return true
}

@Composable
internal fun ScreenBackgroundImageLayer(
    imageSpec: JsonObject,
    modifier: Modifier = Modifier,
    clipShape: Shape = RectangleShape,
) {
    val source = imageSpec["source"].jsonString() ?: return
    val contentScale = resolveContentScale(imageSpec["contentMode"].jsonString())
    val alignment = resolveImagePositionAlignment(imageSpec["position"])
    val appContext = LocalContext.current.applicationContext
    var measuredSize by remember { mutableStateOf(IntSize.Zero) }
    val clipModifier = if (clipShape != RectangleShape) Modifier.clip(clipShape) else Modifier

    Box(
        modifier = modifier
            .then(clipModifier)
            .onSizeChanged { measuredSize = it },
    ) {
        val bitmap = rememberLoadedBitmap(
            appContext = appContext,
            url = source,
            reqWidth = measuredSize.width,
            reqHeight = measuredSize.height,
            enabled = measuredSize.width > 0 || measuredSize.height > 0,
        )
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = contentScale,
                alignment = alignment,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

internal fun computeIntrinsicImageSize(
    constraints: Constraints,
    bitmapWidth: Int,
    bitmapHeight: Int,
    hasWidthConstraint: Boolean,
    hasHeightConstraint: Boolean,
    hasAspectRatio: Boolean,
): IntSize {
    if (bitmapWidth <= 0 || bitmapHeight <= 0) {
        val w = if (constraints.hasBoundedWidth && (hasWidthConstraint || hasAspectRatio)) constraints.maxWidth else constraints.minWidth
        val h = if (constraints.hasBoundedHeight && (hasHeightConstraint || hasAspectRatio)) constraints.maxHeight else constraints.minHeight
        return IntSize(
            width = w.coerceIn(constraints.minWidth, constraints.maxWidth),
            height = h.coerceIn(constraints.minHeight, constraints.maxHeight),
        )
    }
    val ratio = bitmapWidth.toFloat() / bitmapHeight.toFloat()
    val fillBoth = hasAspectRatio || (hasWidthConstraint && hasHeightConstraint) ||
        (constraints.hasFixedWidth && constraints.hasFixedHeight)
    if (fillBoth && constraints.hasBoundedWidth && constraints.hasBoundedHeight) {
        return IntSize(constraints.maxWidth, constraints.maxHeight)
    }
    val widthDriven = (hasWidthConstraint && !hasHeightConstraint) ||
        (!hasHeightConstraint && constraints.hasFixedWidth)
    val heightDriven = (hasHeightConstraint && !hasWidthConstraint) ||
        (!hasWidthConstraint && constraints.hasFixedHeight)
    return when {
        widthDriven && constraints.hasBoundedWidth -> {
            val w = constraints.maxWidth.coerceIn(constraints.minWidth, constraints.maxWidth)
            val h = (w / ratio).roundToInt().coerceIn(constraints.minHeight, constraints.maxHeight)
            IntSize(w, h)
        }
        heightDriven && constraints.hasBoundedHeight -> {
            val h = constraints.maxHeight.coerceIn(constraints.minHeight, constraints.maxHeight)
            val w = (h * ratio).roundToInt().coerceIn(constraints.minWidth, constraints.maxWidth)
            IntSize(w, h)
        }
        else -> {
            var scale = 1f
            if (constraints.hasBoundedWidth && bitmapWidth > constraints.maxWidth) {
                scale = minOf(scale, constraints.maxWidth.toFloat() / bitmapWidth.toFloat())
            }
            if (constraints.hasBoundedHeight && bitmapHeight > constraints.maxHeight) {
                scale = minOf(scale, constraints.maxHeight.toFloat() / bitmapHeight.toFloat())
            }
            val w = (bitmapWidth * scale).roundToInt().coerceIn(constraints.minWidth, constraints.maxWidth)
            val h = (bitmapHeight * scale).roundToInt().coerceIn(constraints.minHeight, constraints.maxHeight)
            IntSize(w, h)
        }
    }
}

@Composable
internal fun RenderImage(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    val props = node.properties
    val source = props["source"].jsonString().orEmpty()
    val contentScale = resolveContentScale(props["contentMode"].jsonString())
    val alignment = resolveImagePositionAlignment(props["position"])
    val padding = SurfaceParser.padding(props["padding"]).toPaddingValues()
    val clipShape = props["clipShape"].jsonString()
    val radii = SurfaceParser.cornerRadii(props["cornerRadius"])
    val shouldClip = clipShape != null || !radii.isZero || props["clip"].jsonBool() == true
    val shape = SurfaceParser.shape(clipShape, radii)
    val a11yLabel = props["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() }

    val appContext = LocalContext.current.applicationContext
    val density = LocalDensity.current
    val fallbackBg = if (context.isDark) Color(0xFF2C2C2E) else Color(0xFFE5E5EA)
    val explicitW = props["width"].jsonDouble()?.toFloat()?.takeIf { it > 0f }?.let { with(density) { it.dp.roundToPx() } } ?: 0
    val explicitH = props["height"].jsonDouble()?.toFloat()?.takeIf { it > 0f }?.let { with(density) { it.dp.roundToPx() } } ?: 0
    val hasWidthConstraint = explicitW > 0 || props["fillsWidth"].jsonBool() == true
    val hasHeightConstraint = explicitH > 0 || props["fillsHeight"].jsonBool() == true
    val hasAspectRatio = props["aspectRatio"].jsonDouble()?.let { it > 0.0 } == true
    var measuredSize by remember { mutableStateOf(IntSize.Zero) }
    val reqW = if (measuredSize.width > 0) measuredSize.width else explicitW
    val reqH = if (measuredSize.height > 0) measuredSize.height else explicitH

    val containerModifier = extra
        .applyParentPlacement(node, context)
        .padding(padding)
        .applyNodeFrame(node, skipOffset = LocalSequenceFrameState.current.controlsTranslation(node))
        .then(if (shouldClip) Modifier.clip(shape) else Modifier)
        .onSizeChanged { measuredSize = it }

    val semanticsModifier = if (a11yLabel != null) {
        Modifier.semantics {
            contentDescription = a11yLabel
            role = Role.Image
        }
    } else {
        Modifier.clearAndSetSemantics {}
    }

    Box(
        modifier = containerModifier.then(semanticsModifier),
        contentAlignment = alignment,
        propagateMinConstraints = true,
    ) {
        val bitmap = rememberLoadedBitmap(
            appContext = appContext,
            url = source,
            reqWidth = reqW,
            reqHeight = reqH,
            enabled = true,
        )
        if (bitmap != null) {
            val imageModifier = if (hasAspectRatio || (hasWidthConstraint && hasHeightConstraint)) {
                Modifier.fillMaxSize()
            } else {
                Modifier.layout { measurable, constraints ->
                    val target = computeIntrinsicImageSize(
                        constraints = constraints,
                        bitmapWidth = bitmap.width,
                        bitmapHeight = bitmap.height,
                        hasWidthConstraint = hasWidthConstraint,
                        hasHeightConstraint = hasHeightConstraint,
                        hasAspectRatio = hasAspectRatio,
                    )
                    val placeable = measurable.measure(Constraints.fixed(target.width, target.height))
                    layout(target.width, target.height) {
                        placeable.place(0, 0)
                    }
                }
            }
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = contentScale,
                alignment = alignment,
                modifier = imageModifier,
            )
        } else {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(fallbackBg),
            )
        }
    }
}

@Composable
internal fun RenderVideo(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    val props = node.properties
    val source = props["source"].jsonString()
    val posterUrl = props["poster"].jsonString()
    val loop = props["loop"].jsonBool() != false
    val contentMode = props["fit"].jsonString() ?: props["contentMode"].jsonString() ?: "cover"
    val contentScale = resolveContentScale(contentMode)
    val padding = SurfaceParser.padding(props["padding"]).toPaddingValues()
    val clipShape = props["clipShape"].jsonString()
    val radii = SurfaceParser.cornerRadii(props["cornerRadius"])
    val shouldClip = clipShape != null || !radii.isZero || props["clip"].jsonBool() == true
    val shape = SurfaceParser.shape(clipShape, radii)
    val a11yLabel = props["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() }

    val androidContext = LocalContext.current
    val appContext = androidContext.applicationContext
    val density = LocalDensity.current
    val reduceMotion = rememberEffectiveReduceMotion(context.reduceMotionOverride)
    val allowInsecure = AppActorUI.allowInsecureLocalhost()
    val shouldPlayVideo = shouldCreateVideoPlayer(source, reduceMotion, allowInsecure)
    val explicitW = props["width"].jsonDouble()?.toFloat()?.let { with(density) { it.dp.roundToPx() } } ?: 0
    val explicitH = props["height"].jsonDouble()?.toFloat()?.let { with(density) { it.dp.roundToPx() } } ?: 0
    var measuredSize by remember { mutableStateOf(IntSize.Zero) }
    var isInViewport by remember { mutableStateOf(false) }
    val reqW = if (measuredSize.width > 0) measuredSize.width else explicitW
    val reqH = if (measuredSize.height > 0) measuredSize.height else explicitH

    val containerModifier = extra
        .applyParentPlacement(node, context)
        .padding(padding)
        .applyNodeFrame(node, skipOffset = LocalSequenceFrameState.current.controlsTranslation(node))
        .then(if (shouldClip) Modifier.clip(shape) else Modifier)
        .onSizeChanged { measuredSize = it }
        .onGloballyPositioned { coordinates ->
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

    val semanticsModifier = if (a11yLabel != null) {
        Modifier.semantics {
            contentDescription = a11yLabel
            role = Role.Image
        }
    } else {
        Modifier.clearAndSetSemantics {}
    }

    val fallbackBg = if (context.isDark) Color(0xFF1C1C1E) else Color(0xFFE5E5EA)

    Box(
        modifier = containerModifier.then(semanticsModifier),
    ) {
        val posterBitmap = if (!posterUrl.isNullOrBlank()) {
            rememberLoadedBitmap(
                appContext = appContext,
                url = posterUrl,
                reqWidth = reqW,
                reqHeight = reqH,
                enabled = reqW > 0 || reqH > 0,
            )
        } else {
            null
        }

        val videoCache = remember(appContext, allowInsecure) {
            ScreenVideoCache.shared(appContext, allowInsecure)
        }
        val coroutineScope = rememberCoroutineScope()

        var hasError by remember(source, reduceMotion) { mutableStateOf(false) }
        var fellBackFromCache by remember(source, reduceMotion) { mutableStateOf(false) }
        var retryEpoch by remember(source, reduceMotion) { mutableStateOf(0) }
        var resolvedLocalFile by remember(source, reduceMotion) { mutableStateOf<File?>(null) }
        var cacheChecked by remember(source, reduceMotion) { mutableStateOf(false) }

        val isContentActive = LocalContentActive.current
        val isScreenActiveNow = context.isScreenActive && isContentActive
        val sessionPaused = context.session?.let { it.isBackgrounded || it.isCovered || !it.isVisible } == true ||
            !context.isScreenActive
        val playerVisible = isContentActive && isInViewport
        var firstFrameRendered by remember(source, reduceMotion, playerVisible) { mutableStateOf(false) }

        var wasScreenActive by remember(source, reduceMotion) { mutableStateOf(isScreenActiveNow) }
        LaunchedEffect(isScreenActiveNow) {
            if (isScreenActiveNow && !wasScreenActive && hasError) {
                hasError = false
                fellBackFromCache = false
                firstFrameRendered = false
                retryEpoch += 1
            }
            wasScreenActive = isScreenActiveNow
        }

        LaunchedEffect(videoCache, source, reduceMotion, retryEpoch, fellBackFromCache) {
            if (!shouldPlayVideo || source == null || fellBackFromCache) {
                resolvedLocalFile = null
                cacheChecked = true
                return@LaunchedEffect
            }
            cacheChecked = false
            val pinned = AtomicBoolean(false)
            try {
                val cached = withContext(Dispatchers.IO) {
                    videoCache.cachedFile(source)?.also {
                        videoCache.pin(source)
                        pinned.set(true)
                    }
                }
                if (cached != null) {
                    resolvedLocalFile = cached
                    cacheChecked = true
                    awaitCancellation()
                } else {
                    resolvedLocalFile = null
                    cacheChecked = true
                    if (!reduceMotion) {
                        videoCache.prefetchInBackground(source)
                    }
                }
            } finally {
                if (pinned.compareAndSet(true, false)) {
                    videoCache.unpin(source)
                }
            }
        }

        if (shouldPlayVideo && !hasError && source != null && cacheChecked && playerVisible) {
            val currentLocalFile = resolvedLocalFile
            key(source, loop, contentMode, currentLocalFile?.absolutePath, retryEpoch, fellBackFromCache) {
                TextureVideoPlayer(
                    sourceUrl = source,
                    localFile = currentLocalFile,
                    loop = loop,
                    contentMode = contentMode,
                    pausedByHost = sessionPaused,
                    onFirstFrame = { firstFrameRendered = true },
                    onSurfaceLost = { firstFrameRendered = false },
                    onError = {
                        if (currentLocalFile != null && !fellBackFromCache) {
                            firstFrameRendered = false
                            fellBackFromCache = true
                            resolvedLocalFile = null
                            coroutineScope.launch(Dispatchers.IO) {
                                videoCache.remove(source)
                            }
                        } else {
                            hasError = true
                            firstFrameRendered = false
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // Poster remains visible until the first real video frame renders, on errors, and under Reduce Motion.
        if (!firstFrameRendered || hasError || !shouldPlayVideo) {
            if (posterBitmap != null) {
                Image(
                    bitmap = posterBitmap.asImageBitmap(),
                    contentDescription = null,
                    contentScale = contentScale,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(fallbackBg),
                )
            }
        }
    }
}

@Composable
private fun TextureVideoPlayer(
    sourceUrl: String,
    localFile: File?,
    loop: Boolean,
    contentMode: String,
    pausedByHost: Boolean,
    onFirstFrame: () -> Unit,
    onSurfaceLost: () -> Unit,
    onError: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val holder = remember(sourceUrl, localFile?.absolutePath, loop, contentMode) {
        VideoPlayerHolder(
            sourceUrl = sourceUrl,
            localFile = localFile,
            loop = loop,
            contentMode = contentMode,
            onFirstFrame = onFirstFrame,
            onSurfaceLost = onSurfaceLost,
            onError = onError,
        )
    }

    LaunchedEffect(pausedByHost) {
        holder.setHostPaused(pausedByHost)
    }

    DisposableEffect(lifecycleOwner, holder) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME, Lifecycle.Event.ON_START -> holder.setLifecycleActive(true)
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> holder.setLifecycleActive(false)
                else -> Unit
            }
        }
        val initialActive = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        holder.setLifecycleActive(initialActive)
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            holder.release()
        }
    }

    AndroidView(
        factory = { ctx ->
            TextureView(ctx).apply {
                isOpaque = false
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(
                        surface: SurfaceTexture,
                        width: Int,
                        height: Int,
                    ) {
                        holder.attach(context, this@apply, surface, width, height)
                    }

                    override fun onSurfaceTextureSizeChanged(
                        surface: SurfaceTexture,
                        width: Int,
                        height: Int,
                    ) {
                        holder.updateTransform(this@apply, width, height)
                    }

                    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                        val asyncHandled = holder.detachSurface(surface)
                        return !asyncHandled
                    }

                    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                        holder.notifyFrameUpdated()
                    }
                }
            }
        },
        modifier = modifier,
    )
}

private class VideoPlayerHolder(
    private val sourceUrl: String,
    private val localFile: File?,
    private val loop: Boolean,
    private val contentMode: String,
    private val onFirstFrame: () -> Unit,
    private val onSurfaceLost: () -> Unit,
    private val onError: () -> Unit,
) {
    private var mediaPlayer: MediaPlayer? = null
    private var surface: Surface? = null
    private var textureView: TextureView? = null
    private var videoWidth = 0
    private var videoHeight = 0
    private var prepared = false
    private var asyncReleaseDispatched = false
    private var lifecycleActive = true
    private var hostPaused = false
    private var firstFrameDispatched = false
    private var completed = false
    private var released = false

    fun attach(
        context: Context,
        view: TextureView,
        surfaceTexture: SurfaceTexture,
        width: Int,
        height: Int,
    ) {
        if (released) return
        releasePlayerOnly()
        textureView = view
        val createdSurface = Surface(surfaceTexture)
        surface = createdSurface

        runCatching {
            val mp = MediaPlayer()
            mediaPlayer = mp
            mp.setSurface(createdSurface)
            mp.setVolume(0f, 0f)
            mp.isLooping = loop
            if (localFile != null) {
                FileInputStream(localFile).use { stream ->
                    mp.setDataSource(stream.fd)
                }
            } else {
                mp.setDataSource(context, Uri.parse(sourceUrl))
            }
            mp.setOnVideoSizeChangedListener { sizePlayer, w, h ->
                if (released || mediaPlayer !== sizePlayer) return@setOnVideoSizeChangedListener
                if (w > 0 && h > 0 && (videoWidth != w || videoHeight != h)) {
                    videoWidth = w
                    videoHeight = h
                    textureView?.let { tv ->
                        val tvW = if (tv.width > 0) tv.width else width
                        val tvH = if (tv.height > 0) tv.height else height
                        updateTransform(tv, tvW, tvH)
                    }
                }
            }
            mp.setOnPreparedListener { readyPlayer ->
                if (released || mediaPlayer !== readyPlayer) return@setOnPreparedListener
                prepared = true
                videoWidth = readyPlayer.videoWidth
                videoHeight = readyPlayer.videoHeight
                readyPlayer.setVolume(0f, 0f)
                readyPlayer.isLooping = loop
                textureView?.let { tv ->
                    updateTransform(tv, if (tv.width > 0) tv.width else width, if (tv.height > 0) tv.height else height)
                }
                if (!loop && completed) {
                    val duration = runCatching { readyPlayer.duration }.getOrDefault(0)
                    if (duration > 0) {
                        runCatching { readyPlayer.seekTo((duration - 1).coerceAtLeast(0)) }
                    }
                } else {
                    syncPlayback()
                }
            }
            mp.setOnSeekCompleteListener { seekPlayer ->
                if (released || mediaPlayer !== seekPlayer) return@setOnSeekCompleteListener
                if (!loop && completed && !firstFrameDispatched) {
                    firstFrameDispatched = true
                    onFirstFrame()
                }
            }
            mp.setOnCompletionListener { completedPlayer ->
                if (released || mediaPlayer !== completedPlayer) return@setOnCompletionListener
                if (!loop) {
                    completed = true
                }
            }
            mp.setOnInfoListener { infoPlayer, what, _ ->
                if (!released && mediaPlayer === infoPlayer &&
                    what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START && !firstFrameDispatched
                ) {
                    firstFrameDispatched = true
                    onFirstFrame()
                }
                false
            }
            mp.setOnErrorListener { errPlayer, _, _ ->
                if (released || mediaPlayer !== errPlayer) return@setOnErrorListener true
                release()
                onError()
                true
            }
            mp.prepareAsync()
        }.onFailure {
            release()
            onError()
        }
    }

    fun setLifecycleActive(active: Boolean) {
        lifecycleActive = active
        syncPlayback()
    }

    fun setHostPaused(paused: Boolean) {
        hostPaused = paused
        syncPlayback()
    }

    fun notifyFrameUpdated() {
        val mp = mediaPlayer ?: return
        if (prepared && !firstFrameDispatched && (completed || runCatching { mp.isPlaying }.getOrDefault(false))) {
            firstFrameDispatched = true
            onFirstFrame()
        }
    }

    fun updateTransform(view: TextureView, viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0 || videoWidth <= 0 || videoHeight <= 0) return
        val matrix = computeVideoTransformMatrix(viewWidth, viewHeight, videoWidth, videoHeight, contentMode)
        view.setTransform(matrix)
    }

    fun detachSurface(surfaceTexture: SurfaceTexture): Boolean {
        val asyncHandled = releasePlayerOnly(surfaceTextureToRelease = surfaceTexture)
        textureView = null
        firstFrameDispatched = false
        onSurfaceLost()
        return asyncHandled
    }

    fun release() {
        released = true
        releasePlayerOnly()
        textureView = null
    }

    private fun syncPlayback() {
        val mp = mediaPlayer ?: return
        if (!prepared || released) return
        val shouldPlay = lifecycleActive && !hostPaused && (loop || !completed)
        runCatching {
            if (shouldPlay && !mp.isPlaying) {
                mp.start()
            } else if (!shouldPlay && mp.isPlaying) {
                mp.pause()
            }
        }
    }

    private fun releasePlayerOnly(surfaceTextureToRelease: SurfaceTexture? = null): Boolean {
        val wasPrepared = prepared
        prepared = false
        val mp = mediaPlayer
        mediaPlayer = null
        val oldSurface = surface
        surface = null

        if (mp != null) {
            runCatching { mp.setOnPreparedListener(null) }
            runCatching { mp.setOnVideoSizeChangedListener(null) }
            runCatching { mp.setOnErrorListener(null) }
            runCatching { mp.setOnInfoListener(null) }
            runCatching { mp.setOnCompletionListener(null) }
            runCatching { mp.setOnSeekCompleteListener(null) }
        }

        if (mp == null && oldSurface == null) {
            if (surfaceTextureToRelease != null && asyncReleaseDispatched) {
                asyncReleaseDispatched = false
                return MediaPlayerReleaseDispatcher.dispatch {
                    runCatching { surfaceTextureToRelease.release() }
                }
            }
            return false
        }

        val dispatched = MediaPlayerReleaseDispatcher.dispatch {
            if (mp != null) {
                if (wasPrepared) {
                    runCatching { if (mp.isPlaying) mp.stop() }
                }
                runCatching { mp.setSurface(null) }
                runCatching { mp.reset() }
                runCatching { mp.release() }
            }
            runCatching { oldSurface?.release() }
            runCatching { surfaceTextureToRelease?.release() }
        }
        asyncReleaseDispatched = dispatched && surfaceTextureToRelease == null
        return dispatched
    }
}

private fun computeVideoTransformMatrix(
    viewWidth: Int,
    viewHeight: Int,
    videoWidth: Int,
    videoHeight: Int,
    contentMode: String,
): Matrix {
    val matrix = Matrix()
    if (contentMode == "stretch") {
        // Default TextureView fills bounds completely.
        return matrix
    }
    val viewRatio = viewWidth.toFloat() / viewHeight.toFloat()
    val videoRatio = videoWidth.toFloat() / videoHeight.toFloat()
    val scaleX: Float
    val scaleY: Float
    if (contentMode == "contain") {
        if (videoRatio > viewRatio) {
            scaleX = 1f
            scaleY = viewRatio / videoRatio
        } else {
            scaleX = videoRatio / viewRatio
            scaleY = 1f
        }
    } else {
        // cover
        if (videoRatio > viewRatio) {
            scaleX = videoRatio / viewRatio
            scaleY = 1f
        } else {
            scaleX = 1f
            scaleY = viewRatio / videoRatio
        }
    }
    matrix.setScale(scaleX, scaleY, viewWidth / 2f, viewHeight / 2f)
    return matrix
}

@Composable
private fun rememberLoadedBitmap(
    appContext: Context,
    url: String,
    reqWidth: Int,
    reqHeight: Int,
    enabled: Boolean = true,
): Bitmap? {
    val bucketW = ScreenImageLoader.bucketDimension(reqWidth)
    val bucketH = ScreenImageLoader.bucketDimension(reqHeight)
    val loader = remember(appContext) {
        ScreenImageLoader.shared(appContext, AppActorUI.allowInsecureLocalhost())
    }
    val syncHit = loader.cachedSync(url, bucketW, bucketH)
    var bitmap by remember(loader, url) { mutableStateOf(syncHit?.first) }
    LaunchedEffect(loader, url, bucketW, bucketH, enabled) {
        val hit = loader.cachedSync(url, bucketW, bucketH)
        if (hit != null) {
            val current = bitmap
            if (current == null || current.isRecycled || (hit.second && hit.first !== current)) {
                bitmap = hit.first
            }
            if (hit.second) return@LaunchedEffect
        }
        if (!enabled) return@LaunchedEffect
        val result = try {
            loader.load(url, bucketW, bucketH)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            null
        }
        if (result != null || bitmap == null || bitmap?.isRecycled == true) {
            bitmap = result
        }
    }
    return (bitmap ?: syncHit?.first)?.takeUnless { it.isRecycled }
}
