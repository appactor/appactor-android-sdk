package com.appactor.screens

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

@Serializable
internal enum class MotionCurve(internal val wireValue: String) {
    @SerialName("linear")
    LINEAR("linear"),

    @SerialName("easeIn")
    EASE_IN("easeIn"),

    @SerialName("easeOut")
    EASE_OUT("easeOut"),

    @SerialName("easeInOut")
    EASE_IN_OUT("easeInOut"),

    @SerialName("spring")
    SPRING("spring"),
    ;

    internal companion object {
        internal fun fromWireValue(value: String): MotionCurve? =
            entries.firstOrNull { it.wireValue == value }
    }
}

@Serializable
internal enum class MotionColorScheme(internal val wireValue: String) {
    @SerialName("light")
    LIGHT("light"),

    @SerialName("dark")
    DARK("dark"),
    ;

    internal companion object {
        internal fun fromWireValue(value: String): MotionColorScheme? =
            entries.firstOrNull { it.wireValue == value }
    }
}

@Serializable
internal data class EnterMotion(
    internal val preset: String,
    internal val durationMs: Int,
    internal val delayMs: Int = 0,
    internal val curve: MotionCurve = MotionCurve.EASE_OUT,
)

@Serializable
internal data class AmbientMotion(
    internal val preset: String,
    internal val periodMs: Int,
)

@Serializable
internal data class NodeMotion(
    internal val enter: EnterMotion? = null,
    internal val ambient: AmbientMotion? = null,
)

internal data class ShimmerConfig(
    internal val enabled: Boolean,
    internal val shimmerMs: Int = DEFAULT_SHIMMER_MS,
) {
    internal companion object {
        internal const val DEFAULT_SHIMMER_MS: Int = 1800
    }
}

@Serializable
internal data class MarqueeModel(
    internal val speed: Double = 40.0,
    internal val direction: String = "leading",
    internal val spacing: Double = 12.0,
    internal val pauseOnTouch: Boolean = true,
    internal val children: List<ScreenNode> = emptyList(),
)

@Serializable
internal data class CarouselIndicator(
    internal val color: JsonObject? = null,
    internal val currentColor: JsonObject? = null,
    internal val dotSize: Double = 8.0,
    internal val height: Double = 24.0,
    internal val spacing: Double = 16.0,
)

@Serializable
internal data class CarouselModel(
    internal val id: String? = null,
    internal val accessibilityLabel: String? = null,
    internal val autoPlayIntervalMs: Int? = null,
    internal val loop: Boolean = false,
    internal val transition: String = "slide",
    internal val transitionMs: Int = 320,
    internal val showIndicators: Boolean = true,
    internal val swipeEnabled: Boolean = true,
    internal val stateVar: String? = null,
    internal val fillsHeight: Boolean = false,
    internal val indicator: CarouselIndicator? = null,
    internal val children: List<ScreenNode> = emptyList(),
)

/**
 * Typed representation of a compiled `<Sequence>` initial or track endpoint value.
 * Supports finite numbers, static strings/hex colors, light/dark adaptive hex pairs, and null.
 */
@Serializable(with = SequenceValueSerializer::class)
internal sealed interface SequenceValue {
    data class Number(internal val value: Double) : SequenceValue
    data class Text(internal val value: String) : SequenceValue
    data class AdaptiveColor(internal val light: String, internal val dark: String) : SequenceValue
    data object Null : SequenceValue
}

internal object SequenceValueSerializer : KSerializer<SequenceValue> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("com.appactor.screens.SequenceValue")

    override fun deserialize(decoder: Decoder): SequenceValue {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("SequenceValue requires JSON decoding")
        return when (val element = jsonDecoder.decodeJsonElement()) {
            is JsonNull -> SequenceValue.Null
            is JsonPrimitive -> {
                if (element.isString) {
                    SequenceValue.Text(element.content)
                } else {
                    element.doubleOrNull?.takeIf { it.isFinite() }?.let {
                        SequenceValue.Number(if (it == 0.0) 0.0 else it)
                    } ?: SequenceValue.Text(element.content)
                }
            }
            is JsonObject -> {
                val light = element["light"]?.let { it as? JsonPrimitive }?.contentOrNull
                val dark = element["dark"]?.let { it as? JsonPrimitive }?.contentOrNull
                if (light != null && dark != null) {
                    SequenceValue.AdaptiveColor(light = light, dark = dark)
                } else {
                    SequenceValue.Null
                }
            }
            is JsonArray -> SequenceValue.Null
        }
    }

    override fun serialize(encoder: Encoder, value: SequenceValue) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("SequenceValue requires JSON encoding")
        val element: JsonElement = when (value) {
            is SequenceValue.Number -> JsonPrimitive(value.value)
            is SequenceValue.Text -> JsonPrimitive(value.value)
            is SequenceValue.AdaptiveColor -> JsonObject(
                mapOf(
                    "light" to JsonPrimitive(value.light),
                    "dark" to JsonPrimitive(value.dark),
                ),
            )
            SequenceValue.Null -> JsonNull
        }
        jsonEncoder.encodeJsonElement(element)
    }
}

@Serializable
internal data class SequencePart(
    internal val index: Int,
    internal val name: String,
    internal val tag: String? = null,
    internal val initial: Map<String, SequenceValue> = emptyMap(),
)

@Serializable
internal data class SequenceTrack(
    internal val partIndex: Int,
    internal val property: String,
    internal val startMs: Double,
    internal val endMs: Double,
    internal val curve: MotionCurve = MotionCurve.EASE_OUT,
    internal val from: SequenceValue = SequenceValue.Null,
    internal val to: SequenceValue = SequenceValue.Null,
)

@Serializable
internal data class SequencePhase(
    internal val index: Int,
    internal val name: String,
    internal val startMs: Double,
    internal val endMs: Double,
    internal val durationMs: Double? = null,
    internal val holdMs: Double? = null,
    internal val moveEndMs: Double? = null,
    internal val curve: MotionCurve = MotionCurve.EASE_OUT,
    internal val tracks: List<SequenceTrack> = emptyList(),
)

@Serializable
internal data class SequenceModel(
    internal val parts: List<SequencePart> = emptyList(),
    internal val phases: List<SequencePhase> = emptyList(),
    internal val totalDurationMs: Double = 0.0,
    internal val loop: Boolean = false,
    internal val playWhenVisible: Boolean = true,
    internal val stillPhase: String? = null,
    internal val stillSampleMs: Double? = null,
    internal val hasControlledMorph: Boolean = false,
    internal val viewWidth: Double? = null,
    internal val viewHeight: Double? = null,
    internal val children: List<ScreenNode> = emptyList(),
)

internal sealed interface SequenceSampleValue {
    data class Number(internal val value: Double) : SequenceSampleValue
    data class Text(internal val value: String) : SequenceSampleValue
    data object Null : SequenceSampleValue
}

internal data class SequenceSample(
    internal val elapsedMs: Double,
    internal val sampleMs: Double,
    internal val phaseIndex: Int,
    internal val phaseName: String?,
    internal val parts: List<Map<String, SequenceSampleValue>>,
    internal val byName: Map<String, Map<String, SequenceSampleValue>>,
)
