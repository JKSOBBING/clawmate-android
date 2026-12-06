package com.clawmate.platform.gui

import com.clawmate.app.task.model.WorkflowStep
import kotlinx.serialization.json.JsonPrimitive

internal object GuiCollectionWorkflow {
    const val TYPE = "android_accessibility"
    const val OPEN = "collection_open_app"
    const val READ = "collection_read_pages"
    const val PREVIEW = "collection_preview"
    const val MODEL_READ = "collection_model_read"

    fun containsNode(steps: List<WorkflowStep>): Boolean = steps.any {
        val screenTask = it.type == "gui_task" &&
            !(it.action == "gui_operation" && it.raw["operation_mode"] == JsonPrimitive("wait"))
        it.type == TYPE || screenTask || (it.type == "gui_action" && it.action != "sleep") ||
            containsNode(it.steps) || containsNode(it.thenSteps) || containsNode(it.elseSteps)
    }
}
