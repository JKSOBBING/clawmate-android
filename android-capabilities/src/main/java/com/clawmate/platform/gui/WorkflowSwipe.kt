package com.clawmate.platform.gui

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

internal data class WorkflowSwipe(val start: Pair<Int, Int>, val end: Pair<Int, Int>, val durationMs: Long = 450)

internal fun savedWorkflowSwipe(raw: JsonObject, automatic: Boolean): WorkflowSwipe {
    if (automatic) {
        val direction = (raw["direction"] as? JsonPrimitive)?.content?.trim()?.lowercase()
        require(direction in setOf("up", "down", "left", "right")) { "滑动方向须为 up、down、left 或 right" }
    }
    fun coord(key: String) = (raw[key] as? JsonPrimitive)?.intOrNull ?: error("滑动缺少已保存的坐标 $key")
    val start = coord("start_x") to coord("start_y")
    val end = coord("end_x") to coord("end_y")
    if (!automatic) return WorkflowSwipe(start, end)
    val duration = (raw["duration_ms"] as? JsonPrimitive)?.intOrNull?.takeIf { it in 550..1600 }
        ?: error("滑动缺少有效的已保存时长 duration_ms")
    return WorkflowSwipe(start, end, duration.toLong())
}
