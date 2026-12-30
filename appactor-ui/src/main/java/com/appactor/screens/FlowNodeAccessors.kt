package com.appactor.screens

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Typed JSON element accessors shared across `:appactor-screens` consumers such as `:appactor-ui`.
 */
internal fun JsonElement?.jsonString(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

internal fun JsonElement?.jsonDouble(): Double? =
    (this as? JsonPrimitive)
        ?.takeUnless { it.isString }
        ?.doubleOrNull
        ?.takeIf { it.isFinite() }

internal fun JsonElement?.jsonInt(): Int? {
    val primitive = (this as? JsonPrimitive)?.takeUnless { it.isString } ?: return null
    primitive.intOrNull?.let { return it }
    val double = primitive.doubleOrNull ?: return null
    if (!double.isFinite() || double % 1.0 != 0.0) return null
    if (double < Int.MIN_VALUE.toDouble() || double > Int.MAX_VALUE.toDouble()) return null
    return double.toInt()
}

internal fun JsonElement?.jsonBool(): Boolean? =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

internal fun JsonElement?.jsonObj(): JsonObject? =
    this as? JsonObject

internal fun JsonElement?.jsonArr(): JsonArray? =
    this as? JsonArray

/**
 * Resolves an adaptive color object (`{ light, dark }`) or literal hex string into a `#RRGGBB`/`#RRGGBBAA`
 * hex string for the given appearance. Does not re-multiply `opacity`, because opacity is already
 * baked into `light`/`dark` hex alpha.
 */
internal fun JsonElement?.adaptiveColorHex(isDark: Boolean): String? = when (this) {
    is JsonPrimitive -> takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
    is JsonObject -> {
        val preferred = if (isDark) this["dark"] else this["light"]
        val fallback = if (isDark) this["light"] else this["dark"]
        preferred.jsonString() ?: fallback.jsonString()
    }
    is JsonNull, null -> null
    else -> null
}

/**
 * Numeric `partIndex` assigned by `Sequence` compilation, preserved inside [ScreenNode.properties].
 */
internal val ScreenNode.partIndex: Int?
    get() = properties["partIndex"].jsonInt()

/**
 * Stable screen-scoped identity key for a node (`nodeId` > `id` > `path`), prefixed by [screenId].
 */
internal fun ScreenNode.stableIdentity(screenId: String, path: String): String {
    val localId = properties["nodeId"].jsonString()?.takeIf { it.isNotBlank() }
        ?: id?.takeIf { it.isNotBlank() }
        ?: path
    return "$screenId:$localId"
}

/**
 * Decodes a nested [ScreenNode] stored under [key] inside [ScreenNode.properties] (for example,
 * `ScreenHeader`'s `leading`/`trailing` action buttons).
 */
internal fun ScreenNode.decodeChildProperty(key: String): ScreenNode? {
    val obj = properties[key].jsonObj() ?: return null
    if (obj["type"].jsonString() == null) return null
    return ScreenNodeSerializer.decodeObject(obj)
}

/**
 * Returns the resolved `leading` action [ScreenNode] of a `ScreenHeader` node, if present.
 */
internal fun ScreenNode.headerLeading(): ScreenNode? = decodeChildProperty("leading")

/**
 * Returns the resolved `trailing` action [ScreenNode] of a `ScreenHeader` node, if present.
 */
internal fun ScreenNode.headerTrailing(): ScreenNode? = decodeChildProperty("trailing")
