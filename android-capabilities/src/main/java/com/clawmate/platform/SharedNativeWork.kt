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
import com.clawmate.platform.gui.PublicWorkflowNodes
import com.clawmate.platform.gui.PublicWorkflowPort
import com.clawmate.platform.display.agentDisplayMetrics
import com.clawmate.platform.display.detailedAgentDisplayMetrics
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
        val session = guiTask as? com.clawmate.platform.gui.MikaWorkflowSession
        val adb = guiTask as? AdbCollectionSession
        session?.bindWorkflow(parsed.definition)
        adb?.bindWorkflow(parsed.definition)
        val collection = adb?.collection ?: session?.collection
        if (collection == null && GuiCollectionWorkflow.containsNode(parsed.definition.steps)) {
            return@runBlocking WorkflowRunResult(RunStatus.BLOCKED, "请在任务列表启动界面工作流")
        }
        // The shared ArkTS host owns its workflow files and commits actual summaries.
        val publicPort = if (session != null && collection != null && PublicWorkflowNodes.matches(parsed.definition)) {
            try {
                PublicWorkflowNodes.validate(parsed.definition)
            } catch (invalid: IllegalArgumentException) {
                return@runBlocking collection.results.receipt(WorkflowRunResult(RunStatus.BLOCKED,
                    invalid.message ?: "公开采集图配置有误"))
            }
            val nodes = PublicWorkflowNodes(parsed.definition.steps)
            PublicWorkflowPort(nodes, session, this) { session.runPublic(parsed.definition, nodes) }
        } else null
        val extended = guiTask != null || parsed.definition.steps.any(::containsWaitOperation)
        val result = try {
            val graph = WorkflowRunnerImpl(modelTool = modelTool, guiTask = publicPort ?: guiTask,
                maxTotalSteps = if (collection?.namedChat == true) 510 else 200,
                maxMillis = if (extended) 660_000 else 60_000,
                parallelWechatHistory = adb?.parallelHistory == true || session?.parallelHistory == true).run(parsed.definition)
            if (publicPort != null) return@runBlocking requireNotNull(collection).results.receipt(publicPort.receipt(graph))
            graph
        } finally {
            publicPort?.close()
        }
        if (collection == null) result else {
            val packageName = adb?.packageName ?: session?.packageName.orEmpty()
            val appName = adb?.appName ?: session?.appName.orEmpty()
            val history = collection.historyReceipt(result)
            val keepVerified = result.status == RunStatus.FAILED && (result.hasSummaryReadFailure ||
                history != null && listOf("时限", "超时", "上限", "budget", "size limit", "timeout")
                    .any { result.message.contains(it, ignoreCase = true) })
            if ((result.status == RunStatus.SUCCESS || keepVerified && result.resultSummary.isNotBlank()) &&
                (result.resultSummary.isNotBlank() || collection.isNamedChatResult(packageName, result) ||
                    collection.results.autoSave && packageName == "com.tencent.mm") && !collection.savedRecord &&
                packageName.isNotEmpty()) {
                val approved = collection.saveSummary(packageName, appName, result, history)
                if (!approved) return@runBlocking result.copy(status = RunStatus.CANCELLED, message = "已取消保存", resultSummary = "", summaryEntries = emptyList())
            }
            collection.results.receipt(result.copy(message = history?.message ?: result.message, collectionModelRequests = collection.requests.get()))
        }
    }

    private fun containsWaitOperation(step: WorkflowStep): Boolean =
        (step.type == "gui_task" && step.action == "gui_operation" && step.raw["operation_mode"] == JsonPrimitive("wait")) ||
            (step.steps + step.thenSteps + step.elseSteps).any(::containsWaitOperation)
}
