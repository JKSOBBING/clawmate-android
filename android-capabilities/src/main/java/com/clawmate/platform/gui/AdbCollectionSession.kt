package com.clawmate.platform.gui

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.util.Base64
import com.clawmate.app.task.model.WorkflowDefinition
import com.clawmate.app.task.model.WorkflowStep
import com.clawmate.app.task.runner.StepOutcome
import com.clawmate.app.task.runner.WorkflowConditionDecision
import com.clawmate.app.task.runner.WorkflowGuiTask
import com.clawmate.app.task.runner.WorkflowModelRequest
import com.clawmate.app.task.runner.WorkflowModelTool
import com.clawmate.app.task.runner.WorkflowRunResult
import com.clawmate.platform.display.BackgroundDisplay
import com.clawmate.platform.mika.MikaEndpoints
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.OpenAiCompatModel
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import java.io.Closeable
import java.io.File
import java.io.IOException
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
    private val onPreviewStop: () -> Unit = {},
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
    @Volatile private var workflowJob: Job? = null
    @Volatile private var activeStep: Job? = null
    @Volatile private var closed = false
    internal var packageName = ""
        private set
    internal var appName = ""
        private set
    private var expectedPage = ""
    private var chatTitle = ""
    private var workflowGoal = ""
    private var pending: GuiCollection? = null
    private var readCondition: ReadCondition? = null
    private val displayId get() = display?.id ?: 0

    internal fun bindWorkflow(definition: WorkflowDefinition, job: Job) {
        workflowJob = job
        workflowGoal = definition.metadata?.description.orEmpty().trim().take(300)
    }

    override fun prepareReadCondition(text: String?, stopWhenMatched: Boolean) {
        readCondition = text?.let { ReadCondition(it, stopWhenMatched) }
    }

    override suspend fun evaluateNaturalCondition(text: String, evidence: JsonObject): WorkflowConditionDecision =
        withContext(Dispatchers.Main.immediate) {
            check(!closed) { "工作流已结束" }
            val screen = port
            try {
                val frame = screen?.let {
                    it.waitStable(1_200)
                    awaitCollectionFrame(it)
                }
                decider.evaluateCondition(text, evidence, screen, frame)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: CollectionDeclined) {
                throw CancellationException("用户取消采集")
            } catch (_: Exception) {
                WorkflowConditionDecision("unknown", "无法取得有效的 Decider 条件判定")
            }
        }

    override suspend fun execute(step: WorkflowStep, goal: String, openOnly: Boolean): StepOutcome = runStep {
        activePort()
        val extract = (step.raw["extract_result"] as? JsonPrimitive)?.booleanOrNull == true
        val count = (step.raw["extract_result_screenshot_count"] as? JsonPrimitive)?.intOrNull ?: 2
        require(!extract || count in 1..WorkflowResultImages.MAX_COUNT) { "每个 GUI 步骤最多保存 8 张结果截图" }
        images.begin(if (extract) count else 0)
        val contact = step.raw.text("conversation_title")
        require(contact.isEmpty() || contact.length <= 120 && contact.none(Char::isISOControl) && contact in goal) {
            "会话标题需与操作说明中的目标一致，且不能超过 120 字"
        }
        val ready = step.raw.text("ready_text")
        val allowTextInput = (step.raw["allow_text_input"] as? JsonPrimitive)?.booleanOrNull ?: true
        val checkArrivalBeforeAction = (step.raw["check_arrival_before_action"] as? JsonPrimitive)?.booleanOrNull != false
        val arrivalRule = WorkflowArrivalRule.from(step.raw)
        val arrivalMarker = ready.ifEmpty {
            if (arrivalRule == null && contact.isEmpty()) defaultCollectionArrivalMarker(packageName, goal) else ""
        }
        val search = step.raw["search_result"] as? JsonObject
        val clues = buildList {
            add(goal)
            if (arrivalMarker.isNotEmpty()) add("可见的到达标志：$arrivalMarker")
            arrivalRule?.let { add(it.prompt) }
            if (search != null) add("按截图核对该节点的搜索结果配置：${search.toString().take(1800)}")
        }.joinToString("\n")
        val answer = navigate(clues, limit = step.maxSteps?.coerceAtMost(40)?.toInt() ?: 20, contact = contact,
            arrival = arrivalMarker.ifEmpty { goal }, allowTextInput = allowTextInput, arrivalMarker = arrivalMarker,
            checkArrivalBeforeAction = checkArrivalBeforeAction, arrivalRule = arrivalRule)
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

    override suspend fun action(step: WorkflowStep): StepOutcome = runStep {
        when (step.action) {
            GuiCollectionWorkflow.OPEN -> openCollection(step)
            GuiCollectionWorkflow.READ -> readCollection(step)
            GuiCollectionWorkflow.PREVIEW -> savePending(step)
            "position" -> {
                val position = step.raw.text("position_at").ifEmpty { "first" }
                require(position in setOf("first", "last")) { "定位位置无效" }
                check(chatTitle.isEmpty() || collection.chatTarget.reached == chatTitle) { "定位前请先核实指定会话" }
                requireAccepted(activePort().seekCollectionBoundary(last = position == "last"))
                actionOutput(step)
            }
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
        setOf("position", "app_start", "app_stop", "click", "click_input", "input", "press_back", "back", "keyevent")

    override suspend fun saveSummaries(step: WorkflowStep, result: WorkflowRunResult): StepOutcome = runStep {
        activePort()
        if (!collection.saveSummary(packageName, appName, result, collection.historyReceipt(result))) throw CollectionDeclined()
        buildJsonObject { put("action", step.action); put("saved", collection.savedRecord) }
    }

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

    private suspend fun openApp(requested: String, goal: String) {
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
        val selected = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(target, app.activityInfo.name)
        val label = app.loadLabel(activity.packageManager).toString().take(60)
        var candidate: BackgroundDisplay? = null
        try {
            val opened = withContext(Dispatchers.IO) {
                BackgroundDisplay.openForAgent(activity, selected)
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
        checkArrivalBeforeAction: Boolean = true,
        arrivalRule: WorkflowArrivalRule? = null,
    ): String {
        if (contact.isNotEmpty()) {
            chatTitle = contact
            expectedPage = "标题精确为「$contact」的会话"
            collection.chatTarget.reached = ""
        }
        val answer = decider.navigate(activePort(), appName, goal, limit, contact,
            allowTextInput = allowTextInput, arrivalMarker = arrivalMarker,
            checkArrivalBeforeAction = checkArrivalBeforeAction, arrivalRule = arrivalRule)
        expectedPage = if (contact.isNotEmpty()) "标题精确为「$contact」的会话" else arrival
        chatTitle = contact
        collection.chatTarget.reached = contact
        return answer
    }

    private suspend fun openCollection(step: WorkflowStep): JsonObject {
        val target = step.raw.text("package_name")
        val appName = step.raw.text("app_name")
        require(target.isNotEmpty() || appName.isNotEmpty()) { "请在打开应用节点选择目标应用" }
        require(appName.length <= 1000 && !appName.contains("\${")) { "应用名称过长或含未解析变量" }
        openApp(target, appName)
        pending = null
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
            put("reused_screenshot", screen.lastStandaloneScreenshotReused)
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
        val result = requireAccepted(screen.workflowSwipe(gesture))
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
        val condition = readCondition
        readCondition = null
        val prompt = step.raw.text("task_description")
        val limit = (step.raw["page_limit"] as? JsonPrimitive)?.intOrNull ?: 1
        require(limit in 1..WORKFLOW_TEXT_COLLECTION_PAGE_LIMIT) { "采集页数须为 1 至 $WORKFLOW_TEXT_COLLECTION_PAGE_LIMIT" }
        val direction = step.raw.text("direction").ifEmpty { "down" }
        val itemLimit = step.raw["item_limit"]?.let {
            (it as? JsonPrimitive)?.intOrNull?.takeIf { n -> n in 0..80 } ?: error("采集条数上限须为 0 至 80")
        } ?: 0
        val fields = CollectionFields.parse(step.raw["collection_fields"])
        val mode = step.raw.text("result_mode").ifEmpty { "replace" }
        require(mode in setOf("replace", "append", "inspect")) { "采集结果处理方式无效" }
        val rankMax = step.raw["rank_max"]?.let {
            (it as? JsonPrimitive)?.intOrNull?.takeIf { max -> max in 1..MAX_RANKED_COLLECTION_ENTRIES }
                ?: error("榜单末位须为 1 至 $MAX_RANKED_COLLECTION_ENTRIES")
        }
        if (rankMax != null) {
            require(fields.ranked && mode != "append") { "榜单采集需要排名、标题和热度字段，并在同一读取节点配置分页" }
        }
        val readLimit = itemLimit.takeIf { it > 0 } ?: 80
        val priorRows = pending?.lines.orEmpty().takeIf { mode == "append" }.orEmpty()
        if (mode == "replace") pending = null
        val read = readPages(prompt.ifEmpty { "按原文抄录目标内容。列表只读取条目，不抄录导航、输入框或按钮。" },
            limit, direction, readLimit, fields, review.takeUnless { mode == "inspect" }, rankMax, condition, priorRows)
        if (mode == "append") pending = pending?.appending(read.record) ?: read.record
        if (mode == "replace") pending = read.record
        return actionOutput(step, read.record, includeLeadCandidate = itemLimit == 0, end = read.end,
            conditionDecision = read.conditionDecision, reachedLastRank = read.reachedLastRank)
    }

    private data class ReadCondition(val text: String, val stopWhenMatched: Boolean)
    private data class PageRead(
        val record: GuiCollection,
        val end: Boolean,
        val conditionDecision: WorkflowConditionDecision?,
        val reachedLastRank: Boolean? = null,
    )

    private suspend fun readPages(prompt: String, limit: Int, direction: String, maxEntries: Int,
        fields: CollectionFields, dateFilter: DailyReview?, rankMax: Int?, condition: ReadCondition?, priorRows: List<String>,
    ): PageRead {
        require(direction in setOf("up", "down")) { "翻页方向无效" }
        val first = record(appName)
        val ranked = rankMax?.let { RankedCollectionRows(it, maxEntries) }
        val untilRankedCondition = ranked != null && condition?.stopWhenMatched == true
        val expectedRank = condition?.text?.let(::readConditionExpectedRank)
        val accumulator = GuiCollectionAccumulator()
        val collectedFields = linkedMapOf<String, JsonObject>()
        var partial = false
        var matched = false
        var scanned = 0
        var end = false
        var decision: WorkflowConditionDecision? = null
        var pagesWithoutNewRows = 0
        val screen = activePort()
        for (page in 1..limit) {
            screen.waitStable(1_200)
            val frame = awaitCollectionFrame(screen)
            val observedAt = dateFilter?.now()
            val task = if (workflowGoal.isEmpty()) "" else "任务目标：$workflowGoal。"
            val entryCount = ranked?.size ?: accumulator.entryCount
            val remaining = (ranked?.limit ?: maxEntries) - entryCount
            val evidence = condition?.let {
                val rows = (priorRows + collectedFields.keys).distinct()
                buildJsonObject {
                    put("已核实去重条数", ranked?.size ?: rows.size)
                    if (ranked != null) put("已核实名次", JsonArray(ranked.confirmedRanks.sorted().map(::JsonPrimitive)))
                    if (rows.isNotEmpty()) put("先前条目", JsonArray(rows.take(80).map { JsonPrimitive(it.take(96)) }))
                }
            }
            val result = try {
                decider.inspect(screen, appName, expectedPage,
                    "$task$prompt 当前为第 $page 页，之前已记录 $entryCount 条，剩余名额 $remaining。", frame,
                    fields = fields, condition = condition?.text, conditionEvidence = evidence)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (declined: CollectionDeclined) {
                throw declined
            } catch (failure: Exception) {
                if (ranked == null || ranked.size == 0) throw failure
                if (condition != null) decision = WorkflowConditionDecision("unknown", "当前页读取失败，无法核实条件")
                break
            }
            if (!result.matches) {
                check(matched) { "Decider 未核实当前画面是本次采集的目标页面" }
                partial = true
                decision = result.conditionDecision
                break
            }
            matched = true
            scanned++
            val added = if (ranked != null) ranked.append(result.entries) else {
                val eligible = result.entries.filter { entry ->
                    dateFilter == null || dateFilter.matches(entry.date, requireNotNull(observedAt), chatClock = chatTitle.isNotEmpty())
                }
                val entries = eligible.associateByTo(linkedMapOf()) { entry ->
                    if (entry.fields.isEmpty()) entry.text else entry.fields.entries.joinToString(" · ") {
                        (key, value) -> "$key：${(value as JsonPrimitive).content}"
                    }.take(500)
                }
                val rows = entries.keys.filter { it !in collectedFields }.take(remaining)
                if (eligible.isNotEmpty() && !fields.isEmpty && eligible.any { it.fields.isEmpty() }) partial = true
                for (text in rows) collectedFields.putIfAbsent(text, entries[text]?.fields ?: JsonObject(emptyMap()))
                accumulator.append(first.copy(lines = rows))
            }
            decision = result.conditionWithVerifiedRank(ranked?.confirmedRanks, expectedRank)
            // A page can look like the list's end before a configured rank is verified.
            end = ranked?.reachedLastRank == true || result.end && !untilRankedCondition
            pagesWithoutNewRows = if (added) 0 else pagesWithoutNewRows + 1
            val noProgress = if (untilRankedCondition) pagesWithoutNewRows >= 2
                else !added && (dateFilter == null || ranked != null) && page > 1
            if (condition?.stopWhenMatched == true && decision?.state == "matched" || end || ranked?.finished == true || noProgress) break
            if (page == limit || !accumulator.hasCapacity || accumulator.entryCount >= maxEntries) {
                partial = partial || accumulator.entryCount < maxEntries && (limit > 1 || !accumulator.hasCapacity)
                break
            }
            val moved = requireAccepted(screen.workflowSwipe(pageGesture(frame.screen, direction)))
            if (moved.changed == false) break
        }
        check(matched) { "尚未核实目标页" }
        if (ranked != null) return PageRead(ranked.record(first, scanned), end, decision,
            rankMax in ranked.confirmedRanks)
        val record = accumulator.record(first, incomplete = partial)
        val structured = if (fields.isEmpty) emptyList() else record.lines.map { collectedFields.getValue(it) }
        return PageRead(record.copy(pages = scanned, items = structured), end, decision)
    }

    private fun GuiCollection.appending(page: GuiCollection): GuiCollection {
        check(sourcePackage == page.sourcePackage) { "无法合并来自不同应用的采集结果" }
        val unique = linkedMapOf<String, JsonObject?>()
        for ((index, line) in lines.withIndex()) unique.putIfAbsent(line, items.getOrNull(index))
        for ((index, line) in page.lines.withIndex()) unique.putIfAbsent(line, page.items.getOrNull(index))
        val combined = GuiCollectionAccumulator().apply {
            append(this@appending.copy(lines = unique.keys.toList()))
        }.record(this, incomplete = partial || page.partial)
        val names = combined.lines
        val fields = if (items.isEmpty() && page.items.isEmpty()) emptyList() else
            names.map { unique[it] ?: JsonObject(emptyMap()) }
        return copy(lines = names, items = fields, pages = pages + page.pages, weibo = null,
            partial = combined.partial || page.partial || unique.size > names.size)
    }

    private fun record(label: String) = GuiCollection(packageName, label, System.currentTimeMillis(), emptyList(), false,
        reviewDay = review?.day?.toString().orEmpty())

    private suspend fun savePending(step: WorkflowStep): JsonObject {
        val staged = pending
        val allowEmpty = (step.raw["allow_empty"] as? JsonPrimitive)?.booleanOrNull == true
        if (allowEmpty && (staged == null || staged.lines.isEmpty())) {
            pending = null
            return actionOutput(step, staged)
        }
        val evidence = step.raw["_verified_collection_summary"] as? JsonObject
        val record = withRankedLead(requireNotNull(staged) { "没有待保存的本次采集结果" }, evidence)
        // This commits an already verified record and does not read the target window.
        if (!collection.results.save(activity, record) {
                check(!closed && record.sourcePackage == packageName) { "本次采集已结束或目标应用已变更" }
                GuiControlEntry.foreground(activity)
            }) throw CollectionDeclined()
        pending = null
        val summary = record.previewLines().joinToString("\n")
        return buildJsonObject {
            put("action", step.action)
            put("saved", collection.savedRecord)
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
            (workflowJob ?: activeStep)?.cancel(CancellationException("用户取消采集"))
            try {
                onPreviewStop()
            } finally {
                close()
            }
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
    }

    override fun close() {
        closed = true
        activeStep?.cancel(CancellationException("任务已关闭"))
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) releaseDisplay()
        else android.os.Handler(android.os.Looper.getMainLooper()).post(::releaseDisplay)
    }

    private companion object {
        fun actionOutput(step: WorkflowStep, record: GuiCollection? = null, includeLeadCandidate: Boolean = false,
            end: Boolean? = null, conditionDecision: WorkflowConditionDecision? = null,
            reachedLastRank: Boolean? = null) = buildJsonObject {
            put("action", step.action)
            end?.let { put("end", it) }
            reachedLastRank?.let { put("reached_last_rank", it) }
            conditionDecision?.let { decision ->
                put("condition_decision", buildJsonObject { put("state", decision.state); put("reason", decision.reason) })
            }
            record?.let {
                put("pages", it.pages); put("lines", it.lines.size); put("partial", it.partial)
                if (it.items.isNotEmpty() || step.raw["collection_fields"] != null) put("items", JsonArray(it.items))
                if (step.raw["rank_max"] != null) put("first_ranked_title", if (includeLeadCandidate)
                    it.items.firstOrNull { row -> (row["rank"] as? JsonPrimitive)?.intOrNull == 1 }?.text("title").orEmpty()
                    else "")
            }
        }
    }
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putResultImages(paths: List<String>) {
    put("result_screenshot_path", paths.last())
    put("result_screenshot_paths", buildJsonArray { paths.forEach { add(JsonPrimitive(it)) } })
    put("result_extraction_screenshot_count", paths.size)
}

// Supply the missing markers for bundled routes already saved on a device.
internal fun defaultCollectionArrivalMarker(packageName: String, goal: String): String {
    val route = goal.filterNot(Char::isWhitespace).trimEnd('。', '！', '.', '!')
    return when (packageName) {
        "tv.danmaku.bili" -> when (route) {
            "请打开「我的→历史记录」", "我的→历史记录", "进入个人中心，打开历史记录页面，查看浏览记录" ->
                "顶部标题为「历史记录」，下方同一排有「全部」和「视频」分类，并显示历史记录或明确的空列表。个人中心的历史记录入口不算到达。"
            else -> ""
        }
        "com.xingin.xhs" -> when (route) {
            "请打开「我→浏览记录」", "我→浏览记录", "菜单→浏览记录", "打开小红书，进入个人中心，打开浏览记录页面，查看浏览记录" ->
                "顶部页面标题为「浏览记录」，正文是已浏览的笔记或明确的无浏览记录提示。个人主页、菜单和公开搜索页不算到达。"
            else -> ""
        }
        "ctrip.android.view" -> when (route) {
            "请打开「我的→待付款→全部」", "我的→待付款→全部", "点击“我的”，进入待付款界面，切换到“全部”标签，查看当前界面的订单" ->
                "当前是携程的订单列表，「全部」是已选中的订单分类，下面有订单或明确的无订单提示。个人中心入口、仍选中的待付款标签或支付页面不算到达。"
            else -> ""
        }
        else -> ""
    }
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
