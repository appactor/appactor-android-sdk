package com.appactor.screens

import java.util.UUID

internal enum class FlowDismissReason(val wireValue: String) {
    USER_DISMISSED("user_dismissed"),
    PURCHASED("purchased"),
    RESTORED("restored"),
    HOST_DISMISSED("host_dismissed"),
}

/** Accessed under the coordinator's presentation lock. Only the committed exposure supplies attribution. */
internal class PresentationFunnel(private val queue: ScreenTelemetryQueue) {
    private data class Visit(val stepId: String, val id: String = UUID.randomUUID().toString())
    private data class Transition(val type: String, val stepId: String, val occurredAt: String)

    private var shown: ScreenTelemetryEvent? = null
    private var active: Visit? = null
    private var covered: Visit? = null
    private val pending = mutableListOf<Transition>()

    fun commit(exposure: ScreenShownExposure, firstStepId: String?) {
        val impression = queue.screenShown(exposure)
        val first = firstStepId?.let { Visit(it) }
        val accepted = if (first == null) {
            queue.enqueue(impression)
        } else {
            queue.enqueue(impression, impression.stepEvent("step_viewed", first, impression.occurredAt))
        }
        if (!accepted) return
        shown = impression
        active = first
        // A tap may have arrived while the first-frame assignment was committing on IO.
        pending.forEach { navigate(it.type, it.stepId, it.occurredAt) }
        pending.clear()
    }

    fun navigate(type: String, stepId: String, occurredAt: String) {
        val impression = shown
        if (impression == null) {
            pending += Transition(type, stepId, occurredAt)
            return
        }
        val previous = active
        val base = covered
        covered = if (type == "openSheet") previous else null
        if (type == "dismissSheet" && base?.stepId == stepId) {
            active = base
            return
        }

        val next = Visit(stepId)
        active = next
        val viewed = impression.stepEvent("step_viewed", next, occurredAt)
        if (previous != null && (type == "navigate" || type == "openSheet")) {
            queue.enqueue(impression.stepEvent("step_completed", previous, occurredAt), viewed, deferDiskWrite = true)
        } else {
            queue.enqueue(viewed, deferDiskWrite = true)
        }
    }

    fun dismiss(reason: FlowDismissReason, occurredAt: String) {
        val impression = shown ?: return
        queue.enqueue(
            impression.copy(
                eventId = UUID.randomUUID().toString(),
                eventType = "flow_dismissed",
                occurredAt = occurredAt,
                stepId = active?.stepId,
                dismissReason = reason.wireValue,
            ),
            deferDiskWrite = true,
        )
    }

    private fun ScreenTelemetryEvent.stepEvent(type: String, visit: Visit, time: String) = copy(
        eventId = UUID.randomUUID().toString(),
        eventType = type,
        occurredAt = time,
        stepId = visit.stepId,
        visitId = visit.id,
    )
}
