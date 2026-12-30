package com.appactor.ui

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import com.appactor.screens.ScreenTelemetryQueue

/** Flushes queued telemetry on app backgrounding and network recovery. */
internal class ScreenTelemetryFlushController internal constructor(
    private val context: Context?,
    private val flushHandler: (bypassBackoff: Boolean) -> Unit,
    private val isAppInForeground: (() -> Boolean)? = null,
) {
    internal constructor(
        context: Context,
        telemetryQueue: ScreenTelemetryQueue,
    ) : this(
        context = context,
        flushHandler = telemetryQueue::flushAsync,
    )

    private val lock = Any()
    private var started = false
    private var closed = false
    private var application: Application? = null
    private var connectivityManager: ConnectivityManager? = null
    private var lifecycleRegistered = false
    private var networkRegistered = false
    private var startedActivityIds = mutableSetOf<Int>()
    private var hasSeenNetworkState = false
    private var wasOffline = false

    private val activityLifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

        override fun onActivityStarted(activity: Activity) {
            onActivityStarted(System.identityHashCode(activity))
        }

        override fun onActivityResumed(activity: Activity) = Unit

        override fun onActivityPaused(activity: Activity) = Unit

        override fun onActivityStopped(activity: Activity) {
            onActivityStopped(
                activityId = System.identityHashCode(activity),
                isChangingConfigurations = activity.isChangingConfigurations,
            )
        }

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val manager = synchronized(lock) { connectivityManager } ?: return
            val isOnline = runCatching {
                manager.getNetworkCapabilities(network)?.let(::hasValidatedInternet) == true
            }.getOrDefault(false)
            if (isOnline) {
                onNetworkStateChanged(isOnline = true)
            }
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities,
        ) {
            onNetworkStateChanged(isOnline = hasValidatedInternet(networkCapabilities))
        }

        override fun onLost(network: Network) {
            val manager = synchronized(lock) { connectivityManager }
            val stillOnline = manager?.let { mgr ->
                runCatching {
                    val active = mgr.activeNetwork ?: return@runCatching false
                    val caps = mgr.getNetworkCapabilities(active) ?: return@runCatching false
                    hasValidatedInternet(caps)
                }.getOrDefault(false)
            } ?: false
            if (!stillOnline) {
                onNetworkStateChanged(isOnline = false)
            }
        }

        override fun onUnavailable() {
            onNetworkStateChanged(isOnline = false)
        }
    }

    internal fun start() {
        val appContext = context?.applicationContext ?: return
        val app = appContext as? Application
        val manager = runCatching {
            appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull()

        synchronized(lock) {
            if (started || closed) return
            started = true
            application = app
            connectivityManager = manager
        }

        if (app != null) {
            runCatching {
                app.registerActivityLifecycleCallbacks(activityLifecycleCallbacks)
                synchronized(lock) {
                    if (closed) {
                        runCatching { app.unregisterActivityLifecycleCallbacks(activityLifecycleCallbacks) }
                    } else {
                        lifecycleRegistered = true
                    }
                }
            }
        }

        if (manager != null) {
            val initialOnline = runCatching {
                val active = manager.activeNetwork ?: return@runCatching false
                val caps = manager.getNetworkCapabilities(active) ?: return@runCatching false
                hasValidatedInternet(caps)
            }.getOrNull()
            if (initialOnline != null) {
                synchronized(lock) {
                    if (!closed && !hasSeenNetworkState) {
                        hasSeenNetworkState = true
                        wasOffline = !initialOnline
                    }
                }
            }
            runCatching {
                manager.registerDefaultNetworkCallback(networkCallback)
                synchronized(lock) {
                    if (closed) {
                        runCatching { manager.unregisterNetworkCallback(networkCallback) }
                    } else {
                        networkRegistered = true
                    }
                }
            }
        }
    }

    internal fun close() {
        val appToUnregister: Application?
        val managerToUnregister: ConnectivityManager?
        synchronized(lock) {
            closed = true
            appToUnregister = if (lifecycleRegistered) application else null
            managerToUnregister = if (networkRegistered) connectivityManager else null
            lifecycleRegistered = false
            networkRegistered = false
            application = null
            connectivityManager = null
            startedActivityIds.clear()
        }
        if (appToUnregister != null) {
            runCatching { appToUnregister.unregisterActivityLifecycleCallbacks(activityLifecycleCallbacks) }
        }
        if (managerToUnregister != null) {
            runCatching { managerToUnregister.unregisterNetworkCallback(networkCallback) }
        }
    }

    internal fun onActivityStarted(activityId: Int) {
        synchronized(lock) {
            if (!closed) {
                startedActivityIds.add(activityId)
            }
        }
    }

    internal fun onActivityStopped(
        activityId: Int,
        isChangingConfigurations: Boolean,
    ) {
        val shouldCheckForeground: Boolean
        synchronized(lock) {
            startedActivityIds.remove(activityId)
            shouldCheckForeground = !closed && !isChangingConfigurations && startedActivityIds.isEmpty()
        }
        if (shouldCheckForeground && !checkAppInForeground()) {
            val stillOpen = synchronized(lock) { !closed }
            if (stillOpen) {
                flushHandler(true)
            }
        }
    }

    private fun checkAppInForeground(): Boolean {
        isAppInForeground?.let { return it() }
        return runCatching {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            if (info.importance <= 0) {
                synchronized(lock) { startedActivityIds.isNotEmpty() }
            } else {
                info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
            }
        }.getOrElse {
            synchronized(lock) { startedActivityIds.isNotEmpty() }
        }
    }

    internal fun onNetworkStateChanged(isOnline: Boolean) {
        val shouldFlush = synchronized(lock) {
            if (closed) return@synchronized false
            if (!hasSeenNetworkState) {
                hasSeenNetworkState = true
                wasOffline = !isOnline
                return@synchronized false
            }
            if (isOnline && wasOffline) {
                wasOffline = false
                true
            } else {
                wasOffline = !isOnline
                false
            }
        }
        if (shouldFlush) {
            flushHandler(true)
        }
    }

    private fun hasValidatedInternet(capabilities: NetworkCapabilities): Boolean =
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}
