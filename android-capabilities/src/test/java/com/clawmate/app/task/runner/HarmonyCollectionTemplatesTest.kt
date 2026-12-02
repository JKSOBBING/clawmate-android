package com.clawmate.app.task.runner

import com.clawmate.app.task.json.WorkflowJsonParser
import com.clawmate.app.task.model.WorkflowDefinition
import com.clawmate.app.task.model.WorkflowStep
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HarmonyCollectionTemplatesTest {
    private fun workflow(id: String): WorkflowDefinition {
        val config = "entry/src/main/resources/rawfile/workflows/configs/default_$id.json"
        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, config) }.first { it.isFile }
        return (WorkflowJsonParser.parse(file.readText()) as WorkflowJsonParser.Result.Ok).definition
    }

    private class Phone(val failStep: String? = null) : WorkflowGuiTask {
        val goals = mutableListOf<Pair<String, Boolean>>()
        val actions = mutableListOf<String>()
        override suspend fun execute(step: WorkflowStep, goal: String, openOnly: Boolean): StepOutcome {
            goals += goal to openOnly
            return if (step.id == failStep) StepOutcome.Failure("目标页未到达") else StepOutcome.Success(buildJsonObject {})
        }
        override suspend fun action(step: WorkflowStep): StepOutcome {
            return when (step.action) {
                "screenshot" -> {
                    val file = step.raw.getValue("file_name").jsonPrimitive.content
                    actions += file
                    StepOutcome.Success(buildJsonObject { put("image_path", file) })
                }
                "swipe_with_coords" -> {
                    actions += "swipe"
                    StepOutcome.Success(buildJsonObject {})
                }
                else -> error("Unexpected action ${step.action}")
            }
        }
    }

    @Test fun ordersHistoryAndHotSearchExecuteTheAuthoredNavigationBeforeReadingTheirScreenshot() = runBlocking {
        val ids = listOf("alipay_bill", "bilibili_history", "ctrip_order", "dianping_order", "ele_order",
            "meituan_order", "tencent_video_history", "xiaohongshu_history", "weibo_hot_search")
        for (id in ids) {
            val graph = workflow(id)
            val gui = graph.steps.filter { it.type == "gui_task" }
            assertEquals(id, if (id == "weibo_hot_search") 3 else 2, gui.size)
            val shot = graph.steps.single { it.action == "screenshot" }.raw.getValue("file_name").jsonPrimitive.content
            val question = graph.steps.last().raw.getValue("inputs").jsonObject.getValue("question").jsonPrimitive.content
            val phone = Phone()
            val reads = mutableListOf<WorkflowModelRequest>()
            val result = WorkflowRunnerImpl(guiTask = phone, modelTool = WorkflowModelTool { request ->
                reads += request
                "fixture summary for ${request.image}"
            }).run(graph)
            assertEquals(id, RunStatus.SUCCESS, result.status)
            assertEquals(id, gui.mapIndexed { i, step -> step.taskDescription to (i == 0) }, phone.goals)
            assertEquals(id, listOf(shot), phone.actions)
            assertEquals(id, question, reads.single().question)
            assertEquals(id, shot, reads.single().image)
            assertEquals(id, "fixture summary for $shot", result.resultSummary)

            val blocked = Phone(gui.last().id)
            val failed = WorkflowRunnerImpl(guiTask = blocked, modelTool = WorkflowModelTool { error("unexpected read") }).run(graph)
            assertEquals(id, RunStatus.FAILED, failed.status)
            assertTrue(id, blocked.actions.isEmpty() && failed.resultSummary.isEmpty())
        }
    }

    @Test fun recentWechatUsesFiveScreensAndFourSwipesAndRetainsEarlierDateLabels() = runBlocking {
        val graph = workflow("weixin_chat").copy(context = buildJsonObject { put("contact_name", "测试会话") })
        val phone = Phone()
        val questions = mutableListOf<WorkflowModelRequest>()
        val result = WorkflowRunnerImpl(clock = WorkflowRunnerImpl.StepClock { }, guiTask = phone, modelTool = WorkflowModelTool { request ->
            questions += request
            "时间原文：昨天｜原文：${request.image}"
        }).run(graph)
        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(listOf("打开微信" to true, "搜索测试会话，进入聊天界面" to false), phone.goals)
        val shots = (1..5).map { "chat_$it.jpg" }
        assertEquals(shots.flatMapIndexed { i, shot -> if (i == shots.lastIndex) listOf(shot) else listOf(shot, "swipe") }, phone.actions)
        assertEquals(shots, questions.map { it.image })
        val template = graph.steps[2].steps[1].raw.getValue("inputs").jsonObject.getValue("question").jsonPrimitive.content
        questions.forEachIndexed { i, request ->
            assertEquals(template.replace("\${loop.index}", (i + 1).toString()).replace("\${context.contact_name}", "测试会话"), request.question)
            assertTrue(request.captureOnly && request.schema == null)
        }
        assertEquals(shots.map { "时间原文：昨天｜原文：$it" }, result.summaryEntries.map { it.text })
    }
}
