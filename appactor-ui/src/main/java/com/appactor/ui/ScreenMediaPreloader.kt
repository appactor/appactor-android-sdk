package com.appactor.ui

import com.appactor.screens.ResolvedFlow
import com.appactor.screens.ResolvedFlowDecoder
import com.appactor.screens.ResolvedScreen
import com.appactor.screens.ScreenNode
import com.appactor.screens.jsonInt
import com.appactor.screens.jsonObj
import com.appactor.screens.jsonString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.atomic.AtomicInteger

/** Extracts and warms image and video assets referenced by flows. */
internal object ScreenMediaPreloader {
    internal const val IMAGE_PREFETCH_CONCURRENCY = 6
    internal const val VIDEO_PREFETCH_CONCURRENCY = 2
    internal const val INITIAL_AWAIT_VIDEO_COUNT = 2
    internal const val DEFAULT_WARMUP_BUDGET_MS = 10_000L

    internal data class EntryMediaUrls(
        val imageUrls: List<String>,
        val videoUrls: List<String>,
    )

    internal data class FlowMediaPlan(
        val firstPaintImageUrls: List<String>,
        val entrySecondaryImageUrls: List<String>,
        val trailingImageUrls: List<String>,
        val videoUrls: List<String>,
    ) {
        val entryImageUrls: List<String> = firstPaintImageUrls + entrySecondaryImageUrls
        val orderedRemainingImageUrls: List<String> = entrySecondaryImageUrls + trailingImageUrls
    }

    internal fun extractEntryScreenMedia(
        flow: ResolvedFlow,
        allowInsecureLocalhost: Boolean = false,
    ): EntryMediaUrls {
        val entryScreen = flow.screenById(flow.entry) ?: flow.screens.firstOrNull()
            ?: return EntryMediaUrls(emptyList(), emptyList())

        val primaryImages = LinkedHashSet<String>()
        val secondaryImages = LinkedHashSet<String>()
        val videos = LinkedHashSet<String>()
        collectScreenMedia(entryScreen, primaryImages, secondaryImages, videos, allowInsecureLocalhost)
        secondaryImages.removeAll(primaryImages)

        return EntryMediaUrls(
            imageUrls = (primaryImages + secondaryImages).toList(),
            videoUrls = videos.toList(),
        )
    }

    internal fun extractFlowMedia(
        flow: ResolvedFlow,
        allowInsecureLocalhost: Boolean = false,
    ): FlowMediaPlan {
        val entryScreen = flow.screenById(flow.entry) ?: flow.screens.firstOrNull()
            ?: return FlowMediaPlan(
                firstPaintImageUrls = emptyList(),
                entrySecondaryImageUrls = emptyList(),
                trailingImageUrls = emptyList(),
                videoUrls = emptyList(),
            )

        val firstPaintImages = LinkedHashSet<String>()
        val entrySecondaryImages = LinkedHashSet<String>()
        val videos = LinkedHashSet<String>()
        collectScreenMedia(entryScreen, firstPaintImages, entrySecondaryImages, videos, allowInsecureLocalhost)
        entrySecondaryImages.removeAll(firstPaintImages)

        val trailingImages = LinkedHashSet<String>()
        for (screen in flow.screens) {
            if (screen.id == entryScreen.id) continue
            val screenPrimary = LinkedHashSet<String>()
            val screenSecondary = LinkedHashSet<String>()
            collectScreenMedia(screen, screenPrimary, screenSecondary, videos, allowInsecureLocalhost)
            trailingImages.addAll(screenPrimary)
            trailingImages.addAll(screenSecondary)
        }
        trailingImages.removeAll(firstPaintImages)
        trailingImages.removeAll(entrySecondaryImages)

        return FlowMediaPlan(
            firstPaintImageUrls = firstPaintImages.toList(),
            entrySecondaryImageUrls = entrySecondaryImages.toList(),
            trailingImageUrls = trailingImages.toList(),
            videoUrls = videos.toList(),
        )
    }

    private fun collectScreenMedia(
        screen: ResolvedScreen,
        primaryImages: MutableSet<String>,
        secondaryImages: MutableSet<String>,
        videos: MutableSet<String>,
        allowInsecureLocalhost: Boolean,
    ) {
        fun addIfAllowed(target: MutableSet<String>, raw: String?) {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isNotEmpty() &&
                ScreenImageLoader.isAllowedImageUrl(trimmed, allowInsecureLocalhost) &&
                !ScreenImageLoader.hasGifExtension(trimmed)
            ) {
                target.add(trimmed)
            }
        }

        fun visitJsonElement(element: JsonElement, isSecondary: Boolean) {
            val imageTarget = if (isSecondary) secondaryImages else primaryImages
            when (element) {
                is JsonObject -> {
                    val type = element["type"].jsonString()
                    when (type) {
                        "Image" -> addIfAllowed(imageTarget, element["source"].jsonString())
                        "Video" -> {
                            addIfAllowed(videos, element["source"].jsonString())
                            addIfAllowed(imageTarget, element["poster"].jsonString())
                        }
                    }
                    addIfAllowed(imageTarget, backgroundImageSpec(element["background"])?.get("source").jsonString())
                    val bgImage = element["backgroundImage"]
                    addIfAllowed(
                        imageTarget,
                        bgImage.jsonString() ?: bgImage.jsonObj()?.get("source").jsonString(),
                    )
                    val isCarousel = type == "Carousel"
                    val jsonChildren = if (isCarousel) element["children"] as? JsonArray else null
                    if (isCarousel && jsonChildren != null && jsonChildren.isNotEmpty()) {
                        val rawDefault = element["defaultPage"].jsonInt() ?: 0
                        val initialIndex = rawDefault.coerceIn(0, jsonChildren.size - 1)
                        visitJsonElement(jsonChildren[initialIndex], isSecondary)
                        for (idx in jsonChildren.indices) {
                            if (idx == initialIndex) continue
                            visitJsonElement(jsonChildren[idx], isSecondary = true)
                        }
                    }
                    for ((key, value) in element) {
                        if (isCarousel && key == "children" && jsonChildren != null && jsonChildren.isNotEmpty()) {
                            continue
                        }
                        visitJsonElement(value, isSecondary)
                    }
                }
                is JsonArray -> {
                    for (item in element) {
                        visitJsonElement(item, isSecondary)
                    }
                }
                else -> Unit
            }
        }

        fun visitNode(node: ScreenNode, isSecondary: Boolean) {
            val imageTarget = if (isSecondary) secondaryImages else primaryImages
            when (node.type) {
                "Image" -> addIfAllowed(imageTarget, node.properties["source"].jsonString())
                "Video" -> {
                    addIfAllowed(videos, node.properties["source"].jsonString())
                    addIfAllowed(imageTarget, node.properties["poster"].jsonString())
                }
            }
            addIfAllowed(imageTarget, backgroundImageSpec(node.properties["background"])?.get("source").jsonString())
            val bgImage = node.properties["backgroundImage"]
            addIfAllowed(
                imageTarget,
                bgImage.jsonString() ?: bgImage.jsonObj()?.get("source").jsonString(),
            )
            node.child?.let { visitNode(it, isSecondary) }

            val isCarousel = node.type == "Carousel"
            val carouselPages = if (isCarousel) {
                node.carousel?.children?.takeIf { it.isNotEmpty() } ?: node.children
            } else {
                emptyList()
            }
            if (isCarousel && carouselPages.isNotEmpty()) {
                val rawDefault = node.properties["defaultPage"].jsonInt() ?: 0
                val initialIndex = rawDefault.coerceIn(0, carouselPages.size - 1)
                visitNode(carouselPages[initialIndex], isSecondary)
                for (idx in carouselPages.indices) {
                    if (idx == initialIndex) continue
                    visitNode(carouselPages[idx], isSecondary = true)
                }
            } else {
                node.children.forEach { visitNode(it, isSecondary) }
                node.carousel?.children?.forEach { visitNode(it, isSecondary) }
            }
            node.sequence?.children?.forEach { visitNode(it, isSecondary) }
            node.marquee?.children?.forEach { visitNode(it, isSecondary) }
            for ((key, value) in node.properties) {
                if (key == "child" && node.child != null) continue
                if (key == "children" && (node.children.isNotEmpty() || carouselPages.isNotEmpty())) continue
                visitJsonElement(value, isSecondary)
            }
        }

        screen.header?.let { visitNode(it, isSecondary = false) }
        screen.body?.let { visitNode(it, isSecondary = false) }
        screen.footer?.let { visitNode(it, isSecondary = false) }
    }

    internal suspend fun warmEntryScreenMedia(
        packBytes: ByteArray,
        imageLoader: ScreenImageLoader,
        videoCache: ScreenVideoCache,
        reduceMotion: Boolean,
        allowInsecureLocalhost: Boolean,
        budgetMs: Long,
    ) {
        if (budgetMs <= 0L) return
        val flow = runCatching { ResolvedFlowDecoder.decode(packBytes) }.getOrNull() ?: return
        val media = extractEntryScreenMedia(flow, allowInsecureLocalhost)
        val shouldWarmVideos = !reduceMotion && media.videoUrls.isNotEmpty()
        if (media.imageUrls.isEmpty() && !shouldWarmVideos) return

        withTimeoutOrNull(budgetMs) {
            coroutineScope {
                if (media.imageUrls.isNotEmpty()) {
                    launch {
                        try {
                            imageLoader.prefetch(media.imageUrls, maxConcurrency = IMAGE_PREFETCH_CONCURRENCY)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            // Ignore preload errors.
                        }
                    }
                }
                if (shouldWarmVideos) {
                    launch {
                        prefetchVideos(
                            videoUrls = media.videoUrls,
                            videoCache = videoCache,
                            priority = ScreenVideoCache.Priority.HIGH,
                        )
                    }
                }
            }
        }
    }

    internal suspend fun warmPriorityFlow(
        packBytes: ByteArray,
        imageLoader: ScreenImageLoader,
        videoCache: ScreenVideoCache,
        reduceMotion: Boolean,
        allowInsecureLocalhost: Boolean,
        budgetMs: Long,
        continuationScope: CoroutineScope,
        onContinuationStarted: ((Job) -> Unit)? = null,
    ): Job? {
        if (budgetMs <= 0L) return null
        val flow = runCatching { ResolvedFlowDecoder.decode(packBytes) }.getOrNull() ?: return null
        return warmPriorityFlow(
            flow = flow,
            imageLoader = imageLoader,
            videoCache = videoCache,
            reduceMotion = reduceMotion,
            allowInsecureLocalhost = allowInsecureLocalhost,
            budgetMs = budgetMs,
            continuationScope = continuationScope,
            onContinuationStarted = onContinuationStarted,
        )
    }

    internal suspend fun warmPriorityFlow(
        flow: ResolvedFlow,
        imageLoader: ScreenImageLoader,
        videoCache: ScreenVideoCache,
        reduceMotion: Boolean,
        allowInsecureLocalhost: Boolean,
        budgetMs: Long,
        continuationScope: CoroutineScope,
        onContinuationStarted: ((Job) -> Unit)? = null,
    ): Job? {
        if (budgetMs <= 0L) return null
        val plan = extractFlowMedia(flow, allowInsecureLocalhost)
        val videos = if (reduceMotion) emptyList() else plan.videoUrls
        val hasEntryImages = plan.entryImageUrls.isNotEmpty()
        val hasTrailingImages = plan.trailingImageUrls.isNotEmpty()
        val hasVideos = videos.isNotEmpty()
        if (!hasEntryImages && !hasTrailingImages && !hasVideos) {
            return null
        }

        val entryImagesReady = CompletableDeferred<Unit>()
        if (!hasEntryImages) {
            entryImagesReady.complete(Unit)
        }
        val criticalCount = minOf(INITIAL_AWAIT_VIDEO_COUNT, videos.size)
        val firstVideosReady = CompletableDeferred<Unit>()
        if (criticalCount == 0) {
            firstVideosReady.complete(Unit)
        }

        val continuationJob = continuationScope.launch {
            runTwoPhasePriorityLanes(
                plan = plan,
                videos = videos,
                imageLoader = imageLoader,
                videoCache = videoCache,
                videoPriority = ScreenVideoCache.Priority.HIGH,
                entryImagesReady = entryImagesReady,
                firstVideosReady = firstVideosReady,
                criticalCount = criticalCount,
            )
        }
        continuationJob.invokeOnCompletion {
            entryImagesReady.complete(Unit)
            firstVideosReady.complete(Unit)
        }
        onContinuationStarted?.invoke(continuationJob)

        try {
            withTimeoutOrNull(budgetMs) {
                entryImagesReady.await()
                firstVideosReady.await()
            }
        } catch (e: CancellationException) {
            continuationJob.cancel()
            throw e
        }

        return continuationJob
    }

    internal suspend fun warmFlowAllMedia(
        flow: ResolvedFlow,
        imageLoader: ScreenImageLoader,
        videoCache: ScreenVideoCache,
        reduceMotion: Boolean,
        allowInsecureLocalhost: Boolean,
        priority: ScreenVideoCache.Priority,
    ) {
        val plan = extractFlowMedia(flow, allowInsecureLocalhost)
        val videos = if (reduceMotion) emptyList() else plan.videoUrls
        if (plan.entryImageUrls.isEmpty() && plan.trailingImageUrls.isEmpty() && videos.isEmpty()) return

        runTwoPhasePriorityLanes(
            plan = plan,
            videos = videos,
            imageLoader = imageLoader,
            videoCache = videoCache,
            videoPriority = priority,
        )
    }

    private suspend fun runTwoPhasePriorityLanes(
        plan: FlowMediaPlan,
        videos: List<String>,
        imageLoader: ScreenImageLoader,
        videoCache: ScreenVideoCache,
        videoPriority: ScreenVideoCache.Priority,
        entryImagesReady: CompletableDeferred<Unit>? = null,
        firstVideosReady: CompletableDeferred<Unit>? = null,
        criticalCount: Int = 0,
    ) {
        val firstVideosRemaining = AtomicInteger(criticalCount)
        try {
            // Phase 1: Screen 0 first-paint images finish with 100% bandwidth and zero contention.
            if (plan.firstPaintImageUrls.isNotEmpty()) {
                prefetchImagesSafely(imageLoader, plan.firstPaintImageUrls)
            }
            if (plan.entrySecondaryImageUrls.isEmpty()) {
                entryImagesReady?.complete(Unit)
            }

            // Phase 2: Dual ordered priority lanes in parallel.
            val hasRemainingImages = plan.entrySecondaryImageUrls.isNotEmpty() || plan.trailingImageUrls.isNotEmpty()
            if (hasRemainingImages || videos.isNotEmpty()) {
                coroutineScope {
                    if (hasRemainingImages) {
                        launch {
                            try {
                                if (plan.entrySecondaryImageUrls.isNotEmpty()) {
                                    prefetchImagesSafely(imageLoader, plan.entrySecondaryImageUrls)
                                }
                            } finally {
                                entryImagesReady?.complete(Unit)
                            }
                            if (plan.trailingImageUrls.isNotEmpty()) {
                                prefetchImagesSafely(imageLoader, plan.trailingImageUrls)
                            }
                        }
                    }
                    if (videos.isNotEmpty()) {
                        launch {
                            try {
                                prefetchVideos(
                                    videoUrls = videos,
                                    videoCache = videoCache,
                                    priority = videoPriority,
                                ) { idx ->
                                    if (idx < criticalCount && firstVideosRemaining.decrementAndGet() <= 0) {
                                        firstVideosReady?.complete(Unit)
                                    }
                                }
                            } finally {
                                firstVideosReady?.complete(Unit)
                            }
                        }
                    }
                }
            }
        } finally {
            entryImagesReady?.complete(Unit)
            firstVideosReady?.complete(Unit)
        }
    }

    private suspend fun prefetchImagesSafely(
        imageLoader: ScreenImageLoader,
        imageUrls: List<String>,
    ) {
        try {
            imageLoader.prefetch(imageUrls, maxConcurrency = IMAGE_PREFETCH_CONCURRENCY)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Ignore preload errors.
        }
    }

    private suspend fun prefetchVideos(
        videoUrls: List<String>,
        videoCache: ScreenVideoCache,
        priority: ScreenVideoCache.Priority,
        onItemFinished: ((Int) -> Unit)? = null,
    ) {
        if (videoUrls.isEmpty()) return
        val nextIndex = AtomicInteger(0)
        val workerCount = minOf(VIDEO_PREFETCH_CONCURRENCY, videoUrls.size)
        coroutineScope {
            repeat(workerCount) {
                launch {
                    while (true) {
                        val idx = nextIndex.getAndIncrement()
                        if (idx >= videoUrls.size) break
                        try {
                            videoCache.prefetch(videoUrls[idx], priority)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            // Ignore preload errors.
                        } finally {
                            onItemFinished?.invoke(idx)
                        }
                    }
                }
            }
        }
    }
}
