package com.appactor.screens

import kotlinx.serialization.Serializable

@Serializable
internal enum class NavigationErrorReason(internal val wireValue: String) {
    INVALID_ACTION("invalid_action"),
    MISSING_TARGET("missing_target"),
    EXTERNAL_FLOW("external_flow"),
    INVALID_STACK("invalid_stack"),
    SHEET_ALREADY_OPEN("sheet_already_open"),
    NO_OPEN_SHEET("no_open_sheet"),
    NOT_BOTTOM_SHEET("not_bottom_sheet"),
    TARGET_IS_SHEET("target_is_sheet"),
    UNKNOWN_SCREEN("unknown_screen"),
    UNSUPPORTED_ACTION("unsupported_action"),
    ;

    internal companion object {
        internal fun fromWireValue(value: String): NavigationErrorReason? =
            entries.firstOrNull { it.wireValue == value }
    }
}

@Serializable
internal data class NavigationState(
    internal val stack: List<String>,
    internal val sheet: String? = null,
)

@Serializable
internal data class NavigationAction(
    internal val type: String? = null,
    internal val screen: String? = null,
    internal val flow: String? = null,
    internal val stack: String? = null,
)

internal sealed class NavigationStepResult {
    internal abstract val ok: Boolean
    internal abstract val state: NavigationState

    internal data class Success(
        override val state: NavigationState,
        internal val dismissedFlow: Boolean = false,
    ) : NavigationStepResult() {
        override val ok: Boolean = true
    }

    internal data class Failure(
        override val state: NavigationState,
        internal val reason: NavigationErrorReason,
    ) : NavigationStepResult() {
        override val ok: Boolean = false
    }
}

/**
 * Pure navigation state machine for flow presentations.
 */
internal object NavigationStateMachine {
    private fun freezeState(stack: List<String>, sheet: String?): NavigationState =
        NavigationState(stack = stack.toList(), sheet = sheet)

    /**
     * Creates the initial immutable navigation state for a Flow presentation.
     */
    internal fun createNavigationState(
        entryScreenId: String,
        presentation: String? = null,
        underlyingScreenId: String? = null,
    ): NavigationState {
        require(entryScreenId.isNotEmpty()) {
            "createNavigationState: entryScreenId must be a non-empty string"
        }
        if (presentation == "bottomSheet") {
            val under = if (!underlyingScreenId.isNullOrEmpty() && underlyingScreenId != entryScreenId) {
                listOf(underlyingScreenId)
            } else {
                emptyList()
            }
            return freezeState(under, entryScreenId)
        }
        return freezeState(listOf(entryScreenId), null)
    }

    /**
     * Returns the currently visible screen id: active `sheet` if open, otherwise top of `stack`.
     */
    internal fun activeScreenOf(state: NavigationState): String? =
        state.sheet ?: state.stack.lastOrNull()

    /**
     * Applies one resolved navigation/sheet action against optional flow screen metadata
     * (`screenId -> presentation`, omitting or passing `null` to skip screen-existence checks).
     */
    internal fun stepNavigation(
        state: NavigationState,
        action: NavigationAction?,
        screens: Map<String, String>? = null,
    ): NavigationStepResult {
        val type = action?.type ?: return NavigationStepResult.Failure(state, NavigationErrorReason.INVALID_ACTION)

        return when (type) {
            "navigate" -> stepNavigate(state, action, screens)
            "openSheet" -> stepOpenSheet(state, action, screens)
            "dismissSheet" -> {
                if (state.sheet == null) {
                    NavigationStepResult.Failure(state, NavigationErrorReason.NO_OPEN_SHEET)
                } else {
                    NavigationStepResult.Success(
                        state = freezeState(state.stack, null),
                        dismissedFlow = state.stack.isEmpty(),
                    )
                }
            }
            "back" -> {
                when {
                    state.sheet != null -> NavigationStepResult.Success(
                        state = freezeState(state.stack, null),
                        dismissedFlow = state.stack.isEmpty(),
                    )
                    state.stack.size > 1 -> NavigationStepResult.Success(
                        state = freezeState(state.stack.dropLast(1), null),
                    )
                    else -> NavigationStepResult.Success(
                        state = state,
                        dismissedFlow = true,
                    )
                }
            }
            "close" -> NavigationStepResult.Success(
                state = freezeState(state.stack, null),
                dismissedFlow = true,
            )
            else -> NavigationStepResult.Failure(state, NavigationErrorReason.UNSUPPORTED_ACTION)
        }
    }

    /**
     * Convenience overload using a [ResolvedFlow]'s screen presentation map.
     */
    internal fun stepNavigation(
        state: NavigationState,
        action: NavigationAction?,
        flow: ResolvedFlow,
    ): NavigationStepResult = stepNavigation(state, action, flow.screenPresentations())

    private fun stepNavigate(
        state: NavigationState,
        action: NavigationAction,
        screens: Map<String, String>?,
    ): NavigationStepResult {
        if (action.screen == null && action.flow != null) {
            return NavigationStepResult.Failure(state, NavigationErrorReason.EXTERNAL_FLOW)
        }
        val targetScreen = action.screen
        if (targetScreen.isNullOrEmpty()) {
            return NavigationStepResult.Failure(state, NavigationErrorReason.MISSING_TARGET)
        }
        if (screens != null) {
            val presentation = screens[targetScreen]
                ?: return NavigationStepResult.Failure(state, NavigationErrorReason.UNKNOWN_SCREEN)
            if (presentation == "bottomSheet") {
                return NavigationStepResult.Failure(state, NavigationErrorReason.TARGET_IS_SHEET)
            }
        }
        return when (action.stack ?: "push") {
            "push" -> {
                if (state.sheet != null) {
                    NavigationStepResult.Failure(state, NavigationErrorReason.SHEET_ALREADY_OPEN)
                } else {
                    NavigationStepResult.Success(freezeState(state.stack + targetScreen, null))
                }
            }
            "replace" -> {
                val base = if (state.stack.isNotEmpty()) state.stack.dropLast(1) else emptyList()
                NavigationStepResult.Success(freezeState(base + targetScreen, null))
            }
            "reset" -> NavigationStepResult.Success(freezeState(listOf(targetScreen), null))
            else -> NavigationStepResult.Failure(state, NavigationErrorReason.INVALID_STACK)
        }
    }

    private fun stepOpenSheet(
        state: NavigationState,
        action: NavigationAction,
        screens: Map<String, String>?,
    ): NavigationStepResult {
        if (state.sheet != null) {
            return NavigationStepResult.Failure(state, NavigationErrorReason.SHEET_ALREADY_OPEN)
        }
        val targetScreen = action.screen
        if (targetScreen.isNullOrEmpty()) {
            return NavigationStepResult.Failure(state, NavigationErrorReason.MISSING_TARGET)
        }
        if (screens != null) {
            val presentation = screens[targetScreen]
                ?: return NavigationStepResult.Failure(state, NavigationErrorReason.UNKNOWN_SCREEN)
            if (presentation != "bottomSheet") {
                return NavigationStepResult.Failure(state, NavigationErrorReason.NOT_BOTTOM_SHEET)
            }
        }
        return NavigationStepResult.Success(freezeState(state.stack, targetScreen))
    }
}
