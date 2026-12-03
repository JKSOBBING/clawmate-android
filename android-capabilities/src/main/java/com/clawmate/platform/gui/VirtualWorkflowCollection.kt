package com.clawmate.platform.gui

import android.app.Activity
import com.clawmate.app.task.model.WorkflowStep
import com.clawmate.app.task.runner.WorkflowModelRequest
import com.clawmate.app.task.runner.WorkflowModelTool
import com.clawmate.platform.mika.MikaVisionConfig
import com.clawmate.platform.mika.mikaVisionService
import com.wangzan101.mika.core.gate.IrreversibleDetector
import com.wangzan101.mika.core.record.RunSink
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.UiElement
import com.wangzan101.mika.core.uistate.VisibleTextLine
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import org.json.JSONObject

internal const val WECHAT_CHAT_BODY_TOP = 84

internal fun wechatChatBodyBottom(screen: ScreenSnapshot): Int =
    screen.elements.filter { it.editable && it.bounds.size == 4 && it.bounds[1] in 510..980 }
        .minOfOrNull { it.bounds[1] }?.coerceAtMost(923) ?: 915

internal fun collectionPrerequisite(labels: List<String>): String? {
    val login = labels.any { it in setOf("手机号登录/注册", "手机号码登录/注册", "淘宝用户快速登录", "手机号快捷登录") } ||
        labels.any { it == "其他登录方式" } && labels.any { it.contains("登录") && it != "其他登录方式" }
    return if (login) "目标应用要求登录，请在目标应用中自行登录后重试" else null
}

internal class CollectionDeclined : IllegalStateException("已取消本次采集，未保存")

internal class WechatCaptureTarget(val requested: String? = null) {
    var reached = ""

    suspend fun requirePage(verify: suspend (String) -> Unit) {
        val title = requested ?: reached
        if (title.isNotEmpty()) verify(title)
    }
}

/** All screen reads and actions use the same target-bound virtual display. Model reads use the approved collection service. */
internal class VirtualWorkflowCollection(private val activity: Activity, private val authorization: WorkflowModelTool,
    private val review: DailyReview? = null,
    private val directChatCapture: Boolean = false,
) {
    val results = CollectionResults(review)
    val savedRecord get() = results.savedRecord

    fun isNamedChatResult(target: String, result: com.clawmate.app.task.runner.WorkflowRunResult): Boolean =
        directChatCapture && review == null && target == "com.tencent.mm" &&
            chatTarget.reached.isNotEmpty() && result.steps.any { it.output?.get("capture_only") == JsonPrimitive(true) }

    internal val namedChat get() = directChatCapture && review == null

    internal data class HistoryReceipt(val partial: Boolean, val message: String)

    internal fun historyReceipt(result: com.clawmate.app.task.runner.WorkflowRunResult): HistoryReceipt? {
        if (!namedChat) return null
        val pages = result.steps.mapNotNull { step ->
            (step.output?.get("structured_output") as? JsonObject)?.takeIf { "continue_history" in it }
        }
        if (pages.isEmpty()) return null
        val missed = pages.count { it["unreadable_page"] == JsonPrimitive(true) }
        val reason = when (pages.last()["history_end"]?.jsonPrimitive?.contentOrNull) {
            "older_date" -> "已翻到今天以前的消息"
            "no_movement" -> "连续两次向前翻页后画面未移动"
            "no_today_messages" -> "当前页未确认有今天的消息"
            else -> ""
        }
        val partial = missed > 0 || reason.isEmpty() || result.status != com.clawmate.app.task.runner.RunStatus.SUCCESS
        val scanned = pages.count { it["unchanged_page"] != JsonPrimitive(true) }
        val stop = reason.ifEmpty {
            if (result.status == com.clawmate.app.task.runner.RunStatus.SUCCESS) "达到翻页上限" else result.message
        }
        val note = if (missed > 0) "，其中 $missed 页未能读清" else ""
        val state = if (partial) "部分采集" else "采集完成"
        return HistoryReceipt(partial, "$state：检查了 $scanned 页$note；$stop")
    }

    suspend fun saveSummary(target: String, label: String, result: com.clawmate.app.task.runner.WorkflowRunResult, history: HistoryReceipt? = null): Boolean {
        val saveNamedChat = isNamedChatResult(target, result)
        val lines = if (saveNamedChat) result.summaryEntries.flatMap { wechatTranscriptMessages(it.text) }
        else if (review == null) result.resultSummary.lines().filter(String::isNotBlank)
        else if (target == "com.tencent.mm") result.steps.flatMap { step ->
            val output = step.output
            if (step.status != com.clawmate.app.task.runner.RunStatus.SUCCESS || output == null ||
                output["capture_only"] != JsonPrimitive(true)) return@flatMap emptyList()
            val capturedDay = (output["capture_day"] as? JsonPrimitive)?.contentOrNull?.let { date ->
                runCatching { java.time.LocalDate.parse(date) }.getOrNull()
            } ?: return@flatMap emptyList()
            review.chat((output["response"] as? JsonPrimitive)?.content.orEmpty().lines(), capturedDay.atStartOfDay(review.zone))
        }.distinct() else review.confirmedScreenshotRows(result.steps)
        val pages = result.steps.count { step ->
            val output = step.output
            step.status == com.clawmate.app.task.runner.RunStatus.SUCCESS && output?.get("capture_only") == JsonPrimitive(true) &&
                (output["structured_output"] as? JsonObject)?.get("unchanged_page") != JsonPrimitive(true)
        }.coerceAtLeast(1)
        val source = if (saveNamedChat) "$label · ${chatTarget.reached}" else label
        val extractionFailed = result.steps.any { it.output?.get("result_extraction_error") != null }
        return results.save(activity, GuiCollection(target, source, System.currentTimeMillis(), lines,
            partial = history?.partial == true || result.hasSummaryReadFailure || extractionFailed,
            pages = pages, reviewDay = review?.day?.toString().orEmpty(),
            summary = history?.message ?: if (saveNamedChat && lines.isEmpty()) "本次未采集到可核实的文字消息" else ""))
    }

    val requests = AtomicInteger()
    val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .readTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            if (chain.request().method == "POST") requests.incrementAndGet()
            chain.proceed(chain.request())
        }.build()
    private var pending: GuiCollection? = null
    private var accountPage: AccountCollectionPage? = null
    private var accountWindow: Int? = null
    internal var chatTarget = WechatCaptureTarget()
    private var readyText = ""
    private var readyId = ""
    private var orderDetails: EleOrderDetails? = null

    companion object {
        private val wechatDateSeparator = Regex(
            """^(?:昨天|前天|上周(?:[一二三四五六日天])?|(?:星期|周|礼拜)[一二三四五六日天]|(?:\d{4}年)?\d{1,2}月\d{1,2}日|\d{4}[-./]\d{1,2}[-./]\d{1,2})(?:(?:凌晨|早上|上午|中午|下午|晚上)?\d{1,2}[:：]\d{2})?$"""
        )
        private val wechatTodaySeparator = Regex("""^(?:今天)?(?:凌晨|早上|上午|中午|下午|晚上)?(?:[01]?\d|2[0-3])[:：][0-5]\d$""")
        val actions = setOf("collection_open_app", "collection_navigate", "collection_read_pages", "collection_model_read", "collection_preview")
    }

    private fun WorkflowStep.field(key: String) = (raw[key] as? JsonPrimitive)?.content.orEmpty().trim()
    internal suspend fun safeScreen(port: ScreenPort, target: String): ScreenSnapshot {
        val screen = port.snapshot()
        check(screen.packageName == target && screen.hasWindow && !screen.protected && !screen.changedDuringRead &&
            screen.elements.none { it.secret }) { "目标页面受保护、窗口已变化或尚未就绪" }
        val labels = screen.elements.map { it.name.trim() }
        val prerequisite = collectionPrerequisite(labels)
        check(prerequisite == null) { prerequisite.orEmpty() }
        return screen
    }

    suspend fun config(reason: String): MikaVisionConfig {
        val response = authorization.evaluate(WorkflowModelRequest("", "collection_authorize", reason, "", null))
        if (response == "cancel") throw CollectionDeclined()
        val credentials = JSONObject(response)
        return requireNotNull(MikaVisionConfig.parse(credentials.getString("url"), credentials.getString("model"), credentials.optString("key"),
            MikaVisionConfig.workflowHttpOrigin(activity))) {
            "请为本次接管配置 HTTPS 模型"
        }
    }

    suspend fun chooseEntry(label: String, name: String, proof: String, options: List<DeciderEntry>,
        screenshot: suspend () -> ByteArray): Int {
        require(options.isNotEmpty() && options.size <= 60) { "当前页面没有可核验的入口" }
        val destination = config("$label · 定位“$name”入口，将发送当前目标窗口截图和候选控件名称")
        return WorkflowDecider.choose(destination, http, "定位“$name”入口。到达标志：$proof。", options, screenshot())
    }

    private suspend fun chooseOnPort(port: ScreenPort, target: String, label: String, name: String, proof: String,
        options: List<UiElement>, observed: ScreenSnapshot): Int {
        suspend fun checkFrame() {
            val now = safeScreen(port, target)
            check(now.width == observed.width && now.height == observed.height && now.elements == observed.elements) {
                "等待 Decider 期间页面已变化，请重新运行"
            }
            check(com.wangzan101.mika.core.uistate.ScreenDiagnosis.paymentText(now.elements.map { it.name }) == null) {
                "请自行处理付款页面"
            }
        }
        return chooseEntry(label, name, proof, options.map { DeciderEntry(it.name, it.bounds) }) {
            checkFrame()
            requireNotNull(port.screenshotPng()) { "无法捕获目标窗口" }.also { checkFrame() }
        }
    }

    private fun matches(element: UiElement, name: String, id: String): Boolean =
        if (id.isNotEmpty()) element.resourceId == id || element.resourceId?.substringAfterLast('/') == id
        else name.isNotEmpty() && element.name.trim() == name

    private suspend fun navigate(port: ScreenPort, target: String, label: String, name: String, id: String, ready: String, proofId: String) {
        require((name.isNotBlank() || id.isNotBlank()) && (ready.isNotBlank() || proofId.isNotBlank())) { "导航步骤需要入口和到达标志" }
        port.waitStable(1500)
        var screen = safeScreen(port, target)
        fun arrived(s: ScreenSnapshot): Boolean = s.elements.any {
            matches(it, ready, proofId) && (ready != name || proofId != id || !it.clickable || "selected" in it.states)
        }
        // Imported routes can start behind the same drawn splash as a built-in account task.
        var attempts = 0
        while (attempts++ < 12 && !arrived(screen) && screen.elements.none { matches(it, name, id) }) {
            val ocr = port.readVisibleText().orEmpty()
            if (!CollectionSplash.dismiss(port, screen, ocr) { safeScreen(port, target) }) break
            delay(400)
            screen = safeScreen(port, target)
        }
        val verifyHeading = name == ready && id.isEmpty() && proofId.isEmpty()
        if (verifyHeading && centeredHeading(port, name)) return
        val exact = screen.elements.filter { matches(it, name, id) }
        if (arrived(screen) && (exact.isEmpty() || ready != name || proofId.isNotEmpty())) return
        val entry = exact.filter { it.clickable }.singleOrNull() ?: exact.singleOrNull()
        val recognized = if (entry == null && exact.isEmpty() && name.isNotBlank() && id.isEmpty())
            port.readVisibleText().orEmpty().singleOrNull { it.text.trim() == name && it.bounds.size == 4 } else null
        val action = if (entry != null) port.tapRef(entry.ref, screen.snapshotId) else if (recognized != null) {
            val b = recognized.bounds
            val current = safeScreen(port, target)
            check(current.elements == screen.elements) { "文字定位期间页面已变化" }
            port.tapXY((b[0] + b[2]) * (current.width - 1) / 1998, (b[1] + b[3]) * (current.height - 1) / 1998)
        } else {
            val options = screen.elements.filter { it.clickable && !it.editable && !it.secret && it.name.isNotBlank() &&
                IrreversibleDetector.matchName(it.name, screen, it) == null }.take(60)
            check(options.isNotEmpty()) { "当前页面没有可核验的入口" }
            val choice = options[chooseOnPort(port, target, label, name.ifBlank { id }, ready.ifBlank { proofId }, options, screen)]
            val current = safeScreen(port, target)
            val same = current.elements.singleOrNull { it.clickable && it.name == choice.name && it.resourceId == choice.resourceId &&
                it.bounds == choice.bounds }
            checkNotNull(same) { "等待操作期间入口已变化，已停止点按" }
            port.tapRef(same.ref, current.snapshotId)
        }
        check(action is ActionResult.Ok) { "入口点按未成功：$action" }
        repeat(12) {
            delay(220)
            val after = safeScreen(port, target)
            if (verifyHeading && centeredHeading(port, name)) return
            if (arrived(after) && (ready != name || proofId.isNotEmpty() ||
                    after.elements.map { it.name to it.states } != screen.elements.map { it.name to it.states })) return
        }
        error("已点按入口，但未核实到达“${ready.ifBlank { proofId }}”")
    }

    private enum class HeadingCheck { MATCH, WINDOW_UNAVAILABLE, NO_CENTERED_TEXT, DIFFERENT_TEXT }

    internal suspend fun centeredHeading(port: ScreenPort, title: String, expectedPackage: String? = null): Boolean =
        checkHeading(port, title, expectedPackage) == HeadingCheck.MATCH

    private suspend fun checkHeading(port: ScreenPort, title: String, expectedPackage: String?): HeadingCheck {
        val expected = title.filterNot(Char::isWhitespace)
        fun centered(bounds: List<Int>) =
            bounds.size == 4 && bounds[1] >= 0 && bounds[3] <= 105 &&
                (bounds[0] + bounds[2]) / 2 in 430..570

        val screen = port.snapshot()
        if (expectedPackage != null && screen.packageName != expectedPackage ||
            !screen.hasWindow || screen.protected || screen.changedDuringRead) return HeadingCheck.WINDOW_UNAVAILABLE
        if (port !is AdbWorkflowScreenPort && screen.elements.any {
                !it.editable && !it.secret && !it.hint && centered(it.bounds) && it.name.filterNot(Char::isWhitespace) == expected
            }) return HeadingCheck.MATCH
        val header = if (port is CollectionScreenPort) port.readTextRegion(210, 0, 790, 105, false)
            else port.readVisibleText().orEmpty()
        val lines = header.filter { centered(it.bounds) }
        val exact = lines.any { it.text.filterNot(Char::isWhitespace) == expected }
        if (port is AdbWorkflowScreenPort && expectedPackage != null) {
            val recognized = header.map { it.text.filterNot(Char::isWhitespace) }
            val differentCharacters = recognized.filter { it.length == expected.length }
                .minOfOrNull { text -> text.indices.count { text[it] != expected[it] } }
            android.util.Log.i("ClawMateWechat", "title evidence width=${screen.width} height=${screen.height}" +
                " ocrLines=${header.size} centeredLines=${lines.size} exact=$exact" +
                " exactAnywhere=${expected in recognized} sameLengthDifferences=$differentCharacters")
        }
        return when {
            exact -> HeadingCheck.MATCH
            lines.isEmpty() -> HeadingCheck.NO_CENTERED_TEXT
            else -> HeadingCheck.DIFFERENT_TEXT
        }
    }

    internal suspend fun requireCapturePage(port: ScreenPort) {
        chatTarget.requirePage { title -> verifyConversationPage(port, title) }
    }

    internal suspend fun verifyConversationPage(port: ScreenPort, title: String) {
        var different = 0
        repeat(3) { attempt ->
            val outcome = checkHeading(port, title, "com.tencent.mm")
            if (port is AdbWorkflowScreenPort) {
                android.util.Log.i("ClawMateWechat", "title source=adb_display attempt=${attempt + 1} outcome=${outcome.name}")
            }
            if (outcome == HeadingCheck.MATCH) return
            if (outcome == HeadingCheck.DIFFERENT_TEXT) different++
            if (attempt < 2) {
                delay(220)
                port.waitStable(700)
            }
        }
        if (port is AdbWorkflowScreenPort && different < 3) error("未能从虚拟屏截图核实聊天标题，已停止采集")
        error("当前聊天标题与指定联系人不一致，未采集这一页")
    }

    internal suspend fun namedConversationRow(port: ScreenPort, target: String, contact: String,
        searchResults: Boolean = false, proposedBox: List<Int>? = null): List<Int>? {
        val screen = safeScreen(port, target)
        // Full-window OCR can join a row with its timestamp or merge several tab labels.
        // Re-read the label columns at higher resolution before declaring that the row is missing.
        val known = screen.elements.filter { !it.secret && !it.editable && it.bounds.size == 4 }.map { it.name.trim() to it.bounds }
        fun textRows(lines: List<VisibleTextLine>) =
            lines.filter { it.bounds.size == 4 }.map { it.text.trim() to it.bounds }
        val whole = known + textRows(port.readVisibleText().orEmpty())
        val chineseGap = Regex("(?<=[\u3400-\u9fff])\\s+(?=[\u3400-\u9fff])")
        fun sameText(label: String, expected: String) = label == expected || label.replace(chineseGap, "") == expected
        fun isListTab(item: Pair<String, List<Int>>): Boolean {
            val (label, bounds) = item
            val x = (bounds[0] + bounds[2]) / 2
            return bounds[1] >= 865 && (x in 260..485 && sameText(label, "通讯录") || x in 515..740 && sameText(label, "发现"))
        }
        val native = port as? CollectionScreenPort
        val hasTab = whole.any(::isListTab) || !searchResults && native != null &&
            (textRows(native.readTextRegion(255, 865, 490, 998, false)).any(::isListTab) ||
                textRows(native.readTextRegion(510, 865, 740, 998, false)).any(::isListTab))
        if (!searchResults && !hasTab) {
            if (native != null) android.util.Log.i("ClawMateWechat", "row footer=false")
            return null
        }
        val sections = if (searchResults) whole.filter { (text, b) -> b[0] <= 145 && b[1] >= 75 &&
            text.filterNot(Char::isWhitespace) in setOf("联系人", "群聊", "最常使用", "聊天记录", "搜一搜", "小程序", "公众号", "服务") }
            else emptyList()
        fun matching(items: List<Pair<String, List<Int>>>) = items.filter { (label, b) ->
            sameText(label, contact) && b[1] >= 42 && b[3] < 923 &&
                (!searchResults || sections.filter { it.second[3] <= b[1] }.maxByOrNull { it.second[3] }
                    ?.first?.filterNot(Char::isWhitespace) in setOf("联系人", "群聊", "最常使用"))
        }.map { it.second }
        val bounds = matching(whole).ifEmpty {
            if (native == null) emptyList() else matching(textRows(native.readTextRegion(145, 76, 800, 918, true)))
                .filter { it[0] in 152..340 && it[2] < 795 }
        }.ifEmpty {
            if (native == null || proposedBox == null || proposedBox[0] !in 145..350 ||
                proposedBox[2] !in 180..800 || proposedBox[1] < 76 || proposedBox[3] > 918) return@ifEmpty emptyList()
            val midY = (proposedBox[1] + proposedBox[3]) / 2
            // Read the full primary-label column, not a box clipped to a possible prefix of another name.
            val local = matching(textRows(native.readTextRegion(145, midY - 17, 800, midY + 17, false)))
                .filter { it[0] in 152..340 && it[2] < 795 }
            android.util.Log.i("ClawMateWechat", "row proposedMidY=$midY localMatches=${local.size}")
            local
        }
        val rows = bounds.map { (it[1] + it[3]) / 2 }
        if (native != null) android.util.Log.i("ClawMateWechat", "row footer=$hasTab search=$searchResults " +
            "matches=${bounds.size} minY=${rows.minOrNull()} maxY=${rows.maxOrNull()}")
        if (bounds.isEmpty()) return null
        check(rows.maxOrNull()!! - rows.minOrNull()!! < 20) { "有多个同名会话，无法唯一确定联系人" }
        return bounds.minBy { (it[2] - it[0]) * (it[3] - it[1]) }
    }

    internal suspend fun chatFrameContext(port: CollectionScreenPort, jpeg: ByteArray, allowLookahead: Boolean = false): JsonObject? {
        if (!directChatCapture || chatTarget.reached.isEmpty()) return null
        val screen = safeScreen(port, "com.tencent.mm")
        val bottom = wechatChatBodyBottom(screen)
        fun label(text: String, bounds: List<Int>): String? {
            if (bounds.size != 4 || bounds[1] < WECHAT_CHAT_BODY_TOP || bounds[3] >= bottom) return null
            val center = (bounds[0] + bounds[2]) / 2
            val value = text.trim()
            if (value.length !in 1..40) return null
            val normalized = value.filterNot(Char::isWhitespace)
            return value.takeIf {
                center in 435..565 && wechatDateSeparator.matches(normalized) ||
                    allowLookahead && center in 460..540 && wechatTodaySeparator.matches(normalized)
            }
        }
        val labels = screen.elements.filter { !it.secret && !it.editable }.mapNotNull { label(it.name, it.bounds) }
            .toMutableSet()
        if (labels.isEmpty() && (allowLookahead || port is AdbWorkflowScreenPort)) {
            labels += port.readTextRegion(330, WECHAT_CHAT_BODY_TOP, 670, bottom, false).mapNotNull { label(it.text, it.bounds) }
        }
        val datedSeparator = labels.any { wechatDateSeparator.matches(it.filterNot(Char::isWhitespace)) }
        val verifiedToday = allowLookahead && !datedSeparator &&
            labels.any { wechatTodaySeparator.matches(it.filterNot(Char::isWhitespace)) }
        return buildJsonObject {
            put("body_key", port.chatImageKey(jpeg, bottom))
            if (verifiedToday) put("verified_today", true)
            if (datedSeparator) put("dated_separator", true)
            put("time_labels", buildJsonArray { labels.forEach { add(JsonPrimitive(it)) } })
        }
    }

    internal suspend fun openWechatConversation(port: CollectionScreenPort, target: String, label: String, step: WorkflowStep,
        sink: RunSink, contact: String): JsonObject {
        require(target == "com.tencent.mm" && contact.isNotBlank()) { "请核对微信和本次采集的联系人" }
        val result = WorkflowDeciderStep.run(this, port, target, label, step, sink, contact)
        chatTarget.reached = contact
        return result
    }

    private suspend fun openPath(step: WorkflowStep, port: ScreenPort, target: String, label: String) {
        pending = null
        chatTarget.reached = ""
        val instructions = step.field("task_description")
        val contact = step.field("contact_name")
        val explicit = step.raw["route"] as? JsonArray
        val route = when {
            explicit != null -> explicit.map { it.jsonPrimitive.content.trim() }
            target == "com.tencent.mm" -> listOf(contact.ifBlank { error("请先填写本次采集的微信联系人") })
            instructions.contains("「") -> Regex("「([^」]+)」").findAll(instructions)
                .flatMap { it.groupValues[1].split("→").asSequence() }.map { it.trim() }.filter { it.isNotBlank() }.toList()
            instructions.isBlank() -> emptyList()
            instructions.length <= 180 && !instructions.any { it in "。！？" } -> instructions.split("→").map { it.trim() }
            else -> error("请给打开应用步骤填写可核验的入口路径，例如「我的 → 订单」")
        }
        require(route.size <= 12 && route.all { it.length in 1..120 }) { "入口路径无效" }
        readyText = step.field("ready_text").ifBlank { route.lastOrNull().orEmpty() }
        readyId = step.field("ready_id")
        accountWindow = null
        orderDetails = null
        accountPage = if (explicit == null && readyId.isBlank() && step.field("ready_text").isBlank())
            AccountCollectionPage.forRoute(target, route) else null
        if (target == "com.tencent.mm" && explicit == null && contact.isNotBlank()) {
            require(port is CollectionScreenPort) { "打开会话需要工作流虚拟屏" }
            openWechatConversation(port, target, label, step, RunSink.NONE, contact)
            return
        }
        accountPage?.let { page ->
            page.open(port, { safeScreen(port, target) }) { entry, choices, observed ->
                chooseOnPort(port, target, label, entry, page.heading, choices, observed)
            }
            accountWindow = (port as? MikaScreenPort)?.lastObservedWindow
            return
        }
        for ((index, entry) in route.withIndex()) {
            val last = index == route.lastIndex
            navigate(port, target, label, entry, "", if (last) readyText else route[index + 1], if (last) readyId else "")
        }
    }

    private suspend fun collect(step: WorkflowStep, port: ScreenPort, target: String, label: String, visual: Boolean): GuiCollection {
        val limit = step.field("page_limit").ifEmpty { "1" }.toIntOrNull()
        val maxPages = if (!visual && target == AccountCollectionPage.ELE.pkg) 7 else GUI_COLLECTION_PAGE_LIMIT
        require(limit != null && limit in 1..maxPages) { "采集页数须为 1 至 $maxPages" }
        val direction = step.field("direction")
        require(direction in setOf("", "up", "down")) { "翻页方向无效" }
        val prompt = step.field("task_description")
        if (visual) require(prompt.length in 1..1000) { "请填写读屏问题" }
        var pageReader = if (visual) {
            val approved = config("$label · 分项读取：将发送问题和目标页的可见文字，纯图像问题按页读图。")
            mikaVisionService(approved, http)
        } else null
        val evidence = pageReader?.let { service ->
            ChatCollectionEvidence.plan(prompt) { system, data -> service.ask(system, data, emptyList()) }
        }
        var inspected = 0
        var lastCandidates: List<String>? = null
        val orderReader = if (!visual && accountPage == AccountCollectionPage.ELE) {
            EleOrderDetails(requireNotNull(port as? MikaScreenPort), review) { safeScreen(port, target) }
        } else null
        orderDetails = orderReader
        val accumulator = GuiCollectionAccumulator()
        var limited = false
        val first = GuiCollection(target, label, System.currentTimeMillis(), emptyList(), false, reviewDay = review?.day?.toString().orEmpty())
        for (page in 1..limit) {
            port.waitStable(1400)
            var screen = try { safeScreen(port, target) } catch (failure: IllegalStateException) {
                if (failure is kotlinx.coroutines.CancellationException || evidence?.hasQuotes != true) throw failure
                limited = true
                break
            }
            if (visual && page > 1) pageReader = mikaVisionService(config("$label · 读取第 ${page} 页用于本次采集"), http)
            val account = accountPage.takeUnless { visual }
            var accountLines: List<String> = emptyList()
            var visibleOrders = emptyList<AccountCollectionPage.OrderCard>()
            if (account != null) {
                var onList = false
                for (attempt in 0..3) {
                    if (attempt > 0) { delay(300); screen = safeScreen(port, target) }
                    val text = if (account == AccountCollectionPage.ELE) port.readVisibleText().orEmpty() else emptyList()
                    visibleOrders = orderReader?.cards(text).orEmpty()
                    val lines = account.records(screen, text)
                    val window = (port as? MikaScreenPort)?.lastObservedWindow
                    // The custom-drawn order list can collapse its tab strip while scrolling.
                    // Require a continuously verified window and a card with a price and item count.
                    val continuedOrders = account == AccountCollectionPage.ELE && window != null && window == accountWindow &&
                        visibleOrders.isNotEmpty()
                    onList = account.onList(screen, text) || continuedOrders
                    if (onList) {
                        accountWindow = window
                        accountLines = if (review != null && account != AccountCollectionPage.ELE)
                            review.page(screen.elements, lines.toSet(), review.now()) else lines
                        if (lines.isNotEmpty() || visibleOrders.isNotEmpty()) break
                    }
                }
                if (!onList && accumulator.entryCount > 0) { limited = true; break }
                check(onList) { "采集目标列表已变化，已停止读取" }
            }
            if (account == null && page == 1 && (readyText.isNotEmpty() || readyId.isNotEmpty())) {
                check(screen.elements.any { matches(it, readyText, readyId) }) { "目标页面标志已消失，已停止采集" }
            }
            if (evidence != null) {
                val body = screen.elements.filter { !it.secret && !it.hint && !it.editable }.map { it.name }
                val inputs = screen.elements.filter { it.editable }.map { it.name }
                val window = (port as? MikaScreenPort)?.lastObservedWindow
                val ocr = if (screen.elements.none { it.editable }) port.readVisibleText().orEmpty().map { it.text } else emptyList()
                val verified = try { safeScreen(port, target) } catch (failure: IllegalStateException) {
                    if (failure is kotlinx.coroutines.CancellationException || !evidence.hasQuotes) throw failure
                    limited = true
                    break
                }
                if (verified.width != screen.width || verified.height != screen.height ||
                    window != (port as? MikaScreenPort)?.lastObservedWindow) {
                    if (evidence.hasQuotes) { limited = true; break }
                    error("读取期间目标页发生变化")
                }
                val candidates = if (review != null) review.page(screen.elements, null, review.now()) else ChatCollectionEvidence.visibleLines((body + ocr).joinToString("\n"), inputs,
                    screen.elements.firstOrNull { it.editable && it.focused }?.name)
                if (page > 1 && candidates == lastCandidates) break
                lastCandidates = candidates
                inspected++
                val service = requireNotNull(pageReader)
                evidence.review(candidates, "$label · 第 ${page} 页") { sys, data -> service.ask(sys, data, emptyList()) }
            }
            val lines = if (evidence != null) emptyList() else if (account != null) {
                (if (orderReader != null && visibleOrders.isNotEmpty())
                    orderReader.pageRecords(visibleOrders) else if (review != null && account == AccountCollectionPage.ELE) emptyList() else accountLines).also {
                    check(review != null || it.isNotEmpty() || page > 1) { "已进入目标页，尚未读到可核实的记录或空列表提示" }
                }
            } else if (review != null) {
                review.page(screen.elements, null, review.now())
            } else if (visual) {
                val image = requireNotNull(port.screenshotPng()) { "当前页面无法截图" }
                requireNotNull(pageReader).ask("根据给定截图回答问题，仅提取可见内容。", prompt, listOf(image)).lines()
            } else {
                screen.elements.filterNot { it.editable }.map { it.name.trim() }.filter { it.isNotEmpty() }.ifEmpty {
                    check(screen.elements.none { it.editable }) { "页面仅含输入框，无法采集可见正文" }
                    port.readVisibleText().orEmpty().map { it.text.trim() }
                }
            }
            val unique = lines.filter { it.isNotBlank() }.map { it.take(500) }.distinct()
            val overlap = orderReader != null && visibleOrders.isNotEmpty() && page > 1
            if (review == null && unique.isEmpty() && page > 1 && account != null && !overlap) { limited = true; break }
            check(review != null || evidence != null || unique.isNotEmpty() || overlap) { "在目标页面未读取到可见内容" }
            val added = evidence != null || accumulator.append(first.copy(lines = unique))
            limited = account != null && page == limit
            if (page == limit || !accumulator.hasCapacity || review == null && !added && account != AccountCollectionPage.ELE) break
            val scroller = if (account == null) screen.elements.firstOrNull { it.scrollable }
                else screen.elements.filter { it.scrollable && it.bounds[3] - it.bounds[1] > 280 && it.bounds[2] - it.bounds[0] > 550 }
                    .sortedByDescending { it.role == "RecyclerView" }.firstOrNull()
            if (orderReader != null && direction != "up") {
                if (orderReader.advance()) continue
                limited = true
                break
            }
            val outcome = when {
                scroller != null -> port.scroll(scroller.ref, screen.snapshotId, direction != "up")
                else -> break
            }
            if (outcome is ActionResult.Ok && outcome.changed == false && orderReader == null) break
            if (outcome !is ActionResult.Ok && evidence?.hasQuotes == true) { limited = true; break }
            check(outcome is ActionResult.Ok) { "采集翻页失败：$outcome" }
        }
        if (evidence != null) {
            if (review != null && !evidence.hasQuotes) return first
            check(evidence.hasQuotes) { "已检查 $inspected 页，尚未找到可核实原文：" + evidence.missing.joinToString("、") }
            return first.copy(lines = if (review == null) evidence.recordLines() else evidence.quotedLines(), pages = inspected,
                partial = limited || !evidence.complete)
        }
        val result = accumulator.record(first, incomplete = limited || !accumulator.hasCapacity || orderReader?.partial == true)
        return if (review != null && orderReader != null) result.copy(reviewIds = orderReader.recordIds.filterKeys { it in result.lines }) else result
    }

    private suspend fun save(record: GuiCollection): String {
        if (!results.save(activity, record)) throw CollectionDeclined()
        pending = null
        return record.lines.joinToString("\n")
    }

    suspend fun perform(step: WorkflowStep, port: ScreenPort, target: String, label: String): JsonObject {
        var saved: String? = null
        when (step.action) {
            "collection_open_app" -> {
                openPath(step, port, target, label)
                val position = step.field("start_position").ifBlank {
                    if (directChatCapture && chatTarget.reached.isNotEmpty()) "last" else "current"
                }
                require(position in setOf("current", "first", "last")) { "采集起始位置无效" }
                if (position != "current" && port is CollectionScreenPort) {
                    port.positionCollection(position == "last")
                }
            }
            "collection_navigate" -> {
                accountPage = null
                accountWindow = null
                val name = step.field("target_text")
                val ready = step.field("ready_text")
                val proof = step.field("ready_id")
                pending = null
                navigate(port, target, label, name, step.field("target_id"), ready, proof)
                readyText = ready
                readyId = proof
            }
            "collection_read_pages", "collection_model_read" -> {
                pending = null
                val visual = step.action == "collection_model_read"
                val verbatim = step.field("task_description").trimEnd('。', '.') in
                    setOf("读取当前页文字", "读取页面", "读取可见文字", "采集当前页的可见文字")
                val record = collect(step, port, target, label, visual && !verbatim)
                pending = record
                if (visual) saved = save(record)
            }
            "collection_preview" -> saved = save(checkNotNull(pending) { "没有待保存的本次采集结果" })
            else -> error("未知采集动作")
        }
        return buildJsonObject {
            put("action", step.action)
            pending?.let { put("pages", it.pages); put("lines", it.lines.size) }
            if (step.action == "collection_read_pages") orderDetails?.let {
                put("order_page_cards", JsonArray(it.pageSizes.map(::JsonPrimitive)))
                put("order_details_opened", it.opens)
                put("order_list_returns", it.returns)
                put("order_verified_overlaps", it.verifiedOverlaps)
                put("list_price_reads", JsonArray(it.reasons.map(::JsonPrimitive)))
            }
            saved?.let { put("saved_summary", it); put("response", it) }
        }
    }
}
