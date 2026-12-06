package com.clawmate.platform

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import com.clawmate.app.image.AndroidChatImagePreparer
import com.clawmate.app.image.PreparedChatImage
import com.clawmate.app.task.json.WorkflowEditValidator
import com.clawmate.app.task.json.WorkflowJsonParser
import com.clawmate.app.task.model.WorkflowStep
import com.clawmate.app.task.runner.RunStatus
import com.clawmate.app.task.runner.WorkflowRunnerImpl
import com.clawmate.app.task.runner.WorkflowRunResult
import com.clawmate.app.task.runner.WorkflowModelTool
import com.clawmate.platform.gui.AdbCollectionSession
import com.clawmate.platform.gui.GuiCollectionWorkflow
import com.clawmate.platform.display.agentDisplayMetrics
import com.clawmate.platform.display.detailedAgentDisplayMetrics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put

/** Blocking entry points for the bounded background bridge, never the UI thread. */
object SharedNativeWork {
    fun workflowDisplayProfiles(context: Context): String {
        val metrics = agentDisplayMetrics(context.getSystemService(DisplayManager::class.java))
        fun viewport(display: DisplayMetrics) = buildJsonObject {
            put("width", display.widthPixels)
            put("height", display.heightPixels)
            put("densityDpi", display.densityDpi)
        }
        return buildJsonObject {
            put("standard", viewport(metrics))
            put("detailed", viewport(detailedAgentDisplayMetrics(metrics)))
        }.toString()
    }

    fun prepareImages(context: Context, uris: List<String>): List<PreparedChatImage> = runBlocking {
        require(uris.size in 1..4) { "每次最多发送4张图片" }
        uris.map { AndroidChatImagePreparer(context).prepare(it) }
    }

    fun runWorkflow(raw: String, modelTool: WorkflowModelTool? = null,
        guiTask: com.clawmate.app.task.runner.WorkflowGuiTask? = null,
    ): WorkflowRunResult = runBlocking {
        require(WorkflowEditValidator.error(raw) == null) { WorkflowEditValidator.error(raw) ?: "工作流无效" }
        val parsed = WorkflowJsonParser.parse(raw) as? WorkflowJsonParser.Result.Ok
            ?: error("无法解析工作流")
        val adb = guiTask as? AdbCollectionSession
        val collection = adb?.collection
        if (guiTask == null && GuiCollectionWorkflow.containsNode(parsed.definition.steps)) {
            return@runBlocking WorkflowRunResult(RunStatus.BLOCKED, "请在任务列表启动界面工作流")
        }
        // The shared ArkTS host owns its workflow files and commits actual summaries.
        val extended = guiTask != null || parsed.definition.steps.any(::containsWaitOperation)
        val result = try {
            coroutineScope {
                adb?.bindWorkflow(parsed.definition, coroutineContext.job)
                WorkflowRunnerImpl(modelTool = modelTool, guiTask = guiTask,
                    maxTotalSteps = if (guiTask != null) 510 else 200,
                    maxMillis = if (extended) 660_000 else 60_000).run(parsed.definition)
            }
        } catch (_: CancellationException) {
            coroutineContext.ensureActive()
            WorkflowRunResult(RunStatus.CANCELLED, "用户取消采集")
        }
        if (collection == null) result else {
            collection.results.receipt(result.copy(collectionModelRequests = collection.requests.get()))
        }
    }

    private fun containsWaitOperation(step: WorkflowStep): Boolean =
        (step.type == "gui_task" && step.action == "gui_operation" && step.raw["operation_mode"] == JsonPrimitive("wait")) ||
            (step.steps + step.thenSteps + step.elseSteps).any(::containsWaitOperation)
}
