package com.clawmate.platform.gui

import com.clawmate.app.task.model.WorkflowStep
import com.clawmate.platform.mika.MikaVisionConfig
import com.wangzan101.mika.core.action.*
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.cap.phone.PHONE
import com.wangzan101.mika.core.gate.IrreversibleDetector
import com.wangzan101.mika.core.guard.OperationGuards
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.record.RunSink
import com.wangzan101.mika.core.uistate.*
import com.wangzan101.mika.core.visual.FrameDiff
import com.wangzan101.mika.core.visual.FrameGrid
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*

/** A gui_task owns one Decider conversation. Adjacent workflow nodes do not inherit its model or actions. */
internal object WorkflowDeciderStep {
    private const val WECHAT_SEARCH_ACTIVITY = "com.tencent.mm/com.tencent.mm.plugin.fts.ui.FTSMainUI"

    suspend fun run(collection: VirtualWorkflowCollection, port: CollectionScreenPort, target: String, label: String,
        step: WorkflowStep, sink: RunSink, contact: String? = null): JsonObject {
        val goal = if (contact == null || step.action != "collection_open_app") requireNotNull(step.taskDescription).trim() else
            "在微信的会话列表中找到名称完全为「$contact」的会话，点击该行进入普通聊天窗口。目标不在列表中时先滑动列表，误入其他页面时返回。仅导航，不发送、转发或编辑任何内容。"
        require(goal.length in 1..2000) { "请填写本步 GUI 目标" }
        val ready = (step.raw["ready_text"] as? JsonPrimitive)?.content.orEmpty().trim()
        var config: MikaVisionConfig? = null
        var searching = false
        var enteredContact = false
        var triedFocusedPaste = false
        val history = mutableListOf<String>()
        val tools = toolDispatcher(port, allowedToolNames = setOf("phone_list_elements", "phone_tap", "phone_type_text", "phone_swipe", "phone_back"))
            .apply { expand(PHONE) }
        suspend fun screen(): ScreenSnapshot {
            val s = collection.safeScreen(port, target)
            val facts = ScreenFacts(target, s.hasWindow, s.elements.size, s.changedDuringRead, emptyList(),
                s.elements.map { it.name }, s.elements.any { it.secret })
            check(!ScreenDiagnosis.classify(facts).needsHuman) { "此页需要用户亲自处理" }
            return s
        }
        val executor = ActionExecutor(tools, OperationGuards(), null, gate = { port.checkAppAccess() },
            recorder = ActionRecorder(sink))
        suspend fun finish(s: ScreenSnapshot, reasoning: String = ""): JsonObject {
            val lines = s.elements.filterNot { it.editable }.map { it.name.trim() }.filter(String::isNotBlank).distinct()
            check(if (contact == null) ready.isEmpty() || ready in lines else collection.centeredHeading(port, contact)) { "未核实 GUI 步骤的到达标志" }
            if ((step.raw["extract_result"] as? JsonPrimitive)?.booleanOrNull == true) port.captureFinalWorkflowImage()
            return buildJsonObject {
                put("response", ("已核对当前页面\n" + lines.joinToString("\n")).take(4000))
                if (reasoning.isNotBlank()) put("final_decider_reasoning", reasoning.take(1000))
            }
        }
        val limit = step.maxSteps?.toInt() ?: 20
        for (index in 0..limit) {
            val stable = port.waitStable(1500)
            val before = screen()
            if (index < limit && stable && searching && !enteredContact && !triedFocusedPaste &&
                contact != null && port is AdbWorkflowScreenPort) {
                val result = port.pasteInEditorActivity(WECHAT_SEARCH_ACTIVITY, contact)
                if (result != null) {
                    triedFocusedPaste = true
                    if (result is ActionResult.Ok) {
                        enteredContact = true
                        android.util.Log.i("ClawMateWechat", "search inputVerified=true source=focused_paste")
                        history += "已在微信顶部搜索框输入并核实指定联系人。"
                        continue
                    }
                    // Re-observe a fresh frame before the model can explicitly focus and replace the text.
                    android.util.Log.i("ClawMateWechat", "search focusedPaste=unverified")
                    continue
                }
            }
            val arrived = if (contact != null) collection.centeredHeading(port, contact) else hasArrivalMarker(ready, before.elements)
            if (contact != null) android.util.Log.i("ClawMateWechat", "navigation step=$index matchedHeading=$arrived")
            if (arrived) return finish(before)
            if (index == limit) break
            val window = port.lastObservedWindow
            suspend fun fresh(): ScreenSnapshot = screen().also {
                check(port.lastObservedWindow == window && it.width == before.width && it.height == before.height &&
                    it.elements == before.elements) { "等待 Decider 期间目标页面已变化" }
            }
            val approved = config ?: collection.config("$label · 执行 GUI 步骤，将发送本步的目标窗口截图和操作记录：$goal").also { config = it }
            fresh()
            val image = requireNotNull(port.screenshotPng()) { "无法读取工作流目标窗口" }
            fresh()
            val searchPending = contact != null && step.action != "collection_open_app" && !enteredContact
            val pixels = if (searchPending) visualGrid(image) else null
            val visualGoal = when {
                !searchPending -> goal
                !searching -> "$goal\n本轮只在截图中定位微信顶部的搜索入口，返回 click、可见目标名称及位置。此轮先不要输入。"
                else -> "$goal\n上一动作已点按搜索区域。请先确认新截图显示微信搜索框。已聚焦时返回 input；未聚焦时可点击顶部搜索输入框，让下一轮输入。"
            }
            val reply = WorkflowDecider.propose(approved, collection.http, visualGoal, history, image)
            val s = fresh()
            val kind = reply.json.getValue("action").jsonPrimitive.content
            val params = WorkflowDecider.parameters(reply.json)
            android.util.Log.i("ClawMateGuiDecision", "model=" + approved.modelName.substringAfterLast('/').take(100) + " step=" + (index + 1) + " action=" + kind.take(32))
            if (searchPending) {
                val targetLabel = (params["target_element"] as? JsonPrimitive)?.content.orEmpty()
                val expected = checkNotNull(contact)
                val suggestedInput = (params["text"] as? JsonPrimitive)?.content
                val point = searchPoint(kind, targetLabel, kind == "click_input" && suggestedInput == expected, params, s)
                if (kind in setOf("click", "click_input", "input")) {
                    val latest = port.frameGrid()
                    val change = FrameDiff.compare(pixels, latest, listOf(0, 0, 999, 180))
                    if (change == null || change.large || (change.region ?: 0.0) >= 0.15) {
                        android.util.Log.i("ClawMateWechat", "search skipped=viewport_changed")
                        history += "搜索区域画面已变动，请根据最新截图重试。"
                        continue
                    }
                    fresh()
                    val snapshotWindow = checkNotNull(window) { "无法识别目标窗口" }
                    // Some Decider backends describe focusing or filling an editor with click_input.
                    // Only enter text after the preceding tap and a new observation of the search page.
                    if (searching && kind in setOf("input", "click_input")) {
                        val field = point ?: if (kind == "input") {
                            port.readTextRegion(0, 0, 999, 170, false).singleOrNull {
                                val label = it.text.filterNot(Char::isWhitespace)
                                label == "搜索" || label.startsWith("搜索本地") ||
                                    label == "搜尋" || label.startsWith("搜尋本機")
                            }?.bounds?.let { (left, top, right, bottom) ->
                                (left + right) * (s.width - 1) / 1998 to (top + bottom) * (s.height - 1) / 1998
                            }
                        } else null
                        fresh()
                        when (val result = port.typeInObservedEditor(snapshotWindow, expected, field)) {
                            is ActionResult.Ok -> {
                                enteredContact = true
                                android.util.Log.i("ClawMateWechat", "search inputVerified=true")
                                history += "已在微信顶部搜索框输入指定联系人。"
                                continue
                            }
                            ActionResult.Failed("no_focused_editor") ->
                                android.util.Log.i("ClawMateWechat", "search editor=not_focused")
                            else -> error("未能核实指定联系人已输入：$result")
                        }
                    }
                    if (point != null) {
                        fresh()
                        val tap = port.tapObservedPoint(snapshotWindow, point.first, point.second)
                        check(tap is ActionResult.Ok) { "未能点按微信顶部搜索：$tap" }
                        searching = true
                        android.util.Log.i("ClawMateWechat", "search tapAccepted=true")
                        history += "已点按微信顶部搜索区域。请查看新截图确认搜索框及其焦点。"
                    } else {
                        android.util.Log.i("ClawMateWechat", "search skipped=no_target hasPosition=" +
                            ("bbox" in params || "coords" in params) + " searchNamed=" + searchLabel(targetLabel) +
                            " contactMatches=" + (suggestedInput == expected))
                        history += "请根据最新截图定位顶部搜索按钮或搜索输入框。"
                    }
                    continue
                }
            }
            if (contact != null && kind == "click") {
                val box = (params["bbox"] as? JsonArray)?.takeIf { it.size == 4 && params["target_element"]?.jsonPrimitive?.content == contact }
                    ?.map { WorkflowDecider.pixel(it, 1000) }?.takeIf { it[0] < it[2] && it[1] < it[3] }
                val row = collection.namedConversationRow(port, target, contact, enteredContact, box)
                if (row == null) {
                    history += "没有在会话列表找到目标名称的唯一行。请滑动列表查找目标。"
                    continue
                }
                // The model may aim at the avatar or the preview on the same verified row.
                val entry = DeciderEntry(contact, listOf(0, (row[1] - 9).coerceAtLeast(0), 999, (row[3] + 35).coerceAtMost(930)))
                if (runCatching { WorkflowDecider.resolve(reply.json.toString(), reply.width, reply.height, listOf(entry)) }.isFailure) {
                    android.util.Log.i("ClawMateWechat", "row bboxMatched=false")
                    history += "点击未对应核实过的目标行。目标名称位于归一化区域 " + row
                    continue
                }
                fresh()
                check(collection.namedConversationRow(port, target, contact, enteredContact, box) == row) { "等待点击期间会话列表已变化" }
                val tap = port.tapXY((row[0] + row[2]) * (s.width - 1) / 1998, (row[1] + row[3]) * (s.height - 1) / 1998)
                android.util.Log.i("ClawMateWechat", "row bboxMatched=true tapped=${tap is ActionResult.Ok}")
                check(tap is ActionResult.Ok) { "未能打开选定的会话行" }
                // Do not send the next screen to the navigation model before local title verification.
                collection.verifyConversationPage(port, contact)
                return finish(screen())
            }
            if (contact != null) require(kind in setOf("press_back", "swipe", "wait", "done")) { "打开会话时无须输入或执行其他操作" }
            if (kind == "done") {
                check(params["status"]?.jsonPrimitive?.content == "success") { "Decider 未能完成当前 GUI 步骤" }
                return finish(s, (reply.json["reasoning"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty())
            }
            if (kind == "wait") delay(1000) else {
                val (tool, args) = action(kind, params, reply, s)
                // Mika's guard resolves a reference against an observation registered in its own session.
                val checked = if ("ref" in args) {
                    val observe = Part.ToolCall("observe-$index", "phone_list_elements", "{}")
                    val registered = executor.run(observe, Origin.McpTool(index + 1)).execution().content
                    check(registered["ok"] == JsonPrimitive(true) && registered["currentApp"] == JsonPrimitive(target)) {
                        "未能登记目标窗口"
                    }
                    fresh()
                    JsonObject(args + ("snapshotId" to registered.getValue("snapshotId")))
                } else args
                val call = Part.ToolCall("decider-${index + 1}", tool, checked.toString())
                val result = executor.run(call, Origin.McpTool(index + 1)).execution().content
                check(result["ok"] == JsonPrimitive(true)) { "未执行 $kind：${result["error"] ?: "目标无法核实"}" }
            }
            history += "${index + 1}. $kind " + (params["target_element"] as? JsonPrimitive)?.content.orEmpty().take(120)
        }
        error("达到本步允许的 Decider 调用次数，尚未核实完成")
    }

    private fun visualGrid(png: ByteArray): FrameGrid? {
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size) ?: return null
        return try {
            FrameGrid.sample(bitmap.width, bitmap.height, bitmap::getPixel)
        } finally {
            bitmap.recycle()
        }
    }

    private fun searchLabel(label: String): Boolean =
        "搜索" in label || "搜尋" in label || "放大镜" in label || "search" in label.lowercase()

    private fun searchPoint(kind: String, label: String, contactMatches: Boolean,
        params: JsonObject, screen: ScreenSnapshot,
    ): Pair<Int, Int>? {
        if (kind !in setOf("click", "click_input") || !searchLabel(label) && !contactMatches ||
            listOf("取消", "清除", "删除", "历史").any { it in label } ||
            IrreversibleDetector.matchName(label, screen) != null) return null
        val position = (params["coords"] ?: params["bbox"]) as? JsonArray ?: return null
        if (position.size != 2 && position.size != 4) return null
        val pixels = runCatching {
            position.mapIndexed { index, value ->
                WorkflowDecider.pixel(value, if (index % 2 == 0) screen.width else screen.height)
            }
        }.getOrNull() ?: return null
        val (x, y) = if (pixels.size == 2) pixels[0] to pixels[1] else {
            val (left, top, right, bottom) = pixels
            if (left >= right || top >= bottom) return null
            (left + right) / 2 to (top + bottom) / 2
        }
        if (y >= screen.height * 18 / 100) return null
        val nx = normalize(x, screen.width)
        val ny = normalize(y, screen.height)
        if (screen.elements.any { element ->
            val b = element.bounds
            b.size == 4 && nx in b[0]..b[2] && ny in b[1]..b[3] &&
                (element.secret || IrreversibleDetector.matchName(element.name, screen, element) != null)
        }) return null
        return x to y
    }

    internal fun hasArrivalMarker(ready: String, elements: List<UiElement>): Boolean {
        if (ready.isBlank()) return false
        val marker = elements.singleOrNull { it.name.trim() == ready } ?: return false
        return !marker.clickable && !marker.editable && !marker.hint && !marker.secret
    }

    private fun action(kind: String, params: JsonObject, reply: WorkflowDecider.Proposal, s: ScreenSnapshot): Pair<String, JsonObject> {
        fun point(key: String): List<Int> {
            val coords = params.getValue(key).jsonArray
            require(coords.size == 2)
            return coords.mapIndexed { i, field ->
                val size = if (i == 0) reply.width else reply.height
                normalize(WorkflowDecider.pixel(field, size), size)
            }
        }
        if (kind == "press_back") return "phone_back" to buildJsonObject {}
        if (kind == "swipe") {
            val from = point("start_coords"); val to = point("end_coords")
            require(from != to) { "Decider 滑动距离为零" }
            return "phone_swipe" to buildJsonObject {
                put("startX", from[0]); put("startY", from[1]); put("endX", to[0]); put("endY", to[1])
            }
        }
        require(kind in setOf("click", "click_input", "input")) { "本步骤不允许 Decider 执行动作 $kind" }
        val typing = kind != "click"
        val candidates = s.elements.filter { !it.secret && if (typing) it.editable else it.clickable }
        val selected = if (kind == "input") candidates.singleOrNull { it.focused } ?: error("未找到唯一的已聚焦输入框")
        else {
            val click = JsonObject(reply.json + ("action" to JsonPrimitive("click")))
            candidates[WorkflowDecider.resolve(click.toString(), reply.width, reply.height, candidates.map { DeciderEntry(it.name, it.bounds) })]
        }
        check(IrreversibleDetector.matchName(selected.name, s, selected) == null) { "此操作需要用户亲自处理" }
        return (if (typing) "phone_type_text" else "phone_tap") to buildJsonObject {
            put("ref", selected.ref); put("snapshotId", s.snapshotId)
            if (typing) {
                val value = params.getValue("text").jsonPrimitive
                require(value.isString && value.content.length in 1..2000)
                put("text", value)
            }
        }
    }
}
