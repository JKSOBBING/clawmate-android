package com.clawmate.platform.gui

import android.content.Intent

/** An app-owned launch with a single target and a known set of collection actions. */
internal class GuiControlRequest(
    val label: String,
    launch: Intent,
    val task: GuiControlTask,
) {
    val launch = Intent(launch)
    val target: String = requireNotNull(this.launch.component?.packageName ?: this.launch.`package`) {
        "手机控制需要指定应用"
    }
    val supportsBackground: Boolean
        get() = task is GuiControlTask.Mika
}

internal sealed interface GuiControlTask {
    data class ManualControl(val remembered: Boolean) : GuiControlTask
    data object ManualCollection : GuiControlTask
    data class Pages(val run: PageGuiRun) : GuiControlTask
    data class Mika(val run: MikaPhoneRun) : GuiControlTask
}

/** Explicit workflow nodes keep their result contracts inside the common phone session. */
internal sealed class PublicWorkflowAction(
    val launch: Intent,
    val result: kotlinx.coroutines.Deferred<com.clawmate.app.task.runner.WorkflowRunResult>,
) {
    class Board(val run: WeiboGuiRun) : PublicWorkflowAction(WeiboGuiWorkflow.launchIntent(), run.result)
    class Notes(val run: XhsGuiRun, keyword: String) : PublicWorkflowAction(XhsGuiWorkflow.launch(keyword), run.result)
}
