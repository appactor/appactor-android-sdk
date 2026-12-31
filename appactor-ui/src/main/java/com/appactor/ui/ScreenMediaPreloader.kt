package com.appactor.ui

import com.appactor.screens.ResolvedFlow
import com.appactor.screens.ResolvedFlowDecoder
import com.appactor.screens.ResolvedScreen
import com.appactor.screens.ScreenNode
import com.appactor.screens.StateVarType
import com.appactor.screens.jsonBool
import com.appactor.screens.jsonObj
import com.appactor.screens.jsonString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.util.concurrent.atomic.AtomicInteger

/** Extracts and warms image and video assets referenced by flows. */
internal object ScreenMediaPreloader {
    internal const val IMAGE_PREFETCH_CONCURRENCY = 6
    internal const val VIDEO_PREFETCH_CONCURRENCY = ScreenVideoCache.MAX_CONCURRENT_DOWNLOADS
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
        val priorityImages: Int,
        val priorityVideos: Int,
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

        val collector = Collector(flow, allowInsecureLocalhost)
        collector.screen(entryScreen)
        collector.drain()
        return EntryMediaUrls(collector.images.toList(), collector.videos.toList())
    }

    internal fun extractFlowMedia(
        flow: ResolvedFlow,
        allowInsecureLocalhost: Boolean = false,
    ): FlowMediaPlan {
        val entry = flow.screenById(flow.entry) ?: flow.screens.firstOrNull()
            ?: return FlowMediaPlan(emptyList(), emptyList(), emptyList(), emptyList(), 0, 0)
        val media = Collector(flow, allowInsecureLocalhost)
        media.screen(entry)
        val firstPaint = media.images.size
        // The next carousel page counts as a step just like a separate screen.
        var needsSecond = !media.nextPage()
        var requiredImages = media.images.size
        var requiredVideos = media.videos.size
        media.drain()
        val entryCount = media.images.size
        // A single explicit forward route is more reliable than declaration order.
        val target = entry.autoNavigate?.action?.let(::navigationTarget) ?: media.targets.singleOrNull()
        val next = target?.let(flow::screenById)?.takeIf { it.id != entry.id && it.presentation != "bottomSheet" }
        val rest = flow.screens.filter { it.id != entry.id && it.id != next?.id }
        for (screen in listOfNotNull(next) + rest) {
            media.screen(screen)
            if (needsSecond) {
                requiredImages = media.images.size
                requiredVideos = media.videos.size
                needsSecond = false
            }
            media.drain()
        }
        val images = media.images.toList()
        return FlowMediaPlan(
            images.take(firstPaint),
            images.subList(firstPaint, entryCount),
            images.drop(entryCount),
            media.videos.toList(),
            requiredImages,
            requiredVideos,
        )
    }

    private fun navigationTarget(action: JsonObject): String? =
        if (action["type"].jsonString() == "navigate") action["screen"].jsonString() else null

    private class Collector(flow: ResolvedFlow, private val allowInsecureLocalhost: Boolean) {
        val images = linkedSetOf<String>()
        val videos = linkedSetOf<String>()
        val targets = linkedSetOf<String>()
        private val initialState = flow.state.filter { it.type == StateVarType.NUMBER }
            .associate { it.name to (it.default as? JsonPrimitive)?.doubleOrNull }
        private val pages = ArrayDeque<() -> Unit>()

        fun screen(screen: ResolvedScreen) {
            screen.header?.let(::visit)
            screen.body?.let(::visit)
            screen.footer?.let(::visit)
        }

        fun nextPage(): Boolean {
            val visitPage = pages.removeFirstOrNull() ?: return false
            visitPage()
            return true
        }

        fun drain() {
            while (pages.isNotEmpty()) nextPage()
        }

        private fun carousel(props: Map<String, JsonElement>, count: Int, visitPage: (Int) -> Unit) {
            val loop = props["loop"].jsonBool() == true
            val start = initialCarouselPage(initialState[props["stateVar"].jsonString()], count, loop)
            for (i in start + 1 until count) pages.addLast { visitPage(i) }
            for (i in 0 until start) pages.addLast { visitPage(if (loop) i else start - 1 - i) }
            visitPage(start)
        }

        private fun addIfAllowed(target: MutableSet<String>, raw: String?) {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isNotEmpty() &&
                ScreenImageLoader.isAllowedImageUrl(trimmed, allowInsecureLocalhost) &&
                !ScreenImageLoader.hasGifExtension(trimmed)
            ) target.add(trimmed)
        }

        private fun sources(type: String?, props: Map<String, JsonElement>) {
            when (type) {
                "Image" -> addIfAllowed(images, props["source"].jsonString())
                "Video" -> addIfAllowed(videos, props["source"].jsonString())
            }
            addIfAllowed(images, backgroundImageSpec(props["background"])?.get("source").jsonString())
            val bg = props["backgroundImage"]
            addIfAllowed(images, bg.jsonString() ?: bg.jsonObj()?.get("source").jsonString())
        }

        private fun visitJson(element: JsonElement) {
            when (element) {
                is JsonObject -> {
                    val type = element["type"].jsonString()
                    sources(type, element)
                    navigationTarget(element)?.let(targets::add)
                    val children = element["children"] as? JsonArray
                    val hasPages = type == "Carousel" && !children.isNullOrEmpty()
                    if (hasPages && children != null) carousel(element, children.size) { visitJson(children[it]) }
                    for ((key, value) in element) {
                        if (key == "children" && hasPages || key == "poster" && type == "Video") continue
                        visitJson(value)
                    }
                }
                is JsonArray -> element.forEach(::visitJson)
                else -> Unit
            }
        }

        private fun visit(node: ScreenNode) {
            sources(node.type, node.properties)
            node.child?.let(::visit)
            val children = node.carousel?.children?.takeIf { it.isNotEmpty() } ?: node.children
            if (node.type == "Carousel" && children.isNotEmpty()) {
                carousel(node.properties, children.size) { visit(children[it]) }
            } else {
                children.forEach(::visit)
            }
            node.sequence?.children?.forEach(::visit)
            node.marquee?.children?.forEach(::visit)
            for ((key, value) in node.properties) {
                if (key == "child" && node.child != null || key == "children" && children.isNotEmpty()) continue
                if (key == "poster" && node.type == "Video") continue
                visitJson(value)
            }
        }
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
        val work = MediaWork(plan, reduceMotion)
        if (work.images.isEmpty() && work.videos.isEmpty()) return null
        val ready = CompletableDeferred<Unit>()
        val job = continuationScope.launch {
            work.run(imageLoader, videoCache, ScreenVideoCache.Priority.HIGH, ready)
        }
        job.invokeOnCompletion { ready.complete(Unit) }
        onContinuationStarted?.invoke(job)
        try {
            withTimeoutOrNull(budgetMs) { ready.await() }
        } catch (cancelled: CancellationException) {
            job.cancel()
            throw cancelled
        }
        return job
    }

    internal suspend fun warmFlowAllMedia(
        flow: ResolvedFlow,
        imageLoader: ScreenImageLoader,
        videoCache: ScreenVideoCache,
        reduceMotion: Boolean,
        allowInsecureLocalhost: Boolean,
        priority: ScreenVideoCache.Priority,
    ) {
        MediaWork(extractFlowMedia(flow, allowInsecureLocalhost), reduceMotion)
            .run(imageLoader, videoCache, priority)
    }

    private data class Completed(val video: Boolean, val required: Boolean)

    private class MediaWork(plan: FlowMediaPlan, reduceMotion: Boolean) {
        val images = plan.entryImageUrls + plan.trailingImageUrls
        val videos = if (reduceMotion) emptyList() else plan.videoUrls
        private val requiredImages = plan.priorityImages
        private val requiredVideos = if (reduceMotion) 0 else plan.priorityVideos

        suspend fun run(
            loader: ScreenImageLoader,
            cache: ScreenVideoCache,
            priority: ScreenVideoCache.Priority,
            ready: CompletableDeferred<Unit>? = null,
        ) = coroutineScope {
            var remaining = requiredImages + requiredVideos
            if (remaining == 0) ready?.complete(Unit)
            // Start the first two pages plus one later video. Refill each slot as it frees up.
            val videoSlots = minOf(VIDEO_PREFETCH_CONCURRENCY, requiredVideos + 1, videos.size)
            val width = if (remaining == 0) VIDEO_PREFETCH_CONCURRENCY
                else minOf(IMAGE_PREFETCH_CONCURRENCY, requiredImages) + videoSlots
            val completed = Channel<Completed>(width)
            var nextImage = 0
            var nextVideo = 0
            var activeImages = 0
            var activeVideos = 0
            while (true) {
                while (activeImages + activeVideos < width) {
                    val canVideo = activeVideos < VIDEO_PREFETCH_CONCURRENCY && nextVideo < videos.size
                    val canImage = activeImages < IMAGE_PREFETCH_CONCURRENCY && nextImage < images.size
                    if (!canVideo && !canImage) break
                    val video = canVideo && (nextVideo < videoSlots || !canImage)
                    val index = if (video) nextVideo++ else nextImage++
                    if (video) activeVideos++ else activeImages++
                    launch {
                        try {
                            if (video) cache.prefetch(videos[index], priority) else loader.load(images[index])
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // A failed asset must not strand the presentation.
                        } finally {
                            val required = index < (if (video) requiredVideos else requiredImages)
                            completed.trySend(Completed(video, required))
                        }
                    }
                }
                if (activeImages + activeVideos == 0) break
                val item = completed.receive()
                if (item.video) activeVideos-- else activeImages--
                if (item.required && --remaining == 0) ready?.complete(Unit)
            }
        }
    }

    private suspend fun prefetchVideos(
        videoUrls: List<String>,
        videoCache: ScreenVideoCache,
        priority: ScreenVideoCache.Priority,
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
                        }
                    }
                }
            }
        }
    }
}
