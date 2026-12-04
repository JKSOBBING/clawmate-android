package com.clawmate.platform.gui

import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.VisibleTextLine
import com.wangzan101.mika.core.visual.FrameDiff
import com.wangzan101.mika.core.visual.FrameGrid
import com.wangzan101.mika.core.visual.FrameTuning
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal enum class WorkflowOcrMode(val wire: String) {
    COLOR("color"),
    DARK_INK("dark_ink"),
    GREEN_HIGHLIGHT("green_highlight"),
}

internal data class WorkflowOcrProbe(val region: List<Int>, val mode: WorkflowOcrMode = WorkflowOcrMode.COLOR) {
    init {
        require(region.isWorkflowOcrRegion()) { "局部 OCR 区域必须为有效的 0 到 999 归一化坐标" }
    }
}

internal data class WorkflowOcrSample(val probe: WorkflowOcrProbe, val status: String, val rows: List<VisibleTextLine> = emptyList())

internal data class WorkflowOcrBatch(val status: String? = null, val samples: List<WorkflowOcrSample> = emptyList())

internal class WorkflowOcrRead internal constructor(
    private val reason: String,
    val status: String,
    val samples: List<WorkflowOcrSample>,
) {
    val rows: List<VisibleTextLine> get() = samples.flatMap { it.rows }.distinct()

    fun diagnostic(verified: Boolean): JsonObject = buildJsonObject {
        put("trigger_reason", reason)
        put("status", status)
        put("verification", if (verified) "verified" else "unverified")
        put("recognized_lines", rows.size)
        put("probes", JsonArray(samples.map { sample ->
            buildJsonObject {
                put("region", JsonArray(sample.probe.region.map(::JsonPrimitive)))
                put("mode", sample.probe.mode.wire)
                put("status", sample.status)
                put("recognized_lines", sample.rows.size)
            }
        }))
    }
}

/** Regional observations stay local and use the same coordinates as the authorized app window. */
internal object WorkflowOcrFallback {
    private const val MAX_PROBES = 6
    private const val TIMEOUT_MS = 12_000L
    private val reasonCode = Regex("[a-z][a-z0-9_]{0,79}")

    fun from(rule: JsonObject, field: String = "ocr_fallback"): List<WorkflowOcrProbe>? {
        val configured = rule[field] ?: return null
        require(configured is JsonArray && configured.size <= MAX_PROBES) {
            "$field 必须是最多包含 $MAX_PROBES 个区域的数组"
        }
        return configured.map { entry ->
            require(entry is JsonObject && entry.keys.all { it == "region" || it == "mode" }) {
                "$field 区域必须为包含 region 和可选 mode 的对象"
            }
            val region = entry["region"] as? JsonArray
            requireNotNull(region) { "$field.region 必须是四个整数坐标" }
            val coordinates = region.map { coordinate ->
                requireNotNull((coordinate as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull) {
                    "$field.region 必须是四个整数坐标"
                }
            }
            val mode = entry["mode"]?.let { configuredMode ->
                val value = (configuredMode as? JsonPrimitive)?.takeIf { it.isString }?.content
                requireNotNull(WorkflowOcrMode.entries.firstOrNull { it.wire == value }) {
                    "$field.mode 必须是 color、dark_ink 或 green_highlight"
                }
            } ?: WorkflowOcrMode.COLOR
            WorkflowOcrProbe(coordinates, mode)
        }.distinct()
    }

    suspend fun read(
        port: CollectionScreenPort,
        screen: ScreenSnapshot,
        probes: List<WorkflowOcrProbe>,
        reason: String,
        baseline: FrameGrid? = null,
        evidenceRegions: List<List<Int>> = emptyList(),
    ): WorkflowOcrRead {
        require(probes.size <= MAX_PROBES) { "一次最多补读 $MAX_PROBES 个区域" }
        val trigger = reason.takeIf(reasonCode::matches) ?: "insufficient_evidence"
        val requested = probes.distinct()
        fun unavailable(status: String) = WorkflowOcrRead(trigger, status, requested.map { WorkflowOcrSample(it, "not_read") })
        if (requested.isEmpty()) return unavailable("not_configured")
        val window = port.lastObservedWindow
        if (window == null || !screen.hasWindow || screen.protected || screen.changedDuringRead)
            return unavailable("window_unavailable")
        val regions = (requested.map { it.region } + evidenceRegions.filter { it.isWorkflowOcrRegion() }).distinct()
        val batch = withTimeoutOrNull(TIMEOUT_MS) { port.readWorkflowOcrBatch(screen, window, requested, baseline, regions) }
            ?: return unavailable("timed_out")
        val samples = batch.samples.map { sample ->
            val rows = if (batch.status != null) emptyList() else sample.rows.filter { line ->
                val bounds = line.bounds
                val region = sample.probe.region
                bounds.isWorkflowOcrRegion() && bounds[0] >= region[0] - 2 && bounds[1] >= region[1] - 2 &&
                    bounds[2] <= region[2] + 2 && bounds[3] <= region[3] + 2
            }
            val status = when {
                batch.status != null && sample.rows.isNotEmpty() -> "discarded"
                sample.status == "recognized" && rows.isEmpty() -> "no_text"
                else -> sample.status
            }
            sample.copy(status = status, rows = rows)
        }.ifEmpty { requested.map { WorkflowOcrSample(it, "not_read") } }
        val status = batch.status ?: when {
            samples.all { it.status == "recognized" } -> "recognized"
            samples.any { it.status == "recognized" } -> "partial"
            samples.all { it.status == "no_text" } -> "no_text"
            samples.all { it.status == "unsupported_mode" } -> "unsupported_mode"
            else -> "unavailable"
        }
        return WorkflowOcrRead(trigger, status, samples)
    }
}

internal fun List<Int>.isWorkflowOcrRegion(): Boolean =
    size == 4 && all { it in 0..999 } && this[0] < this[2] && this[1] < this[3]

internal fun workflowOcrViewportMatches(expected: ScreenSnapshot, current: ScreenSnapshot): Boolean =
    current.hasWindow && !current.protected && !current.changedDuringRead &&
        current.packageName == expected.packageName && current.width == expected.width && current.height == expected.height

internal fun workflowOcrRegionsChanged(before: FrameGrid?, after: FrameGrid?, regions: List<List<Int>>): Boolean =
    regions.any { region -> (FrameDiff.compare(before, after, region)?.region ?: 1.0) >= FrameTuning.REGION_VISIBLE }
