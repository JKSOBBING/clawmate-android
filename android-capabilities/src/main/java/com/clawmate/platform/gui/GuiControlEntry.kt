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
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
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
        destination: String, collection: VirtualWorkflowCollection,
    ): WorkflowRunResult {
        val steps = definition.steps
        if (steps.any { it.action == XhsGuiWorkflow.ACTION }) {
            return runXhsWorkflow(activity, steps, model, destination, collection)
        }
        if (steps.any { it.type == WeiboGuiWorkflow.TYPE && it.action?.startsWith("weibo_") == true }) {
            return runWeiboWorkflow(activity, steps, collection)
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
    fun mikaAppAccess(activity: Activity) {
        foreground(activity)
        val access = MikaAppAccess.current(activity)
        val apps = launchers(activity).distinctBy { it.activityInfo.packageName }
            .sortedBy { it.loadLabel(activity.packageManager).toString() }
        val packages = apps.map { it.activityInfo.packageName }
        val labels = apps.map { "${it.loadLabel(activity.packageManager)}\n${it.activityInfo.packageName}" }.toTypedArray()
        val blocked = access.blocked.toMutableSet()
        val dialog = AlertDialog.Builder(activity, com.clawmate.platform.R.style.ClawMateDialog).setTitle("Mika 应用访问 · 勾选禁用")
            .setMultiChoiceItems(labels, BooleanArray(packages.size) { packages[it] in blocked }) { _, index, checked ->
                if (checked) blocked.add(packages[index]) else blocked.remove(packages[index])
            }
            .setNegativeButton("取消", null)
        if (access.available) {
            dialog.setPositiveButton("保存") { _, _ ->
                runCatching { MikaAppAccess.saveBlocked(activity, blocked.toSet()) }.onFailure {
                    android.widget.Toast.makeText(activity, "无法保存 Mika 应用访问规则", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        } else {
            dialog.setTitle("无法读取 Mika 应用访问规则")
        }
        dialog.show()
    }

    fun manualGrants(activity: Activity) {
        foreground(activity)
        val grants = ManualControlGrants(activity)
        val dialog = controlDialog(activity).setTitle("手动控制授权")
        val themed = dialog.context
        val inset = (20 * themed.resources.displayMetrics.density).toInt()
        val layout = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(inset, inset, inset, 0)
        }
        val description = TextView(themed).apply { setPadding(0, inset / 2, 0, inset) }
        fun updateDescription(enabled: Boolean) {
            description.text = if (enabled) "已开启。选择应用后可直接执行浮窗手势。关闭后，仅已单独授权的应用免重复确认。"
                else "已关闭。仅已单独授权的应用免重复确认。开启后，你选择的所有应用都可直接执行浮窗手势。"
        }
        layout.addView(Switch(themed).apply {
            text = "所有手动选择的应用免重复确认"
            minHeight = (48 * themed.resources.displayMetrics.density).toInt()
            switchPadding = inset / 2
            isChecked = grants.allSelected
            setOnCheckedChangeListener { _, checked ->
                grants.setAllSelected(checked)
                updateDescription(checked)
                GuiControlService.connected?.stopRevokedManualSession()
            }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        updateDescription(grants.allSelected)
        layout.addView(description)
        val individual = LinearLayout(themed).apply { orientation = LinearLayout.VERTICAL }
        layout.addView(individual)
        val empty = TextView(themed).apply { text = "暂无单独授权的应用" }
        layout.addView(empty)
        val pm = activity.packageManager
        for (pkg in grants.packages.sorted()) {
            val name = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
            individual.addView(Button(themed).apply {
                text = "撤销 $name 的单独授权\n$pkg"
                isAllCaps = false
                setOnClickListener {
                    grants.setAllowed(pkg, false)
                    GuiControlService.connected?.stopRevokedManualSession()
                    individual.removeView(this)
                    if (individual.childCount == 0) empty.visibility = android.view.View.VISIBLE
                }
            })
        }
        if (individual.childCount > 0) empty.visibility = android.view.View.GONE
        dialog.setView(ScrollView(themed).apply { addView(layout) }).setPositiveButton("完成", null).show()
    }

    fun settings(activity:Activity) {
        foreground(activity)
        if(Build.VERSION.SDK_INT<34){controlDialog(activity).setMessage("跨应用窗口截图需要Android 14及以上；不必开启无障碍权限。").setPositiveButton("知道了",null).show();return}
        controlDialog(activity).setTitle("开启界面控制权限？")
            .setMessage("Android 无障碍权限可读取窗口并发送手势。你可以在「手动控制授权」管理免重复确认的应用。Mika 云端任务在虚拟屏打开指定的应用，可在「Mika 应用访问」中禁用。屏幕文字会交给已授权的云模型，已配置的 Decider 看图工具可能接收窗口图片。本功能需要 Android 14 及以上，可在系统设置中关闭。")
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
            .distinctBy{it.activityInfo.packageName}.sortedBy{it.loadLabel(activity.packageManager).toString()}.take(200)
        if(apps.isEmpty()){controlDialog(activity).setMessage("没有可选择的启动应用").setPositiveButton("知道了",null).show();return}
        val labels=apps.map{it.loadLabel(activity.packageManager).toString().take(60)+"\n"+it.activityInfo.packageName}.toTypedArray()
        controlDialog(activity).setTitle(if (collectOnly) "选择要采集的应用" else "仅允许控制一个应用").setItems(labels){_,index->
            val selected=apps[index];val label=selected.loadLabel(activity.packageManager).toString();val pkg=selected.activityInfo.packageName
            val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(ComponentName(pkg, selected.activityInfo.name))
            if (collectOnly) {
                beginAfterConfirmation(activity, GuiControlRequest(label, launch, GuiControlTask.ManualCollection))
            } else {
                val grants = ManualControlGrants(activity)
                fun start(remembered: Boolean) =
                    beginAfterConfirmation(activity, GuiControlRequest(label, launch, GuiControlTask.ManualControl(remembered)))
                if (grants.allows(pkg)) {
                    start(true)
                } else {
                    controlDialog(activity).setTitle("允许手动控制「$label」？")
                        .setMessage("$pkg\n\n「仅本次」逐次确认手势，最长 120 秒、最多 20 次。选择「始终允许」后，你从浮窗发起的手势直接执行，再次选择此应用也可直接开始。可在「手动控制授权」中撤销。锁屏、离开目标应用或点停止均会结束本次控制。")
                        .setNegativeButton("取消", null).setNeutralButton("仅本次") { _, _ -> start(false) }
                        .setPositiveButton("始终允许") { _, _ -> grants.setAllowed(pkg, true); start(true) }
                        .show()
                }
            }
        }.setNegativeButton("取消",null).show()
    }

    private suspend fun runWeiboWorkflow(activity: Activity, steps: List<WorkflowStep>, collection: VirtualWorkflowCollection): WorkflowRunResult {
        val limit = try {
            WeiboGuiWorkflow.validate(steps)
        } catch (failure: IllegalArgumentException) {
            return WorkflowRunResult(RunStatus.BLOCKED, failure.message ?: "微博采集图配置有误")
        }
        val run = WeiboGuiRun(steps, limit, collection)
        return MikaPhoneEntry.runPublicAction(activity, "采集微博热搜榜", PublicWorkflowAction.Board(run))
    }

    private suspend fun runXhsWorkflow(activity: Activity, steps: List<WorkflowStep>, model: WorkflowModelTool,
        destination: String, collection: VirtualWorkflowCollection,
    ): WorkflowRunResult {
        val (keyword, task) = try { XhsGuiWorkflow.validate(steps) }
        catch (failure: IllegalArgumentException) {
            return WorkflowRunResult(RunStatus.BLOCKED, failure.message ?: "小红书 AI 采集配置有误")
        }
        val local = task == XhsGuiWorkflow.DEFAULT_PROMPT
        if (!local && destination.isBlank()) return WorkflowRunResult(RunStatus.BLOCKED, "自定义笔记采集需要配置 Decider，请从任务卡运行")
        val run = XhsGuiRun(steps.single(), keyword, task, model, collection)
        return MikaPhoneEntry.runPublicAction(activity, "在小红书搜索「$keyword」。$task", PublicWorkflowAction.Notes(run, keyword))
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
            result.put(org.json.JSONObject().put("scene", key.first).put("pkg", key.second).put("label", latest.sourceLabel)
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
