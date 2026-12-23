package com.appactor.android.managers

import android.content.Context
import com.appactor.android.models.AppActorIntegrationConsentPurpose
import com.appactor.android.models.AppActorIntegrationValidation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class AppActorAdvertisingIdInfo(
    val id: String?,
    val isLimitAdTrackingEnabled: Boolean,
)

internal class AppActorDeviceIdentifierCollector(
    private val context: Context,
    private val advertisingIdReader: (Context) -> AppActorAdvertisingIdInfo? = ::readAdvertisingIdViaReflection,
) {
    suspend fun collectAndSubmit(
        hasGrantedAdvertisingConsent: () -> Boolean,
        submitGpsAdid: suspend (String) -> Unit,
    ) {
        if (!hasGrantedAdvertisingConsent()) {
            return
        }
        val info = withContext(Dispatchers.IO) {
            try {
                advertisingIdReader(context)
            } catch (throwable: Throwable) {
                if (throwable is CancellationException || throwable is VirtualMachineError) throw throwable
                null
            }
        } ?: return

        if (info.isLimitAdTrackingEnabled) {
            return
        }
        val validAdid = AppActorIntegrationValidation.validateGpsAdid(info.id) ?: return
        submitGpsAdid(validAdid)
    }

    internal companion object {
        const val ADVERTISING_ID_CLIENT_CLASS = "com.google.android.gms.ads.identifier.AdvertisingIdClient"
        val REQUIRED_PURPOSE: AppActorIntegrationConsentPurpose = AppActorIntegrationConsentPurpose.Advertising

        fun readAdvertisingIdViaReflection(context: Context): AppActorAdvertisingIdInfo? {
            return try {
                val clientClass = Class.forName(ADVERTISING_ID_CLIENT_CLASS)
                val method = clientClass.getMethod("getAdvertisingIdInfo", Context::class.java)
                val info = method.invoke(null, context) ?: return null
                val getIdMethod = info.javaClass.getMethod("getId")
                val isLimitMethod = info.javaClass.getMethod("isLimitAdTrackingEnabled")
                val rawId = getIdMethod.invoke(info) as? String
                val limitAdTracking = isLimitMethod.invoke(info) as? Boolean ?: return null
                AppActorAdvertisingIdInfo(
                    id = rawId,
                    isLimitAdTrackingEnabled = limitAdTracking,
                )
            } catch (_: Throwable) {
                null
            }
        }
    }
}
