package com.appactor.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.RestrictTo
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.core.view.WindowInsetsControllerCompat
import com.appactor.screens.NavigationAction
import com.appactor.screens.NavigationStateMachine

/** Non-exported host Activity for presented AppActor flows. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public open class AppActorScreenActivity : ComponentActivity() {
    private var session: ScreenPresentationSession? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val presentationId = intent?.getStringExtra(AppActorUI.EXTRA_PRESENTATION_ID)
        val resolvedSession = presentationId?.let(ScreenPresentationSessionRegistry::get)
        if (resolvedSession == null || resolvedSession.isDismissed) {
            finish()
            return
        }
        session = resolvedSession

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val active = session ?: return finish()
                    if (active.isStoreBusy) return
                    active.applyNavigationAction(NavigationAction(type = "back"))
                }
            },
        )

        setContent {
            val activeSession = resolvedSession
            val isDark = activeSession.isDarkOverride ?: isSystemInDarkTheme()
            val activeScreenId = NavigationStateMachine.activeScreenOf(activeSession.navigationState)
            val activeScreen = activeScreenId?.let(activeSession.flow::screenById)
            val statusBarStyle = activeScreen?.statusBarStyle

            SideEffect {
                val controller = WindowInsetsControllerCompat(window, window.decorView)
                val lightIcons = when (statusBarStyle) {
                    "light" -> true
                    "dark" -> false
                    else -> isDark
                }
                controller.isAppearanceLightStatusBars = !lightIcons
                controller.isAppearanceLightNavigationBars = !isDark
            }

            LaunchedEffect(activeSession.isDismissed) {
                if (activeSession.isDismissed && !isFinishing) {
                    finish()
                }
            }

            AppActorUI.AppActorScreenHost(session = activeSession)
        }
    }

    override fun onStart() {
        super.onStart()
        session?.attachHostActivity(this)
        session?.setLifecycleState(visible = true, backgrounded = false, covered = true)
    }

    override fun onResume() {
        super.onResume()
        session?.attachHostActivity(this)
        session?.setLifecycleState(visible = true, backgrounded = false, covered = false)
    }

    override fun onPause() {
        session?.setLifecycleState(visible = true, backgrounded = false, covered = true)
        super.onPause()
    }

    override fun onStop() {
        session?.setLifecycleState(visible = false, backgrounded = true, covered = true)
        super.onStop()
    }

    override fun onDestroy() {
        val active = session
        active?.detachHostActivity(this)
        if (active != null && isFinishing && !isChangingConfigurations) {
            if (active.hasCommittedImpression) {
                active.dismiss()
            } else {
                active.cancelIfUnexposed()
            }
        }
        session = null
        super.onDestroy()
    }
}

/** A sheet with no underlying flow screen must show the presenting app through the scrim. */
internal class AppActorSheetActivity : AppActorScreenActivity()
