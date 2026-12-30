package com.appactor.plugin.requests

import com.appactor.android.api.AppActor
import com.appactor.android.models.AppActorWebPurchaseRedemption
import com.appactor.android.models.AppActorWebPurchaseRedemptionResult
import com.appactor.plugin.encoding.CustomerInfoSurrogate
import com.appactor.plugin.infrastructure.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
private data class RedeemWebPurchaseParams(
    val url: String? = null,
    val token: String? = null,
)

@Serializable
internal data class WebPurchaseRedemptionResultSurrogate(
    val result: String,
    @SerialName("customer_info") val customerInfo: CustomerInfoSurrogate? = null,
    val error: PluginError? = null,
)

internal class RedeemWebPurchaseRequest(
    private val url: String?,
    private val token: String?,
) : PluginRequest {

    override suspend fun execute(): PluginResult {
        val redemption = when {
            url != null -> AppActor.parseAsWebPurchaseRedemption(url)
            token != null -> AppActorWebPurchaseRedemption.fromToken(token)
            else -> return PluginResult.Error(
                PluginError(
                    code = PluginError.DECODING_FAILED,
                    message = "Either 'url' or 'token' must be provided for '$method'",
                )
            )
        } ?: return PluginResult.encoding(
            WebPurchaseRedemptionResultSurrogate.serializer(),
            WebPurchaseRedemptionResultSurrogate(result = "invalid_token"),
        )

        val payload = when (val result = AppActor.redeemWebPurchase(redemption)) {
            is AppActorWebPurchaseRedemptionResult.Success -> WebPurchaseRedemptionResultSurrogate(
                result = "success",
                customerInfo = CustomerInfoSurrogate(result.customerInfo),
            )
            AppActorWebPurchaseRedemptionResult.InvalidToken -> WebPurchaseRedemptionResultSurrogate(
                result = "invalid_token",
            )
            AppActorWebPurchaseRedemptionResult.Expired -> WebPurchaseRedemptionResultSurrogate(
                result = "expired",
            )
            AppActorWebPurchaseRedemptionResult.AlreadyOwned -> WebPurchaseRedemptionResultSurrogate(
                result = "already_owned",
            )
            is AppActorWebPurchaseRedemptionResult.Error -> WebPurchaseRedemptionResultSurrogate(
                result = "error",
                error = result.error.toPluginError(),
            )
        }
        return PluginResult.encoding(WebPurchaseRedemptionResultSurrogate.serializer(), payload)
    }

    companion object : PluginRequestFactory {
        override val method: String = "redeem_web_purchase"
        override fun create(json: String): PluginRequest {
            val params = if (json.isBlank()) {
                RedeemWebPurchaseParams()
            } else {
                PluginCoder.json.decodeFromString(RedeemWebPurchaseParams.serializer(), json)
            }
            return RedeemWebPurchaseRequest(url = params.url, token = params.token)
        }
    }
}
