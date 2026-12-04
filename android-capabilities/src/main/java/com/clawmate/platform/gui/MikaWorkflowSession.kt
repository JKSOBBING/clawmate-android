package com.clawmate.platform.gui

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import com.clawmate.platform.display.WirelessDisplayPairing
import com.clawmate.app.task.model.WorkflowDefinition
import com.clawmate.app.task.model.WorkflowStep
import com.clawmate.app.task.runner.GUI_DIAGNOSTICS
import com.clawmate.app.task.runner.StepOutcome
import com.clawmate.app.task.runner.WorkflowGuiTask
import com.clawmate.app.task.runner.WorkflowStepDiagnosticException
import com.clawmate.platform.display.BackgroundDisplay
import com.clawmate.platform.mika.MikaRunStore
import com.clawmate.platform.mika.MikaEndpoints
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.OpenAiCompatModel
import com.clawmate.app.task.runner.WorkflowModelRequest
import com.clawmate.platform.mika.MikaVisionConfig
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun requestedWechatConversation(definition: WorkflowDefinition): String? {
    val open = definition.steps.firstOrNull()
    val search = definition.steps.getOrNull(1)
    if (open?.id != "1" || open.type != "gui_task" || open.action != null || open.taskDescription != "打开微信" ||
        search?.id != "2" || search.type != "gui_task" || search.action != null ||
        search.taskDescription != "搜索\${context.contact_name}，进入聊天界面") return null
    val contact = (definition.context["contact_name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
    require(contact.length in 1..120 && '\n' !in contact && '\r' !in contact && "\${" !in contact) { "请先填写本次采集的微信联系人" }
    return contact
}

/** One imported workflow owns its approved app and display until the last step or cancellation. */
class MikaWorkflowSession(
    private val activity: Activity,
    private val url: String,
    private val model: String,
    private val key: String,
    private val vision: MikaVisionConfig?,
    runName: String,
    private val modelAccess: com.clawmate.app.task.runner.WorkflowModelTool? = null,
    autoSave: Boolean = false,
    private val destination: String = "",
    reviewTask: String = "",
    private val directChatCapture: Boolean = false,
    internal val parallelHistory: Boolean = false,
    private val readChatDates: Boolean = parallelHistory,
) : WorkflowGuiTask, Closeable {
    private val reviewing = autoSave
    private var pendingChatNavigation: String? = null
    private var screenRoute = WorkflowScreenRoute.SPECIALIZED
    private var visualDisplay: BackgroundDisplay? = null
    private var visualPort: AdbWorkflowScreenPort? = null
    private var visualPreview: MikaDisplayCard? = null
    private var visualPreviewScope: CoroutineScope? = null
    @Volatile private var visualStep: Job? = null

    override suspend fun awaitPostSwipeWait(millis: Long, previous: JsonObject?): Boolean {
        if (!directChatCapture || screenRoute != WorkflowScreenRoute.ADB || readChatDates || millis != 1_000L || previous == null) return false
        if (previous["action"] != JsonPrimitive("swipe_with_coords")) return false
        val settled = (previous["settled"] as? JsonPrimitive)?.booleanOrNull ?: return false
        val port = activeVisualPort() ?: return false
        val start = android.os.SystemClock.elapsedRealtime()
        // An unchanged page at the end of a conversation can still be fully stable.
        // If the swipe is still settling, use the template's remaining second to observe it.
        val ready = settled || withTimeoutOrNull(millis) { port.waitStable(millis) } == true
        val waited = android.os.SystemClock.elapsedRealtime() - start
        android.util.Log.i("ClawMateWechat", "swipe settledBefore=$settled ready=$ready postWaitMs=$waited")
        return true
    }

    internal fun bindWorkflow(definition: WorkflowDefinition) {
        pendingChatNavigation = requestedWechatConversation(definition)
        screenRoute = if (collection == null) WorkflowScreenRoute.SPECIALIZED
            else workflowScreenRoute(definition, reviewing, directChatCapture)
        if (directChatCapture && pendingChatNavigation != null && screenRoute == WorkflowScreenRoute.ADB) {
            packageName = "com.tencent.mm"
        }
        collection?.chatTarget = WechatCaptureTarget(pendingChatNavigation)
    }
    internal suspend fun routingModel(): ChatModel? {
        val mailbox = modelAccess ?: return null
        val client = collection?.http ?: return null
        val reply = mailbox.evaluate(WorkflowModelRequest("", "planner_config", "", "", null))
        val config = org.json.JSONObject(reply)
        val origin = MikaEndpoints.experienceProfile(activity).optString("cloudPlannerBaseUrl")
        val base = MikaEndpoints.planner(config.getString("url"), origin)?.second ?: return null
        return OpenAiCompatModel(base, config.optString("key").ifBlank { null }, config.getString("model"),
            Capabilities(toolCalls = false, vision = false, contextTokens = 16_000, reasoning = false), client)
    }

    internal var purpose: String? = null
        private set
    internal var navigationTaps: Int? = null
        private set
    private var followedByGui = false
    internal var useExperience = true
        private set

    override fun isStandaloneLaunch(goal: String): Boolean = MikaAppRequest.isStandaloneLaunch(goal,
        GuiControlEntry.launchers(activity).map { it.activityInfo.packageName to it.loadLabel(activity.packageManager).toString() })

    override fun prepareStep(description: String, next: WorkflowStep?, useExperience: Boolean) {
        this.useExperience = useExperience
        followedByGui = next?.type == "gui_task"
        purpose = buildJsonObject {
            if (description.isNotBlank()) put("workflowDescription", description)
            if (followedByGui) put("nextStepKind", "separate_gui_task")
            if (next?.type == "gui_action") put("nextAction", next.action)
        }.takeUnless { it.isEmpty() }?.toString()
    }

    internal val collection = modelAccess?.let { VirtualWorkflowCollection(activity, it, if (autoSave) DailyReview.at(
        runName.removePrefix("android-").substringBefore('-').toLongOrNull() ?: System.currentTimeMillis(), reviewTask) else null, directChatCapture) }
    internal suspend fun runPublic(definition: WorkflowDefinition, nodes: PublicWorkflowNodes) =
        GuiControlEntry.runWorkflow(activity, definition, requireNotNull(modelAccess), destination, requireNotNull(collection), nodes)

    internal val previewState = MikaPreviewState(zoomed = true, hidden = false)
    internal var packageName = ""
    internal var appName = ""
    internal var runId = ""
    internal var displayId = 0
    private var retained: BackgroundDisplay? = null
    private var onRetentionEnded: (() -> Unit)? = null

    private fun endRetention() {
        retained = null
        onRetentionEnded?.invoke()
        onRetentionEnded = null
    }
    private var closed = false
    private val images = WorkflowResultImages(File(activity.filesDir, "files"), runName)
    internal val collectingImages: Boolean get() = images.collecting
    internal fun observedImage(jpeg: ByteArray?) = images.observe(jpeg)

    @Synchronized internal fun takeDisplay(target: String, required: Boolean = false): BackgroundDisplay? {
        check(!closed && packageName == target) { "工作流会话已结束或目标应用已变化" }
        val display = retained ?: run {
            check(!required) { "工作流原虚拟屏已释放" }
            return null
        }
        endRetention()
        if (display.connected) return display
        display.close()
        error("工作流虚拟屏已断开")
    }

    @Synchronized internal fun retainDisplay(target: String, display: BackgroundDisplay, released: () -> Unit): Boolean {
        if (closed || target != packageName) { display.close(); return false }
        retained = display
        onRetentionEnded = released
        return true
    }

    @Synchronized override fun close() {
        closed = true
        retained?.close()
        endRetention()
        visualDisplay?.close()
        visualDisplay = null
        visualPort = null
        val card = visualPreview
        visualPreview = null
        visualPreviewScope?.cancel()
        visualPreviewScope = null
        if (card != null) activity.runOnUiThread { card.close() }
    }

    @Synchronized
    private fun keepVisualDisplay(display: BackgroundDisplay, port: AdbWorkflowScreenPort): Boolean {
        if (closed || visualDisplay != null) return false
        visualDisplay = display
        visualPort = port
        displayId = display.id
        return true
    }

    @Synchronized
    private fun activeVisualPort(): AdbWorkflowScreenPort? {
        check(!closed) { "工作流会话已结束" }
        return visualPort
    }

    @Synchronized
    private fun showVisualPreview(display: BackgroundDisplay, label: String) {
        if (closed || visualDisplay !== display) return
        val frames = display.agentDisplay ?: return
        val token = activity.window.decorView.windowToken ?: return
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val card = MikaDisplayCard(activity, label, frames, scope, previewState, false, null, token) {
            visualStep?.cancel(CancellationException("用户停止采集"))
            close()
        }
        try {
            card.show()
            visualPreview = card
            visualPreviewScope = scope
        } catch (failure: RuntimeException) {
            scope.cancel()
            android.util.Log.w("ClawMateDisplay", "Task activity could not attach its preview", failure)
        }
    }

    private suspend fun runLocalStep(step: WorkflowStep, open: Boolean): MikaPhoneResult {
        if (screenRoute != WorkflowScreenRoute.ADB) return MikaPhoneEntry.runLocal(activity, this, step, open)
        return withContext(Dispatchers.Main.immediate) {
            if (Build.VERSION.SDK_INT < 34) return@withContext MikaPhoneResult("blocked", "虚拟屏任务需要 Android 14 及以上")
            visualStep = currentCoroutineContext()[Job]
            try {
                GuiControlEntry.foreground(activity)
                val result = withTimeoutOrNull(MikaPhoneRun.GUI_BUDGET_MS) {
                    if (open) openVisualApp(step.taskDescription.orEmpty()) else {
                        val port = checkNotNull(activeVisualPort()) { "工作流原虚拟屏已释放" }
                        // Ordinary visual navigation verifies the authorized viewport in its retry loop.
                        if (step.type != "gui_task" || step.action in VirtualWorkflowCollection.actions || usesChatNavigation(step))
                            port.checkAppAccess()
                        MikaPhoneResult("success", "已完成工作流动作", performAction(step, port))
                    }
                }
                result ?: MikaPhoneResult("cancelled", "虚拟屏任务超时")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: CollectionDeclined) {
                MikaPhoneResult("cancelled", "已取消本次采集")
            } catch (diagnostic: WorkflowStepDiagnosticException) {
                throw diagnostic
            } catch (failure: Exception) {
                MikaPhoneResult("failed", failure.message ?: "虚拟屏动作失败")
            } finally {
                visualStep = null
            }
        }
    }

    private suspend fun openVisualApp(goal: String): MikaPhoneResult {
        val existing = activeVisualPort()
        if (existing != null) {
            existing.checkAppAccess()
            return MikaPhoneResult("success", "已在虚拟屏打开 $appName")
        }
        if (!BackgroundDisplay.available) {
            WirelessDisplayPairing.prepareForTask(activity)?.let {
                return MikaPhoneResult("blocked", it, setupIssue =
                    if (WirelessDisplayPairing.status(activity).paired) "reconnect" else "pair")
            }
        }
        GuiControlEntry.foreground(activity)
        val app = if (packageName.isNotEmpty()) {
            GuiControlEntry.launchers(activity, packageName).firstOrNull()
                ?: return MikaPhoneResult("blocked", "工作流的目标应用已不可用")
        } else MikaPhoneEntry.chooseWorkflowApp(activity, goal, this)
            ?: return MikaPhoneResult("cancelled", "未选择应用")
        val target = app.activityInfo.packageName
        val label = app.loadLabel(activity.packageManager).toString().take(40)
        val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(ComponentName(target, app.activityInfo.name))
        val display = BackgroundDisplay.openForAgent(activity, launch)
        val port = AdbWorkflowScreenPort(activity, display, target,
            collectingImages = { collectingImages }, observeImage = ::observedImage)
        var kept = false
        try {
            port.checkAppAccess()
            packageName = target
            appName = label
            kept = keepVisualDisplay(display, port)
            check(kept) { "工作流会话已结束" }
            showVisualPreview(display, label)
            return MikaPhoneResult("success", "已在虚拟屏打开 $label")
        } finally {
            if (!kept) display.close()
        }
    }

    override suspend fun action(step: WorkflowStep): StepOutcome {
        if (collection != null && step.action in VirtualWorkflowCollection.actions) {
            val before = collection.requests.get()
            if (step.action == "collection_open_app") {
                val target = step.raw["package_name"]?.let { it as? JsonPrimitive }?.content.orEmpty()
                require(target.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+"))) { "请选择目标应用" }
                require(packageName.isEmpty() || packageName == target) { "工作流不能切换到其他应用" }
                packageName = target
            }
            val opening = step.action == "collection_open_app" && displayId == 0
            val result = if (opening) runLocalStep(step, true) else null
            if (result != null && result.status != "success") return localOutcome(result, before)
            return localOutcome(runLocalStep(step, false), before)
        }
        if (packageName.isEmpty() || displayId <= 0) return StepOutcome.Failure("独立动作需要已打开的工作流虚拟屏")
        val result = if (collection != null) runLocalStep(step, false)
            else MikaPhoneEntry.runCloud(activity, "工作流 " + step.action, url, model, key, workflow = this, workflowAction = step)
        result.diagnosticFailure()?.let { return it }
        return result.workflowOutput?.let { output ->
            StepOutcome.Success(JsonObject(output - GUI_DIAGNOSTICS), result.guiDiagnostics)
        } ?: when (result.status) {
            "cancelled" -> StepOutcome.Cancelled(result.message)
            else -> StepOutcome.Failure(result.message)
        }
    }

    private val MikaPhoneResult.guiDiagnostics: JsonObject?
        get() = workflowOutput?.get(GUI_DIAGNOSTICS) as? JsonObject

    private fun MikaPhoneResult.diagnosticFailure(): StepOutcome? {
        if (status == "success") return null
        val diagnostics = guiDiagnostics ?: return null
        return if (status == "needs_user") StepOutcome.NeedsUser(message, diagnostics)
        else StepOutcome.Failure(message, guiDiagnostics = diagnostics)
    }

    private fun localOutcome(result: MikaPhoneResult, before: Int): StepOutcome {
        val count = requireNotNull(collection).requests.get() - before
        result.diagnosticFailure()?.let { return it }
        return when (result.status) {
            "success" -> StepOutcome.Success(buildJsonObject {
                result.workflowOutput?.forEach { (key, value) -> if (key != GUI_DIAGNOSTICS) put(key, value) }
                put("display_id", displayId)
                put("package_name", packageName)
                put("model_requests", count)
                put("executor", if (count == 0) "workflow" else "mika")
            }, result.guiDiagnostics)
            "cancelled" -> StepOutcome.Cancelled(result.message)
            else -> StepOutcome.Failure(result.message)
        }
    }

    private fun usesChatNavigation(step: WorkflowStep): Boolean =
        pendingChatNavigation != null && step.id == "2" && step.action == null

    internal suspend fun performAction(step: WorkflowStep, port: CollectionScreenPort) = when (step.action) {
        "screenshot" -> {
            collection?.requireCapturePage(port)
            val (jpeg, screen) = port.standaloneScreenshot()
            val chatContext = collection?.chatFrameContext(port, jpeg, readChatDates)
            val requested = (step.raw["file_name"] as? JsonPrimitive)?.content ?: "screenshot.jpg"
            val stem = requested.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9_-]"), "_").take(64).ifEmpty { "screenshot" }
            val name = "$stem.jpg"
            withContext(Dispatchers.IO) {
                images.begin(1)
                images.observe(jpeg)
                val path = images.publish(name).single()
                collection?.results?.review?.observeScreenshot(path, screen)
                buildJsonObject {
                    put("action", "screenshot"); put("display_id", displayId); put("package_name", packageName)
                    chatContext?.let { put("chat_frame_context", it) }
                    put("file_name", name); put("width", screen.width); put("height", screen.height)
                    put("image_path", path); put("image_b64", android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP))
                    put("reused_screenshot", false); put("source_screenshot", if (port is AdbWorkflowScreenPort) "adb_display" else "mika_window")
                    put("result_screenshot_path", path); put("result_screenshot_paths", buildJsonArray { add(JsonPrimitive(path)) })
                }
            }
        }
        "swipe", "swipe_with_coords" -> {
            val automatic = step.action == "swipe"
            val gesture = savedWorkflowSwipe(step.raw, automatic)
            val result = port.workflowSwipe(gesture, stockWechatHistory = !automatic && directChatCapture && packageName == "com.tencent.mm")
            check(result is com.wangzan101.mika.core.uistate.ActionResult.Ok) { "滑动未完成: $result" }
            buildJsonObject {
                put("action", step.action); put("display_id", displayId); put("package_name", packageName)
                put("result", "ok"); put("changed", result.changed)
                result.settled?.let { put("settled", it) }
                if (automatic) {
                    put("direction", (step.raw["direction"] as? JsonPrimitive)?.content?.trim()?.lowercase().orEmpty())
                    put("duration_ms", gesture.durationMs)
                    put("start_x", gesture.start.first); put("start_y", gesture.start.second)
                    put("end_x", gesture.end.first); put("end_y", gesture.end.second)
                }
            }
        }
        else -> {
            val runner = requireNotNull(collection) { "不支持的独立界面动作" }
            if (step.type == "gui_task" && step.action !in VirtualWorkflowCollection.actions) {
                val recorder = MikaRunStore(File(activity.filesDir, "mika-runs"))
                    .begin(runId, step.taskDescription.orEmpty(), "Decider", origin = "workflow")
                try {
                    val contact = pendingChatNavigation
                    val output = if (contact != null && usesChatNavigation(step)) {
                        pendingChatNavigation = null
                        runner.openWechatConversation(port, packageName, appName, step, recorder, contact).also {
                            if (directChatCapture) port.positionCollection(last = true)
                        }
                    } else WorkflowDeciderStep.run(runner, port, packageName, appName, step, recorder)
                    recorder.close("success", "已将 GUI 步骤交回工作流")
                    output
                } catch (diagnostic: WorkflowStepDiagnosticException) {
                    recorder.close(if (diagnostic.needsUser) "needs_user" else "failed", diagnostic.message)
                    throw diagnostic
                } catch (failure: Exception) {
                    val cancelled = failure is kotlinx.coroutines.CancellationException || failure is CollectionDeclined
                    recorder.close(if (cancelled) "cancelled" else "failed", if (cancelled) "工作流已停止" else "GUI 步骤未完成")
                    throw failure
                }
            } else runner.perform(step, port, packageName, appName)
        }
    }

    override suspend fun execute(step: WorkflowStep, goal: String, openOnly: Boolean): StepOutcome {
        runId = ""
        val extract = !openOnly && (step.raw["extract_result"] as? JsonPrimitive)?.booleanOrNull == true
        navigationTaps = if (!openOnly && !extract && followedByGui) navigationTapCount(goal) else null
        val count = (step.raw["extract_result_screenshot_count"] as? JsonPrimitive)?.intOrNull ?: 2
        if (extract && count > WorkflowResultImages.MAX_COUNT) return StepOutcome.Failure("每个 GUI 步骤最多保存 8 张结果截图")
        images.begin(if (extract) count.takeIf { it > 0 } ?: 2 else 0)
        val before = collection?.requests?.get()
        val result = if (collection != null) {
            val resolved = step.copy(taskDescription = goal)
            val opened = if (openOnly || displayId <= 0) runLocalStep(resolved, true) else null
            if (openOnly || opened != null && opened.status != "success") requireNotNull(opened)
            else {
                runId = "decider-" + System.nanoTime()
                runLocalStep(resolved, false)
            }
        } else {
            MikaPhoneEntry.runCloud(activity, goal, url, model, key,
                visionConfig = vision, workflow = this, openOnly = openOnly, maxSteps = step.maxSteps?.toInt())
        }
        result.diagnosticFailure()?.let { return it }
        var extractionError = ""
        val paths = if (result.status == "success" && extract) {
            try { withContext(Dispatchers.IO) { images.publish() } }
            catch (error: IOException) {
                extractionError = "无法保存本次工作流截图"
                emptyList()
            }
        } else emptyList()
        return when (result.status) {
            "success" -> StepOutcome.Success(buildJsonObject {
                if (before != null) put("model_requests", requireNotNull(collection).requests.get() - before)
                put("task_description", goal)
                put("app_name", appName)
                put("package_name", packageName)
                put("device", "Android")
                put("display_id", displayId)
                put("mode", if (openOnly) "planner_only" else "decider_only")
                if (openOnly) put("planner_task_description", goal) else {
                    put("response", (result.workflowOutput?.get("response") as? JsonPrimitive)?.content ?: result.message)
                    put("run_id", runId)
                    result.workflowOutput?.get("final_decider_reasoning")?.let { put("final_decider_reasoning", it) }
                    if (paths.isNotEmpty()) {
                        put("result_screenshot_path", paths.last())
                        put("result_screenshot_paths", buildJsonArray { paths.forEach { add(JsonPrimitive(it)) } })
                        put("result_extraction_screenshot_count", paths.size)
                    } else if (extract) {
                        put("result_extraction_error", extractionError.ifEmpty { "当前目标窗口无法提供可核验的结果截图" })
                    }
                }
            }, result.guiDiagnostics)
            "cancelled" -> StepOutcome.Cancelled(result.message)
            "unverified" -> StepOutcome.Failure("尚未核实采集结果。\n" + result.message)
            "blocked", "needs_user" -> StepOutcome.Unsupported(result.message)
            else -> StepOutcome.Failure(result.message)
        }
    }
}

// Only plain, explicit sequences of taps are eligible for an early navigation check.
// The count permits a verifier call; it never certifies the destination by itself.
internal fun navigationTapCount(goal: String): Int? {
    val clauses = goal.trim().trimEnd('。', '.').split(Regex("[，,；;。\\n]+|然后|接着|\\s+then\\s+", RegexOption.IGNORE_CASE))
    val tap = Regex("^(点击|点按|轻点|单击|tap\\s+|click\\s+).+", RegexOption.IGNORE_CASE)
    return clauses.size.takeIf { clauses.isNotEmpty() && clauses.all { tap.matches(it.trim()) } }
}
