package com.clawmate.app.task.runner

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal const val GUI_DIAGNOSTICS = "gui_diagnostics"

/**
 * A GUI observation or recovery failure. Keep details to fixed codes, counters,
 * and timings so receipts never collect page text, images, or model responses.
 */
internal class WorkflowStepDiagnosticException(
    code: String,
    message: String,
    details: JsonObject = JsonObject(emptyMap()),
    val needsUser: Boolean = false,
) : IllegalStateException(message) {
    val diagnostics = JsonObject(details + ("code" to JsonPrimitive(code)))

    fun outcome(): StepOutcome = if (needsUser) {
        StepOutcome.NeedsUser(message.orEmpty(), diagnostics)
    } else {
        StepOutcome.Failure(message.orEmpty(), guiDiagnostics = diagnostics)
    }
}
