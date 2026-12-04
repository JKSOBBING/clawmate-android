package com.clawmate.platform.gui

import com.clawmate.app.task.json.WorkflowJsonParser
import com.clawmate.app.task.model.WorkflowDefinition
import com.clawmate.app.task.model.WorkflowStep

/** Both permission setup and the running session select the same screen adapter from the graph. */
internal enum class WorkflowScreenRoute { ADB, SPECIALIZED }

internal fun workflowScreenRoute(definition: WorkflowDefinition, review: Boolean, directChat: Boolean): WorkflowScreenRoute {
    if (directChat && requestedWechatConversation(definition) != null) return WorkflowScreenRoute.ADB
    if (review || PublicWorkflowNodes.matches(definition)) return WorkflowScreenRoute.SPECIALIZED
    if (visualAccountPackage(definition) != null) return WorkflowScreenRoute.ADB
    fun needsSpecializedReader(step: WorkflowStep): Boolean =
        step.type == GuiCollectionWorkflow.TYPE || step.action in VirtualWorkflowCollection.actions ||
            "ready_resource_id" in step.raw ||
            (step.steps + step.thenSteps + step.elseSteps).any(::needsSpecializedReader)
    return if (definition.steps.any(::needsSpecializedReader)) WorkflowScreenRoute.SPECIALIZED else WorkflowScreenRoute.ADB
}

fun workflowRequiresAccessibility(raw: String, review: Boolean, directChat: Boolean): Boolean {
    require(raw.length <= 256_000) { "工作流配置过长" }
    val definition = (WorkflowJsonParser.parse(raw) as? WorkflowJsonParser.Result.Ok)?.definition
        ?: throw IllegalArgumentException("无法解析工作流")
    return workflowScreenRoute(definition, review, directChat) == WorkflowScreenRoute.SPECIALIZED
}
