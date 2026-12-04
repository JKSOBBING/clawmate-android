package com.clawmate.platform.gui

import com.wangzan101.mika.core.uistate.VisibleTextLine
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.visual.FrameGrid
import java.text.Normalizer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal data class WorkflowArrivalResult(
    val requiredConditions: Int,
    val unmatchedConditions: List<Int>,
    val observationIssue: String? = null,
) {
    val matchedConditions: Int get() = requiredConditions - unmatchedConditions.size
    val matched: Boolean get() = unmatchedConditions.isEmpty()

    // Condition numbers refer to the configuration order. Neither expected nor observed text belongs in this receipt.
    fun diagnostic(): JsonObject = buildJsonObject {
        put("status", when {
            matched -> "verified"
            observationIssue != null -> "unavailable"
            else -> "missing_markers"
        })
        put("required_conditions", requiredConditions)
        put("matched_conditions", matchedConditions)
        put("unmatched_conditions", JsonArray(unmatchedConditions.map(::JsonPrimitive)))
        observationIssue?.let { put("reason", it) }
    }
}

internal class WorkflowArrivalRule private constructor(
    private val conditions: List<Condition>,
    private val ocrFallback: List<WorkflowOcrProbe>?,
) {
    val hasOcrFallback: Boolean get() = !ocrFallback.isNullOrEmpty()
    val prompt: String
        get() = "到达页面需同时看到以下标志：" + conditions.joinToString("；") { it.description }.take(2_000) + "。"

    fun result(rows: List<VisibleTextLine>): WorkflowArrivalResult {
        val observed = rows.mapNotNull(::observedText)
        val missing = conditions.mapIndexedNotNull { index, condition ->
            (index + 1).takeUnless { condition.matches(observed) }
        }
        return WorkflowArrivalResult(conditions.size, missing)
    }

    suspend fun verifyObservation(
        port: CollectionScreenPort,
        observation: WorkflowVisualObservation,
        onOcr: (JsonObject) -> Unit = {},
        guardSupplement: (List<VisibleTextLine>) -> Unit = {},
    ): WorkflowArrivalResult = verifyWithFallback(
        port, observation.screen, observation.rows, observation.grid, ocrFallback.orEmpty(),
        observation.ocrIssue, onOcr, guardSupplement,
    )

    suspend fun verify(
        port: CollectionScreenPort,
        expectedPackage: String? = null,
        onOcr: (JsonObject) -> Unit = {},
    ): WorkflowArrivalResult {
        fun unavailable(reason: String) = WorkflowArrivalResult(conditions.size, (1..conditions.size).toList(), reason)
        fun usable(s: ScreenSnapshot) = s.hasWindow && !s.protected && !s.changedDuringRead &&
            (expectedPackage == null || s.packageName == expectedPackage)

        val before = port.snapshot()
        val window = port.lastObservedWindow
        if (!usable(before)) return unavailable("window_unavailable")
        val native = before.elements.filterNot { it.editable || it.secret || it.hint }
            .map { VisibleTextLine(it.name, it.bounds) }
        val nativeResult = result(native)
        if (nativeResult.matched) return nativeResult

        val baseline = port.frameGrid()
        val rows = port.readVisibleText().orEmpty()
        val after = port.snapshot()
        if (!usable(after) || port.lastObservedWindow != window || before.packageName != after.packageName ||
            before.width != after.width || before.height != after.height) return unavailable("window_changed")
        val evidence = rows + native.takeIf { before.elements == after.elements }.orEmpty()
        val probes = ocrFallback ?: run {
            // Earlier workflows used the union of their marker regions for the focused reader.
            enclosing(conditions.map { it.readRegion })?.let {
                listOf(WorkflowOcrProbe(listOf(it.left, it.top, it.right, it.bottom)))
            }.orEmpty()
        }
        if (evidence.isEmpty() && probes.isEmpty()) return unavailable("no_visible_text")
        return verifyWithFallback(port, after, evidence, baseline, probes, null, onOcr) {}
    }

    private suspend fun verifyWithFallback(
        port: CollectionScreenPort,
        screen: ScreenSnapshot,
        rows: List<VisibleTextLine>,
        baseline: FrameGrid?,
        probes: List<WorkflowOcrProbe>,
        fullIssue: String?,
        onOcr: (JsonObject) -> Unit,
        guardSupplement: (List<VisibleTextLine>) -> Unit,
    ): WorkflowArrivalResult {
        val initial = result(rows)
        if (initial.matched || probes.isEmpty()) return initial
        val evidenceRegions = rows.filter { line ->
            observedText(line)?.let { row -> conditions.any { it.maySupport(row) } } == true
        }.map(VisibleTextLine::bounds).distinct()
        val read = WorkflowOcrFallback.read(port, screen, probes,
            fullIssue ?: if (rows.isEmpty()) "ocr_empty" else "arrival_markers_missing", baseline, evidenceRegions)
        val joint = if (baseline == null) read.rows else rows + read.rows
        val result = if (read.rows.isEmpty()) initial else result(joint)
        onOcr(JsonObject(read.diagnostic(result.matched) + ("arrival_check" to result.diagnostic())))
        if (result.matched) guardSupplement(joint)
        return result
    }

    private interface Condition {
        val description: String
        val readRegion: Region?
        fun matches(rows: List<ObservedText>): Boolean
        fun maySupport(row: ObservedText): Boolean
    }

    private data class Region(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        fun contains(bounds: Region): Boolean =
            bounds.left >= left && bounds.top >= top && bounds.right <= right && bounds.bottom <= bottom
    }

    private data class ObservedText(val compact: String, val tokens: Set<String>, val bounds: Region) {
        val x: Int get() = (bounds.left + bounds.right) / 2
        val y: Int get() = (bounds.top + bounds.bottom) / 2
    }

    private enum class Match { EXACT, CONTAINS, TOKEN }

    private data class Marker(
        val labels: List<String>,
        val match: Match,
        val region: Region?,
        val centerX: IntRange?,
    ) : Condition {
        private val expected = labels.map { normalize(it).filterNot(Char::isWhitespace) }
        override val description: String = labels.joinToString("或") { "「$it」" }
        override val readRegion: Region? get() = region

        fun matches(row: ObservedText): Boolean {
            if (region?.contains(row.bounds) == false || centerX?.contains(row.x) == false) return false
            return expected.any { text ->
                when (match) {
                    Match.EXACT -> row.compact == text
                    Match.CONTAINS -> row.compact.contains(text)
                    Match.TOKEN -> row.compact == text || text in row.tokens
                }
            }
        }

        override fun matches(rows: List<ObservedText>): Boolean = rows.any(::matches)
        override fun maySupport(row: ObservedText): Boolean = matches(row)
    }

    private data class SameRow(
        val markers: List<Marker>,
        val tolerance: Int,
        val region: Region?,
    ) : Condition {
        override val description: String = "同一行的" + markers.joinToString("和") { it.description }
        override val readRegion: Region? get() = region ?: enclosing(markers.map { it.readRegion })
        override fun maySupport(row: ObservedText): Boolean =
            region?.contains(row.bounds) != false && markers.any { it.matches(row) }

        override fun matches(rows: List<ObservedText>): Boolean {
            val withinRegion = rows.filter { region?.contains(it.bounds) != false }
            val positions = markers.map { marker -> withinRegion.filter(marker::matches).map { it.y } }
            if (positions.any { it.isEmpty() }) return false
            // At least one match per marker must share a single band. One OCR line may contain several tab labels.
            return positions.asSequence().flatten().any { top ->
                positions.all { ys -> ys.any { it in top..top + tolerance } }
            }
        }
    }

    companion object {
        private val markerKeys = setOf("text", "any_text", "match", "region", "center_x")
        private val tokenSeparator = Regex("\\s+")

        fun from(raw: JsonObject): WorkflowArrivalRule? {
            val value = raw["arrival"] ?: return null
            val arrival = requireNotNull(value as? JsonObject) { "arrival 必须为对象" }
            require(arrival.keys.all { it in setOf("all", "ocr_fallback") }) { "arrival 包含未知字段" }
            val conditions = arrival["all"] as? JsonArray
            require(conditions != null && conditions.size in 1..16) { "arrival.all 必须包含 1 到 16 个条件" }
            return WorkflowArrivalRule(conditions.map { item ->
                val condition = requireNotNull(item as? JsonObject) { "到达条件必须为对象" }
                if ("same_row" in condition) parseSameRow(condition) else parseMarker(condition)
            }, WorkflowOcrFallback.from(arrival))
        }

        private fun parseSameRow(value: JsonObject): SameRow {
            require(value.keys.all { it in setOf("same_row", "tolerance", "region") }) { "同排条件包含未知字段" }
            val markers = value["same_row"] as? JsonArray
            require(markers != null && markers.size in 2..8) { "same_row 必须包含 2 到 8 个标志" }
            val tolerance = value["tolerance"]?.let { requireNotNull(number(it)) { "同排容差必须为整数" } } ?: 30
            require(tolerance in 0..100) { "同排容差必须在 0 到 100 之间" }
            return SameRow(markers.map {
                parseMarker(requireNotNull(it as? JsonObject) { "同排标志必须为对象" })
            }, tolerance, value["region"]?.let(::parseRegion))
        }

        private fun parseMarker(value: JsonObject): Marker {
            require(markerKeys.containsAll(value.keys)) { "页面标志包含未知字段" }
            require(("text" in value) != ("any_text" in value)) { "页面标志必须填写 text 或 any_text" }
            val labels = value["text"]?.let { listOf(label(it)) } ?: run {
                val choices = value["any_text"] as? JsonArray
                require(choices != null && choices.size in 1..12) { "any_text 必须包含 1 到 12 个文本" }
                choices.map(::label)
            }
            val match = when (value["match"]?.let(::string)) {
                "exact" -> Match.EXACT
                "contains" -> Match.CONTAINS
                "token" -> Match.TOKEN
                null -> {
                    require("match" !in value) { "页面标志的 match 必须为字符串" }
                    Match.EXACT
                }
                else -> throw IllegalArgumentException("页面标志的 match 必须为 exact、contains 或 token")
            }
            val centerX = value["center_x"]?.let {
                val (min, max) = coordinates(it, 2, "center_x")
                require(min <= max) { "center_x 最小值不能大于最大值" }
                min..max
            }
            return Marker(labels, match, value["region"]?.let(::parseRegion), centerX)
        }

        private fun label(value: JsonElement): String {
            val text = string(value)?.trim()
            require(text != null && text.length in 1..160 && text.none(Char::isISOControl)) { "页面标志文本无效" }
            return text
        }

        private fun parseRegion(value: JsonElement): Region {
            val (left, top, right, bottom) = coordinates(value, 4, "region")
            require(left < right && top < bottom) { "页面标志区域无效" }
            return Region(left, top, right, bottom)
        }

        private fun coordinates(value: JsonElement, count: Int, field: String): List<Int> {
            val values = value as? JsonArray
            require(values != null && values.size == count) { "$field 坐标数量无效" }
            return values.map {
                val coordinate = requireNotNull(number(it)) { "$field 坐标必须为整数" }
                require(coordinate in 0..999) { "$field 坐标必须在 0 到 999 之间" }
                coordinate
            }
        }

        private fun number(value: JsonElement): Int? =
            (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

        private fun string(value: JsonElement): String? =
            (value as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun normalize(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)

        private fun enclosing(regions: List<Region?>): Region? {
            if (regions.any { it == null }) return null
            val bounds = regions.filterNotNull()
            return Region(bounds.minOf { it.left }, bounds.minOf { it.top },
                bounds.maxOf { it.right }, bounds.maxOf { it.bottom })
        }

        private fun observedText(line: VisibleTextLine): ObservedText? {
            if (line.bounds.size != 4) return null
            val (left, top, right, bottom) = line.bounds
            if (left > right || top > bottom || line.bounds.any { it !in 0..999 }) return null
            val text = normalize(line.text)
            return ObservedText(text.filterNot(Char::isWhitespace), text.split(tokenSeparator).toSet(),
                Region(left, top, right, bottom))
        }
    }
}
