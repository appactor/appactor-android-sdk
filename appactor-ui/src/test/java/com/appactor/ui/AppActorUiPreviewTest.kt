package com.appactor.ui

import android.os.Looper
import androidx.activity.ComponentActivity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppActorUiPreviewTest {

    @Before
    fun setUp() {
        ScreenPresentationSessionRegistry.clearAll()
    }

    @After
    fun tearDown() {
        ScreenPresentationSessionRegistry.clearAll()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
    }

    @Test
    fun `extractPreviewToken parses scheme URLs https URLs fragments raw tokens and rejects invalid input`() {
        assertEquals(
            "tok_abc123",
            AppActorUI.extractPreviewToken("appactor://screen-preview?token=tok_abc123"),
        )
        assertEquals(
            "a+b/c==",
            AppActorUI.extractPreviewToken("https://api.example.com/v1/screens/preview?foo=1&token=a+b%2Fc%3D%3D"),
        )
        assertEquals(
            "tok_frag",
            AppActorUI.extractPreviewToken("appactor://screen-preview#token=tok_frag"),
        )
        assertEquals(
            "tok_second",
            AppActorUI.extractPreviewToken("https://api.example.com/v1/screens/preview?token=%20&token=tok_second"),
        )
        assertEquals(
            "raw_preview_token",
            AppActorUI.extractPreviewToken("  raw_preview_token\n "),
        )
        assertNull(AppActorUI.extractPreviewToken("appactor://screen-preview?other=1"))
        assertNull(AppActorUI.extractPreviewToken("appactor://screen-preview?token="))
        assertNull(AppActorUI.extractPreviewToken("appactor://[malformed"))
        assertNull(AppActorUI.extractPreviewToken("   \n\t  "))
    }

    @Test
    fun `presentPreview fails cleanly on invalid URL without mutating session registry`() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val result = runBlocking {
                AppActorUI.presentPreview(activity, "appactor://screen-preview?noToken=1")
            }
            assertTrue("Expected Failure for invalid preview URL", result is ScreenOperationResult.Failure)
            assertEquals(
                ScreenError.Failed("Invalid preview token or URL."),
                (result as ScreenOperationResult.Failure).error,
            )
            assertNull(Shadows.shadowOf(activity).nextStartedActivity)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
