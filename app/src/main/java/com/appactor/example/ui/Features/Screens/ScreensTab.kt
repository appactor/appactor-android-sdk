package com.appactor.example.ui

import android.app.Activity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.unit.dp
import com.appactor.ui.AppActorUI
import com.appactor.ui.ScreenError
import com.appactor.ui.ScreenOperationResult
import kotlinx.coroutines.launch

private enum class ScreensLaunchMode(val label: String) {
    Preview("Preview"),
    Placement("Placement"),
}

@Composable
fun ScreensTab(
    modifier: Modifier,
    activity: Activity,
    configured: Boolean,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    var mode by remember { mutableStateOf(ScreensLaunchMode.Preview) }
    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    val label = if (mode == ScreensLaunchMode.Preview) {
        "Preview token or appactor:// link"
    } else {
        "Placement key"
    }

    ToolingPage(
        modifier = modifier,
        title = "Screens",
        subtitle = "Open an isolated preview link/token or preload and present a placement.",
    ) {
        item {
            ToolingSection(title = "Launch") {
                TabRow(selectedTabIndex = mode.ordinal) {
                    ScreensLaunchMode.entries.forEach { entry ->
                        Tab(
                            selected = mode == entry,
                            onClick = {
                                mode = entry
                                statusMessage = null
                                isError = false
                            },
                            text = { Text(entry.label) },
                        )
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(label) },
                        singleLine = true,
                        enabled = !busy,
                        trailingIcon = {
                            TextButton(
                                onClick = {
                                    val pasted = clipboard.getText()?.text.orEmpty()
                                    if (pasted.isNotBlank()) {
                                        input = pasted.trim()
                                        statusMessage = null
                                        isError = false
                                    }
                                },
                                enabled = !busy,
                            ) {
                                Text("Paste")
                            }
                        },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (mode == ScreensLaunchMode.Placement) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        when (val result = AppActorUI.preloadPlacement(input.trim())) {
                                            is ScreenOperationResult.Success -> {
                                                statusMessage = "Preloaded placement"
                                                isError = false
                                            }
                                            is ScreenOperationResult.Failure -> {
                                                statusMessage = formatScreenError(result.error)
                                                isError = true
                                            }
                                        }
                                        busy = false
                                    }
                                },
                                enabled = configured && !busy && input.isNotBlank(),
                            ) {
                                Text("Preload")
                            }
                        }
                        Button(
                            onClick = {
                                scope.launch {
                                    busy = true
                                    val result = if (mode == ScreensLaunchMode.Preview) {
                                        AppActorUI.presentPreview(activity, input)
                                    } else {
                                        AppActorUI.presentPlacement(activity, input.trim())
                                    }
                                    when (result) {
                                        is ScreenOperationResult.Success -> {
                                            statusMessage = "Opened screen."
                                            isError = false
                                        }
                                        is ScreenOperationResult.Failure -> {
                                            statusMessage = formatScreenError(result.error)
                                            isError = true
                                        }
                                    }
                                    busy = false
                                }
                            },
                            modifier = Modifier.weight(1f),
                            enabled = configured && !busy && input.isNotBlank(),
                        ) {
                            Text(if (busy) "Opening..." else "Open Screen")
                        }
                    }
                }

                statusMessage?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isError) ExamplePalette.Error else ExamplePalette.Success,
                    )
                }
            }
        }
    }
}

private fun formatScreenError(error: ScreenError): String = when (error) {
    ScreenError.NotConfigured -> "SDK is not configured."
    ScreenError.Timeout -> "Request timed out."
    is ScreenError.Skipped -> "Skipped: ${error.reason}"
    ScreenError.AlreadyPresented -> "A screen is already presented."
    ScreenError.NoPresenter -> "Host activity is unavailable."
    is ScreenError.Failed -> error.message
}
