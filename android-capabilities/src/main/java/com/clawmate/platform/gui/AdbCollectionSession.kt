package com.clawmate.platform.gui

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.util.Base64
import com.clawmate.app.task.model.WorkflowDefinition
import com.clawmate.app.task.model.WorkflowStep
import com.clawmate.app.task.runner.StepOutcome
import com.clawmate.app.task.runner.WorkflowGuiTask
import com.clawmate.app.task.runner.WorkflowModelRequest
import com.clawmate.app.task.runner.WorkflowModelTool
import com.clawmate.platform.display.BackgroundDisplay
import com.clawmate.platform.mika.MikaEndpoints
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.OpenAiCompatModel
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.visual.FrameDiff
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.time.ZonedDateTime
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import org.json.JSONObject

/** Common task-page executor for both saved graphs and nodes created in the editor. */
class AdbCollectionSession(
    private val activity: Activity,
    private val modelAccess: WorkflowModelTool,
    runName: String,
    autoSave: Boolean,
    reviewTask: String,
    private val directChatCapture: Boolean,
    internal val parallelHistory: Boolean,
) : WorkflowGuiTask, Closeable {
    private val review = if (autoSave) DailyReview.at(
        runName.removePrefix("android-").substringBefore('-').toLongOrNull() ?: System.currentTimeMillis(), reviewTask,
    ) else null
    internal val collection = VirtualWorkflowCollection(activity, modelAccess, review, directChatCapture)
    private val decider = AdbCollectionDecider(collection)
    private val images = WorkflowResultImages(File(activity.filesDir, "files"), runName)
    private var display: BackgroundDisplay? = null
    private var port: AdbWorkflowScreenPort? = null
    private var preview: MikaDisplayCard? = null
    private var previewScope: CoroutineScope? = null
    @Volatile private var activeStep: Job? = null
    @Volatile private var closed = false
    internal var packageName = ""
        private set
    internal var appName = ""
        private set
    private var expectedPage = ""
    private var chatTitle = ""
    private var configuredContact = ""
    private var workflowGoal = ""
    private var pending: GuiCollection? = null
    private var observedWeibo: Pair<WorkflowVisualObservation, CollectionObservation>? = null
    private val displayId get() = display?.id ?: 0

    internal fun bindWorkflow(definition: WorkflowDefinition) {
        configuredContact = definition.context.text("contact_name")
        workflowGoal = definition.metadata?.description.orEmpty().trim().take(300)
    }

    override suspend fun execute(step: WorkflowStep, goal: String, openOnly: Boolean): StepOutcome = runStep {
        if (display == null || openOnly) openApp(step.raw.text("package_name"), goal)
        if (openOnly) {
            buildJsonObject {
                put("task_description", goal)
                put("planner_task_description", goal)
                put("mode", "planner_only")
            }
        } else {
            val extract = (step.raw["extract_result"] as? JsonPrimitive)?.booleanOrNull == true
            val count = (step.raw["extract_result_screenshot_count"] as? JsonPrimitive)?.intOrNull ?: 2
            require(!extract || count in 1..WorkflowResultImages.MAX_COUNT) { "每个 GUI 步骤最多保存 8 张结果截图" }
            images.begin(if (extract) count else 0)
            val contact = configuredContact.takeIf { packageName == WECHAT && it.isNotEmpty() && it in goal }.orEmpty()
            val ready = step.raw.text("ready_text")
            val allowTextInput = (step.raw["allow_text_input"] as? JsonPrimitive)?.booleanOrNull ?: true
            val arrivalMarker = ready.takeIf { !allowTextInput || step.action == "gui_operation" }.orEmpty()
            val arrival = step.raw["arrival"] as? JsonObject
            val search = step.raw["search_result"] as? JsonObject
            val clues = buildList {
                add(goal)
                if (ready.isNotEmpty()) add("可见的到达标志：$ready")
                if (arrival != null) add("按截图核对该节点的页面到达配置：${arrival.toString().take(1800)}")
                if (search != null) add("按截图核对该节点的搜索结果配置：${search.toString().take(1800)}")
            }.joinToString("\n")
            val answer = if (wantsWeiboBoard(ready) && confirmWeiboBoard()) "已核实微博实时热搜主榜"
                else navigate(clues, limit = step.maxSteps?.coerceAtMost(40)?.toInt() ?: 20, contact = contact,
                    arrival = ready.ifEmpty { goal }, allowTextInput = allowTextInput, arrivalMarker = arrivalMarker)
            var imageError = ""
            val paths = if (extract) try { withContext(Dispatchers.IO) { images.publish() } }
                catch (_: IOException) { imageError = "无法保存本次工作流截图"; emptyList() } else emptyList()
            buildJsonObject {
                put("task_description", goal)
                put("mode", "decider_only")
                put("response", answer)
                put("final_decider_reasoning", answer)
                if (paths.isNotEmpty()) putResultImages(paths)
                else if (extract) put("result_extraction_error", imageError.ifEmpty { "当前窗口未提供结果截图" })
            }
        }
    }

    override suspend fun action(step: WorkflowStep): StepOutcome = runStep {
        when (step.action) {
            GuiCollectionWorkflow.OPEN -> openCollection(step)
            "collection_navigate" -> navigateCollection(step)
            GuiCollectionWorkflow.READ, GuiCollectionWorkflow.MODEL_READ -> readCollection(step)
            GuiCollectionWorkflow.PREVIEW -> savePending(step.raw["_verified_collection_summary"] as? JsonObject)
            "screenshot" -> screenshot(step)
            "swipe", "swipe_with_coords" -> swipe(step)
            "app_start" -> {
                openApp(step.raw.text("package_name"), step.taskDescription.orEmpty().ifBlank { step.raw.text("app_name") })
                buildJsonObject { put("result", "ok") }
            }
            "app_stop" -> {
                check(pending == null) { "请在关闭虚拟屏前保存本次采集" }
                val requested = step.raw.text("package_name")
                check(requested.isEmpty() || requested == packageName) { "不能关闭其他应用" }
                releaseDisplay()
                buildJsonObject { put("result", "ok") }
            }
            "click", "click_input", "input", "press_back", "back", "keyevent" -> discreteAction(step)
            else -> error("不支持的任务采集动作 ${step.action.orEmpty()}")
        }
    }

    override fun handlesAction(action: String): Boolean = super.handlesAction(action) || action in
        setOf("app_start", "app_stop", "click", "click_input", "input", "press_back", "back", "keyevent")

    private suspend fun runStep(block: suspend () -> JsonObject): StepOutcome = withContext(Dispatchers.Main.immediate) {
        if (Build.VERSION.SDK_INT < 34) return@withContext StepOutcome.Unsupported("虚拟屏任务需要 Android 14 及以上")
        val before = collection.requests.get()
        val job = currentCoroutineContext()[Job]
        activeStep = job
        try {
            check(!closed) { "工作流已结束" }
            GuiControlEntry.foreground(activity)
            val output = withTimeoutOrNull(635_000) { block() } ?: return@withContext StepOutcome.Failure("虚拟屏任务超时")
            StepOutcome.Success(buildJsonObject {
                output.forEach { (key, value) -> put(key, value) }
                put("display_id", displayId)
                put("package_name", packageName)
                put("app_name", appName)
                put("device", "Android")
                put("model_requests", collection.requests.get() - before)
                put("executor", "adb_decider")
            })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: CollectionDeclined) {
            StepOutcome.Cancelled("已取消采集")
        } catch (failure: Exception) {
            StepOutcome.Failure(failure.message ?: "ADB 采集步骤失败")
        } finally {
            if (activeStep === job) activeStep = null
        }
    }

    private suspend fun openApp(requested: String, goal: String, launch: Intent? = null) {
        if (display != null) {
            require(requested.isEmpty() || requested == packageName) { "工作流不能切换到其他应用" }
            activePort().checkAppAccess()
            return
        }
        require(requested.isEmpty() || requested.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+"))) { "请选择目标应用" }
        check(BackgroundDisplay.available) { "ADB 虚拟屏助手未连接，请返回任务页完成配对或重连" }
        val apps = GuiControlEntry.launchers(activity, requested.takeIf(String::isNotEmpty))
            .distinctBy { it.activityInfo.packageName }
        val choices = apps.associate { it.activityInfo.packageName to it.loadLabel(activity.packageManager).toString() }
        val target = requested.ifEmpty {
            MikaAppRequest.target(goal, choices.toList()) ?: planApp(goal, choices).orEmpty()
        }
        val app = requireNotNull(apps.firstOrNull { it.activityInfo.packageName == target }) { "未确定已安装的目标应用，请在节点中选择应用" }
        val selected = launch ?: Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(target, app.activityInfo.name)
        val label = app.loadLabel(activity.packageManager).toString().take(60)
        var candidate: BackgroundDisplay? = null
        try {
            val opened = withContext(Dispatchers.IO) {
                BackgroundDisplay.openForAgent(activity, selected, detailedText = target == AccountCollectionPage.ELE.pkg)
                    .also { candidate = it }
            }
            val screen = AdbWorkflowScreenPort(activity, opened, target, { images.collecting }, images::observe,
                useLocalTextEvidence = false)
            screen.checkAppAccess()
            currentCoroutineContext().ensureActive()
            check(!closed) { "工作流已结束" }
            display = opened
            port = screen
            packageName = target
            appName = label
            expectedPage = "已打开的 $label 页面"
            showPreview(opened)
        } catch (failure: Throwable) {
            if (display != null && display === candidate) releaseDisplay() else candidate?.close()
            throw failure
        }
    }

    private suspend fun planApp(goal: String, choices: Map<String, String>): String? {
        if (choices.isEmpty() || goal.isBlank()) return null
        val reply = JSONObject(modelAccess.evaluate(WorkflowModelRequest("", "planner_config", "", "", null)))
        val origin = MikaEndpoints.experienceProfile(activity).optString("cloudPlannerBaseUrl")
        val url = MikaEndpoints.planner(reply.getString("url"), origin)?.second ?: error("Planner 服务地址无效")
        val planner = OpenAiCompatModel(url, reply.optString("key").ifBlank { null }, reply.getString("model"),
            Capabilities(toolCalls = false, vision = false, contextTokens = 16_000, reasoning = false), collection.http)
        val apps = choices.entries.joinToString("\n") { (pkg, label) -> "$pkg $label" }
        val message = Message(Role.User, listOf(Part.Text("$goal\n$apps")), Author.User)
        val response = planner.complete("按任务从已安装应用列表选择一个目标。仅输出完整包名，无法确定时输出问号。",
            listOf(message), emptyList())
        return response.parts.filterIsInstance<Part.Text>().joinToString("") { it.text }.trim().takeIf(choices::containsKey)
    }

    private fun activePort() = requireNotNull(port) { "请先在工作流中打开目标应用" }

    private suspend fun navigate(
        goal: String,
        limit: Int = 20,
        contact: String = "",
        arrival: String = goal,
        allowTextInput: Boolean = true,
        arrivalMarker: String = "",
    ): String {
        val answer = decider.navigate(activePort(), appName, goal, limit, contact,
            allowTextInput = allowTextInput, arrivalMarker = arrivalMarker)
        expectedPage = if (contact.isNotEmpty()) "标题精确为「$contact」的微信会话" else arrival
        chatTitle = contact
        collection.chatTarget.reached = contact
        return answer
    }

    private suspend fun openCollection(step: WorkflowStep): JsonObject {
        val target = step.raw.text("package_name")
        require(target.isNotEmpty()) { "请在打开应用节点选择目标应用" }
        val ready = step.raw.text("ready_text")
        val ranked = target == WeiboGuiWorkflow.PACKAGE && isWeiboBoardLabel(ready)
        openApp(target, step.taskDescription.orEmpty(), if (ranked) WeiboGuiWorkflow.launchIntent() else null)
        pending = null
        val contact = step.raw.text("contact_name").ifEmpty { configuredContact }
        val route = (step.raw["route"] as? JsonArray)?.joinToString(" → ") { (it as? JsonPrimitive)?.content.orEmpty() }.orEmpty()
        val instructions = step.raw.text("task_description").ifEmpty { step.taskDescription.orEmpty().trim() }
        val chat = packageName == WECHAT && contact.isNotEmpty() && route.isEmpty()
        if (packageName == WECHAT && route.isEmpty() && directChatCapture) require(chat) { "请先填写本次采集的微信联系人" }
        require(step.raw.text("ready_id").isEmpty() || ready.isNotEmpty() || instructions.isNotEmpty() || route.isNotEmpty()) {
            "页面到达条件只有资源 ID，请补充可见的页面文字或入口描述"
        }
        if (!ranked || !confirmWeiboBoard()) {
            if (chat) navigate("搜索联系人「$contact」，进入标题精确为「$contact」的微信聊天界面。", contact = contact)
            else if (route.isNotEmpty() || instructions.isNotEmpty() || ready.isNotEmpty()) {
                val goal = listOf(instructions, route.takeIf(String::isNotEmpty)?.let { "依次进入：$it" }.orEmpty(),
                    ready.takeIf(String::isNotEmpty)?.let { "到达标志：$it" }.orEmpty()).filter(String::isNotEmpty).joinToString("。")
                navigate(goal, arrival = ready.ifEmpty { goal })
            }
        }
        val position = step.raw.text("start_position").ifEmpty { if (chat && directChatCapture) "last" else "current" }
        require(position in setOf("current", "first", "last")) { "采集起始位置无效" }
        if (position != "current") activePort().positionCollection(position == "last")
        return actionOutput(step)
    }

    private suspend fun navigateCollection(step: WorkflowStep): JsonObject {
        val target = step.raw.text("target_text").ifEmpty { step.raw.text("task_description") }
        val ready = step.raw.text("ready_text")
        require(target.isNotEmpty() && ready.isNotEmpty()) { "请填写可见的入口和到达标志。只配置资源 ID 的节点需补充界面描述" }
        pending = null
        navigate("打开入口「$target」，以界面显示「$ready」核实到达。", arrival = ready)
        return actionOutput(step)
    }

    private suspend fun screenshot(step: WorkflowStep): JsonObject {
        val screen = activePort()
        val (jpeg, view) = screen.standaloneScreenshot()
        val chatLabels = if (chatTitle.isEmpty()) emptyList() else {
            val result = decider.inspect(screen, appName, expectedPage,
                "核对会话标题。仅抄录聊天正文中居中的可见时间分隔文字，忽略状态栏、聊天气泡和编辑框。", image = jpeg)
            check(result.matches) { "当前聊天标题与指定联系人不一致，未采集这一页" }
            result.entries.map(CollectionEntry::text)
        }
        val stem = step.raw.text("file_name").substringBeforeLast('.').replace(Regex("[^A-Za-z0-9_-]"), "_").take(64).ifEmpty { "screenshot" }
        val name = "$stem.jpg"
        val path = withContext(Dispatchers.IO) {
            images.begin(1)
            images.observe(jpeg)
            images.publish(name).single()
        }
        return buildJsonObject {
            put("action", "screenshot")
            put("file_name", name)
            put("width", view.width)
            put("height", view.height)
            put("image_path", path)
            put("image_b64", Base64.encodeToString(jpeg, Base64.NO_WRAP))
            put("reused_screenshot", false)
            put("source_screenshot", "adb_display")
            putResultImages(listOf(path))
            if (chatTitle.isNotEmpty() && directChatCapture) put("chat_frame_context", chatFrameContext(jpeg, chatLabels))
        }
    }

    private suspend fun swipe(step: WorkflowStep): JsonObject {
        val screen = activePort()
        val automatic = step.action == "swipe"
        val coordinates = listOf("start_x", "start_y", "end_x", "end_y").count(step.raw::containsKey)
        require(coordinates == 0 || coordinates == 4) { "固定滑动需要完整的起点和终点" }
        val gesture = if (automatic && coordinates == 0) {
            val view = screen.snapshot().also { check(it.hasWindow && !it.protected) { "无法核实虚拟屏窗口" } }
            val base = pageGesture(view, step.raw.text("direction"))
            if (step.raw.text("operation_mode") == "swipe") {
                val duration = step.raw["duration_ms"]?.let {
                    (it as? JsonPrimitive)?.intOrNull?.takeIf { millis -> millis in 80..5000 }
                        ?: error("固定滑动的时长须为 80 至 5000 毫秒")
                }
                base.copy(start = base.end, end = base.start, durationMs = duration?.toLong() ?: base.durationMs)
            } else base
        } else savedWorkflowSwipe(step.raw, automatic)
        val legacyChatSwipe = directChatCapture && packageName == WECHAT &&
            (!automatic || step.raw.text("operation_mode") == "swipe" && step.raw["swipe_basis"] == null)
        val result = requireAccepted(screen.workflowSwipe(gesture, stockWechatHistory = legacyChatSwipe))
        return buildJsonObject {
            put("action", step.action)
            put("result", "ok")
            result.changed?.let { put("changed", it) }
            if (automatic) {
                put("direction", step.raw.text("direction"))
                put("duration_ms", gesture.durationMs)
                put("start_x", gesture.start.first); put("start_y", gesture.start.second)
                put("end_x", gesture.end.first); put("end_y", gesture.end.second)
            }
        }
    }

    private suspend fun discreteAction(step: WorkflowStep): JsonObject {
        val screen = activePort()
        val action = step.action
        if (action in setOf("press_back", "back", "keyevent")) {
            val key = (step.raw["key"] as? JsonPrimitive)?.content.orEmpty().lowercase()
            require(action != "keyevent" || key in setOf("back", "4")) { "采集中的独立按键只支持返回" }
            check(screen.snapshot().hasWindow) { "无法核实当前任务窗口" }
            requireAccepted(screen.back())
        } else {
            val text = step.raw.text("text")
            val control = step.raw.text("target_element")
            if (action == "click" && control.isEmpty()) {
                val x = (step.raw["x"] as? JsonPrimitive)?.intOrNull ?: error("请填写点击坐标或可见控件名称")
                val y = (step.raw["y"] as? JsonPrimitive)?.intOrNull ?: error("请填写点击坐标或可见控件名称")
                val before = awaitCollectionFrame(screen)
                require(x in 0 until before.screen.width && y in 0 until before.screen.height) { "点击坐标超出任务窗口" }
                val nx = x * 1000 / before.screen.width
                val ny = y * 1000 / before.screen.height
                val decision = decider.inspect(screen, appName, expectedPage,
                    "仅当归一化坐标 ($nx, $ny) 明确落在可见的普通导航控件且无敏感操作时确认；否则返回 matches=false。items 返回空数组。", before)
                check(decision.matches) { "Decider 未核实点击位置是普通界面控件" }
                val after = awaitCollectionFrame(screen, includePng = false)
                val region = listOf(nx - 30, ny - 25, nx + 30, ny + 25).map { it.coerceIn(0, 999) }
                val diff = com.wangzan101.mika.core.visual.FrameDiff.compare(before.grid, after.grid, region)
                check(before.window == after.window && diff != null && !diff.large && (diff.region ?: 1.0) < 0.35) {
                    "等待 Decider 时点击位置已变化"
                }
                requireAccepted(screen.tapObservedPoint(after.window, x, y))
                return actionOutput(step)
            }
            val goal = if (action == "click") "点击指定控件「$control」，核实点击结果。"
                else "在当前搜索或筛选控件${control.takeIf(String::isNotEmpty)?.let { "「$it」" }.orEmpty()}中输入「$text」，核实输入结果。"
            require(if (action == "click") control.isNotEmpty() else text.isNotEmpty()) { "请填写可见的控件名称或要输入的搜索词" }
            navigate(goal)
        }
        return actionOutput(step)
    }

    private suspend fun readCollection(step: WorkflowStep): JsonObject {
        pending = null
        val prompt = step.raw.text("task_description")
        val modelRead = step.action == GuiCollectionWorkflow.MODEL_READ
        val verbatim = prompt.trimEnd('。', '.') in setOf("读取当前页文字", "读取页面", "读取可见文字", "采集当前页的可见文字")
        val limit = VirtualWorkflowCollection.readPageLimit(step.action,
            (step.raw["page_limit"] as? JsonPrimitive)?.content.orEmpty(), packageName, modelRead && !verbatim)
        val direction = step.raw.text("direction").ifEmpty { "down" }
        val itemLimit = step.raw["item_limit"]?.let {
            (it as? JsonPrimitive)?.intOrNull?.takeIf { n -> n in 0..80 } ?: error("采集条数上限须为 0 至 80")
        } ?: 0
        val fields = CollectionFields.parse(step.raw["collection_fields"])
        val details = packageName == AccountCollectionPage.ELE.pkg && (!modelRead || verbatim) &&
            (expectedPage.contains("订单") || expectedPage.contains("全部"))
        val record = if (fields.ranked && wantsWeiboBoard(expectedPage)) {
            collectRankedBoard(itemLimit.coerceAtMost(WEIBO_BOARD_SIZE), limit, direction, prompt, fields)
        } else readPages(prompt.ifEmpty { "按原文抄录目标内容。列表只读取条目，不抄录导航、输入框或按钮。" },
            limit, direction, itemLimit.takeIf { it > 0 } ?: 80, orderDetails = details && fields.isEmpty, fields = fields)
        pending = record
        return if (modelRead) savePending() else actionOutput(step, record, includeLeadCandidate = itemLimit == 0)
    }

    private suspend fun readPages(prompt: String, limit: Int, direction: String, maxEntries: Int = 80,
        orderDetails: Boolean = false, fields: CollectionFields = CollectionFields.NONE,
    ): GuiCollection {
        require(direction in setOf("up", "down")) { "翻页方向无效" }
        val first = record(appName)
        val accumulator = GuiCollectionAccumulator()
        val collectedFields = linkedMapOf<String, JsonObject>()
        var partial = false
        var matched = false
        var scanned = 0
        val screen = activePort()
        val details = if (orderDetails) AdbCollectionDetails(decider, screen, appName, expectedPage, review) else null
        for (page in 1..limit) {
            screen.waitStable(1_200)
            val frame = awaitCollectionFrame(screen)
            val observedAt = review?.now()
            val task = if (workflowGoal.isEmpty()) "" else "任务目标：$workflowGoal。"
            val orderPage = details?.page(minOf(6, maxEntries - accumulator.entryCount), frame)
            val result = if (orderPage == null) decider.inspect(screen, appName, expectedPage,
                "$task$prompt 当前为第 $page 页，之前已记录 ${accumulator.entryCount} 条，剩余名额 ${maxEntries - accumulator.entryCount}。",
                frame, fields = fields) else null
            if (orderPage?.matches != true && result?.matches != true) {
                check(matched) { "Decider 未核实当前画面是本次采集的目标页面" }
                partial = true
                break
            }
            matched = true
            scanned++
            val eligible = result?.entries.orEmpty().filter { entry ->
                review == null || review.matches(entry.date, requireNotNull(observedAt), chatClock = packageName == WECHAT)
            }
            val entries = eligible.associateByTo(linkedMapOf()) { entry ->
                if (entry.fields.isEmpty()) entry.text else entry.fields.entries.joinToString(" · ") {
                    (key, value) -> "$key：${(value as JsonPrimitive).content}"
                }.take(500)
            }
            val rows = orderPage?.rows ?: entries.keys.filter { it !in collectedFields }.take(maxEntries - accumulator.entryCount)
            if (eligible.isNotEmpty() && !fields.isEmpty && eligible.any { it.fields.isEmpty() }) partial = true
            for (text in rows) collectedFields.putIfAbsent(text, entries[text]?.fields ?: JsonObject(emptyMap()))
            if (orderPage?.partial == true) partial = true
            val added = accumulator.append(first.copy(lines = rows))
            val end = orderPage?.end == true || result?.end == true
            if (end || !added && review == null && page > 1) break
            if (page == limit || !accumulator.hasCapacity || accumulator.entryCount >= maxEntries) {
                partial = partial || !end && accumulator.entryCount < maxEntries && (limit > 1 || !accumulator.hasCapacity)
                break
            }
            val moved = requireAccepted(screen.workflowSwipe(pageGesture(frame.screen, direction)))
            if (moved.changed == false) break
        }
        check(matched) { "尚未核实目标页" }
        val record = accumulator.record(first, incomplete = partial)
        val structured = if (fields.isEmpty) emptyList() else record.lines.map { collectedFields.getValue(it) }
        return record.copy(pages = scanned, reviewIds = details?.reviewIds?.filterKeys { it in record.lines }.orEmpty(),
            items = structured)
    }

    private fun wantsWeiboBoard(label: String): Boolean = packageName == WeiboGuiWorkflow.PACKAGE && isWeiboBoardLabel(label)

    private suspend fun confirmWeiboBoard(): Boolean {
        val screen = activePort()
        val previous = observedWeibo
        observedWeibo = if (previous == null) probeWeibo() else {
            val current = awaitCollectionFrame(screen, includePng = false)
            previous.takeIf { sameBoard(it.first, current) } ?: probeWeibo()
        }
        if (observedWeibo == null) return false
        appName = "微博实时热搜"
        expectedPage = WEIBO_BOARD
        return true
    }

    private suspend fun probeWeibo(): Pair<WorkflowVisualObservation, CollectionObservation>? {
        val screen = activePort()
        return try {
            screen.waitStable(1_200)
            val frame = awaitCollectionFrame(screen)
            val result = decider.inspect(screen, appName, WEIBO_BOARD, WEIBO_READ, frame)
            (frame to result).takeIf { result.matches && result.entries.any { weiboTopic(it) != null } }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (declined: CollectionDeclined) {
            throw declined
        } catch (_: Exception) {
            null
        }
    }

    private fun sameBoard(previous: WorkflowVisualObservation, current: WorkflowVisualObservation): Boolean =
        previous.window == current.window && current.capturedAtNanos - previous.capturedAtNanos in 0..12_000_000_000L &&
            FrameDiff.compare(previous.grid, current.grid)?.visible == false

    private suspend fun collectRankedBoard(limit: Int, maxPages: Int, direction: String, prompt: String,
        fields: CollectionFields,
    ): GuiCollection {
        check(packageName == WeiboGuiWorkflow.PACKAGE) { "请先打开微博热搜榜" }
        val screen = activePort()
        val accumulator = WeiboBoardAccumulator()
        var pages = 0
        var endReason = "达到翻页上限"
        val instructions = if (prompt.isEmpty()) WEIBO_READ else "$WEIBO_READ\n采集要求：$prompt"
        for (page in 1..maxPages) {
            screen.waitStable(1_200)
            var frame = awaitCollectionFrame(screen)
            val verified = observedWeibo?.takeIf { page == 1 && prompt.isBlank() && sameBoard(it.first, frame) }?.second
            observedWeibo = null
            var result = try { verified ?: decider.inspect(screen, appName, WEIBO_BOARD, instructions, frame, fields = fields) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (declined: CollectionDeclined) { throw declined }
            catch (failure: Exception) {
                if (accumulator.size == 0) throw failure
                endReason = "后续页面未读清，保留已核实条目"
                break
            }
            if (page == 1 && !result.matches) {
                navigate("核实并进入微博实时热搜主榜，显示一列数字名次和热搜标题。", limit = 6, arrival = WEIBO_BOARD)
                frame = awaitCollectionFrame(screen)
                result = decider.inspect(screen, appName, WEIBO_BOARD, instructions, frame, fields = fields)
            }
            val topics = result.entries.mapNotNull(::weiboTopic)
            if (!result.matches || topics.isEmpty()) {
                endReason = "未读到更多已核实的主榜条目"
                break
            }
            pages++
            val added = accumulator.append(topics)
            if (limit > 0 && accumulator.size >= limit || accumulator.complete || accumulator.reachedLastRank || result.end) {
                endReason = "已到达请求的榜单范围"
                break
            }
            if (page == maxPages) break
            if (!added && page > 1 || requireAccepted(screen.workflowSwipe(pageGesture(frame.screen, direction))).changed == false) {
                endReason = "画面中没有更多热搜"
                break
            }
        }
        val entries = accumulator.entries().sortedBy { it.rank ?: Int.MAX_VALUE }.let { if (limit > 0) it.take(limit) else it }
        check(entries.isNotEmpty()) { "未读到可核实的微博热搜排名" }
        val now = ZonedDateTime.now()
        val complete = (limit == 0 || limit == WEIBO_BOARD_SIZE) && accumulator.complete
        val snapshot = WeiboSnapshot(now.toLocalDate().toString(), now.zone.id, entries, complete, endReason)
        val items = if (fields.isEmpty) emptyList() else entries.map { entry -> buildJsonObject {
            entry.rank?.let { put("rank", it) }
            put("title", entry.title)
            if (entry.heat.isNotEmpty()) put("heat", entry.heat)
        } }
        return record(appName).copy(lines = entries.map(WeiboTopic::display), partial = !complete, pages = pages,
            weibo = snapshot, items = items)
    }

    private fun record(label: String) = GuiCollection(packageName, label, System.currentTimeMillis(), emptyList(), false,
        reviewDay = review?.day?.toString().orEmpty())

    private suspend fun savePending(evidence: JsonObject? = null): JsonObject {
        val record = withRankedLead(requireNotNull(pending) { "没有待保存的本次采集结果" }, evidence)
        // This commits an already verified record and does not read the target window.
        if (!collection.results.save(activity, record) {
                check(!closed && record.sourcePackage == packageName) { "本次采集已结束或目标应用已变更" }
                GuiControlEntry.foreground(activity)
            }) throw CollectionDeclined()
        pending = null
        val summary = record.previewLines().joinToString("\n")
        return buildJsonObject {
            put("pages", record.pages)
            put("lines", record.lines.size)
            if (record.items.isNotEmpty()) put("items", JsonArray(record.items))
            put("saved_summary", summary)
            put("response", summary)
        }
    }

    private fun withRankedLead(record: GuiCollection, evidence: JsonObject?): GuiCollection {
        val board = record.weibo ?: return record
        val title = board.entries.firstOrNull { it.rank == 1 }?.title ?: return record
        if (evidence?.text("topic_title") != title) return record
        val excerpt = evidence.text("summary").take(260)
        if (excerpt.replace(title, "").trim().length < 12) return record
        return record.copy(weibo = board.copy(lead = WeiboLead(title, excerpt)))
    }

    private fun showPreview(opened: BackgroundDisplay) {
        val agent = opened.agentDisplay ?: return
        val token = activity.window.decorView.windowToken ?: return
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val card = MikaDisplayCard(activity, appName, agent, scope,
            MikaPreviewState(zoomed = true, hidden = false), false, null, ownerToken = token) {
            activeStep?.cancel(CancellationException("用户停止采集"))
            close()
        }
        try {
            card.show()
            preview = card
            previewScope = scope
        } catch (failure: RuntimeException) {
            scope.cancel()
            android.util.Log.w("ClawMateDisplay", "Unable to attach task preview", failure)
        }
    }

    private fun releaseDisplay() {
        port = null
        display?.close()
        display = null
        previewScope?.cancel()
        previewScope = null
        preview?.close()
        preview = null
        expectedPage = ""
        chatTitle = ""
        observedWeibo = null
    }

    override fun close() {
        closed = true
        activeStep?.cancel(CancellationException("任务已关闭"))
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) releaseDisplay()
        else android.os.Handler(android.os.Looper.getMainLooper()).post(::releaseDisplay)
    }

    private companion object {
        const val WECHAT = "com.tencent.mm"
        const val WEIBO_BOARD = "微博实时热搜主榜，包含数字名次和热搜标题"
        const val WEIBO_READ = "抄录当前画面主榜数字名次、标题和可见热度。每条填写 text、rank、heat。" +
            "跳过置顶未编号内容及其他分区，不推测名次。超过第 50 名的内容不读取。" +
            "这是分页扫描，当前页读完不能作为结束条件。仅在看到第 50 名、其他榜单分区或明确的列表末尾时置 end=true。"

        private fun isWeiboBoardLabel(label: String): Boolean = label.contains("微博实时热搜主榜")

        private fun weiboTopic(entry: CollectionEntry): WeiboTopic? {
            entry.rank?.let { return WeiboTopic(entry.text, it, entry.heat) }
            val numbered = Regex("^(?:第\\s*)?([1-9]\\d?)\\s*(?:名|[.、．:：])\\s*(.+)$").matchEntire(entry.text) ?: return null
            val rank = numbered.groupValues[1].toInt().takeIf { it in 1..WEIBO_BOARD_SIZE } ?: return null
            return WeiboTopic(numbered.groupValues[2], rank, entry.heat)
        }

        fun actionOutput(step: WorkflowStep, record: GuiCollection? = null, includeLeadCandidate: Boolean = false) = buildJsonObject {
            put("action", step.action)
            record?.let {
                put("pages", it.pages); put("lines", it.lines.size); put("partial", it.partial)
                if (it.items.isNotEmpty() || step.raw["collection_fields"] != null) put("items", JsonArray(it.items))
                it.weibo?.let { board -> put("first_ranked_title",
                    if (includeLeadCandidate) board.entries.firstOrNull { row -> row.rank == 1 }?.title.orEmpty() else "") }
            }
        }
    }
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putResultImages(paths: List<String>) {
    put("result_screenshot_path", paths.last())
    put("result_screenshot_paths", buildJsonArray { paths.forEach { add(JsonPrimitive(it)) } })
    put("result_extraction_screenshot_count", paths.size)
}

internal fun pageGesture(view: ScreenSnapshot, direction: String): WorkflowSwipe {
    val w = view.width - 1
    val h = view.height - 1
    require(w > 1 && h > 1) { "任务窗口尺寸无效" }
    fun point(x: Double, y: Double) = (w * x).roundToInt() to (h * y).roundToInt()
    val vertical = point(.50, .76) to point(.50, .28)
    val horizontal = point(.80, .50) to point(.20, .50)
    val (start, end) = when (direction) {
        "down" -> vertical
        "up" -> vertical.second to vertical.first
        "right" -> horizontal
        "left" -> horizontal.second to horizontal.first
        else -> error("滑动方向须为 up、down、left 或 right")
    }
    return WorkflowSwipe(start, end, 550)
}

private fun chatFrameContext(jpeg: ByteArray, labels: List<String>): JsonObject {
    val bitmap = requireNotNull(android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)) { "聊天截图解码失败" }
    val key = try {
        val crc = java.util.zip.CRC32()
        for (y in bitmap.height / 10 until bitmap.height * 85 / 100 step maxOf(1, bitmap.height / 180)) {
            for (x in 0 until bitmap.width step maxOf(1, bitmap.width / 128)) {
                val color = bitmap.getPixel(x, y)
                crc.update((android.graphics.Color.red(color) + 2 * android.graphics.Color.green(color) + android.graphics.Color.blue(color)) / 32)
            }
        }
        crc.value.toString(16)
    } finally { bitmap.recycle() }
    return buildJsonObject {
        put("body_key", key)
        put("time_labels", JsonArray(labels.distinct().take(30).map(::JsonPrimitive)))
    }
}
