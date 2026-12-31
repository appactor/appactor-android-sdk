package com.appactor.android.spi

import android.app.Activity
import android.content.Context
import androidx.annotation.RestrictTo
import com.appactor.android.api.AppActor
import com.appactor.android.backend.auth.AppActorEndpointSigningPolicy
import com.appactor.android.backend.client.AppActorResponseSignatureHeaders
import com.appactor.android.backend.client.AppActorResponseSignatureVerifier
import com.appactor.android.internal.AppActorBucketVariant
import com.appactor.android.internal.AppActorClock
import com.appactor.android.internal.AppActorMurmurHash3
import com.appactor.android.models.AppActorPackage
import com.appactor.android.models.AppActorPurchaseResult
import com.appactor.android.models.AppActorScreenContext
import com.appactor.android.models.AppActorSubscriptionReplacementMode
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Opt-in boundary for sibling AppActor library modules (e.g. `:appactor-screens`).
 * Not part of the public app-facing API contract.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Internal AppActor SPI for sibling modules such as :appactor-screens. Do not use from app code.",
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.TYPEALIAS,
)
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public annotation class InternalAppActorScreensApi

@InternalAppActorScreensApi
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public data class AppActorScreensRuntimeSnapshot(
    public val apiKey: String,
    public val baseUrl: String,
    public val headerMode: String,
    public val environment: String,
    public val verifyResponseSignatures: Boolean,
    public val requireResponseSignatures: Boolean,
    public val sessionId: Long,
    public val operationEpoch: Long,
    public val installId: String,
    public val appUserId: String?,
    public val isAnonymous: Boolean,
    public val activeEntitlementKeys: Set<String>,
    public val queuedAttributes: Map<String, JsonElement>,
)

@InternalAppActorScreensApi
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
@Serializable
public data class AppActorScreensScreenContext(
    public val placementId: String? = null,
    public val campaignId: String? = null,
    public val variantId: String? = null,
    public val splitVersion: Int? = null,
    public val presentationId: String? = null,
    public val screenId: String? = null,
    public val revisionId: String? = null,
    public val buildId: String? = null,
    public val environment: String? = null,
    public val packageKey: String? = null,
    public val stepId: String? = null,
) {
    internal fun toInternal(): AppActorScreenContext = AppActorScreenContext(
        placementId = placementId,
        campaignId = campaignId,
        variantId = variantId,
        splitVersion = splitVersion,
        presentationId = presentationId,
        screenId = screenId,
        revisionId = revisionId,
        buildId = buildId,
        environment = environment,
        packageKey = packageKey,
        stepId = stepId,
    )
}

@InternalAppActorScreensApi
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public data class AppActorScreensBucketVariant(
    public val id: String,
    public val weightBp: Int,
    public val position: Int,
)

@InternalAppActorScreensApi
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public enum class AppActorScreensSigningPolicy {
    NONCE_REQUIRED,
    NONCE_FREE,
    UNSIGNED,
}

@InternalAppActorScreensApi
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public enum class AppActorScreensVerificationResult {
    SUCCESS,
    SIGNATURE_MISSING,
    SIGNING_NOT_SUPPORTED,
    SIGNATURE_INVALID,
    TIMESTAMP_OUT_OF_RANGE,
    NONCE_MISMATCH,
    PUBLIC_KEY_UNAVAILABLE,
    INTERMEDIATE_CERT_INVALID,
    INTERMEDIATE_KEY_EXPIRED,
}

@InternalAppActorScreensApi
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public fun interface AppActorScreensResetListener {
    public suspend fun onAppActorReset(apiKey: String)
}

@InternalAppActorScreensApi
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public object AppActorScreensSpi {

    public fun registerResetListener(listener: AppActorScreensResetListener): AutoCloseable =
        AppActor.registerScreensResetListener(listener)

    public fun applicationContext(): Context? = AppActor.screensApplicationContext()

    public fun runtimeSnapshot(): AppActorScreensRuntimeSnapshot? = AppActor.screensRuntimeSnapshot()

    public val installId: String?
        get() = AppActor.installId

    public val operationEpoch: Long
        get() = AppActor.operationEpoch

    public fun murmurHash32(input: String, seed: Int = 0): UInt = AppActorMurmurHash3.hash32(input, seed)

    public fun bucket(installId: String, salt: String, seed: Int = 0): Int =
        AppActorMurmurHash3.bucket(installId, salt, seed)

    public fun selectVariantId(
        installId: String,
        salt: String,
        variants: List<AppActorScreensBucketVariant>,
        seed: Int = 0,
    ): String? = AppActorMurmurHash3.selectVariantId(
        installId = installId,
        salt = salt,
        variants = variants.map { AppActorBucketVariant(it.id, it.weightBp, it.position) },
        seed = seed,
    )

    public val v1KeyId: String
        get() = AppActorResponseSignatureVerifier.v1KeyId

    public val v1Keyring: Map<String, ByteArray>
        get() = AppActorResponseSignatureVerifier.v1Keyring.mapValues { it.value.copyOf() }

    public fun computeEd25519KeyId(rawPublicKey: ByteArray): String =
        AppActorResponseSignatureVerifier.computeKeyId(rawPublicKey)

    public fun verifyEd25519Signature(
        signature: ByteArray,
        payload: ByteArray,
        keyId: String? = null,
        keyring: Map<String, ByteArray> = v1Keyring,
    ): AppActorScreensVerificationResult = AppActorResponseSignatureVerifier.verifyEd25519Signature(
        signature = signature,
        payload = payload,
        keyId = keyId,
        keyring = keyring,
    ).toSpi()

    public fun verifyCatalog(
        signature: String?,
        signatureTimestamp: String?,
        expires: String?,
        bodySha256: String?,
        keyId: String?,
        mode: String?,
        rawBytes: ByteArray,
        apiKey: String,
        target: String,
        eTag: String?,
        status: Int,
        sentETag: String?,
        cachedBodySha256: String?,
        httpDate: String?,
        keyring: Map<String, ByteArray> = v1Keyring,
    ): AppActorScreensVerificationResult = AppActorResponseSignatureVerifier.verifyCatalog(
        headers = AppActorResponseSignatureHeaders(
            signature = signature,
            signatureTimestamp = signatureTimestamp,
            expires = expires,
            bodySha256 = bodySha256,
            keyId = keyId,
            mode = mode,
        ),
        rawBytes = rawBytes,
        apiKey = apiKey,
        target = target,
        eTag = eTag,
        status = status,
        sentETag = sentETag,
        cachedBodySha256 = cachedBodySha256,
        httpDate = httpDate,
        keyring = keyring,
    ).toSpi()

    public fun calibratedNowSeconds(): Double = AppActorClock.calibratedNowSeconds()

    public fun calibratedTimestampMs(): Long = AppActorClock.calibratedTimestampMs()

    public fun elapsedRealtimeMs(): Long = AppActorClock.elapsedRealtimeMillis()

    public fun calibrateClockToEpochSeconds(serverEpochSeconds: Double): Boolean =
        AppActorClock.calibrateToEpochSeconds(serverEpochSeconds)

    public fun parseHttpDateEpochSeconds(headerValue: String?): Double? =
        AppActorClock.parseHttpDateEpochSeconds(headerValue)

    public fun signingPolicyForPath(path: String): AppActorScreensSigningPolicy =
        when (AppActorEndpointSigningPolicy.forPath(path)) {
            AppActorEndpointSigningPolicy.NonceRequired -> AppActorScreensSigningPolicy.NONCE_REQUIRED
            AppActorEndpointSigningPolicy.NonceFree -> AppActorScreensSigningPolicy.NONCE_FREE
            AppActorEndpointSigningPolicy.UNSIGNED -> AppActorScreensSigningPolicy.UNSIGNED
        }

    public suspend fun purchasePackageForScreens(
        activity: Activity,
        appActorPackage: AppActorPackage,
        screenContext: AppActorScreensScreenContext,
        oldPurchaseToken: String? = null,
        replacementMode: AppActorSubscriptionReplacementMode? = null,
    ): AppActorPurchaseResult = AppActor.purchaseForScreens(
        activity = activity,
        appActorPackage = appActorPackage,
        screenContext = screenContext.toInternal(),
        oldPurchaseToken = oldPurchaseToken,
        replacementMode = replacementMode,
    )

    private fun AppActorResponseSignatureVerifier.VerificationResult.toSpi(): AppActorScreensVerificationResult =
        when (this) {
            AppActorResponseSignatureVerifier.VerificationResult.Success ->
                AppActorScreensVerificationResult.SUCCESS
            AppActorResponseSignatureVerifier.VerificationResult.SignatureMissing ->
                AppActorScreensVerificationResult.SIGNATURE_MISSING
            AppActorResponseSignatureVerifier.VerificationResult.SigningNotSupported ->
                AppActorScreensVerificationResult.SIGNING_NOT_SUPPORTED
            AppActorResponseSignatureVerifier.VerificationResult.SignatureInvalid ->
                AppActorScreensVerificationResult.SIGNATURE_INVALID
            AppActorResponseSignatureVerifier.VerificationResult.TimestampOutOfRange ->
                AppActorScreensVerificationResult.TIMESTAMP_OUT_OF_RANGE
            AppActorResponseSignatureVerifier.VerificationResult.NonceMismatch ->
                AppActorScreensVerificationResult.NONCE_MISMATCH
            AppActorResponseSignatureVerifier.VerificationResult.PublicKeyUnavailable ->
                AppActorScreensVerificationResult.PUBLIC_KEY_UNAVAILABLE
            AppActorResponseSignatureVerifier.VerificationResult.IntermediateCertInvalid ->
                AppActorScreensVerificationResult.INTERMEDIATE_CERT_INVALID
            AppActorResponseSignatureVerifier.VerificationResult.IntermediateKeyExpired ->
                AppActorScreensVerificationResult.INTERMEDIATE_KEY_EXPIRED
        }
}
