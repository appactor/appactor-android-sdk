package com.appactor.android.managers

import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorResponseSignatureVerifier
import com.appactor.android.models.AppActorError
import java.io.IOException

internal fun shouldFallbackToCache(throwable: Throwable): Boolean = when (throwable) {
    // Public mapping wraps 408 and unsigned client errors as Unknown.
    is AppActorError -> throwable.isTransient ||
        (throwable.cause as? AppActorBackendException.Http)?.let(::shouldFallbackToCache) == true
    is AppActorBackendException.Http -> !throwable.signatureVerified ||
        throwable.statusCode in 500..599 || throwable.statusCode in listOf(304, 408, 429)
    is AppActorBackendException.Signature ->
        throwable.result == AppActorResponseSignatureVerifier.VerificationResult.TimestampOutOfRange
    is AppActorBackendException.Network, is IOException -> true
    else -> false
}
