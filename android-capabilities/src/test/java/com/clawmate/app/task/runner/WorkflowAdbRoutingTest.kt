package com.clawmate.app.task.runner

import com.clawmate.app.task.json.WorkflowJsonParser
import com.clawmate.app.task.model.WorkflowDefinition
import com.clawmate.app.task.model.WorkflowStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkflowAdbRoutingTest {
    @Test
    fun bundledCollectionNodesUseOneActionPortInsideLoopsAndBranches() = runBlocking {
        val calls = mutableListOf<Pair<String, String?>>()
        val host = object : WorkflowGuiTask {
            override suspend fun execute(step: WorkflowStep, goal: String, openOnly: Boolean): StepOutcome =
                error("Collection reads and saves must use the collection action port")

            override suspend fun action(step: WorkflowStep): StepOutcome {
                calls += step.id to step.action
                return StepOutcome.Success(buildJsonObject {
                    put("executor", "adb_decider")
                    put("model_requests", 1)
                })
            }
        }
        val definition = parse("""
            {"steps":[{"id":1,"type":"loop","times":2,"steps":[
              {"id":2,"type":"if","condition":{"left":"${'$'}{loop.index}","operator":"==","right":1},
                "then_steps":[
                  {"id":3,"type":"gui_task","action":"collection_open_app"},
                  {"id":4,"type":"android_accessibility","action":"collection_read_pages","item_limit":5},
                  {"id":5,"type":"android_accessibility","action":"collection_preview"}
                ],
                "else_steps":[{"id":6,"type":"android_accessibility","action":"collection_read_pages","item_limit":15}]
              }
            ]}]}
        """.trimIndent())

        val result = WorkflowRunnerImpl(guiTask = host).run(definition)

        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(listOf(
            "3" to "collection_open_app", "4" to "collection_read_pages",
            "5" to "collection_preview", "6" to "collection_read_pages",
        ), calls)
        assertEquals(listOf("1.iter1.2.then.3", "1.iter1.2.then.4", "1.iter1.2.then.5",
            "1.iter2.2.else.6"),
            result.steps.filter { it.output?.get("executor") == JsonPrimitive("adb_decider") }.map { it.stepId })
    }

    @Test
    fun libraryOperationModesKeepTheirExistingExecutionAndTiming() = runBlocking {
        val calls = mutableListOf<String>()
        val host = object : WorkflowGuiTask {
            override suspend fun execute(step: WorkflowStep, goal: String, openOnly: Boolean): StepOutcome {
                calls += "execute:${step.id}:$goal:$openOnly"
                return StepOutcome.Success(buildJsonObject {})
            }

            override fun handlesAction(action: String): Boolean = action == "swipe" || action == "sleep"

            override suspend fun action(step: WorkflowStep): StepOutcome {
                calls += "action:${step.id}:${step.action}:${(step.raw["duration_ms"] as? JsonPrimitive)?.content}"
                return StepOutcome.Success(buildJsonObject {})
            }
        }
        val definition = parse("""
            {"steps":[
              {"id":1,"type":"gui_task","action":"gui_operation","task_description":"打开查询页面"},
              {"id":2,"type":"loop","times":1,"steps":[
                {"id":3,"type":"if","condition":{"left":true,"operator":"==","right":true},"then_steps":[
                  {"id":4,"type":"gui_task","action":"gui_operation","operation_mode":"swipe","direction":"down","duration_ms":720},
                  {"id":5,"type":"gui_task","action":"gui_operation","operation_mode":"wait","seconds":1}
                ]}
              ]}
            ]}
        """.trimIndent())
        val clock = WorkflowRunnerImpl.StepClock { millis -> calls += "sleep:$millis" }

        val result = WorkflowRunnerImpl(guiTask = host, clock = clock).run(definition)

        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(listOf("execute:1:打开查询页面:false", "action:4:swipe:720", "sleep:1000"), calls)
        assertEquals("gui_task", result.steps.single { it.stepId.endsWith(".4") }.type)
    }

    private fun parse(raw: String): WorkflowDefinition {
        val result = WorkflowJsonParser.parse(raw)
        check(result is WorkflowJsonParser.Result.Ok) { "Invalid workflow fixture: $result" }
        return result.definition
    }
}
