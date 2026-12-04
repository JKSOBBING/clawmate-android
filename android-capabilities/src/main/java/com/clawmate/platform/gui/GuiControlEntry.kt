package com.clawmate.platform.gui

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.res.Configuration
import android.os.Build
import android.provider.Settings
import com.clawmate.app.task.model.WorkflowDefinition
import com.clawmate.app.task.model.WorkflowStep
import com.clawmate.app.task.runner.RunStatus
import com.clawmate.app.task.runner.WorkflowModelTool
import com.clawmate.app.task.runner.WorkflowRunResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Resolves launchers locally and handles grants in the foreground. */
object GuiControlEntry {
    private fun controlDialog(activity: Activity): AlertDialog.Builder {
        return AlertDialog.Builder(activity, com.clawmate.platform.R.style.ClawMateDialog)
    }

    internal suspend fun runWorkflow(activity: Activity, definition: WorkflowDefinition, model: WorkflowModelTool,
        destination: String, collection: VirtualWorkflowCollection, nodes: PublicWorkflowNodes,
    ): WorkflowRunResult {
        val steps = definition.steps
        if (XhsGuiWorkflow.matches(definition) || steps.any { it.action == XhsGuiWorkflow.ACTION }) {
            return runXhsWorkflow(activity, definition, model, destination, collection, nodes)
        }
        if (steps.any { it.type == WeiboGuiWorkflow.TYPE && it.action?.startsWith("weibo_") == true }) {
            return runWeiboWorkflow(activity, steps, collection, nodes)
        }
        return WorkflowRunResult(RunStatus.BLOCKED, "无法识别公开采集节点")
    }

    internal fun launchers(activity: Activity, target: String? = null): List<ResolveInfo> {
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(target)
        return activity.packageManager.queryIntentActivities(query, 0).filter {
            it.activityInfo.packageName != activity.packageName && it.activityInfo.enabled && it.activityInfo.exported
        }
    }

    fun collectionApps(activity: Activity): String {
        foreground(activity)
        val pm = activity.packageManager
        val apps = launchers(activity).distinctBy { it.activityInfo.packageName }
            .map { it.loadLabel(pm).toString().take(60) to it.activityInfo.packageName }
            .sortedBy { it.first }.take(200)
        return JSONArray(apps.map { (label, target) ->
            JSONObject().put("label", label).put("packageName", target)
        }).toString()
    }

    internal fun foreground(activity:Activity) {
        check(!activity.isFinishing && !activity.isDestroyed && activity.hasWindowFocus() && !activity.getSystemService(KeyguardManager::class.java).isKeyguardLocked) { "请返回前台并解锁后操作" }
    }
    fun settings(activity:Activity) {
        foreground(activity)
        if(Build.VERSION.SDK_INT<34){controlDialog(activity).setMessage("跨应用窗口截图需要Android 14及以上；不必开启无障碍权限。").setPositiveButton("知道了",null).show();return}
        controlDialog(activity).setTitle("开启界面控制权限？")
            .setMessage("Android 无障碍权限用于读取任务指定的应用窗口、执行已确认的手势，以及在你启动自动配对后读取系统配对窗口。已授权的云模型可能接收任务窗口的文字或图片。本功能需要 Android 14 及以上，可在系统设置中关闭。")
            .setNegativeButton("取消",null).setPositiveButton("去系统设置"){_,_->
                activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }.show()
    }
    fun open(activity:Activity, collectOnly:Boolean=false) {
        foreground(activity)
        if(Build.VERSION.SDK_INT<34){controlDialog(activity).setMessage("跨应用窗口截图需要Android 14及以上；仍可使用本应用截图与规划。").setPositiveButton("知道了",null).show();return}
        if(GuiControlService.connected==null){controlDialog(activity).setTitle("尚未启用界面控制")
            .setMessage("请先进入 Android 无障碍设置，开启「ClawMate 界面控制」。")
            .setPositiveButton("知道了",null).show();return}
        val apps=launchers(activity)
            .distinctBy { it.activityInfo.packageName }.sortedBy { it.loadLabel(activity.packageManager).toString() }
        if(apps.isEmpty()){controlDialog(activity).setMessage("没有可选择的启动应用").setPositiveButton("知道了",null).show();return}
        val labels=apps.map{it.loadLabel(activity.packageManager).toString().take(60)+"\n"+it.activityInfo.packageName}.toTypedArray()
        controlDialog(activity).setTitle(if (collectOnly) "选择要采集的应用" else "选择本次要控制的应用").setItems(labels){_,index->
            val selected=apps[index];val label=selected.loadLabel(activity.packageManager).toString();val pkg=selected.activityInfo.packageName
            val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(ComponentName(pkg, selected.activityInfo.name))
            val task = if (collectOnly) GuiControlTask.ManualCollection else GuiControlTask.ManualControl
            beginAfterConfirmation(activity, GuiControlRequest(label, launch, task))
        }.setNegativeButton("取消",null).show()
    }

    private suspend fun runWeiboWorkflow(activity: Activity, steps: List<WorkflowStep>, collection: VirtualWorkflowCollection, nodes: PublicWorkflowNodes): WorkflowRunResult {
        val limit = try {
            WeiboGuiWorkflow.validate(steps)
        } catch (failure: IllegalArgumentException) {
            return WorkflowRunResult(RunStatus.BLOCKED, failure.message ?: "微博采集图配置有误")
        }
        val run = WeiboGuiRun(steps, limit, collection, nodes)
        return MikaPhoneEntry.runPublicAction(activity, "采集微博热搜榜", PublicWorkflowAction.Board(run))
    }

    private suspend fun runXhsWorkflow(activity: Activity, definition: WorkflowDefinition, model: WorkflowModelTool,
        destination: String, collection: VirtualWorkflowCollection, nodes: PublicWorkflowNodes,
    ): WorkflowRunResult {
        val search = try { XhsGuiWorkflow.plan(definition) }
        catch (failure: IllegalArgumentException) {
            return WorkflowRunResult(RunStatus.BLOCKED, failure.message ?: "小红书 AI 采集配置有误")
        }
        val local = search.prompt == XhsGuiWorkflow.DEFAULT_PROMPT
        if (!local && destination.isBlank()) return WorkflowRunResult(RunStatus.BLOCKED, "自定义笔记采集需要配置 Decider，请从任务卡运行")
        val run = XhsGuiRun(search, model, collection, nodes)
        val result = MikaPhoneEntry.runPublicAction(activity, "在小红书搜索「${search.keyword}」。${search.prompt}",
            PublicWorkflowAction.Notes(run, search.keyword))
        run.finish(result.status, result.message)
        return run.result.await()
    }

    private fun beginAfterConfirmation(activity: Activity, request: GuiControlRequest) {
        activity.window.decorView.postDelayed({
            val onError: (Exception) -> Unit = {
                if (!activity.isFinishing && !activity.isDestroyed && activity.hasWindowFocus()) {
                    AlertDialog.Builder(activity, com.clawmate.platform.R.style.ClawMateDialog).setMessage(it.message ?: "无法开启会话")
                        .setPositiveButton("知道了", null).show()
                }
            }
            val service = GuiControlService.connected
            if (service == null) onError(IllegalStateException("无障碍服务已断开"))
            else service.startManual(request, { foreground(activity) }, onError)
        }, 250)
    }

    fun floatingGroups(context: android.content.Context): String {
        val groups = GuiCollectionHistory.read(context).filter { it.floating != null }
            .groupBy { it.floating!!.scene to it.sourcePackage }
        val result = org.json.JSONArray()
        for ((key, group) in groups) {
            val latest = group.first()
            result.put(org.json.JSONObject().put("scene", key.first).put("pkg", key.second).put("label", latest.displaySourceLabel)
                .put("count", group.size).put("summary", latest.summary).put("capturedAt", latest.capturedAt))
        }
        return result.toString()
    }

    fun showCollections(activity: Activity, scene: Int? = null, pkg: String = "", onDeleted: () -> Unit = {}) {
        foreground(activity)
        runCatching { GuiCollectionHistory.show(activity, scene, pkg, onDeleted) }.onFailure {
            AlertDialog.Builder(activity, com.clawmate.platform.R.style.ClawMateDialog).setMessage("无法读取本机采集记录，请稍后重试。")
                .setPositiveButton("知道了", null).show()
        }
    }
}
