package com.appactor.android.api

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.util.Collections
import java.util.WeakHashMap

internal class AppActorLifecycleCallbacks(
    private val onForeground: () -> Unit,
    private val onBackground: () -> Unit,
    private val onResume: () -> Unit = {},
) : Application.ActivityLifecycleCallbacks {

    // Tracks started activities weakly so pre-existing activities at configure() do not skew background detection.
    private val startedActivities: MutableSet<Activity> = Collections.newSetFromMap(WeakHashMap())

    // Set while the last started activity is recreated for a configuration change (rotation, dark
    // mode, locale): the app stays in the foreground, and its new instance's start is no return.
    private var recreatingLastActivity = false

    override fun onActivityStarted(activity: Activity) {
        val wasBackground = startedActivities.isEmpty() && !recreatingLastActivity
        recreatingLastActivity = false
        startedActivities += activity
        if (wasBackground) {
            onForeground()
        }
    }

    override fun onActivityStopped(activity: Activity) {
        // An activity never seen started is left alone: without it the set can't tell whether
        // another one it missed is still showing.
        if (!startedActivities.remove(activity) || startedActivities.isNotEmpty()) return
        if (activity.isChangingConfigurations) {
            recreatingLastActivity = true
        } else {
            onBackground()
        }
    }

    override fun onActivityResumed(activity: Activity) {
        track(activity)
        onResume()
    }

    override fun onActivityPaused(activity: Activity) = track(activity)

    // The first activity found this way was started before registration. Registration assumed the
    // foreground but couldn't act on it; the foreground's work (the 5-minute refresh among it) runs
    // now.
    private fun track(activity: Activity) {
        val discovered = startedActivities.isEmpty()
        startedActivities += activity
        if (discovered) {
            onForeground()
        }
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityDestroyed(activity: Activity) {
        startedActivities -= activity
        // The recreated instance finished before it started, so nothing shows.
        if (recreatingLastActivity && !activity.isChangingConfigurations && startedActivities.isEmpty()) {
            recreatingLastActivity = false
            onBackground()
        }
    }
}
