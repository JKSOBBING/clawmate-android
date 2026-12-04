package com.clawmate.platform.gui

import com.clawmate.app.task.runner.GUI_DIAGNOSTICS
import com.clawmate.app.task.runner.WorkflowStepDiagnosticException
import com.wangzan101.mika.core.action.ActionExecutor
import com.wangzan101.mika.core.action.ActionRecorder
import com.wangzan101.mika.core.action.Origin
import com.wangzan101.mika.core.action.execution
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.cap.phone.PHONE
import com.wangzan101.mika.core.guard.OperationGuards
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.record.RunSink
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.VisibleTextLine
import com.wangzan101.mika.core.visual.FrameDiff
import com.wangzan101.mika.core.visual.FrameTuning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import kotlin.math.abs
import kotlin.math.roundToInt

internal class WorkflowVisualBlocked(
    val code: String,
    message: String,
    val evidenceSource: String? = null,
    val riskAction: String? = null,
) : IllegalStateException(message)

/** Recovers an interrupted observation inside a single GUI workflow node. */
internal class WorkflowVisualNavigation(
    private val port: CollectionScreenPort,
    private val capture: suspend (includePng: Boolean) -> WorkflowVisualObservation,
    private val step: WorkflowVisualStep,
    sink: RunSink,
    private val arrivalEvidence: ((List<VisibleTextLine>) -> String?)? = null,
    private val arrivalRule: WorkflowArrivalRule? = null,
    private val searchRule: WorkflowSearchRule? = null,
) {
    private class Retry(val code: String, message: String, val needsUser: Boolean = false) : IllegalStateException(message)
    private data class ActionViewport(val window: Int, val width: Int, val height: Int)
    private val trace = WorkflowVisualTrace()
    private val actions = ObservedWorkflowActions(port, step) { observe(false) }
    private val tools = toolDispatcher(actions, allowedToolNames = setOf(
        "phone_tap", "phone_type_text", "phone_swipe", "phone_back", "phone_list_elements",
    )).apply { expand(PHONE) }
    private val executor = ActionExecutor(
        tools, OperationGuards(), null, gate = { port.checkAppAccess() }, recorder = ActionRecorder(sink),
    )
    private var actionViewport: ActionViewport? = null
    private val history = mutableListOf<String>()
    private val dismissed = mutableSetOf<Int>()
    private var pendingPopup = false
    private var awaitingClickObservation = false
    private var failedObservations = 0
    private var searchQueryVerified = false
    private var searchResultClicked = false

    private suspend fun observe(includePng: Boolean): WorkflowVisualObservation {
        trace.observationAttempts++
        return capture(includePng).also { trace.observations++ }
    }

    suspend fun run(
        limit: Int,
        extract: Boolean,
        authorize: suspend () -> Unit,
        propose: suspend (ByteArray, List<String>) -> WorkflowDecider.Proposal,
    ): JsonObject {
        var authorized = false
        try {
            while (true) {
                try {
                    trace.stage = "observe"
                    trace.action = null
                    val before = observe(true)
                    if (handlePopup(before)) {
                        failedObservations = 0
                        continue
                    }
                    if (before.rows.isNotEmpty()) step.checkPage(before.screen, before.rows)
                    val effect = step.observe(before.window, before.grid, before.rows)
                    val verifiedPage = if (searchRule == null || searchResultClicked) pageEvidence(before) else null
                    if (awaitingClickObservation) {
                        val observed = effect == true || verifiedPage != null
                        trace.event(if (observed) "click_effect_observed" else "click_effect_unconfirmed", "verify_effect", "click")
                        if (!observed)
                            history += "上一次点击已发送，当前画面尚未核实其效果。请根据最新截图判断，避免重复点击同一位置。"
                        awaitingClickObservation = false
                    }
                    val arrival = if (arrivalRule == null && arrivalEvidence == null) step.arrival(before.rows) else verifiedPage
                    if (arrival != null && (searchRule == null || searchResultClicked)) return finish(arrival, "", extract)
                    if (before.rows.isEmpty()) {
                        if (searchQueryVerified && !searchResultClicked && searchRule?.hasOcrFallback == true) {
                            val match = searchRule.find(port, before.screen, visibleRows = before.rows, baseline = before.grid) {
                                trace.recordOcr("search_result", it, "resolve_control")
                            }
                            trace.recordSearchResult(match, "workflow")
                        }
                        // Coordinate dispatch still needs a readable page for popup and risk checks.
                        throw Retry(before.ocrIssue ?: "ocr_empty", "暂时无法核实目标窗口的可见文字")
                    }
                    if (trace.modelRequests >= limit)
                        throw trace.failure("decision_limit", "达到本步的 Decider 调用上限，尚未核实到达目标页")

                    if (!authorized) {
                        trace.stage = "authorize"
                        authorize()
                        authorized = true
                        // Authorization can take arbitrarily long. Observe again before sending an image.
                        continue
                    }
                    trace.stage = "decide"
                    trace.modelRequests++
                    val reply = propose(checkNotNull(before.png), history)
                    val kind = reply.json.getValue("action").jsonPrimitive.content
                    trace.action = kind.takeIf { it in setOf("click", "click_input", "input", "swipe", "press_back", "wait", "done") }
                    val params = WorkflowDecider.parameters(reply.json)
                    if (kind != "wait") trace.consecutiveWaits = 0
                    if (kind == "done") {
                        trace.stage = "verify_arrival"
                        if (searchRule != null && !searchResultClicked)
                            throw Retry("search_result_not_selected", "尚未核实并点击指定搜索结果")
                        val current = observe(false)
                        if (handlePopup(current)) continue
                        if (current.rows.isNotEmpty()) step.checkPage(current.screen, current.rows)
                        if (current.window != before.window)
                            throw Retry("window_changed", "核对完成依据时窗口已变化")
                        if (params["status"]?.jsonPrimitive?.content != "success")
                            throw trace.failure("decider_incomplete", "Decider 尚未完成当前 GUI 步骤")
                        val answer = (params["result"] as? JsonPrimitive)?.content.orEmpty()
                        val proof = completion(answer, before)
                        if (completion(answer, current) != proof)
                            throw Retry("arrival_evidence_changed", "核对完成依据时目标页已变化")
                        return finish(proof, (reply.json["reasoning"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty(), extract)
                    }
                    if (kind == "wait") {
                        waitBeforeReobserving(params, effect == false)
                    } else {
                        execute(kind, params, reply, before)
                    }
                    failedObservations = 0
                } catch (retry: Retry) {
                    retry(retry.code, retry.message.orEmpty(), retry.needsUser)
                } catch (capture: WorkflowObservationFailure) {
                    if (!capture.retryable)
                        throw trace.failure(capture.reason, capture.message.orEmpty(), capture.reason == "window_protected")
                    retry(capture.reason, capture.message.orEmpty())
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (blocked: WorkflowVisualBlocked) {
            throw trace.failure(blocked.code, blocked.message.orEmpty(), needsUser = true,
                evidenceSource = blocked.evidenceSource, riskAction = blocked.riskAction)
        } catch (declined: CollectionDeclined) {
            throw declined
        } catch (diagnostic: WorkflowStepDiagnosticException) {
            throw diagnostic
        } catch (_: Exception) {
            val message = when (trace.stage) {
                "authorize" -> "无法准备本步的视觉操作授权"
                "decide" -> "无法取得有效的 Decider 决策"
                "result_capture" -> "无法保存核实后的目标窗口截图"
                else -> "执行当前 GUI 步骤时出现错误"
            }
            throw trace.failure(trace.stage + "_failed", message)
        }
    }

    private suspend fun waitBeforeReobserving(params: JsonObject, unconfirmedAction: Boolean) {
        val requested = (params["reason_code"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        val reason = requested?.takeIf { it in WAIT_REASONS }
            ?: if (unconfirmedAction) "action_effect_unconfirmed" else "reason_not_provided"
        val description = WAIT_REASONS[reason] ?: if (unconfirmedAction) "尚未核实上次动作的效果" else "模型未提供明确原因"
        trace.modelWaits++
        trace.consecutiveWaits++
        trace.event("model_wait", outcome = "reobserve_after_wait", reason = reason)
        delay(1_000)
        history += "${trace.modelRequests}. wait 已等待 1 秒（$description，连续等待 ${trace.consecutiveWaits} 次）。" +
            "如果最新画面仍未变化且没有加载迹象，请核对是否已到达目标页，或尝试其他操作。"
    }

    private suspend fun retry(code: String, message: String, needsUser: Boolean = false) {
        if (failedObservations == MAX_RETRIES || trace.retries == MAX_TOTAL_RETRIES)
            throw trace.failure(code, "$message，已达到本步的重新观察上限", needsUser)
        trace.event(code)
        when (code) {
            "invalid_coordinates" -> history += "上次位置无效。请从当前截图返回 0–1000 范围内的两个 coords 或四个 bbox 数值。"
            "ocr_match_failed" -> history += "输入目标未匹配到唯一可见文字。请从当前截图读取输入框的准确提示及位置。"
            "arrival_evidence_missing" -> history += "上次完成声明未通过页面核验。请根据最新截图核对本步要求的到达标志。"
            "search_query_mismatch" -> history += "输入不符合工作流指定搜索词，请按任务要求重新输入。"
            "search_query_unverified" -> history += "还未核实搜索词，先在搜索框输入并核实，再选择结果。"
            "search_result_not_selected" -> history += "尚未选择已核实的搜索结果，请继续当前搜索步骤。"
            "search_arrival_pending" -> history += "已发送结果点击，请等待或核实目标页，避免重复点击。"
            else -> if (code.startsWith("search_result_"))
                history += "点击未通过搜索结果核实。请根据当前截图定位指定分组内的唯一同名结果。"
        }
        failedObservations++
        trace.retries++
        delay(200L * failedObservations)
    }

    private suspend fun pageEvidence(observation: WorkflowVisualObservation): String? {
        val rule = arrivalRule ?: return arrivalEvidence?.invoke(observation.rows)
        val result = rule.verifyObservation(port, observation, onOcr = { trace.recordOcr("arrival", it, "verify_arrival") }) { joint ->
            if (WorkflowPopup.classify(joint, observation.separateWindow) != WorkflowPopup.None)
                throw Retry("popup_appeared", "核对到达标志时发现弹窗，需要重新观察")
            step.checkPage(observation.screen, joint)
        }
        trace.arrivalCheck = result.diagnostic()
        return "已核实工作流配置的页面标志".takeIf { result.matched }
    }

    private suspend fun completion(answer: String, observation: WorkflowVisualObservation): String {
        if (arrivalRule != null || arrivalEvidence != null) return pageEvidence(observation)
            ?: throw Retry("arrival_evidence_missing", "当前画面缺少目标页所需标志")
        return try {
            step.completion(answer, observation.rows)
        } catch (_: IllegalArgumentException) {
            throw Retry("arrival_evidence_missing", "无法核实 Decider 提供的目标页依据")
        } catch (_: IllegalStateException) {
            throw Retry("action_effect_unverified", "尚未核实本步动作已生效")
        }
    }

    private suspend fun execute(kind: String, params: JsonObject, reply: WorkflowDecider.Proposal,
                                before: WorkflowVisualObservation) {
        trace.stage = "resolve_control"
        if (searchResultClicked) throw Retry("search_arrival_pending", "已点击搜索结果，正在核实到达目标页")
        val queryAction = searchRule != null && kind in setOf("click_input", "input")
        if (queryAction && (params["text"] as? JsonPrimitive)?.content != searchRule?.text)
            throw Retry("search_query_mismatch", "输入与工作流指定搜索词不一致")
        val proposedField = if (kind in setOf("click", "click_input", "input")) {
            try {
                step.field(kind, params, before.window, before.screen, before.rows)
            } catch (problem: WorkflowControlProblem) {
                throw Retry(problem.code, problem.message.orEmpty())
            }
        } else null
        if (searchRule != null && !searchQueryVerified && proposedField?.ordinaryClick == true &&
            searchRule.isResultPoint(before.rows, proposedField.x, proposedField.y))
            throw Retry("search_query_unverified", "点击结果前需要核实工作流指定搜索词")
        val selected = if (searchRule != null && searchQueryVerified && proposedField?.ordinaryClick == true)
            verifySearchTarget(searchRule, proposedField, before) else null
        val field = if (selected != null && proposedField != null) {
            proposedField.copy(label = requireNotNull(searchRule).text, bounds = selected.bounds, ocrMatched = true,
                matchedBounds = selected.bounds, tapPoint = null).also { step.checkControl(it, before.screen, before.rows) }
        } else proposedField
        val clickWithoutOcr = field?.let { it.ordinaryClick && !it.ocrMatched } == true
        if (clickWithoutOcr) trace.event("ocr_match_failed", outcome = "using_proposed_coordinates")
        if (step.repeatsUnconfirmedAction(kind, field))
            throw Retry("action_effect_unverified", "上一动作已发送，尚未核实结果")
        val (tool, args) = if (field != null) step.action(kind, params, field)
            else WorkflowDeciderStep.action(kind, params, reply, before.screen)

        trace.stage = "guard_action"
        val recheck: (suspend (WorkflowVisualObservation) -> String?)? = if (selected != null && searchRule != null) {
            { current ->
                val result = searchRule.find(port, current.screen, visibleRows = current.rows, baseline = current.grid) {
                    trace.recordOcr("search_result", it, "guard_action")
                }
                trace.recordSearchResult(result, "workflow", recheck = true)
                if (result is WorkflowSearchRow.Found && selected.sameRow(result)) null
                else "search_result_changed"
            }
        } else null
        actions.bind(before, field, recheck)?.let { throw Retry(it, "执行前页面或目标控件已变化") }
        refreshActionViewport(before)
        trace.stage = "dispatch"
        val index = trace.modelRequests
        // The bound workflow port checks ordinary clicks against the latest authorized
        // window, popup state and sensitive controls. Model coordinates need no OCR ref.
        val origin = if (field?.ordinaryClick == true) Origin.Model(index) else Origin.McpTool(index)
        val result = executor.run(Part.ToolCall("decider-$index", tool, args.toString()), origin).execution().content
        if (result["ok"] != JsonPrimitive(true)) {
            // Only guard failures recorded before dispatch can be replanned automatically.
            actions.rejectedBeforeInput?.let { throw Retry(it, "执行前页面或目标控件已变化") }
            actions.blockedBeforeInput?.let { throw it }
            throw trace.failure("input_unconfirmed", "无法核实界面动作已执行，已停止自动操作")
        }
        trace.inputs++
        if (clickWithoutOcr) trace.coordinateOnlyClicks++
        trace.event("input_accepted")
        if (tool == "phone_type_text" && result["verification"] != JsonPrimitive("match"))
            throw trace.failure("input_unverified", "无法核实输入已生效，已停止自动操作")
        if (queryAction) {
            searchQueryVerified = true
            trace.event("search_query_verified", "verify_input", reason = "editor_readback")
        }
        if (selected != null) {
            searchResultClicked = true
            trace.event("search_result_click_accepted")
        }
        val baseline = actions.inputBaseline ?: before
        step.acted(kind, field, baseline.grid, baseline.window, baseline.rows)
        awaitingClickObservation = kind == "click"
        history += "$index. $kind " + (params["target_element"] as? JsonPrimitive)?.content.orEmpty().take(120)
    }

    private suspend fun refreshActionViewport(before: WorkflowVisualObservation) {
        val current = ActionViewport(before.window, before.screen.width, before.screen.height)
        if (actionViewport != null && current != actionViewport) {
            // Coordinate tools scale using their last registered snapshot. Refresh it after switching windows.
            val read = tools.executeRead(Part.ToolCall("viewport-${trace.modelRequests}", "phone_list_elements", "{}")).content
            val size = read["viewport"] as? JsonObject
            if (read["ok"] != JsonPrimitive(true) || read["currentApp"] != JsonPrimitive(before.screen.packageName) ||
                size?.get("width") != JsonPrimitive(current.width) || size?.get("height") != JsonPrimitive(current.height) ||
                port.lastObservedWindow != current.window) {
                throw Retry("action_viewport_unverified", "未能核实动作所用的当前窗口尺寸")
            }
            trace.event("action_viewport_refreshed", reason = "window_or_dimensions_changed")
        }
        actionViewport = current
    }

    private suspend fun verifySearchTarget(rule: WorkflowSearchRule, field: WorkflowVisualStep.Field,
                                           before: WorkflowVisualObservation): WorkflowSearchRow.Found {
        val result = rule.find(port, before.screen, field.bounds, before.rows, baseline = before.grid) {
            trace.recordOcr("search_result", it, "resolve_control")
        }
        trace.recordSearchResult(result, "workflow")
        if (result is WorkflowSearchRow.Missing)
            throw Retry(result.reason, "未核实指定分组内的唯一搜索结果")
        val found = result as WorkflowSearchRow.Found
        if (field.y !in (found.bounds[1] - 9)..(found.bounds[3] + 35))
            throw Retry("search_result_point_mismatch", "点击位置不在已核实的搜索结果行")
        return found
    }

    private suspend fun handlePopup(before: WorkflowVisualObservation): Boolean {
        when (val popup = WorkflowPopup.classify(before.rows, before.separateWindow)) {
            WorkflowPopup.None -> {
                if (pendingPopup) {
                    trace.event("popup_recovered", "popup")
                    trace.popupRecoveries++
                    pendingPopup = false
                }
                return false
            }
            WorkflowPopup.Wait -> {
                trace.stage = "popup"
                throw Retry("popup_waiting", "弹窗仍遮挡目标，无法核实可关闭的控件", needsUser = true)
            }
            WorkflowPopup.NeedsUser -> {
                trace.stage = "popup"
                throw WorkflowVisualBlocked("popup_needs_user", "当前弹窗需要用户亲自处理")
            }
            is WorkflowPopup.Dismiss -> {
                trace.stage = "popup"
                if (popup.fingerprint in dismissed)
                    throw Retry("popup_still_visible", "关闭后弹窗仍在，或同一弹窗再次出现", needsUser = true)
                if (dismissed.size >= MAX_POPUPS)
                    throw WorkflowVisualBlocked("popup_limit", "连续出现多次弹窗，需要用户亲自处理")

                val current = observe(false)
                val candidate = WorkflowPopup.classify(current.rows, current.separateWindow)
                if (before.window != current.window || candidate !is WorkflowPopup.Dismiss || !popup.sameControl(candidate))
                    throw Retry("popup_changed", "核实关闭按钮时弹窗已变化")
                step.checkPage(current.screen, current.rows)
                val change = FrameDiff.compare(current.grid, port.frameGrid(), candidate.bounds)
                    ?: throw Retry("popup_frame_unavailable", "暂时无法复核弹窗关闭按钮")
                if ((change.region ?: 1.0) >= FrameTuning.REGION_VISIBLE)
                    throw Retry("popup_changed", "核实关闭按钮时弹窗已变化")
                val (left, top, right, bottom) = candidate.bounds
                val x = ((left + right) * (current.screen.width - 1) / 1998.0).roundToInt()
                val y = ((top + bottom) * (current.screen.height - 1) / 1998.0).roundToInt()
                dismissed += candidate.fingerprint
                trace.dismissAttempts++
                if (port.tapObservedPoint(current.window, x, y) !is ActionResult.Ok)
                    throw WorkflowVisualBlocked("popup_input_unconfirmed", "无法核实弹窗关闭动作，需用户检查当前页面")
                pendingPopup = true
                trace.event("popup_close_sent")
                delay(250)
                return true
            }
        }
    }

    private fun WorkflowPopup.Dismiss.sameControl(other: WorkflowPopup.Dismiss): Boolean =
        fingerprint == other.fingerprint && label == other.label && bounds.indices.all { abs(bounds[it] - other.bounds[it]) <= 8 }

    private suspend fun finish(evidence: String, reasoning: String, extract: Boolean): JsonObject {
        if (arrivalRule != null || arrivalEvidence != null) {
            trace.stage = "verify_arrival"
            trace.event("arrival_verified", reason = "required_page_markers",
                evidenceSource = if (arrivalRule != null) "workflow" else null)
        }
        if (extract) {
            trace.stage = "result_capture"
            port.captureFinalWorkflowImage()
        }
        return buildJsonObject {
            put("response", "已核对当前页面\n$evidence")
            if (reasoning.isNotBlank()) put("final_decider_reasoning", reasoning.take(1000))
            put(GUI_DIAGNOSTICS, trace.details("arrived"))
        }
    }

    companion object {
        private const val MAX_RETRIES = 3
        private const val MAX_TOTAL_RETRIES = 8
        private const val MAX_POPUPS = 3

        private val WAIT_REASONS = mapOf(
            "screen_loading" to "页面仍在加载",
            "transition_pending" to "等待界面跳转",
            "target_not_visible" to "目标暂不可见",
            "screen_unchanged" to "画面暂无变化",
        )
        val WAIT_INSTRUCTIONS = "选择 wait 时，请在 parameters.reason_code 填写等待原因，" +
            "可选 ${WAIT_REASONS.keys.joinToString()}。前一次等待后画面若未变化且无加载迹象，请重新判断，避免反复等待。"
    }
}

internal class WorkflowVisualTrace {
    private val started = System.nanoTime()
    var stage = "observe"
    var action: String? = null
    var observationAttempts = 0
    var observations = 0
    var retries = 0
    var modelRequests = 0
    var modelWaits = 0
    var consecutiveWaits = 0
    var inputs = 0
    var coordinateOnlyClicks = 0
    var dismissAttempts = 0
    var popupRecoveries = 0
    var arrivalCheck: JsonObject? = null
    private var searchCheck: JsonObject? = null
    private var ocrFallbacks = 0
    private val latestOcrChecks = linkedMapOf<String, JsonObject>()
    private var eventCount = 0
    private val events = ArrayDeque<JsonObject>()

    private fun elapsedMs() = (System.nanoTime() - started) / 1_000_000

    fun recordSearchResult(result: WorkflowSearchRow, source: String, recheck: Boolean = false) {
        val found = result as? WorkflowSearchRow.Found
        val reason = (result as? WorkflowSearchRow.Missing)?.reason
        val stage = if (recheck) "guard_action" else "resolve_control"
        searchCheck = buildJsonObject {
            put("status", if (found != null) "matched" else "unverified")
            put("rule_source", source)
            put("phase", stage)
            found?.let { put("evidence_source", it.source) }
            found?.sectionIndex?.let { put("section_index", it) }
            reason?.let { put("reason", it) }
        }
        event("search_result_verification", stage, outcome = if (found != null) "matched" else "unverified",
            reason = reason, evidenceSource = found?.source)
    }

    fun recordOcr(purpose: String, report: JsonObject, phase: String) {
        ocrFallbacks++
        val diagnostic = JsonObject(report + ("purpose" to JsonPrimitive(purpose)) + ("phase" to JsonPrimitive(phase)))
        latestOcrChecks[purpose] = diagnostic
        event("ocr_fallback", phase, ocrCheck = diagnostic)
    }

    fun event(code: String, at: String = stage, eventAction: String? = action, outcome: String? = null,
              reason: String? = null, evidenceSource: String? = null, riskAction: String? = null,
              ocrCheck: JsonObject? = null) {
        if (events.size == 128) events.removeFirst()
        events.addLast(buildJsonObject {
            put("index", ++eventCount)
            put("phase", at)
            put("code", code)
            eventAction?.let { put("action", it) }
            outcome?.let { put("outcome", it) }
            reason?.let { put("reason", it) }
            evidenceSource?.let { put("evidence_source", it) }
            riskAction?.let { put("risk_action", it) }
            ocrCheck?.let { put("ocr_check", it) }
            if (modelRequests > 0) put("decision", modelRequests)
            if (code == "model_wait") put("consecutive_waits", consecutiveWaits)
            if (code.startsWith("arrival_")) arrivalCheck?.let { put("arrival_check", it) }
            put("elapsed_ms", elapsedMs())
        })
    }

    fun details(code: String, evidenceSource: String? = null, riskAction: String? = null) = buildJsonObject {
        put("code", code)
        put("phase", stage)
        put("navigation_elapsed_ms", elapsedMs())
        put("observation_attempts", observationAttempts)
        put("observations", observations)
        put("retries", retries)
        put("model_requests", modelRequests)
        put("model_waits", modelWaits)
        put("consecutive_waits", consecutiveWaits)
        put("inputs_accepted", inputs)
        put("coordinate_only_clicks", coordinateOnlyClicks)
        put("popup_close_attempts", dismissAttempts)
        put("popup_recoveries", popupRecoveries)
        put("event_count", eventCount)
        put("events", JsonArray(events.toList()))
        if (ocrFallbacks > 0) {
            put("ocr_fallback_count", ocrFallbacks)
            put("ocr_checks", JsonObject(latestOcrChecks))
        }
        searchCheck?.let { put("search_result_check", it) }
        arrivalCheck?.let { put("arrival_check", it) }
        evidenceSource?.let { put("evidence_source", it) }
        riskAction?.let { put("risk_action", it) }
    }

    fun failure(code: String, message: String, needsUser: Boolean = false,
                evidenceSource: String? = null, riskAction: String? = null): WorkflowStepDiagnosticException {
        event(code, evidenceSource = evidenceSource, riskAction = riskAction)
        return WorkflowStepDiagnosticException(code, message, details(code, evidenceSource, riskAction), needsUser)
    }
}
