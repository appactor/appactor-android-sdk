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
import kotlinx.serialization.json.intOrNull

@Serializable
internal enum class StateVarType(internal val wireValue: String) {
    @SerialName("boolean")
    BOOLEAN("boolean"),

    @SerialName("number")
    NUMBER("number"),

    @SerialName("string")
    STRING("string"),
    ;

    internal companion object {
        internal fun fromWireValue(value: String): StateVarType? =
            entries.firstOrNull { it.wireValue == value }
    }
}

@Serializable
internal data class StateVarDeclaration(
    internal val name: String,
    internal val type: StateVarType,
    internal val default: JsonElement,
)

@Serializable
internal data class StoreWordForms(
    internal val bare: String = "",
    internal val one: String = "",
    internal val other: String = "",
    internal val zero: String? = null,
    internal val two: String? = null,
    internal val few: String? = null,
    internal val many: String? = null,
)

@Serializable
internal data class StoreWords(
    internal val date: List<String> = emptyList(),
    internal val day: StoreWordForms = StoreWordForms(),
    internal val week: StoreWordForms = StoreWordForms(),
    internal val month: StoreWordForms = StoreWordForms(),
    internal val year: StoreWordForms = StoreWordForms(),
    internal val digits: String = "0123456789",
    internal val free: String = "free",
    internal val percent: String = "{value}%",
    internal val plural: String = "one",
    internal val pricePerPeriod: String = "{price} / {period}",
)

@Serializable
internal data class ResolvedAutoNavigate(
    internal val after: Double? = null,
    internal val afterMs: Int? = null,
    internal val action: JsonObject = JsonObject(emptyMap()),
)

@Serializable
internal data class ResolvedScreenOnAppear(
    internal val action: JsonObject = JsonObject(emptyMap()),
    internal val delayMs: Double? = null,
) {
    internal val delayMsLong: Long
        get() {
            val raw = delayMs ?: return 0L
            if (!raw.isFinite() || raw <= 0.0) return 0L
            return raw.toLong()
        }
}

@Serializable
internal data class ResolvedScreen(
    internal val type: String = "Screen",
    internal val id: String,
    internal val presentation: String? = null,
    internal val statusBarStyle: String? = null,
    internal val defaultPackage: String? = null,
    internal val header: ScreenNode? = null,
    internal val body: ScreenNode? = null,
    internal val footer: ScreenNode? = null,
    internal val autoNavigate: ResolvedAutoNavigate? = null,
    internal val onAppear: ResolvedScreenOnAppear? = null,
    internal val gates: List<JsonObject> = emptyList(),
)

@Serializable
internal data class ResolvedFlow(
    internal val type: String,
    internal val schemaVersion: String,
    internal val compilerDigest: String,
    internal val minSdkVersion: String,
    internal val capabilities: List<String> = emptyList(),
    internal val id: String,
    internal val language: String,
    internal val direction: String,
    internal val storeWords: StoreWords = StoreWords(),
    internal val entry: String,
    internal val state: List<StateVarDeclaration> = emptyList(),
    internal val screens: List<ResolvedScreen> = emptyList(),
    internal val decorations: List<JsonObject> = emptyList(),
) {
    /**
     * Resolves a screen by [screenId] within this flow.
     */
    internal fun screenById(screenId: String): ResolvedScreen? =
        screens.firstOrNull { it.id == screenId }

    /**
     * Maps each screen id to its presentation (`"fullscreen"` when omitted).
     */
    internal fun screenPresentations(): Map<String, String> =
        screens.associate { it.id to (it.presentation ?: "fullscreen") }
}

/**
 * Lossless strongly-typed envelope for any resolved DSL component node (all 40 tags).
 * Preserves unknown future optional fields inside [properties].
 */
@Serializable(with = ScreenNodeSerializer::class)
internal data class ScreenNode(
    internal val type: String,
    internal val id: String? = null,
    internal val part: String? = null,
    internal val shimmer: Boolean? = null,
    internal val shimmerMs: Int? = null,
    internal val motion: NodeMotion? = null,
    internal val sequence: SequenceModel? = null,
    internal val marquee: MarqueeModel? = null,
    internal val carousel: CarouselModel? = null,
    internal val child: ScreenNode? = null,
    internal val children: List<ScreenNode> = emptyList(),
    internal val properties: Map<String, JsonElement> = emptyMap(),
) {
    internal fun shimmerConfig(): ShimmerConfig? =
        if (shimmer == true) {
            ShimmerConfig(enabled = true, shimmerMs = shimmerMs ?: ShimmerConfig.DEFAULT_SHIMMER_MS)
        } else {
            null
        }
}

internal object ScreenNodeSerializer : KSerializer<ScreenNode> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("com.appactor.screens.ScreenNode")

    override fun deserialize(decoder: Decoder): ScreenNode {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("ScreenNode requires JSON decoding")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("ScreenNode must be a JSON object")
        return decodeObject(obj)
    }

    override fun serialize(encoder: Encoder, value: ScreenNode) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("ScreenNode requires JSON encoding")
        jsonEncoder.encodeJsonElement(JsonObject(value.properties))
    }

    internal fun decodeObject(obj: JsonObject): ScreenNode {
        val json = ScreenJson.instance
        val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: throw SerializationException("ScreenNode missing string 'type'")
        val id = (obj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val part = (obj["part"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val shimmer = (obj["shimmer"] as? JsonPrimitive)?.booleanOrNull
        val shimmerMs = (obj["shimmerMs"] as? JsonPrimitive)?.intOrNull
        val motion = obj["motion"]
            ?.takeUnless { it is JsonNull }
            ?.takeIf { it is JsonObject }
            ?.let { json.decodeFromJsonElement<NodeMotion>(it) }
        val child = (obj["child"] as? JsonObject)
            ?.takeIf { (it["type"] as? JsonPrimitive)?.isString == true }
            ?.let { decodeObject(it) }
        val children = (obj["children"] as? JsonArray)
            ?.mapNotNull { elem ->
                (elem as? JsonObject)
                    ?.takeIf { (it["type"] as? JsonPrimitive)?.isString == true }
                    ?.let { decodeObject(it) }
            }
            ?: emptyList()
        val sequence = if (type == "Sequence") json.decodeFromJsonElement<SequenceModel>(obj) else null
        val marquee = if (type == "Marquee") json.decodeFromJsonElement<MarqueeModel>(obj) else null
        val carousel = if (type == "Carousel") json.decodeFromJsonElement<CarouselModel>(obj) else null

        return ScreenNode(
            type = type,
            id = id,
            part = part,
            shimmer = shimmer,
            shimmerMs = shimmerMs,
            motion = motion,
            sequence = sequence,
            marquee = marquee,
            carousel = carousel,
            child = child,
            children = children,
            properties = obj.toMap(),
        )
    }
}

internal object ResolvedFlowDecoder {
    /**
     * Decodes a resolved `Flow` JSON string into a lossless [ResolvedFlow].
     * Tolerates unknown future optional fields.
     */
    internal fun decode(json: String): ResolvedFlow {
        val decoded = ScreenJson.instance.decodeFromString<ResolvedFlow>(json)
        require(decoded.type == "Flow") { "Expected envelope type 'Flow', got '${decoded.type}'" }
        require(decoded.id.isNotEmpty()) { "ResolvedFlow id must not be empty" }
        require(decoded.entry.isNotEmpty()) { "ResolvedFlow entry must not be empty" }
        require(decoded.language.isNotEmpty()) { "ResolvedFlow language must not be empty" }
        require(decoded.direction.isNotEmpty()) { "ResolvedFlow direction must not be empty" }
        return decoded
    }

    /**
     * Decodes a resolved `Flow` UTF-8 JSON byte array into a lossless [ResolvedFlow].
     */
    internal fun decode(bytes: ByteArray): ResolvedFlow = decode(bytes.decodeToString())
}
