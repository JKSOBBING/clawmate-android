package com.clawmate.platform.gui

import com.clawmate.app.task.json.WorkflowJsonParser
import com.clawmate.app.task.model.WorkflowStep
import com.clawmate.app.task.runner.RunStatus
import com.clawmate.app.task.runner.StepOutcome
import com.clawmate.app.task.runner.WorkflowGuiTask
import com.clawmate.app.task.runner.WorkflowModelTool
import com.clawmate.app.task.runner.WorkflowRunnerImpl
import com.clawmate.platform.SharedNativeWork
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class GuiCollectionWorkflowTest {
    @Test fun copiedNamedChatStepsBindTheContactBeforeRunning() {
        val raw = """{"steps":[{"id":1,"type":"gui_task","task_description":"打开微信"},
            {"id":2,"type":"gui_task","task_description":"搜索${'$'}{context.contact_name}，进入聊天界面"}],
            "context":{"contact_name":"文件传输助手"}}"""
        fun contact(json: String) =
            requestedWechatConversation((WorkflowJsonParser.parse(json) as WorkflowJsonParser.Result.Ok).definition)
        assertEquals("文件传输助手", contact(raw))
        assertThrows(IllegalArgumentException::class.java) { contact(raw.replace("文件传输助手", "")) }
        assertEquals(null, contact(raw.replace("打开微信", "打开其它应用")))
    }

    @Test fun continuingAfterFailedChatNavigationStillChecksTheNamedContactBeforeCapture() = runBlocking {
        val graph = """{"steps":[{"id":1,"type":"gui_task","task_description":"打开微信"},
            {"id":2,"type":"gui_task","task_description":"搜索${'$'}{context.contact_name}，进入聊天界面","on_error":"continue"},
            {"id":3,"type":"gui_action","action":"screenshot"},
            {"id":4,"type":"tool","tool_name":"vlm_qa","inputs":{"image":"${'$'}{steps.3.output.image_b64}","question":"读取可见消息"}}],
            "context":{"contact_name":"文件传输助手"}}"""
        val definition = (WorkflowJsonParser.parse(graph) as WorkflowJsonParser.Result.Ok).definition
        val target = WechatCaptureTarget(requestedWechatConversation(definition))
        var captured = 0
        val checked = mutableListOf<String>()
        val phone = object : WorkflowGuiTask {
            override suspend fun execute(step: WorkflowStep, goal: String, openOnly: Boolean) =
                if (openOnly) StepOutcome.Success(buildJsonObject {}) else StepOutcome.Failure("未找到指定聊天")
            override suspend fun action(step: WorkflowStep): StepOutcome {
                try {
                    target.requirePage { expected ->
                        checked += expected
                        check(expected == "其他会话") { "当前居中标题不匹配" }
                    }
                } catch (failure: IllegalStateException) {
                    return StepOutcome.Failure(failure.message.orEmpty())
                }
                captured++
                return StepOutcome.Success(buildJsonObject {})
            }
        }
        val result = WorkflowRunnerImpl(guiTask = phone, modelTool = WorkflowModelTool { error("不能发送错误会话的图片") }).run(definition)
        assertEquals(RunStatus.FAILED, result.status)
        assertEquals(listOf("1", "2", "3"), result.steps.map { it.stepId })
        assertEquals(listOf("文件传输助手"), checked)
        assertEquals(0, captured)
    }

    private val raw = """
        {
          "context": {"contact_name":"测试联系人"},
          "steps": [
            {"id":1,"type":"android_accessibility","action":"collection_open_app","package_name":"com.tencent.mm",
             "task_description":"请打开指定联系人的聊天"},
            {"id":2,"type":"android_accessibility","action":"collection_read_pages","page_limit":3,"direction":"up"},
            {"id":3,"type":"android_accessibility","action":"collection_preview"}
          ]
        }
    """.trimIndent()

    private fun validate(json: String) = GuiCollectionWorkflow.validate(WorkflowJsonParser.parseOrDefault(json))

    @Test fun editedGraphRequiresPhoneSessionAndPreservesScopeAndReceipt() {
        val batch = SharedNativeWork.runWorkflow(raw)
        assertEquals(RunStatus.BLOCKED, batch.status)
        val result = runBlocking {
            val plan = validate(raw)
            assertEquals("com.tencent.mm", plan.target)
            assertEquals("请打开指定联系人的聊天\n请核对联系人：测试联系人", plan.instructions)
            assertEquals(3, plan.pages)
            assertEquals(CollectionDirection.UP, plan.direction)
            val run = PageGuiRun(plan)
            run.advance(plan.read, "opened")
            run.readyToPreview("read")
            run.finish(RunStatus.SUCCESS, "saved")
            run.finish(RunStatus.CANCELLED, "late stop")
            run.result.await()
        }
        assertEquals(RunStatus.SUCCESS, result.status)
        assertEquals(listOf("1", "2", "3"), result.steps.map { it.stepId })
        assertEquals("", result.resultSummary)
    }

    @Test fun harmonyGuiNodesKeepTheUserPromptAndUseTheInteractiveModelPath() {
        val graph = """{"steps":[
            {"id":1,"type":"gui_task","action":"collection_open_app","package_name":"com.example.notes"},
            {"id":2,"type":"gui_task","action":"collection_model_read","task_description":"保留标题\n最多五条","page_limit":2}
        ]}"""
        assertEquals(RunStatus.BLOCKED, SharedNativeWork.runWorkflow(graph).status)
        val plan = validate(graph)
        assertEquals("保留标题\n最多五条", plan.prompt)
        assertEquals(2, plan.pages)
        assertEquals(null, plan.preview)
        assertThrows(IllegalArgumentException::class.java) { validate(graph.replace("保留标题\\n最多五条", "")) }
    }

    @Test fun screenRepliesCannotIntroduceAnActionOrContinueBeyondThePageLimit() {
        val request = GuiScreenModel.request("提取标题", "jpeg", 3, 1, false)
        assertEquals("screen_collection", request.mode)
        assertEquals("jpeg", request.image)
        assertEquals(listOf("标题"), GuiScreenModel.decision("""{"action":"finish","lines":[" 标题 ","标题"]}""", false).lines)
        assertThrows(IllegalArgumentException::class.java) {
            GuiScreenModel.decision("""{"action":"continue","lines":[]}""", false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            GuiScreenModel.decision("""{"action":"finish","lines":[],"x":42}""", true)
        }
    }

    @Test fun rejectsUnsafeFieldsAndRequiresASeparatePreviewNode() {
        for (invalid in listOf(
            raw.replace("com.tencent.mm", "https://invalid.example"),
            raw.replace(""""page_limit":3""", """"page_limit":"3""""),
            raw.replace(""""page_limit":3""", """"page_limit":4"""),
            raw.replace(""""direction":"up"""", """"direction":"left""""),
            raw.replace(""""page_limit":3""", """"page_limit":3,"package_name":"com.other.app""""),
            raw.replace("collection_preview", "collection_read_pages"),
        )) {
            assertThrows(IllegalArgumentException::class.java) { validate(invalid) }
        }
    }

    @Test fun cancellationWhileWaitingForThePageDoesNotCompleteTheReadOrPreview() = runBlocking {
        val plan = validate(raw)
        val run = PageGuiRun(plan)
        run.advance(plan.read, "opened")
        run.finish(RunStatus.CANCELLED, "cancelled")
        assertEquals(listOf(RunStatus.SUCCESS, RunStatus.CANCELLED), run.result.await().steps.map { it.status })
    }
}
