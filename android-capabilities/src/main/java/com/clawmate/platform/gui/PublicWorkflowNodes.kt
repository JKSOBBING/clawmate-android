package com.clawmate.platform.gui

import com.clawmate.app.task.model.WorkflowDefinition
import com.clawmate.app.task.model.WorkflowStep
import com.clawmate.app.task.runner.RunStatus
import com.clawmate.app.task.runner.StepOutcome
import com.clawmate.app.task.runner.StepResult
import com.clawmate.app.task.runner.WorkflowGuiTask
import com.clawmate.app.task.runner.WorkflowRunResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.JsonObject

/** The graph releases one node at a time. The foreground service owns the approved display and its evidence. */
internal class PublicWorkflowNodes(steps: List<WorkflowStep>) {
    private class Node {
        val admitted = CompletableDeferred<Unit>()
        val recorded = CompletableDeferred<StepResult>()
    }
    private val nodes = steps.associate { it.id to Node() }
    private val last = steps.last().id

    suspend fun awaitAdmission(step: WorkflowStep) = nodes.getValue(step.id).admitted.await()
    fun isAdmitted(step: WorkflowStep): Boolean = nodes.getValue(step.id).admitted.isCompleted
    fun record(receipt: StepResult) { nodes.getValue(receipt.stepId).recorded.complete(receipt) }

    suspend fun dispatch(step: WorkflowStep, execution: Deferred<WorkflowRunResult>): StepOutcome {
        val node = nodes.getValue(step.id)
        check(node.admitted.complete(Unit)) { "公开采集步骤已执行" }
        execution.start()
        // The final step also waits for save/preview and the phone session's cleanup.
        if (step.id != last) {
            val receipt = select<StepResult?> {
                node.recorded.onAwait { it }
                execution.onAwait { result -> result.steps.find { it.stepId == step.id } }
            }
            if (receipt?.status == RunStatus.SUCCESS) return outcome(receipt.status, receipt.note, receipt.output)
        }
        val result = execution.await()
        val receipt = result.steps.find { it.stepId == step.id }
        if (result.status == RunStatus.SUCCESS && receipt == null) return StepOutcome.Failure("公开采集缺少步骤回执")
        return outcome(result.status, result.message, receipt?.output)
    }

    private fun outcome(status: RunStatus, message: String, output: JsonObject?): StepOutcome = when (status) {
        RunStatus.SUCCESS -> StepOutcome.Success(output ?: JsonObject(emptyMap()))
        RunStatus.BLOCKED -> StepOutcome.Unsupported(message)
        RunStatus.NOT_CONFIGURED -> StepOutcome.NotConfigured(message)
        RunStatus.CANCELLED -> StepOutcome.Cancelled(message)
        RunStatus.FAILED -> StepOutcome.Failure(message, output)
    }

    companion object {
        fun validate(definition: WorkflowDefinition) {
            if (XhsGuiWorkflow.matches(definition) || definition.steps.any { it.action == XhsGuiWorkflow.ACTION }) {
                XhsGuiWorkflow.plan(definition)
            } else {
                WeiboGuiWorkflow.validate(definition.steps)
            }
        }

        fun matches(definition: WorkflowDefinition): Boolean = XhsGuiWorkflow.matches(definition) ||
            definition.steps.any { it.type == GuiCollectionWorkflow.TYPE &&
                (it.action == XhsGuiWorkflow.ACTION || it.action?.startsWith("weibo_") == true) }
    }
}

internal class PublicWorkflowPort(
    private val nodes: PublicWorkflowNodes, session: WorkflowGuiTask, scope: CoroutineScope,
    run: suspend () -> WorkflowRunResult,
) : WorkflowGuiTask by session {
    private val execution = scope.async(start = CoroutineStart.LAZY) { run() }

    override suspend fun executeSpecialStep(step: WorkflowStep): StepOutcome = nodes.dispatch(step, execution)

    suspend fun receipt(graph: WorkflowRunResult): WorkflowRunResult {
        if (!execution.isCompleted || execution.isCancelled) return graph
        val actual = execution.await()
        if (graph.status != actual.status) return graph
        val recorded = actual.steps.associateBy { it.stepId }
        return actual.copy(steps = graph.steps.map { recorded[it.stepId] ?: it })
    }

    fun close() { execution.cancel() }
}
