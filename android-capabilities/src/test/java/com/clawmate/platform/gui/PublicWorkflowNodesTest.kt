package com.clawmate.platform.gui

import com.clawmate.app.task.json.WorkflowJsonParser
import com.clawmate.app.task.runner.RunStatus
import com.clawmate.app.task.runner.StepResult
import com.clawmate.app.task.runner.WorkflowGuiTask
import com.clawmate.app.task.runner.WorkflowRunResult
import com.clawmate.app.task.runner.WorkflowRunnerImpl
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PublicWorkflowNodesTest {
    private val graph = WorkflowJsonParser.parseOrDefault("""{"steps":[
        {"id":1,"type":"android_accessibility","action":"weibo_open_board"},
        {"id":2,"type":"gui_action","action":"sleep","seconds":1},
        {"id":3,"type":"android_accessibility","action":"weibo_select_hot"},
        {"id":4,"type":"android_accessibility","action":"weibo_read_hot","item_limit":1},
        {"id":5,"type":"android_accessibility","action":"weibo_preview"}
    ]}""")
    private val general = WorkflowGuiTask { _, _, _ -> error("Unexpected general-purpose action") }

    @Test fun runsEachConfiguredNodeOnceAndWaitsForFinalSave() = runBlocking {
        withTimeout(2_000) {
            val nodes = PublicWorkflowNodes(graph.steps)
            val saving = CompletableDeferred<Unit>()
            val saved = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            val port = PublicWorkflowPort(nodes, general, this) {
                val receipts = graph.steps.mapIndexed { index, step ->
                    nodes.awaitAdmission(step)
                    graph.steps.getOrNull(index + 1)?.let { assertFalse(nodes.isAdmitted(it)) }
                    events += step.id
                    StepResult(step.id, step.type, RunStatus.SUCCESS, step.action.orEmpty()).also(nodes::record)
                }
                saving.complete(Unit)
                saved.await()
                WorkflowRunResult(RunStatus.SUCCESS, "saved", receipts, resultSummary = "verified", collectionModelRequests = 2)
            }
            try {
                val result = async { port.receipt(WorkflowRunnerImpl(guiTask = port).run(graph)) }
                saving.await()
                assertFalse(result.isCompleted)
                saved.complete(Unit)
                val actual = result.await()
                assertEquals(graph.steps.map { it.id }, events)
                assertEquals(events, actual.steps.map { it.stepId })
                assertEquals("verified", actual.resultSummary)
                assertEquals(2, actual.collectionModelRequests)
            } finally { port.close() }
        }
    }

    @Test fun stopsServiceWaitingForNextNodeWhenGraphExhaustsBudget() = runBlocking {
        withTimeout(2_000) {
            val nodes = PublicWorkflowNodes(graph.steps)
            val stopped = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            val port = PublicWorkflowPort(nodes, general, this) {
                try {
                    for (step in graph.steps) {
                        nodes.awaitAdmission(step)
                        events += step.id
                        nodes.record(StepResult(step.id, step.type, RunStatus.SUCCESS, "done"))
                    }
                    error("Graph budget should stop the session")
                } finally { stopped.complete(Unit) }
            }
            try {
                assertEquals(RunStatus.FAILED, WorkflowRunnerImpl(guiTask = port, maxTotalSteps = 1).run(graph).status)
            } finally { port.close() }
            stopped.await()
            assertEquals(listOf(graph.steps.first().id), events)
        }
    }

    @Test fun expiresActiveNodeAndCancelsItsPhoneSession() = runBlocking {
        withTimeout(3_000) {
            val nodes = PublicWorkflowNodes(graph.steps)
            val stopped = CompletableDeferred<Unit>()
            val port = PublicWorkflowPort(nodes, general, this) {
                try {
                    nodes.awaitAdmission(graph.steps.first())
                    awaitCancellation()
                } finally { stopped.complete(Unit) }
            }
            try {
                val result = WorkflowRunnerImpl(guiTask = port, maxMillis = 300).run(graph)
                assertEquals(RunStatus.FAILED, result.status)
                assertFalse(nodes.isAdmitted(graph.steps[1]))
            } finally { port.close() }
            stopped.await()
        }
    }

    @Test fun deniedSessionEndsGraphAtFirstNode() = runBlocking {
        withTimeout(2_000) {
            val nodes = PublicWorkflowNodes(graph.steps)
            val port = PublicWorkflowPort(nodes, general, this) { WorkflowRunResult(RunStatus.CANCELLED, "declined") }
            try {
                val actual = port.receipt(WorkflowRunnerImpl(guiTask = port).run(graph))
                assertEquals(RunStatus.CANCELLED, actual.status)
                assertEquals("declined", actual.message)
                assertFalse(nodes.isAdmitted(graph.steps[1]))
            } finally { port.close() }
        }
    }
}
