package com.appactor.screens

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Isolated environment namespace for screen catalog manifests, packs, and preview storage.
 */
internal enum class ScreenEnvironment(internal val wireValue: String) {
    PRODUCTION("production"),
    SANDBOX("sandbox"),
    PREVIEW("preview"),
    ;

    internal companion object {
        internal fun fromWireValue(value: String): ScreenEnvironment? =
            entries.firstOrNull { it.wireValue == value }
    }
}

/**
 * Typed result shared across screen manifest, pack, preview, and offline fallback operations.
 */
internal sealed class ScreenOperationResult<out T> {
    internal data class Success<out T>(internal val value: T) : ScreenOperationResult<T>()
    internal data class Failure(internal val error: ScreenError) : ScreenOperationResult<Nothing>()
}

/**
 * Typed screen runtime error hierarchy shared across screen presentation operations.
 */
internal sealed class ScreenError {
    internal data object NotConfigured : ScreenError()
    internal data object Timeout : ScreenError()
    internal data class Skipped(internal val reason: String) : ScreenError()
    internal data object AlreadyPresented : ScreenError()
    internal data object NoPresenter : ScreenError()
    internal data class Failed(
        internal val reason: String,
        internal val isTransient: Boolean = false,
    ) : ScreenError()
}

@Serializable
internal data class PublicScreenManifestEnvelope(
    internal val data: PublicScreenManifest,
    internal val requestId: String? = null,
)

@Serializable
internal data class PublicScreenManifest(
    internal val schemaVersion: Int,
    internal val environment: String,
    internal val generation: Int,
    internal val packBaseUrl: String? = null,
    internal val blockedRevisionIds: List<String> = emptyList(),
    internal val entries: Map<String, ScreenCatalogEntry> = emptyMap(),
    // Ignored when decoding older responses; never used for delivery.
    internal val experimentRevisions: Map<String, ScreenCatalogEntry> = emptyMap(),
    internal val placements: List<PublicScreenManifestPlacement> = emptyList(),
) {
    internal fun isRevisionBlocked(revisionId: String): Boolean {
        val target = revisionId.lowercase()
        return blockedRevisionIds.any { it.lowercase() == target }
    }

    /**
     * Returns placements containing only deliverable campaigns with active variants.
     */
    internal fun deliverablePlacements(): List<PublicScreenManifestPlacement> =
        placements.map { placement ->
            placement.copy(
                campaigns = placement.campaigns.filter { campaign ->
                    campaign.targetExperimentId == null && campaign.variants.isNotEmpty()
                },
            )
        }

    /**
     * Returns active entry for [screenSlug], enforcing `blockedRevisionIds` fail-closed.
     */
    internal fun resolveActiveEntry(screenSlug: String): ScreenCatalogEntry? {
        val entry = entries[screenSlug] ?: return null
        return if (isRevisionBlocked(entry.revisionId)) null else entry
    }
}

@Serializable
internal data class PublicScreenManifestPlacement(
    internal val id: String,
    internal val key: String,
    internal val campaigns: List<PublicScreenManifestCampaign> = emptyList(),
)

@Serializable
internal data class PublicScreenManifestCampaign(
    internal val id: String,
    internal val name: String,
    internal val priority: Int,
    internal val targetScreenId: String? = null,
    internal val targetExperimentId: String? = null,
    internal val salt: String,
    internal val splitVersion: Int,
    internal val variants: List<PublicScreenManifestVariant> = emptyList(),
    internal val startsAt: String? = null,
    internal val endsAt: String? = null,
    internal val targetingRules: JsonObject = JsonObject(emptyMap()),
    internal val frequencyCap: ScreenFrequencyCap? = null,
)

@Serializable
internal data class PublicScreenManifestVariant(
    internal val id: String,
    internal val name: String,
    internal val screenId: String,
    internal val screenRowId: String,
    internal val revisionId: String,
    internal val buildId: String,
    internal val weightBp: Int,
    internal val position: Int,
)

@Serializable
internal data class ScreenFrequencyCap(
    internal val maxImpressions: Int,
    internal val windowSeconds: Int,
)

@Serializable
internal data class ScreenCatalogEntry(
    internal val screenRowId: String,
    internal val buildId: String,
    internal val revisionId: String,
    internal val revisionNumber: Int,
    internal val schemaVersion: String,
    internal val compilerVersion: String,
    internal val compilerDigest: String,
    internal val minSdkVersion: String,
    internal val capabilities: List<String> = emptyList(),
    internal val sourceLanguage: String,
    internal val languages: List<String> = emptyList(),
    internal val cdnNamespace: String,
    internal val artifacts: Map<String, ScreenBuildArtifact> = emptyMap(),
    internal val assetIds: List<String> = emptyList(),
    internal val screenRefs: List<String> = emptyList(),
    internal val publishContentHash: String,
)

@Serializable
internal data class ScreenBuildArtifact(
    internal val language: String,
    internal val r2Key: String,
    internal val jsonSha256: String,
    internal val gzipSha256: String,
    internal val jsonBytes: Int,
    internal val gzipBytes: Int,
    internal val verifiedAt: String,
)

@Serializable
internal data class ScreenPreviewResolveEnvelope(
    internal val data: ScreenPreviewResolveResponse,
    internal val requestId: String? = null,
)

@Serializable
internal data class ScreenPreviewResolveResponse(
    internal val schemaVersion: Int,
    internal val preview: Boolean,
    internal val telemetryDisabled: Boolean,
    internal val experimentAssignmentDisabled: Boolean,
    internal val appId: String,
    internal val environment: String,
    internal val screenKey: String,
    internal val language: String,
    internal val expiresAt: String,
    internal val packBaseUrl: String? = null,
    internal val entry: ScreenCatalogEntry,
)

/**
 * Verified catalog-v1 manifest snapshot paired with signed validator metadata.
 */
internal data class VerifiedManifestSnapshot(
    internal val manifest: PublicScreenManifest,
    internal val rawJson: String,
    internal val etag: String,
    internal val bodySha256: String,
    internal val signedAt: Long,
    internal val expiresAt: Long,
    internal val keyId: String? = null,
    internal val changed: Boolean = true,
    // Only set on a caller-local disk fallback. Never persisted or promoted.
    internal val refreshError: ScreenError? = null,
) {
    internal companion object {
        internal const val MAX_CLOCK_BACKWARD_DRIFT_SECONDS: Long = 300L
    }

    internal fun isExpired(nowEpochSeconds: Double): Boolean =
        isExpired(nowEpochSeconds, MAX_CLOCK_BACKWARD_DRIFT_SECONDS)

    internal fun isExpired(
        nowEpochSeconds: Double,
        maxClockBackwardDriftSeconds: Long,
    ): Boolean {
        if (!nowEpochSeconds.isFinite()) return true
        val drift = maxClockBackwardDriftSeconds.coerceAtLeast(0L).toDouble()
        return !(signedAt.toDouble() <= nowEpochSeconds + drift && nowEpochSeconds < expiresAt.toDouble())
    }
}

/**
 * Verified screen pack JSON payload with matched locale and reading direction.
 */
internal data class VerifiedScreenPack(
    internal val entry: ScreenCatalogEntry,
    internal val artifact: ScreenBuildArtifact,
    internal val language: String,
    internal val direction: ScreenTextDirection,
    internal val jsonBytes: ByteArray,
    internal val fromCache: Boolean,
    internal val manifestGeneration: Int? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VerifiedScreenPack) return false
        return entry == other.entry &&
            artifact == other.artifact &&
            language == other.language &&
            direction == other.direction &&
            jsonBytes.contentEquals(other.jsonBytes) &&
            fromCache == other.fromCache &&
            manifestGeneration == other.manifestGeneration
    }

    override fun hashCode(): Int {
        var result = entry.hashCode()
        result = 31 * result + artifact.hashCode()
        result = 31 * result + language.hashCode()
        result = 31 * result + direction.hashCode()
        result = 31 * result + jsonBytes.contentHashCode()
        result = 31 * result + fromCache.hashCode()
        result = 31 * result + (manifestGeneration ?: 0)
        return result
    }
}

/**
 * Reason why an online placement lookup did or did not fall through to Tier 2 offline fallback.
 */
internal enum class FallbackEligibility {
    UNAVAILABLE,
    TARGETING_REJECTED,
    FREQUENCY_CAP_REACHED,
    ONLINE_NO_MATCH,
    REVISION_BLOCKED,
}

/**
 * Result of resolving and downloading a QR preview screen into the isolated `preview` namespace.
 */
internal data class VerifiedPreviewPack(
    internal val response: ScreenPreviewResolveResponse,
    internal val direction: ScreenTextDirection,
    internal val jsonBytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VerifiedPreviewPack) return false
        return response == other.response &&
            direction == other.direction &&
            jsonBytes.contentEquals(other.jsonBytes)
    }

    override fun hashCode(): Int {
        var result = response.hashCode()
        result = 31 * result + direction.hashCode()
        result = 31 * result + jsonBytes.contentHashCode()
        return result
    }
}

internal object ScreenJson {
    val instance: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }
}
