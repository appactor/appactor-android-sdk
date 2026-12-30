package com.appactor.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.TelephonyManager
import com.appactor.screens.ScreenLocaleResolver
import java.util.Locale

internal data class AndroidDeviceContext(
    val preferredLocales: List<String>,
    val country: String?,
    val appVersion: String?,
)

internal object DeviceContextProvider {
    fun read(context: Context): AndroidDeviceContext = AndroidDeviceContext(
        preferredLocales = preferredLocales(context),
        country = country(context),
        appVersion = appVersion(context),
    )

    fun preferredLocales(context: Context): List<String> {
        val tags = mutableListOf<String>()
        runCatching {
            val locales = context.resources.configuration.locales
            for (index in 0 until locales.size()) {
                val tag = locales.get(index)?.toLanguageTag()?.trim()
                if (!tag.isNullOrEmpty() && tag != "und") {
                    tags.add(tag)
                }
            }
        }
        if (tags.isEmpty()) {
            val fallback = runCatching { Locale.getDefault().toLanguageTag().trim() }.getOrNull()
            tags.add(if (!fallback.isNullOrEmpty() && fallback != "und") fallback else ScreenLocaleResolver.DEFAULT_LANGUAGE)
        }
        return tags
    }

    fun country(context: Context): String? {
        runCatching {
            val telephony = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            normalizeCountry(telephony?.networkCountryIso)?.let { return it }
            normalizeCountry(telephony?.simCountryIso)?.let { return it }
        }
        runCatching {
            val locales = context.resources.configuration.locales
            if (locales.size() > 0) {
                normalizeCountry(locales.get(0)?.country)?.let { return it }
            }
        }
        return runCatching { normalizeCountry(Locale.getDefault().country) }.getOrNull()
    }

    fun appVersion(context: Context): String? = runCatching {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, 0)
        }
        info.versionName?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun normalizeCountry(raw: String?): String? {
        val trimmed = raw?.trim()?.uppercase(Locale.ROOT) ?: return null
        return if (trimmed.length == 2 && trimmed.all { it in 'A'..'Z' }) trimmed else null
    }
}
