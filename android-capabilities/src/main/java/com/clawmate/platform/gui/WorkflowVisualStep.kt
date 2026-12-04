package com.clawmate.platform.gui

import com.wangzan101.mika.core.gate.IrreversibleDetector
import com.wangzan101.mika.core.risk.IrrevAction
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenDiagnosis
import com.wangzan101.mika.core.uistate.ScreenFacts
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.UiElement
import com.wangzan101.mika.core.uistate.VisibleTextLine
import com.wangzan101.mika.core.visual.FrameDiff
import com.wangzan101.mika.core.visual.FrameGrid
import com.wangzan101.mika.core.visual.FrameTuning
import kotlinx.serialization.json.*
import java.text.Normalizer
import java.util.Locale
import kotlin.math.roundToInt

internal class WorkflowControlProblem(val code: String, message: String) : IllegalStateException(message)

/** Local evidence for GUI workflow steps whose window exposes only pixels. */
internal class WorkflowVisualStep(private val goal: String, private val ready: String) {
    data class Field(
        val label: String,
        val bounds: List<Int>,
        val window: Int,
        val ordinaryClick: Boolean = false,
        val ocrMatched: Boolean = true,
        val matchedBounds: List<Int>? = null,
        val tapPoint: Pair<Int, Int>? = null,
    ) {
        val x: Int get() = tapPoint?.first ?: (bounds[0] + bounds[2]) / 2
        val y: Int get() = tapPoint?.second ?: (bounds[1] + bounds[3]) / 2
    }

    val instructions = """
        按当前截图定位点击位置，用 coords 给出点位，或用 bbox 给出控件范围。带字的控件请在 target_element 填写可见原文，图标没有文字时可填写简短描述。
        输入时用 click_input 指定可见的输入框提示原文、位置和内容。不要点击发送、提交、支付或删除。
        完成时把能证明本步目标的当前页面原文（完整一行）逐字放在 parameters.result。
    """.trimIndent() + if (ready.isBlank()) "" else "\n到达标志：$ready"

    private var lastField: Field? = null
    private data class PendingAction(
        val kind: String,
        val field: Field?,
        val grid: FrameGrid,
        val window: Int,
        val headings: Set<String>,
        val body: Set<String>,
        val local: Set<String>,
    )
    private var pending: PendingAction? = null
    private var observedEffect = false
    private var readyMissingBeforeAction = false

    fun observe(window: Int, grid: FrameGrid, rows: List<VisibleTextLine>): Boolean? {
        val action = pending ?: return null
        val reached = readyMissingBeforeAction && rows.count { sameLabel(it.text, ready) } == 1
        val regionChanged = action.field?.let { field ->
            val region = if (field.ordinaryClick) clickRegion(field) else field.bounds
            val textChanged = if (field.ordinaryClick) localLabels(rows, region) != action.local else !stillAt(field, rows)
            textChanged && (FrameDiff.compare(action.grid, grid, region)?.region ?: 0.0) >= FrameTuning.REGION_VISIBLE
        } == true
        val body = bodyLabels(rows)
        val bodyChanged = (FrameDiff.compare(action.grid, grid, listOf(0, 205, 999, 880))?.region ?: 0.0) >= FrameTuning.FRAME_LARGE
        val bodyAnchorsChanged = (action.body - body).size >= 2 || (body - action.body).size >= 2
        val headingChanged = body != action.body && pageHeadings(rows).any { it !in action.headings }
        val pageChanged = bodyChanged && when {
            action.kind == "swipe" -> bodyAnchorsChanged
            action.field?.ordinaryClick == true -> bodyAnchorsChanged || headingChanged
            else -> headingChanged
        }
        val changed = reached || action.window != window || regionChanged || pageChanged
        if (changed) {
            observedEffect = true
            pending = null
        }
        return changed
    }

    fun acted(kind: String, field: Field?, grid: FrameGrid, window: Int, before: List<VisibleTextLine>) {
        readyMissingBeforeAction = ready.isNotBlank() && before.none { sameLabel(it.text, ready) }
        lastField = field?.takeIf { kind == "click" && it.ocrMatched }?.let {
            val bounds = if (it.ordinaryClick) {
                it.matchedBounds?.let { box -> matchingRow(it.label, box, before)?.bounds?.takeIf { row -> containsPoint(row, it) } }
            } else it.bounds
            bounds?.let { box -> Field(it.label, box, it.window) }
        }
        observedEffect = kind == "click_input" || kind == "input" // The executor verified the input.
        pending = if (observedEffect) null else {
            val local = field?.takeIf { it.ordinaryClick }?.let { localLabels(before, clickRegion(it)) }.orEmpty()
            PendingAction(kind, field, grid, window, pageHeadings(before), bodyLabels(before), local)
        }
    }

    fun repeatsUnconfirmedAction(kind: String, field: Field?): Boolean {
        val action = pending ?: return false
        val previous = action.field ?: return false
        return kind == action.kind && field != null && field.window == previous.window &&
            (field.ordinaryClick && previous.ordinaryClick || sameLabel(field.label, previous.label)) &&
            kotlin.math.abs(field.x - previous.x) <= 8 && kotlin.math.abs(field.y - previous.y) <= 8
    }

    private fun pageHeadings(rows: List<VisibleTextLine>): Set<String> =
        rows.filter(::isHeading).mapTo(mutableSetOf()) { compact(it.text) }

    private fun bodyLabels(rows: List<VisibleTextLine>): Set<String> =
        rows.filter { it.bounds.size == 4 && (it.bounds[1] + it.bounds[3]) / 2 in 205..880 }
            .mapTo(mutableSetOf()) { compact(it.text) }

    private fun clickRegion(field: Field) = listOf(
        (field.x - 48).coerceAtLeast(0), (field.y - 48).coerceAtLeast(0),
        (field.x + 48).coerceAtMost(999), (field.y + 48).coerceAtMost(999),
    )

    private fun localLabels(rows: List<VisibleTextLine>, region: List<Int>): Set<String> =
        rows.filter { overlapsLabel(region, it.bounds) }.mapTo(mutableSetOf()) { compact(it.text) }

    fun arrival(rows: List<VisibleTextLine>): String? {
        val expected = ready.ifBlank { observationTarget(goal) ?: return null }
        val row = rows.singleOrNull { sameLabel(it.text, expected) } ?: return null
        if (!observedEffect && ready.isNotBlank() && !isHeading(row)) return null
        return row.text.trim().takeIf { canFinish(row) }
    }

    private fun isHeading(row: VisibleTextLine) = row.bounds.size == 4 && row.bounds[3] <= 170 &&
        (row.bounds[0] + row.bounds[2]) / 2 in 335..665

    private fun canFinish(row: VisibleTextLine): Boolean {
        val requested = goal.replace(NEGATED_ACTION, "")
        if (observedEffect) return true
        if (EXPLICIT_ACTION.containsMatchIn(requested)) return false
        if (!NAVIGATION.containsMatchIn(requested)) return true
        return ready.isNotBlank() && sameLabel(ready, row.text) && isHeading(row)
    }

    fun completion(result: String, rows: List<VisibleTextLine>): String {
        val expected = ready.ifBlank { observationTarget(goal) ?: result.trim() }
        require(expected.isNotBlank() && rows.count { sameLabel(it.text, expected) } == 1) {
            "无法在当前目标窗口核实 GUI 步骤的完成依据"
        }
        val row = rows.single { sameLabel(it.text, expected) }
        check(canFinish(row)) { "尚未核实本步动作已生效" }
        return row.text.trim()
    }

    fun checkPage(screen: ScreenSnapshot, rows: List<VisibleTextLine>) {
        val labels = rows.map { it.text.trim() }
        check(labels.isNotEmpty()) { "无法从目标窗口核实可见文字" }
        val password = labels.any { it in setOf("密码", "请输入密码", "登录密码", "支付密码") || it.equals("password", true) }
        val facts = ScreenFacts(screen.packageName, screen.hasWindow, labels.size, screen.changedDuringRead,
            emptyList(), labels, password)
        if (ScreenDiagnosis.classify(facts).needsHuman || collectionPrerequisite(labels) != null)
            throw WorkflowVisualBlocked("page_needs_user", "此页需要用户亲自处理")
    }

    fun field(kind: String, params: JsonObject, window: Int,
              screen: ScreenSnapshot, rows: List<VisibleTextLine>): Field {
        val ordinary = kind == "click"
        val anchor = lastField?.takeIf { kind == "input" && it.window == window }
        val declared = (params["target_element"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty().trim()
        val label = declared.ifEmpty { anchor?.label.orEmpty() }
        val position = (params["coords"] ?: params["bbox"])?.let { coordinates(it, input = !ordinary) }
        val box = position?.bounds ?: anchor?.bounds ?: if (kind == "input") {
            throw WorkflowControlProblem("ocr_match_failed", "需要重新定位当前输入框")
        } else throw invalidCoordinates()
        val hit = matchingRow(label, box, rows)
        if (!ordinary && hit == null)
            throw WorkflowControlProblem("ocr_match_failed", "截图坐标未对应唯一的已核实输入框")
        val field = if (ordinary) {
            val proposed = Field(hit?.text ?: label, box, window, ordinaryClick = true,
                ocrMatched = hit != null, tapPoint = requireNotNull(position).point)
            proposed.copy(matchedBounds = hit?.bounds?.takeIf { containsPoint(it, proposed) })
        } else {
            val verified = requireNotNull(hit)
            Field(verified.text, verified.bounds, window)
        }
        checkControl(field, screen, rows, declared)
        return field
    }

    private fun invalidCoordinates() = WorkflowControlProblem("invalid_coordinates", "Decider 提议的控件坐标无效")

    private data class ProposedPosition(val bounds: List<Int>, val point: Pair<Int, Int>)

    private fun coordinates(position: JsonElement, input: Boolean): ProposedPosition {
        val coordinates = position as? JsonArray ?: throw invalidCoordinates()
        if (coordinates.size != 2 && coordinates.size != 4) throw invalidCoordinates()
        val normalized = coordinates.map { coordinate ->
            val value = coordinate as? JsonPrimitive ?: throw invalidCoordinates()
            val number = value.doubleOrNull ?: throw invalidCoordinates()
            if (value.isString || !number.isFinite() || number !in 0.0..1000.0) throw invalidCoordinates()
            number
        }
        fun grid(value: Double) = value.toInt().coerceAtMost(999)
        val values = normalized.map(::grid)
        if (values.size == 2) return ProposedPosition(values + values, values[0] to values[1])
        if (normalized[0] >= normalized[2] || normalized[1] >= normalized[3]) throw invalidCoordinates()
        if (input) {
            val width = values[2] - values[0]
            val height = values[3] - values[1]
            if (width <= 0 || height <= 0 || height > 300 || width * height > 180_000) throw invalidCoordinates()
        }
        val x = grid((normalized[0] + normalized[2]) / 2)
        val y = grid((normalized[1] + normalized[3]) / 2)
        return ProposedPosition(values, x to y)
    }

    private fun matchingRow(label: String, box: List<Int>, rows: List<VisibleTextLine>): VisibleTextLine? {
        if (label.isBlank() || label.length > 180) return null
        val description = compact(label)
        val row = rows.singleOrNull { overlapsLabel(box, it.bounds) } ?: return null
        val name = compact(row.text)
        if (description == name) return row
        val conflicts = rows.any { other ->
            val otherName = compact(other.text)
            otherName.length >= 2 && otherName != name && otherName !in name && otherName in description
        }
        return row.takeIf { name.length >= 2 && !conflicts &&
            (describesLabel(label, name) || goalNamesControl(name) && CONTROL_ROLE.containsMatchIn(label)) }
    }

    fun checkControl(field: Field, screen: ScreenSnapshot, rows: List<VisibleTextLine>, declared: String? = null) {
        val elements = ocrElements(rows)
        val context = screen.copy(elements = elements)

        fun block(action: IrrevAction, source: String): Nothing = throw WorkflowVisualBlocked(
            "control_needs_user", "此操作需要用户亲自处理", evidenceSource = source, riskAction = action.name,
        )

        // A matching label can provide evidence for its whole control, e.g. when its text
        // sits to one side of a wide button. Unmatched OCR must be at the point of input.
        val proposedLabel = declared ?: field.label.takeUnless { field.ocrMatched }
        proposedLabel?.let { IrreversibleDetector.matchName(it, context) }?.let { block(it, "proposed_target") }
        if (field.ocrMatched) IrreversibleDetector.matchName(field.label, context)?.let { block(it, "matched_target") }
        val padding = if (field.ordinaryClick) 12 else 0
        for (element in elements) {
            if (!containsPoint(element.bounds, field, padding)) continue
            val action = IrreversibleDetector.matchName(element.name, context, element)
                ?: IrreversibleDetector.matchName(compact(element.name), context, element)
                ?: continue
            block(action, if (containsPoint(element.bounds, field)) "target_point_ocr" else "near_target_point_ocr")
        }
        if (field.ordinaryClick && !field.ocrMatched) {
            val (left, top, right, bottom) = field.bounds
            // A button-sized box with one fully enclosed label can identify the clicked control.
            // Larger regions and boxes spanning multiple labels do not identify a control.
            if (right - left in 1..350 && bottom - top in 1..85) {
                val label = elements.singleOrNull { overlapsLabel(field.bounds, it.bounds) }
                if (label != null && label.bounds[0] >= left && label.bounds[1] >= top &&
                    label.bounds[2] <= right && label.bounds[3] <= bottom) {
                    val action = IrreversibleDetector.matchName(label.name, context, label)
                        ?: IrreversibleDetector.matchName(compact(label.name), context, label)
                    action?.let { block(it, "unique_label_in_target_box") }
                }
            }
        }
    }

    private fun containsPoint(bounds: List<Int>, field: Field, padding: Int = 0): Boolean =
        bounds.size == 4 && field.x in (bounds[0] - padding)..(bounds[2] + padding) &&
            field.y in (bounds[1] - padding)..(bounds[3] + padding)

    fun stillAt(field: Field, rows: List<VisibleTextLine>): Boolean {
        val relevant = rows.filter { it.bounds.size == 4 && field.x in it.bounds[0]..it.bounds[2] && field.y in it.bounds[1]..it.bounds[3] }
        return relevant.size == 1 && sameLabel(relevant.single().text, field.label)
    }

    fun action(kind: String, params: JsonObject, field: Field): Pair<String, JsonObject> {
        val typing = kind != "click"
        return (if (typing) "phone_type_text" else "phone_tap") to buildJsonObject {
            put("x", field.x); put("y", field.y)
            if (typing) {
                val value = params.getValue("text").jsonPrimitive
                require(value.isString && value.content.length in 1..2000 && MikaInput.allowed(goal, value.content)) { "输入内容无效" }
                put("text", value.content)
            } else if (field.label.isNotBlank()) put("target", field.label.take(80))
        }
    }

    // Model coordinates and OCR bounds both use the window's normalized 0–999 grid.
    // Require meaningful overlap on both axes. An adjacent line grazing the box is not a target.
    private fun overlapsLabel(box: List<Int>, row: List<Int>): Boolean {
        if (row.size != 4 || row[2] <= row[0] || row[3] <= row[1]) return false
        if (box[0] == box[2] && box[1] == box[3])
            return box[0] in row[0]..row[2] && box[1] in row[1]..row[3]
        fun overlaps(a: Int, b: Int, c: Int, d: Int) =
            (minOf(b, d) - maxOf(a, c)) * 2 >= minOf(b - a, d - c)
        return overlaps(box[0], box[2], row[0], row[2]) && overlaps(box[1], box[3], row[1], row[3])
    }

    private fun compact(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).filterNot(Char::isWhitespace)

    private fun sameLabel(a: String, b: String) = compact(a) == compact(b)

    private fun describesLabel(description: String, name: String): Boolean {
        val bare = description.trim().replace(ARTICLE_PREFIX, "").replace(CONTROL_PREFIX, "").replace(CONTROL_SUFFIX, "")
            .trim { it.isWhitespace() || it in LABEL_QUOTES }
        return compact(bare) == name
    }

    private fun goalNamesControl(name: String): Boolean = ACTION_TARGET.findAll(goal).any { match ->
        compact(match.groupValues[1].trim { it.isWhitespace() || it in LABEL_QUOTES }) == name
    }
    private companion object {
        val NEGATED_ACTION = Regex("""(?:不要|不用|无需|禁止|不必|勿|do not |don't )[^，。；,;.]*""", RegexOption.IGNORE_CASE)
        val EXPLICIT_ACTION = Regex("""点击|点按|返回|填写|输入|切换|滑动|翻页|\b(?:click|tap|type|swipe|toggle)\b""", RegexOption.IGNORE_CASE)
        val NAVIGATION = Regex("""打开|进入|前往|\b(?:open|navigate)\b""", RegexOption.IGNORE_CASE)
        const val LABEL_QUOTES = "\"'‘’“”「」【】"
        val ARTICLE_PREFIX = Regex("""^(?:the|a|an)\s+""", RegexOption.IGNORE_CASE)
        val CONTROL_ROLE = Regex("""\b(?:button|tab|menu item|entry|field)\b|按钮|按键|选项卡|入口|输入框""", RegexOption.IGNORE_CASE)
        val CONTROL_PREFIX = Regex("""^(?:the\s+)?(?:button|tab|menu item|entry|field)(?:\s+(?:labelled|labeled|named|with (?:the )?text))?\s*[:：]?\s+|^(?:按钮|入口|输入框)[:：]\s*""", RegexOption.IGNORE_CASE)
        val CONTROL_SUFFIX = Regex("""(?:\s+(?:button|tab|menu item|entry|field)|(?:按钮|选项卡|入口|输入框))$""", RegexOption.IGNORE_CASE)
        val ACTION_TARGET = Regex("""(?:\b(?:tap|click|select|press)\s+(?:on\s+)?(?:the\s+)?|点击|点按|选择)\s*(.+?)(?:\s+(?:button|once|then)\b|按钮|一次|[，。；,;.!]|$)""", RegexOption.IGNORE_CASE)
    }
}

private fun ocrElements(rows: List<VisibleTextLine>) = rows.filter { it.bounds.size == 4 }.mapIndexed { index, row ->
    val b = row.bounds
    UiElement("ocr-$index", "text", row.text, (b[0] + b[2]) / 2, (b[1] + b[3]) / 2, b, null, false, false, false)
}

/** Binds a proposal to an observed control and verifies the current page before input. */
internal class ObservedWorkflowActions(
    private val port: CollectionScreenPort,
    private val step: WorkflowVisualStep,
    private val observe: suspend () -> WorkflowVisualObservation,
) : ScreenPort by port {
    private data class Bound(
        val before: WorkflowVisualObservation,
        val field: WorkflowVisualStep.Field?,
        val elements: List<UiElement> = emptyList(),
        val recheck: (suspend (WorkflowVisualObservation) -> String?)? = null,
    )
    private var bound: Bound? = null
    var rejectedBeforeInput: String? = null
        private set
    var blockedBeforeInput: WorkflowVisualBlocked? = null
        private set
    var inputBaseline: WorkflowVisualObservation? = null
        private set

    suspend fun bind(before: WorkflowVisualObservation, field: WorkflowVisualStep.Field?,
                     recheck: (suspend (WorkflowVisualObservation) -> String?)? = null): String? {
        bound = null
        rejectedBeforeInput = null
        blockedBeforeInput = null
        inputBaseline = null
        if (field == null) {
            bound = Bound(before, null)
            return null
        }
        if (before.window != field.window) return "guard_window_changed"
        val current = observe()
        mismatch(before, current, field)?.let { return "guard_$it" }
        bound = Bound(before, field, ocrElements(current.rows), recheck)
        return null
    }

    private fun windowMismatch(before: WorkflowVisualObservation, screen: ScreenSnapshot, window: Int?): String? = when {
        screen.protected -> throw WorkflowVisualBlocked("window_protected", "目标页面受保护或设备已锁定")
        !screen.hasWindow -> "window_unavailable"
        screen.packageName != before.screen.packageName -> "package_changed"
        screen.changedDuringRead -> "window_unstable"
        screen.width != before.screen.width || screen.height != before.screen.height -> "dimensions_changed"
        before.window != window -> "window_changed"
        else -> null
    }

    private fun mismatch(before: WorkflowVisualObservation, current: WorkflowVisualObservation,
                         field: WorkflowVisualStep.Field?): String? {
        windowMismatch(before, current.screen, current.window)?.let { return it }
        if (WorkflowPopup.classify(current.rows, current.separateWindow) != WorkflowPopup.None)
            return "popup_appeared"
        if (current.rows.isEmpty()) return current.ocrIssue ?: "ocr_empty"
        step.checkPage(current.screen, current.rows)

        if (field != null) {
            step.checkControl(field, current.screen, current.rows)
            if (field.ordinaryClick) return null
            val previous = before.rows.mapTo(HashSet()) { it.text }
            val elements = ocrElements(current.rows)
            val context = current.screen.copy(elements = elements)
            if (elements.any { it.name !in previous && IrreversibleDetector.matchName(it.name, context, it) != null })
                return "page_context_changed"
        }

        val change = FrameDiff.compare(before.grid, current.grid, field?.bounds) ?: return "frame_unavailable"
        if (field == null)
            return "viewport_changed".takeIf { change.large && !stablePageContext(before, current) }
        if (!step.stillAt(field, current.rows)) return "control_changed"
        return "target_region_changed".takeIf { (change.region ?: 1.0) >= FrameTuning.REGION_VISIBLE }
    }

    private fun stablePageContext(before: WorkflowVisualObservation, current: WorkflowVisualObservation): Boolean {
        // A stable title outside the content area can identify a scrolling page despite
        // changes in the moving content. Gestures have no independently verified label.
        val headings = before.rows.filter { it.bounds.getOrNull(3)?.let { bottom -> bottom in 1..170 } == true }
        return headings.any { old -> current.rows.any { it.text == old.text && it.bounds == old.bounds } }
    }

    override suspend fun peek(): ScreenSnapshot {
        // An optional cancelled observation leaves the bound proposal intact.
        val screen = port.peek()
        val action = bound ?: return screen
        windowMismatch(action.before, screen, port.lastObservedWindow)?.let {
            reject("guard_$it")
            return screen.copy(elements = emptyList())
        }
        return screen.copy(elements = action.elements)
    }

    private fun reject(reason: String): ActionResult {
        bound = null
        rejectedBeforeInput = reason
        return ActionResult.Failed("stale_snapshot_$reason")
    }

    private suspend fun dispatch(point: Pair<Int, Int>?, input: suspend (Int) -> ActionResult): ActionResult {
        val action = bound ?: return reject(rejectedBeforeInput ?: "no_bound_target")
        bound = null
        val field = action.field
        if (point != null) {
            if (field == null) return reject("no_bound_target")
            fun pixel(n: Int, size: Int) = (n * (size - 1) / 999.0).roundToInt()
            if (point != (pixel(field.x, action.before.screen.width) to pixel(field.y, action.before.screen.height)))
                return reject("point_mismatch")
        }
        val current = try {
            observe().also {
                mismatch(action.before, it, field)?.let { reason -> return reject("dispatch_$reason") }
                action.recheck?.invoke(it)?.let { reason -> return reject(reason) }
                if (action.recheck != null && port.lastObservedWindow != it.window) return reject("dispatch_window_changed")
            }
        } catch (blocked: WorkflowVisualBlocked) {
            blockedBeforeInput = blocked
            return ActionResult.Failed(blocked.code)
        } catch (failure: WorkflowObservationFailure) {
            if (!failure.retryable) {
                blockedBeforeInput = WorkflowVisualBlocked(failure.reason, failure.message.orEmpty())
                return ActionResult.Failed(failure.reason)
            }
            return reject("dispatch_" + failure.reason)
        }
        if (field?.ordinaryClick == true) return input(current.window).also { result ->
            if (result is ActionResult.Ok) inputBaseline = current
        }
        val change = FrameDiff.compare(current.grid, port.frameGrid(), field?.bounds)
            ?: return reject("dispatch_frame_unavailable")
        if (field != null && (change.region ?: 1.0) >= FrameTuning.REGION_VISIBLE)
            return reject("dispatch_target_region_changed")
        if (field == null && change.large) return reject("dispatch_viewport_changed")
        return input(current.window)
    }

    override suspend fun tapXY(x: Int, y: Int) =
        dispatch(x to y) { port.tapObservedPoint(it, x, y) }

    override suspend fun typeAt(x: Int, y: Int, text: String) =
        dispatch(x to y) { port.typeInObservedEditor(it, text, x to y) }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) =
        dispatch(null) { port.swipe(x1, y1, x2, y2, durationMs) }

    override suspend fun back() = dispatch(null) { port.back() }
}
