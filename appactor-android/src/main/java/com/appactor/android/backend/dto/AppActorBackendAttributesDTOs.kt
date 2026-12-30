package com.appactor.android.backend.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
internal data class AppActorAttributesPatchRequestDTO(
    val attributes: Map<String, JsonElement> = emptyMap(),
    @SerialName("unset_attributes")
    val unsetAttributes: List<String> = emptyList(),
    val source: String = "android_sdk",
    @SerialName("sdk_version")
    val sdkVersion: String? = null,
    @SerialName("observed_at")
    val observedAt: String? = null,
)
