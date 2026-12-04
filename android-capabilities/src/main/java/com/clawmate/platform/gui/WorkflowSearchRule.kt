package com.clawmate.platform.gui

import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.VisibleTextLine
import com.wangzan101.mika.core.visual.FrameGrid
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlin.math.abs

internal sealed interface WorkflowSearchRow {
    data class Found(val bounds: List<Int>, val source: String, val sectionIndex: Int? = null) : WorkflowSearchRow {
        fun sameRow(other: Found): Boolean = sectionIndex == other.sectionIndex &&
            bounds.indices.all { abs(bounds[it] - other.bounds[it]) <= 12 }
    }

    data class Missing(val reason: String) : WorkflowSearchRow
}

/** A search result is an exact label, optionally scoped to the nearest preceding section heading. */
internal class WorkflowSearchRule private constructor(
    val text: String,
    private val sections: List<Section>,
    private val excludedSections: Set<String>,
    private val sectionRegion: List<Int>,
    private val labelRegion: List<Int>,
    private val sectionProbe: List<Int>?,
    private val labelProbe: List<Int>?,
    private val ocrFallback: List<WorkflowOcrProbe>? = null,
) {
    private data class Section(
        val header: String,
        val onlyText: String? = null,
        val labelLeft: List<Int>? = null,
        val maxGap: Int? = null,
        val highlightGreen: Boolean = false,
    )

    private data class Heading(val name: String, val top: Int, val bottom: Int)
    private val sectionNames = sections.mapTo(mutableSetOf()) { it.header } + excludedSections
    private val requiresSection = sections.isNotEmpty()
    val hasOcrFallback: Boolean
        get() = ocrFallback?.isNotEmpty() ?: (sectionProbe != null || labelProbe != null || sections.any { it.highlightGreen })

    private fun heading(row: VisibleTextLine): Heading? {
        val name = headingText(row.text)
        return row.bounds.takeIf { name in sectionNames && it.validBox() && it[0] in sectionRegion[0]..sectionRegion[2] &&
            it[1] in sectionRegion[1]..sectionRegion[3] }
            ?.let { Heading(name, it[1], it[3]) }
    }

    private fun headings(rows: List<VisibleTextLine>): List<Heading> = rows.mapNotNull(::heading).distinct()

    private fun sectionFor(bounds: List<Int>, headings: List<Heading>): Int? {
        val previous = headings.filter { it.bottom <= bounds[1] }
        val nearest = previous.maxByOrNull(Heading::bottom) ?: return null
        if (previous.any { it.name != nearest.name && abs(it.bottom - nearest.bottom) <= 6 }) return null
        val index = sections.indexOfFirst { it.header == nearest.name }
        val section = sections.getOrNull(index) ?: return null
        if (section.onlyText != null && section.onlyText != text) return null
        if (section.labelLeft != null && bounds[0] !in section.labelLeft[0]..section.labelLeft[1]) return null
        if (section.maxGap != null && bounds[1] - nearest.bottom > section.maxGap) return null
        return index
    }

    private fun candidates(rows: List<VisibleTextLine>, headings: List<Heading>, source: String): WorkflowSearchRow {
        val named = rows.filter { sameWorkflowSearchText(it.text, text) && labelRegion.containsBox(it.bounds) && heading(it) == null }
        val verified = named.mapNotNull { row ->
            val section = if (requiresSection) sectionFor(row.bounds, headings) ?: return@mapNotNull null else null
            WorkflowSearchRow.Found(row.bounds, source, section)
        }
        if (verified.isEmpty()) return WorkflowSearchRow.Missing(
            if (named.isEmpty()) "search_result_name_not_found" else "search_result_section_unverified"
        )
        return unique(verified)
    }

    private fun unique(verified: List<WorkflowSearchRow.Found>): WorkflowSearchRow {
        fun duplicates(a: WorkflowSearchRow.Found, b: WorkflowSearchRow.Found): Boolean {
            val left = a.bounds
            val right = b.bounds
            return a.sectionIndex == b.sectionIndex &&
                abs(left[1] + left[3] - right[1] - right[3]) < 40 &&
                minOf(left[2], right[2]) > maxOf(left[0], right[0])
        }
        if (verified.any { a -> verified.any { b -> !duplicates(a, b) } })
            return WorkflowSearchRow.Missing("search_result_ambiguous")
        return verified.minBy { it.bounds.let { b -> (b[2] - b[0]) * (b[3] - b[1]) } }
    }

    internal fun match(rows: List<VisibleTextLine>): WorkflowSearchRow = candidates(rows, headings(rows), "visible_text")

    fun isResultPoint(rows: List<VisibleTextLine>, x: Int, y: Int): Boolean {
        val sectionsOnScreen = headings(rows)
        return rows.any { row ->
            val bounds = row.bounds
            labelRegion.containsBox(bounds) && sameWorkflowSearchText(row.text, text) &&
                y in (bounds[1] - 9)..(bounds[3] + 35) &&
                if (requiresSection) sectionsOnScreen.any { it.bottom <= bounds[1] }
                else x in bounds[0]..bounds[2]
        }
    }

    suspend fun find(
        port: ScreenPort,
        screen: ScreenSnapshot,
        proposedBox: List<Int>? = null,
        visibleRows: List<VisibleTextLine>? = null,
        baseline: FrameGrid? = null,
        onOcr: (JsonObject) -> Unit = {},
    ): WorkflowSearchRow {
        val native = port as? CollectionScreenPort
        val window = native?.lastObservedWindow
        val result = findOnWindow(port, screen, proposedBox, visibleRows, baseline, onOcr)
        return if (window != null && native.lastObservedWindow != window)
            WorkflowSearchRow.Missing("search_result_window_changed") else result
    }

    private suspend fun findOnWindow(
        port: ScreenPort,
        screen: ScreenSnapshot,
        proposedBox: List<Int>?,
        visibleRows: List<VisibleTextLine>?,
        baseline: FrameGrid?,
        onOcr: (JsonObject) -> Unit,
    ): WorkflowSearchRow {
        if (!screen.hasWindow || screen.protected || screen.changedDuringRead)
            return WorkflowSearchRow.Missing("search_result_window_unverified")
        val native = port as? CollectionScreenPort
        val anchor = baseline ?: if (visibleRows == null && hasOcrFallback)
            native?.frameGrid() else null
        val whole = searchVisibleText(screen, visibleRows ?: port.readVisibleText().orEmpty())
        var headings = headings(whole)
        val initial = candidates(whole, headings, "visible_text")
        if (initial !is WorkflowSearchRow.Missing || initial.resolved() || native == null) return initial
        val evidence = whole.filter { heading(it) != null ||
            labelRegion.containsBox(it.bounds) && sameWorkflowSearchText(it.text, text) }.map { it.bounds }
        val editors = screen.copy(elements = screen.elements.filter { it.secret || it.editable })

        if (ocrFallback != null) {
            if (ocrFallback.isEmpty()) return initial
            val read = WorkflowOcrFallback.read(native, screen, ocrFallback, initial.reason, anchor, evidence)
            if (read.rows.isEmpty()) return read.recordResult(initial, onOcr)
            val supplemented = read.samples.flatMap { sample -> sample.intactRows() }
            // Whole-screen headings can only corroborate another OCR pass if the relevant regions
            // have been checked against their original observation.
            val combined = (if (anchor == null) emptyList() else whole) + searchVisibleText(editors, supplemented)
            return read.recordResult(candidates(combined, headings(combined), "configured_crop"), onOcr)
        }

        suspend fun read(probes: List<WorkflowOcrProbe>, corroboration: List<List<Int>> = evidence) =
            WorkflowOcrFallback.read(native, screen, probes, initial.reason, anchor, corroboration)
        val croppedHeadings = mutableListOf<List<Int>>()
        val highlightedSections = sections.filter { it.highlightGreen && (it.onlyText == null || it.onlyText == text) }

        if (anchor == null && requiresSection) {
            val probes = listOfNotNull(
                sectionProbe?.let { WorkflowOcrProbe(it) },
                labelProbe?.let { WorkflowOcrProbe(it, WorkflowOcrMode.DARK_INK) },
                labelProbe?.takeIf { highlightedSections.isNotEmpty() }
                    ?.let { WorkflowOcrProbe(it, WorkflowOcrMode.GREEN_HIGHLIGHT) },
            )
            if (probes.isEmpty()) return initial
            val cropped = read(probes)
            val local = searchVisibleText(editors, cropped.samples.flatMap { it.intactRows() })
            return cropped.recordResult(candidates(local, headings(local), "legacy_crops"), onOcr)
        }

        if (sectionProbe != null) {
            val read = read(listOf(WorkflowOcrProbe(sectionProbe)))
            val scopedRows = whole + read.rows
            croppedHeadings += read.rows.filter { heading(it) != null }.map { it.bounds }
            headings = headings(scopedRows)
            val scoped = read.recordResult(candidates(whole, headings, "section_crop"), onOcr)
            if (read.interrupted()) return scoped
            if (scoped.resolved()) return scoped
        }
        val corroboration = evidence + croppedHeadings

        if (highlightedSections.isNotEmpty()) {
            val highlighted = mutableListOf<WorkflowSearchRow.Found>()
            for (heading in headings.filter { item -> highlightedSections.any { it.header == item.name } }) {
                val section = highlightedSections.first { it.header == heading.name }
                val next = headings.filter { it.name != heading.name && it.top >= heading.bottom }
                    .minOfOrNull(Heading::top)
                val probe = labelProbe ?: labelRegion
                val region = listOf(
                    maxOf(probe[0], section.labelLeft?.get(0) ?: 0),
                    maxOf(probe[1], heading.bottom),
                    probe[2],
                    minOf(probe[3], heading.bottom + (section.maxGap ?: 100), next ?: 999),
                )
                if (!region.validBox()) continue
                val color = read(listOf(WorkflowOcrProbe(region)), corroboration)
                val colorResult = color.recordResult(candidates(color.rows, headings, "result_color_crop"), onOcr)
                if (color.interrupted()) return colorResult
                val result = if (colorResult.resolved()) colorResult else {
                    val highlight = read(listOf(WorkflowOcrProbe(region, WorkflowOcrMode.GREEN_HIGHLIGHT)), corroboration)
                    val verified = highlight.recordResult(candidates(highlight.rows, headings, "result_highlight_crop"), onOcr)
                    if (highlight.interrupted()) return verified
                    verified
                }
                if (result is WorkflowSearchRow.Found) highlighted += result
                else if (result.resolved()) return result
            }
            if (highlighted.isNotEmpty()) return unique(highlighted)
        }

        if (labelProbe != null) {
            fun intact(rows: List<VisibleTextLine>) = rows.filter {
                it.bounds.validBox() && it.bounds[0] >= labelProbe[0] + 7 && it.bounds[2] < labelProbe[2] - 5
            }
            val columnRead = read(listOf(WorkflowOcrProbe(labelProbe, WorkflowOcrMode.DARK_INK)), corroboration)
            val column = columnRead.recordResult(candidates(intact(columnRead.rows), headings, "result_column_crop"), onOcr)
            if (columnRead.interrupted()) return column
            if (column.resolved()) return column
            if (proposedBox != null && proposedBox.validBox() && labelProbe.containsBox(proposedBox)) {
                // Read across the whole configured column so a clipped prefix cannot count as an exact result.
                val middle = (proposedBox[1] + proposedBox[3]) / 2
                val region = listOf(labelProbe[0], maxOf(labelProbe[1], middle - 17), labelProbe[2], minOf(labelProbe[3], middle + 17))
                val bandRead = read(listOf(WorkflowOcrProbe(region)), corroboration)
                val band = bandRead.recordResult(candidates(intact(bandRead.rows), headings, "result_proposed_row_crop"), onOcr)
                if (bandRead.interrupted()) return band
                if (band.resolved()) return band
            }
        }
        return if (requiresSection && headings.isEmpty()) WorkflowSearchRow.Missing("search_result_section_unverified") else initial
    }

    private fun WorkflowSearchRow.resolved() =
        this is WorkflowSearchRow.Found || this is WorkflowSearchRow.Missing && reason == "search_result_ambiguous"

    companion object {
        private val full = listOf(0, 0, 999, 999)
        private val wechatLabelRegion = listOf(0, 42, 999, 922)
        private val wechatLabelProbe = listOf(145, 76, 800, 918)

        fun legacyWechat(text: String): WorkflowSearchRule = WorkflowSearchRule(
            text = text,
            sections = listOf(Section("联系人"), Section("群聊"), Section("最常使用"),
                Section("功能", "文件传输助手", listOf(145, 350), 100, true)),
            excludedSections = setOf("聊天记录", "搜一搜", "搜索网络结果", "小程序", "公众号", "服务"),
            sectionRegion = listOf(0, 75, 145, 999),
            labelRegion = wechatLabelRegion,
            sectionProbe = listOf(0, 80, 365, 390),
            labelProbe = wechatLabelProbe,
        )

        fun legacyWechatList(text: String): WorkflowSearchRule = WorkflowSearchRule(
            text, emptyList(), emptySet(), full, wechatLabelRegion, null, wechatLabelProbe,
        )

        fun from(raw: JsonObject): WorkflowSearchRule? {
            val value = raw["search_result"] ?: return null
            val rule = requireNotNull(value as? JsonObject) { "search_result 必须是对象" }
            val text = requiredText(rule["text"], "text", 300)
            val sections = array(rule["sections"], "sections").map { entry ->
                if (entry is JsonPrimitive) return@map Section(headingText(requiredText(entry, "sections", 100)))
                val section = requireNotNull(entry as? JsonObject) { "search_result.sections 需要标题或对象" }
                val title = headingText(requiredText(section["header"], "header", 100))
                val onlyText = section["only_text"]?.let { requiredText(it, "only_text", 300) }
                val labelLeft = coordinates(section["label_left"], "label_left", 2)
                val gap = section["max_gap"]?.let { coordinate(it, "max_gap") }
                val highlight = section["highlight_green"]?.let {
                    val boolean = (it as? JsonPrimitive)?.takeUnless { field -> field.isString }?.booleanOrNull
                    requireNotNull(boolean) { "search_result.highlight_green 必须是布尔值" }
                } ?: false
                Section(title, onlyText, labelLeft, gap, highlight)
            }
            val excluded = array(rule["excluded_sections"], "excluded_sections")
                .map { headingText(requiredText(it, "excluded_sections", 100)) }.toSet()
            require(sections.map(Section::header).distinct().size == sections.size &&
                sections.none { it.header in excluded }) { "search_result 分组标题不能重复或同时允许和排除" }
            require(excluded.isEmpty() || sections.isNotEmpty()) { "search_result.excluded_sections 需要配置允许的分组" }
            val region = coordinates(rule["label_region"], "label_region")
            require(sections.isNotEmpty() || region != null) { "search_result 未设置分组时需要 label_region" }
            return WorkflowSearchRule(
                text, sections, excluded, coordinates(rule["section_region"], "section_region") ?: full,
                region ?: full, coordinates(rule["section_probe"], "section_probe"),
                coordinates(rule["label_probe"], "label_probe"), WorkflowOcrFallback.from(rule),
            )
        }

        private fun array(value: JsonElement?, key: String): List<JsonElement> {
            if (value == null) return emptyList()
            val list = requireNotNull(value as? JsonArray) { "search_result.$key 必须是数组" }
            require(list.size <= 30) { "search_result.$key 最多支持 30 项" }
            return list
        }

        private fun requiredText(value: JsonElement?, key: String, maxSize: Int): String {
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty().trim()
            require(text.length in 1..maxSize && text.none(Char::isISOControl) && "\${" !in text) {
                "search_result.$key 必须是已解析的有效文字"
            }
            return text
        }

        private fun coordinate(value: JsonElement, key: String): Int {
            val number = (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            require(number != null && number in 0..999) { "search_result.$key 必须使用 0 至 999 的整数" }
            return number
        }

        private fun coordinates(value: JsonElement?, key: String, size: Int = 4): List<Int>? = value?.let {
            val numbers = array(it, key).map { entry -> coordinate(entry, key) }
            require(numbers.size == size && if (size == 4) numbers.validBox() else numbers[0] <= numbers[1]) {
                "search_result.$key 坐标范围无效"
            }
            numbers
        }
    }
}

private fun WorkflowOcrSample.intactRows(): List<VisibleTextLine> = rows.filter { line ->
    val crop = probe.region
    val bounds = line.bounds
    crop.containsBox(bounds) && (crop[0] == 0 || bounds[0] >= crop[0] + 7) &&
        (crop[2] == 999 || bounds[2] < crop[2] - 5)
}

private fun WorkflowOcrRead.interrupted(): Boolean =
    status in setOf("window_unavailable", "window_changed", "frame_unavailable", "region_changed", "timed_out")

private fun WorkflowOcrRead.recordResult(result: WorkflowSearchRow, onOcr: (JsonObject) -> Unit): WorkflowSearchRow {
    val checked = if (interrupted()) WorkflowSearchRow.Missing("search_result_$status") else result
    val code = (checked as? WorkflowSearchRow.Missing)?.reason ?: "search_result_verified"
    onOcr(JsonObject(diagnostic(checked is WorkflowSearchRow.Found) + ("verification_code" to JsonPrimitive(code))))
    return checked
}

private val chineseGap = Regex("(?<=[\u3400-\u9fff])\\s+(?=[\u3400-\u9fff])")

internal fun sameWorkflowSearchText(observed: String, expected: String): Boolean =
    observed.trim().let { it == expected || it.replace(chineseGap, "") == expected }

private fun headingText(value: String): String = value.filterNot(Char::isWhitespace)

private fun List<Int>.validBox(): Boolean = size == 4 && all { it in 0..999 } && this[0] < this[2] && this[1] < this[3]

private fun List<Int>.containsBox(box: List<Int>): Boolean = box.validBox() &&
    box[0] >= this[0] && box[1] >= this[1] && box[2] <= this[2] && box[3] <= this[3]

internal fun searchVisibleText(screen: ScreenSnapshot, ocr: List<VisibleTextLine>): List<VisibleTextLine> {
    val nodes = screen.elements.filter { it.bounds.validBox() }
    val editors = nodes.filter { it.editable || it.secret }
    val readable = nodes.filterNot { it.editable || it.secret || it.hint }
    return readable.map { VisibleTextLine(it.name, it.bounds) } + ocr.filter { line ->
        line.bounds.validBox() && editors.none { editor -> editor.bounds.containsBox(line.bounds) }
    }
}
