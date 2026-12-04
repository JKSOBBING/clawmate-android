package com.clawmate.platform.gui

import com.clawmate.app.task.model.WorkflowStep
import com.clawmate.app.task.runner.GUI_DIAGNOSTICS
import com.clawmate.app.task.runner.WorkflowStepDiagnosticException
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
import kotlinx.coroutines.CancellationException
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
        val (arrivalRule, searchRule) = try {
            val arrival = WorkflowArrivalRule.from(step.raw)
            val search = WorkflowSearchRule.from(step.raw)
            require(contact == null || search == null || search.text == contact) { "搜索结果名称与本次微信联系人不一致" }
            arrival to search
        } catch (invalid: IllegalArgumentException) {
            throw WorkflowStepDiagnosticException("verification_config_invalid", invalid.message ?: "工作流的界面核实规则无效")
        }
        if (contact == null && port is AdbWorkflowScreenPort) {
            val visual = WorkflowVisualStep(goal, ready)
            val biliHistory = target == AccountCollectionPage.BILI.pkg && goal == BiliHistoryScreen.DEFAULT_NAVIGATION_GOAL &&
                (ready.isEmpty() || ready == "历史记录")
            val eleOrders = target == AccountCollectionPage.ELE.pkg && goal == AccountCollectionPage.DEFAULT_ELE_NAVIGATION_GOAL &&
                (ready.isEmpty() || ready == "全部订单")
            val legacyEvidence = when {
                arrivalRule != null -> null
                biliHistory -> BiliHistoryScreen::arrivalEvidence
                eleOrders -> AccountCollectionPage.ELE::orderListEvidence
                else -> null
            }
            val arrivalInstructions = when {
                arrivalRule != null -> "\n" + arrivalRule.prompt
                biliHistory -> "\n到达历史记录页应同时看到顶部「历史记录」标题及下方同一行的「全部」「视频」筛选项。"
                eleOrders -> "\n顶部「全部订单」与订单状态筛选项同排时，即已进入订单列表，可以结束导航。"
                else -> ""
            }
            lateinit var config: MikaVisionConfig
            return WorkflowVisualNavigation(port, { includePng ->
                port.observeWorkflowVisual(includePng,
                    allowEmptyOcr = arrivalRule?.hasOcrFallback == true || searchRule?.hasOcrFallback == true)
            }, visual, sink,
                arrivalEvidence = legacyEvidence, arrivalRule = arrivalRule, searchRule = searchRule).run(
                limit = step.maxSteps?.toInt() ?: 20,
                extract = (step.raw["extract_result"] as? JsonPrimitive)?.booleanOrNull == true,
                authorize = { config = collection.config("$label · 执行 GUI 步骤，将发送本步的目标窗口截图和操作记录：$goal") },
                propose = { image, history ->
                    val searchInstructions = searchRule?.let {
                        "\n输入并核实搜索词「${it.text}」后，请点击符合配置分组的同名结果。"
                    }.orEmpty()
                    val task = "$goal\n${visual.instructions}$arrivalInstructions$searchInstructions\n${WorkflowVisualNavigation.WAIT_INSTRUCTIONS}"
                    WorkflowDecider.propose(config, collection.http, task, history, image, includeResult = true)
                },
            )
        }
        val trace = WorkflowVisualTrace()
        if (contact == null && searchRule != null)
            throw trace.failure("search_result_route_unsupported", "搜索结果核实需要可观察的通用执行器窗口")
        val hasVerification = contact != null || arrivalRule != null
        suspend fun checkConfiguredArrival(): Boolean {
            val result = requireNotNull(arrivalRule).verify(port, expectedPackage = target) {
                trace.recordOcr("arrival", it, "verify_arrival")
            }
            trace.arrivalCheck = result.diagnostic()
            return result.matched
        }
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
            if (ScreenDiagnosis.classify(facts).needsHuman) {
                if (contact != null) throw trace.failure("wechat_page_needs_user", "此页需要用户亲自处理", needsUser = true)
                error("此页需要用户亲自处理")
            }
            return s
        }
        val executor = ActionExecutor(tools, OperationGuards(), null, gate = { port.checkAppAccess() },
            recorder = ActionRecorder(sink))
        suspend fun finish(s: ScreenSnapshot, reasoning: String = "", arrivalChecked: Boolean = false): JsonObject {
            val lines = s.elements.filterNot { it.editable }.map { it.name.trim() }.filter(String::isNotBlank).distinct()
            val verified = when {
                arrivalChecked -> true
                arrivalRule != null -> !enteredContact && checkConfiguredArrival()
                contact != null -> collection.centeredHeading(port, contact)
                else -> ready.isEmpty() || ready in lines
            }
            if (!verified) throw trace.failure("arrival_evidence_missing", "未核实 GUI 步骤的到达标志")
            if (arrivalRule != null) trace.event("arrival_verified", "verify_arrival", reason = "workflow_arrival_rule")
            if ((step.raw["extract_result"] as? JsonPrimitive)?.booleanOrNull == true) port.captureFinalWorkflowImage()
            return buildJsonObject {
                put("response", ("已核对当前页面\n" + lines.joinToString("\n")).take(4000))
                if (reasoning.isNotBlank()) put("final_decider_reasoning", reasoning.take(1000))
                if (hasVerification) put(GUI_DIAGNOSTICS, trace.details("arrived"))
            }
        }
        suspend fun modelConfig() = config ?: collection.config("$label · 执行 GUI 步骤，将发送本步的目标窗口截图和操作记录：$goal").also { config = it }
        val limit = step.maxSteps?.toInt() ?: 20
        for (index in 0..limit) {
            trace.stage = "observe"
            trace.action = null
            trace.observationAttempts++
            val stable = port.waitStable(1500)
            val before = screen()
            trace.observations++
            if (contact != null && !stable) trace.event("wechat_observation_unstable", reason = "frame_not_stable")
            if (index < limit && stable && searching && !enteredContact && !triedFocusedPaste &&
                contact != null && port is AdbWorkflowScreenPort) {
                val result = port.pasteInEditorActivity(WECHAT_SEARCH_ACTIVITY, contact)
                if (result != null) {
                    triedFocusedPaste = true
                    if (result is ActionResult.Ok) {
                        enteredContact = true
                        trace.inputs++
                        trace.event("wechat_input_verified", "verify_input", "input", "focused_paste")
                        android.util.Log.i("ClawMateWechat", "search inputVerified=true source=focused_paste")
                        history += "已在微信顶部搜索框输入并核实指定联系人。"
                        continue
                    }
                    // Re-observe a fresh frame before the model can explicitly focus and replace the text.
                    android.util.Log.i("ClawMateWechat", "search focusedPaste=unverified")
                    trace.event("wechat_input_unverified", "verify_input", "input", reason = wechatInputFailure(result))
                    continue
                }
            }
            val arrived = when {
                arrivalRule != null -> !enteredContact && checkConfiguredArrival()
                contact != null -> collection.centeredHeading(port, contact)
                else -> hasArrivalMarker(ready, before.elements)
            }
            if (contact != null) android.util.Log.i("ClawMateWechat", "navigation step=$index matchedHeading=$arrived")
            if (arrived) return finish(before, arrivalChecked = arrivalRule != null)
            if (index == limit) break
            val window = port.lastObservedWindow
            suspend fun fresh(): ScreenSnapshot = screen().also {
                if (port.lastObservedWindow != window || it.width != before.width || it.height != before.height ||
                    it.elements != before.elements) {
                    val message = "等待 Decider 期间目标页面已变化"
                    if (contact != null) throw trace.failure("wechat_window_changed", message)
                    error(message)
                }
            }
            val approved = modelConfig()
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
            trace.stage = "decide"
            trace.modelRequests++
            val reply = WorkflowDecider.propose(approved, collection.http, visualGoal, history, image)
            val s = fresh()
            val kind = reply.json.getValue("action").jsonPrimitive.content
            trace.action = kind.takeIf { it in setOf("click", "click_input", "input", "swipe", "press_back", "wait", "done") }
            if (kind != "wait") trace.consecutiveWaits = 0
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
                        trace.event("wechat_search_click_deferred", "guard_action",
                            reason = if (change == null) "frame_unavailable" else "search_region_changed")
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
                                trace.inputs++
                                trace.event("wechat_input_verified", "verify_input", outcome = "editor_readback")
                                android.util.Log.i("ClawMateWechat", "search inputVerified=true")
                                history += "已在微信顶部搜索框输入指定联系人。"
                                continue
                            }
                            ActionResult.Failed("no_focused_editor") -> {
                                trace.event("wechat_input_deferred", "verify_input", reason = "no_focused_editor")
                                android.util.Log.i("ClawMateWechat", "search editor=not_focused")
                            }
                            else -> {
                                trace.stage = "verify_input"
                                trace.event("wechat_editor_readback_failed", reason = wechatInputFailure(result))
                                throw trace.failure("wechat_input_unverified", "未能核实指定联系人已输入")
                            }
                        }
                    }
                    if (point != null) {
                        fresh()
                        val tap = port.tapObservedPoint(snapshotWindow, point.first, point.second)
                        if (tap !is ActionResult.Ok) throw trace.failure("wechat_search_click_unconfirmed", "未能点按微信顶部搜索")
                        searching = true
                        trace.inputs++
                        trace.event("wechat_search_click_accepted", "dispatch")
                        android.util.Log.i("ClawMateWechat", "search tapAccepted=true")
                        history += "已点按微信顶部搜索区域。请查看新截图确认搜索框及其焦点。"
                    } else {
                        android.util.Log.i("ClawMateWechat", "search skipped=no_target hasPosition=" +
                            ("bbox" in params || "coords" in params) + " searchNamed=" + searchLabel(targetLabel) +
                            " contactMatches=" + (suggestedInput == expected))
                        trace.event("wechat_search_target_unverified", "resolve_control", reason = "search_entry_not_located")
                        history += "请根据最新截图定位顶部搜索按钮或搜索输入框。"
                    }
                    continue
                }
            }
            if (contact != null && kind == "click") {
                val box = (params["bbox"] as? JsonArray)?.takeIf { it.size == 4 && params["target_element"]?.jsonPrimitive?.content == contact }
                    ?.map { WorkflowDecider.pixel(it, 1000) }?.takeIf { it[0] < it[2] && it[1] < it[3] }
                trace.stage = "resolve_control"
                val match = collection.namedConversationRow(port, target, contact, enteredContact, box, searchRule) {
                    trace.recordOcr("search_result", it, "resolve_control")
                }
                trace.recordSearchResult(match, if (searchRule != null) "workflow" else "legacy")
                if (match is WorkflowSearchRow.Missing) {
                    trace.event("wechat_result_row_rejected", reason = match.reason)
                    if (match.reason in setOf("conversation_name_ambiguous", "search_result_ambiguous"))
                        throw trace.failure("wechat_result_ambiguous", "有多个同名会话，无法唯一确定联系人")
                    trace.retries++
                    history += if (enteredContact) "未核实到可打开的会话结果，请检查结果分组，不要点击同名网络搜索。" else
                        "没有在会话列表找到目标名称的唯一行。请滑动列表查找目标。"
                    continue
                }
                val row = (match as WorkflowSearchRow.Found).bounds
                // The model may aim at the avatar or the preview on the same verified row.
                val entry = DeciderEntry(contact, listOf(0, (row[1] - 9).coerceAtLeast(0), 999, (row[3] + 35).coerceAtMost(930)))
                if (runCatching { WorkflowDecider.resolve(reply.json.toString(), reply.width, reply.height, listOf(entry)) }.isFailure) {
                    android.util.Log.i("ClawMateWechat", "row bboxMatched=false")
                    trace.retries++
                    trace.event("wechat_result_row_rejected", reason = "proposed_point_outside_verified_row")
                    history += "点击未对应核实过的目标行。目标名称位于归一化区域 " + row
                    continue
                }
                fresh()
                val current = collection.namedConversationRow(port, target, contact, enteredContact, box, searchRule) {
                    trace.recordOcr("search_result", it, "guard_action")
                }
                trace.recordSearchResult(current, if (searchRule != null) "workflow" else "legacy", recheck = true)
                if (current !is WorkflowSearchRow.Found || !match.sameRow(current))
                    throw trace.failure("wechat_result_row_changed", "等待点击期间会话列表已变化")
                trace.stage = "dispatch"
                val (left, top, right, bottom) = current.bounds
                val tap = port.tapXY((left + right) * (s.width - 1) / 1998, (top + bottom) * (s.height - 1) / 1998)
                android.util.Log.i("ClawMateWechat", "row bboxMatched=true tapped=${tap is ActionResult.Ok}")
                if (tap !is ActionResult.Ok) throw trace.failure("wechat_result_click_unconfirmed", "未能打开选定的会话行")
                trace.inputs++
                trace.event("wechat_result_click_accepted")
                // Do not send the next screen to the navigation model before local title verification.
                trace.stage = "verify_arrival"
                try {
                    if (arrivalRule != null) {
                        var verified = false
                        for (attempt in 0..2) {
                            if (checkConfiguredArrival()) {
                                verified = true
                                break
                            }
                            if (attempt < 2) {
                                trace.event("arrival_wait", reason = "required_page_markers_missing")
                                delay(220)
                                port.waitStable(700)
                            }
                        }
                        check(verified) { "未核实到达工作流指定会话" }
                    } else collection.verifyConversationPage(port, contact)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: IllegalStateException) {
                    throw trace.failure("wechat_title_unverified", failure.message ?: "未能核实会话标题")
                }
                trace.event("wechat_title_verified")
                return finish(screen(), arrivalChecked = arrivalRule != null)
            }
            if (contact != null) require(kind in setOf("press_back", "swipe", "wait", "done")) { "打开会话时无须输入或执行其他操作" }
            if (kind == "done") {
                check(params["status"]?.jsonPrimitive?.content == "success") { "Decider 未能完成当前 GUI 步骤" }
                return finish(s, (reply.json["reasoning"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty())
            }
            if (kind == "wait") {
                if (contact != null) {
                    trace.modelWaits++
                    trace.consecutiveWaits++
                    trace.event("model_wait", reason = when {
                        searching && !enteredContact -> "search_input_not_verified"
                        searchPending -> "search_entry_not_open"
                        else -> "conversation_not_open"
                    })
                }
                delay(1000)
            } else {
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
        if (contact != null) throw trace.failure("wechat_decision_limit", "达到本步允许的 Decider 调用次数，尚未核实到达指定会话")
        error("达到本步允许的 Decider 调用次数，尚未核实完成")
    }

    private fun wechatInputFailure(result: ActionResult): String =
        when (val reason = (result as? ActionResult.Failed)?.reason) {
            "editor_paste_unverified", "invalid_input_text", "no_focused_editor", "stale_snapshot",
            "adb_input_rejected", "text_not_verified_inspect_before_retry" -> reason
            else -> "input_unconfirmed"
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

    internal fun action(kind: String, params: JsonObject, reply: WorkflowDecider.Proposal, s: ScreenSnapshot): Pair<String, JsonObject> {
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
