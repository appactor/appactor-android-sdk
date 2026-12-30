package com.appactor.ui

import android.graphics.Typeface
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import com.appactor.screens.ScreenNode
import com.appactor.screens.StoreWords
import com.appactor.screens.jsonArr
import com.appactor.screens.jsonBool
import com.appactor.screens.jsonDouble
import com.appactor.screens.jsonInt
import com.appactor.screens.jsonObj
import com.appactor.screens.jsonString
import com.appactor.screens.partIndex
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.time.LocalDate
import java.util.Locale

internal data class DrawnTextResult(
    val value: String,
    val usedFallback: Boolean,
    val pricePackages: Set<String> = emptySet(),
)

internal object TextSegmentResolver {
    private val priceTermVariables = setOf(
        "price",
        "pricePerDay",
        "pricePerWeek",
        "pricePerMonth",
        "pricePerYear",
        "pricePerPeriod",
        "offerPrice",
        "secondOfferPrice",
        "comparePrice",
        "discount",
    )

    fun resolveDrawnText(
        node: ScreenNode,
        storeWords: StoreWords,
        packages: Map<String, ScreenPackageSummary>,
        selectedPackageKey: String?,
        fieldLookup: (String) -> String?,
        stateLookup: (String) -> String? = { null },
        answerLookup: (String) -> String? = { null },
        today: LocalDate = LocalDate.now(),
    ): DrawnTextResult? {
        val props = node.properties
        val primary = resolveSegmentsWithMeta(
            segmentsElement = props["text"],
            storeWords = storeWords,
            packages = packages,
            selectedPackageKey = selectedPackageKey,
            fieldLookup = fieldLookup,
            stateLookup = stateLookup,
            answerLookup = answerLookup,
            today = today,
            skipMissingFields = false,
        )
        if (primary != null) {
            return DrawnTextResult(primary.first, usedFallback = false, pricePackages = primary.second)
        }

        val fallbackElem = props["fallbackText"] ?: return null
        val fallback = resolveSegmentsWithMeta(
            segmentsElement = fallbackElem,
            storeWords = storeWords,
            packages = packages,
            selectedPackageKey = selectedPackageKey,
            fieldLookup = fieldLookup,
            stateLookup = stateLookup,
            answerLookup = answerLookup,
            today = today,
            skipMissingFields = false,
        ) ?: return null
        return DrawnTextResult(fallback.first, usedFallback = true, pricePackages = fallback.second)
    }

    fun resolveSegments(
        segmentsElement: JsonElement?,
        storeWords: StoreWords,
        packages: Map<String, ScreenPackageSummary>,
        selectedPackageKey: String?,
        fieldLookup: (String) -> String?,
        stateLookup: (String) -> String? = { null },
        answerLookup: (String) -> String? = { null },
        today: LocalDate = LocalDate.now(),
        skipMissingFields: Boolean = false,
    ): String? = resolveSegmentsWithMeta(
        segmentsElement = segmentsElement,
        storeWords = storeWords,
        packages = packages,
        selectedPackageKey = selectedPackageKey,
        fieldLookup = fieldLookup,
        stateLookup = stateLookup,
        answerLookup = answerLookup,
        today = today,
        skipMissingFields = skipMissingFields,
    )?.first

    fun resolveSegmentsWithMeta(
        segmentsElement: JsonElement?,
        storeWords: StoreWords,
        packages: Map<String, ScreenPackageSummary>,
        selectedPackageKey: String?,
        fieldLookup: (String) -> String?,
        stateLookup: (String) -> String? = { null },
        answerLookup: (String) -> String? = { null },
        today: LocalDate = LocalDate.now(),
        skipMissingFields: Boolean = false,
    ): Pair<String, Set<String>>? {
        if (segmentsElement == null) return null
        val segments = segmentsElement.jsonArr()
        if (segments == null) {
            val raw = segmentsElement.jsonString() ?: return null
            return raw to emptySet()
        }
        val sb = StringBuilder()
        val pricePackages = LinkedHashSet<String>()
        for (segment in segments) {
            val obj = segment.jsonObj() ?: continue
            when (obj["type"].jsonString()) {
                "literal" -> sb.append(obj["value"].jsonString().orEmpty())
                "variable" -> {
                    val varName = obj["name"].jsonString() ?: return null
                    val pkgKey = obj["package"].jsonString() ?: selectedPackageKey
                    val summary = pkgKey?.let { packages[it] }
                    val resolved = PackageVariableResolver.resolveVariable(
                        summary = summary,
                        name = varName,
                        storeWords = storeWords,
                        today = today,
                    )
                    if (resolved.isNullOrEmpty()) return null
                    if (pkgKey != null && varName in priceTermVariables) {
                        pricePackages.add(pkgKey)
                    }
                    sb.append(resolved)
                }
                "field" -> {
                    val fieldName = obj["name"].jsonString() ?: return null
                    val raw = fieldLookup(fieldName)?.let(ScreenInputMath::trimUnicodeSpaces)
                    if (raw.isNullOrEmpty()) {
                        if (skipMissingFields) continue
                        return null
                    }
                    sb.append(raw)
                }
                "answer" -> {
                    val answerName = obj["name"].jsonString() ?: return null
                    val raw = answerLookup(answerName)
                    if (raw.isNullOrEmpty()) {
                        if (skipMissingFields) continue
                        return null
                    }
                    sb.append(raw)
                }
                "state" -> {
                    val stateName = obj["name"].jsonString() ?: return null
                    val raw = stateLookup(stateName)
                    if (raw.isNullOrEmpty()) {
                        if (skipMissingFields) continue
                        return null
                    }
                    sb.append(raw)
                }
            }
        }
        return sb.toString() to pricePackages
    }

    fun formatStateValue(value: Any?): String? = when (value) {
        null -> null
        is String -> if (ScreenInputMath.trimUnicodeSpaces(value).isEmpty()) null else value
        is Number -> {
            val d = value.toDouble()
            if (!d.isFinite()) null else stringifyStateValue(if (d == 0.0) 0.0 else d)
        }
        is Boolean -> if (value) "true" else "false"
        else -> null
    }

    fun stringifyStateValue(value: Any): String = when (value) {
        is Boolean -> if (value) "true" else "false"
        is Number -> {
            val d = value.toDouble()
            if (d.isFinite() && d % 1.0 == 0.0 && d >= Long.MIN_VALUE.toDouble() && d <= Long.MAX_VALUE.toDouble()) {
                d.toLong().toString()
            } else {
                d.toString()
            }
        }
        is String -> value
        else -> value.toString()
    }

    fun applyTextCase(
        text: String,
        textCase: String?,
        language: String,
    ): String {
        val locale = Locale.forLanguageTag(language)
        return when (textCase) {
            "uppercase" -> text.uppercase(locale)
            "lowercase" -> text.lowercase(locale)
            else -> text
        }
    }

    fun isSafeHttpsUrl(raw: String?): Boolean {
        val trimmed = raw?.trim() ?: return false
        if (trimmed.isEmpty()) return false
        return runCatching {
            val uri = URI(trimmed)
            uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()
        }.getOrDefault(false)
    }
}

private fun effectivePackagesForText(
    context: NodeRenderContext,
    packageCtx: PackageVisualContext?,
): Map<String, ScreenPackageSummary> {
    val scopedKey = packageCtx?.lookupKey ?: context.effectiveSelectedPackageKey
    val scopedSummary = packageCtx?.summary ?: context.selectedPackageSummary()
    return if (scopedKey != null && scopedSummary != null) {
        context.packages + (scopedKey to scopedSummary)
    } else {
        context.packages
    }
}

private fun recordRenderedPricePackages(
    pricePackages: Set<String>,
    context: NodeRenderContext,
    packageCtx: PackageVisualContext?,
    effectivePackages: Map<String, ScreenPackageSummary>,
) {
    val session = context.session ?: return
    for (pkgKey in pricePackages) {
        val offeringKey = when {
            packageCtx != null && pkgKey == packageCtx.lookupKey -> packageCtx.offeringKey
            pkgKey == context.effectiveSelectedPackageKey -> context.effectiveSelectedOfferingKey
            else -> null
        }
        val terms = session.resolvedPackageTerms(offeringKey, pkgKey)
            ?: effectivePackages[pkgKey]?.toFallbackTerms()
        session.recordDisplayedPackageTerms(offeringKey, pkgKey, terms)
    }
}

@Composable
internal fun RenderText(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    // Observe package selection and state revisions so package variables and fields stay live.
    context.session?.stateRevision
    val packageCtx = LocalPackageContext.current
    val selectedPkgKey = packageCtx?.lookupKey ?: context.effectiveSelectedPackageKey
    val effectivePackages = effectivePackagesForText(context, packageCtx)
    val resolved = TextSegmentResolver.resolveDrawnText(
        node = node,
        storeWords = context.storeWords,
        packages = effectivePackages,
        selectedPackageKey = selectedPkgKey,
        fieldLookup = context.stateStore::getFieldAnswer,
        stateLookup = { name -> TextSegmentResolver.formatStateValue(context.stateStore.getVar(name)) },
        answerLookup = context::resolveAnswerText,
    ) ?: return
    if (resolved.pricePackages.isNotEmpty()) {
        recordRenderedPricePackages(resolved.pricePackages, context, packageCtx, effectivePackages)
    }

    val props = node.properties
    val displayText = TextSegmentResolver.applyTextCase(
        text = resolved.value,
        textCase = props["textCase"].jsonString(),
        language = context.language,
    )

    val fontSize = props["fontSize"].jsonDouble()?.toFloat()?.coerceAtLeast(1f) ?: 17f
    val fontWeight = FontWeight((props["fontWeight"].jsonInt() ?: 400).coerceIn(100, 900))
    val fontStyle = if (props["italic"].jsonBool() == true) FontStyle.Italic else FontStyle.Normal
    val fontFamily = resolveFontFamily(props["fontFamily"].jsonString(), props["fontDesign"].jsonString())
    val staticColor = SurfaceParser.resolveColor(props["color"], context.isDark)
        ?: if (context.isDark) Color.White else Color.Black
    val seqController = LocalSequenceFrameState.current
    val partIdx = node.partIndex
    val color = if (seqController != null && partIdx != null && seqController.controlsProperty(partIdx, "color")) {
        seqController.partColor(partIdx, "color") ?: staticColor
    } else {
        staticColor
    }
    val gradientBrush = props["gradient"].jsonObj()?.let { SurfaceParser.resolveGradientBrush(it, context.isDark) }
    val textAlign = resolveTextAlign(props["align"].jsonString())
    val decoration = resolveTextDecoration(props["decoration"].jsonString())
    val lineHeight = resolveLineHeight(props, fontSize)
    val letterSpacing = props["letterSpacing"].jsonDouble()?.toFloat()?.sp ?: TextUnit.Unspecified
    val fontFeatureSettings = if (props["numericVariant"].jsonString() == "tabular") "tnum" else null
    val lines = resolveMaxLines(props)
    val overflow = if (props["truncation"].jsonString() == "clip") TextOverflow.Clip else TextOverflow.Ellipsis
    val padding = SurfaceParser.padding(props["padding"]).toPaddingValues()

    val baseStyle = if (gradientBrush != null) {
        TextStyle(
            brush = gradientBrush,
            fontSize = fontSize.sp,
            fontWeight = fontWeight,
            fontStyle = fontStyle,
            fontFamily = fontFamily,
            textAlign = textAlign,
            textDecoration = decoration,
            lineHeight = lineHeight,
            letterSpacing = letterSpacing,
            fontFeatureSettings = fontFeatureSettings,
        )
    } else {
        TextStyle(
            color = color,
            fontSize = fontSize.sp,
            fontWeight = fontWeight,
            fontStyle = fontStyle,
            fontFamily = fontFamily,
            textAlign = textAlign,
            textDecoration = decoration,
            lineHeight = lineHeight,
            letterSpacing = letterSpacing,
            fontFeatureSettings = fontFeatureSettings,
        )
    }

    Text(
        text = displayText,
        style = baseStyle,
        maxLines = lines ?: Int.MAX_VALUE,
        overflow = if (lines != null) overflow else TextOverflow.Clip,
        modifier = extra
            .applyParentPlacement(node, context)
            .applyNodeFrame(node, skipOffset = LocalSequenceFrameState.current.controlsTranslation(node))
            .padding(padding),
    )
}

@Composable
internal fun RenderRichText(
    node: ScreenNode,
    context: NodeRenderContext,
    nodeKey: String,
    extra: Modifier,
) {
    context.session?.stateRevision
    val props = node.properties
    val spanArray = props["spans"].jsonArr() ?: return
    val packageCtx = LocalPackageContext.current
    val selectedPkgKey = packageCtx?.lookupKey ?: context.effectiveSelectedPackageKey
    val effectivePackages = effectivePackagesForText(context, packageCtx)
    val textCase = props["textCase"].jsonString()
    val paragraphDecoration = props["decoration"].jsonString()

    val resolvedSpans = ArrayList<Pair<kotlinx.serialization.json.JsonObject, String>>(spanArray.size)
    val renderedPricePackages = LinkedHashSet<String>()
    for (elem in spanArray) {
        val spanObj = elem.jsonObj() ?: continue
        val resolved = TextSegmentResolver.resolveSegmentsWithMeta(
            segmentsElement = spanObj["text"],
            storeWords = context.storeWords,
            packages = effectivePackages,
            selectedPackageKey = selectedPkgKey,
            fieldLookup = context.stateStore::getFieldAnswer,
            stateLookup = { name -> TextSegmentResolver.formatStateValue(context.stateStore.getVar(name)) },
            answerLookup = context::resolveAnswerText,
            skipMissingFields = true,
        ) ?: continue
        val text = resolved.first
        if (text.isEmpty()) continue
        renderedPricePackages.addAll(resolved.second)
        resolvedSpans.add(spanObj to TextSegmentResolver.applyTextCase(text, textCase, context.language))
    }
    if (resolvedSpans.isEmpty() || resolvedSpans.all { it.second.isBlank() }) return
    if (renderedPricePackages.isNotEmpty()) {
        recordRenderedPricePackages(renderedPricePackages, context, packageCtx, effectivePackages)
    }

    val scope = rememberCoroutineScope()
    val androidContext = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val isInteractive = LocalNodeInteractive.current

    val baseFontSize = props["fontSize"].jsonDouble()?.toFloat()?.coerceAtLeast(1f) ?: 17f
    val baseWeight = FontWeight((props["fontWeight"].jsonInt() ?: 400).coerceIn(100, 900))
    val baseItalic = props["italic"].jsonBool() == true
    val fontFamily = resolveFontFamily(props["fontFamily"].jsonString(), props["fontDesign"].jsonString())
    val staticBaseColor = SurfaceParser.resolveColor(props["color"], context.isDark)
        ?: if (context.isDark) Color.White else Color.Black
    val seqController = LocalSequenceFrameState.current
    val partIdx = node.partIndex
    val baseColor = if (seqController != null && partIdx != null && seqController.controlsProperty(partIdx, "color")) {
        seqController.partColor(partIdx, "color") ?: staticBaseColor
    } else {
        staticBaseColor
    }
    val textAlign = resolveTextAlign(props["align"].jsonString())
    val resolvedSpanFontSizes = resolvedSpans.mapNotNull { (spanObj, _) ->
        resolveSpanFontSize(spanObj, baseFontSize)
    }
    val lineHeight = resolveRichTextLineHeight(props, baseFontSize, resolvedSpanFontSizes)
    val letterSpacing = props["letterSpacing"].jsonDouble()?.toFloat()?.sp ?: TextUnit.Unspecified
    val fontFeatureSettings = if (props["numericVariant"].jsonString() == "tabular") "tnum" else null
    val lines = resolveMaxLines(props)
    val overflow = if (props["truncation"].jsonString() == "clip") TextOverflow.Clip else TextOverflow.Ellipsis
    val padding = SurfaceParser.padding(props["padding"]).toPaddingValues()
    val a11yLabel = props["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() }

    val annotated = buildAnnotatedString {
        for ((spanObj, spanText) in resolvedSpans) {
            val spanColor = SurfaceParser.resolveColor(spanObj["color"], context.isDark) ?: baseColor
            val spanWeight = spanObj["fontWeight"].jsonInt()?.let { FontWeight(it.coerceIn(100, 900)) }
            val spanFontSize = resolveSpanFontSize(spanObj, baseFontSize)?.sp ?: TextUnit.Unspecified
            val spanItalic = spanObj["italic"].jsonBool()?.let {
                if (it) FontStyle.Italic else FontStyle.Normal
            }
            val effectiveDeco = resolveTextDecoration(spanObj["decoration"].jsonString() ?: paragraphDecoration)

            val spanStyle = SpanStyle(
                color = spanColor,
                fontWeight = spanWeight,
                fontSize = spanFontSize,
                fontStyle = spanItalic,
                textDecoration = effectiveDeco,
            )

            val linkUrl = spanObj["link"].jsonString()?.takeIf(TextSegmentResolver::isSafeHttpsUrl)
            val startIndex = length
            append(spanText)
            val endIndex = length
            addStyle(spanStyle, startIndex, endIndex)
            if (linkUrl != null && isInteractive) {
                addLink(
                    url = LinkAnnotation.Url(
                        url = linkUrl,
                        linkInteractionListener = {
                            val openUrlAction = buildJsonObject {
                                put("type", "openUrl")
                                put("url", linkUrl)
                            }
                            val session = context.session
                            val router = context.actionRouter
                            when {
                                session != null -> {
                                    scope.launch {
                                        session.dispatchTapAction(
                                            action = openUrlAction,
                                            sourceNodeId = nodeKey,
                                            context = androidContext,
                                        )
                                    }
                                }
                                router != null -> {
                                    scope.launch {
                                        router.dispatch(openUrlAction, nodeKey)
                                    }
                                }
                                else -> {
                                    runCatching { uriHandler.openUri(linkUrl) }
                                }
                            }
                        },
                    ),
                    start = startIndex,
                    end = endIndex,
                )
            }
        }
    }

    val paragraphStyle = TextStyle(
        color = baseColor,
        fontSize = baseFontSize.sp,
        fontWeight = baseWeight,
        fontStyle = if (baseItalic) FontStyle.Italic else FontStyle.Normal,
        fontFamily = fontFamily,
        textAlign = textAlign,
        lineHeight = lineHeight,
        letterSpacing = letterSpacing,
        fontFeatureSettings = fontFeatureSettings,
    )

    val semanticsModifier = if (a11yLabel != null) {
        Modifier.semantics { contentDescription = a11yLabel }
    } else {
        Modifier
    }

    Text(
        text = annotated,
        style = paragraphStyle,
        maxLines = lines ?: Int.MAX_VALUE,
        overflow = if (lines != null) overflow else TextOverflow.Clip,
        modifier = extra
            .applyParentPlacement(node, context)
            .applyNodeFrame(node, skipOffset = LocalSequenceFrameState.current.controlsTranslation(node))
            .padding(padding)
            .then(semanticsModifier),
    )
}

internal fun resolveFontFamily(
    fontFamilyName: String?,
    fontDesign: String?,
): FontFamily {
    val normalized = fontFamilyName?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
    if (normalized != null) {
        when (normalized) {
            "sans-serif", "sans", "system", "default", "roboto", "helvetica", "helvetica neue", "sf pro", "inter" ->
                return FontFamily.SansSerif
            "serif", "georgia", "times", "times new roman", "new york" ->
                return FontFamily.Serif
            "monospace", "monospaced", "mono", "courier", "courier new", "sf mono" ->
                return FontFamily.Monospace
            "cursive" ->
                return FontFamily.Cursive
            else -> {
                val system = runCatching { Typeface.create(fontFamilyName.trim(), Typeface.NORMAL) }.getOrNull()
                if (system != null && system != Typeface.DEFAULT) {
                    return FontFamily(system)
                }
            }
        }
    }
    return when (fontDesign) {
        "serif" -> FontFamily.Serif
        "monospaced" -> FontFamily.Monospace
        "rounded" -> FontFamily.SansSerif
        else -> FontFamily.Default
    }
}

private fun resolveTextAlign(raw: String?): TextAlign = when (raw) {
    "center" -> TextAlign.Center
    "trailing", "end" -> TextAlign.End
    else -> TextAlign.Start
}

private fun resolveTextDecoration(raw: String?): TextDecoration = when (raw) {
    "underline" -> TextDecoration.Underline
    "strikethrough" -> TextDecoration.LineThrough
    else -> TextDecoration.None
}

internal fun resolveMaxLines(props: Map<String, JsonElement>): Int? =
    props["lines"].jsonInt()?.takeIf { it > 0 }

internal fun resolveSpanFontSize(
    spanObj: Map<String, JsonElement>,
    baseFontSize: Float,
): Float? = spanObj["fontSize"].jsonDouble()?.toFloat()?.takeIf { it > 0f }
    ?: spanObj["sizeScale"].jsonDouble()?.toFloat()?.takeIf { it > 0f }?.let { baseFontSize * it }

internal fun resolveRichTextLineHeight(
    props: Map<String, JsonElement>,
    baseFontSize: Float,
    resolvedSpanFontSizes: List<Float>,
): TextUnit {
    val maxFontSize = resolvedSpanFontSizes.fold(baseFontSize) { acc, size -> maxOf(acc, size) }
    return resolveLineHeight(props, maxFontSize)
}

private fun resolveLineHeight(
    props: Map<String, JsonElement>,
    fontSize: Float,
): TextUnit {
    val fixed = props["lineHeight"].jsonDouble()?.toFloat()?.takeIf { it > 0f }
    if (fixed != null) return fixed.sp
    val multiplier = props["lineHeightMultiplier"].jsonDouble()?.toFloat()?.takeIf { it > 0f }
    if (multiplier != null) return (fontSize * multiplier).sp
    return TextUnit.Unspecified
}
