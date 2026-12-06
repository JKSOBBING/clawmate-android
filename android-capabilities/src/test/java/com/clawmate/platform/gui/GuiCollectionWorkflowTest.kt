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
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class GuiCollectionWorkflowTest {
    @Test fun continuingAfterFailedChatNavigationStillChecksTheNamedContactBeforeCapture() = runBlocking {
        val graph = """{"steps":[{"id":1,"type":"gui_task","task_description":"打开微信"},
            {"id":2,"type":"gui_task","task_description":"搜索${'$'}{context.contact_name}，进入聊天界面","on_error":"continue"},
            {"id":3,"type":"gui_action","action":"screenshot"},
            {"id":4,"type":"tool","tool_name":"vlm_qa","inputs":{"image":"${'$'}{steps.3.output.image_b64}","question":"读取可见消息"}}],
            "context":{"contact_name":"文件传输助手"}}"""
        val definition = (WorkflowJsonParser.parse(graph) as WorkflowJsonParser.Result.Ok).definition
        val target = WechatCaptureTarget(definition.context.getValue("contact_name").jsonPrimitive.content)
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

    @Test fun nestedCollectionNodeRequiresThePhoneRunner() {
        val graph = """{"steps":[{"id":1,"type":"loop","times":1,"steps":[
            {"id":1,"type":"gui_task","action":"collection_open_app","package_name":"com.example.notes"},
            {"id":2,"type":"android_accessibility","action":"collection_read_pages","page_limit":3},
            {"id":3,"type":"android_accessibility","action":"collection_preview"}
        ]}]}"""
        assertEquals(RunStatus.BLOCKED, SharedNativeWork.runWorkflow(graph).status)
    }
}
