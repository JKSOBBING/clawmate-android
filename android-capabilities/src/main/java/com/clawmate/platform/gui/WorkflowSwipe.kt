package com.clawmate.platform.gui

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

internal data class WorkflowSwipe(val start: Pair<Int, Int>, val end: Pair<Int, Int>, val durationMs: Long = 450)

/** Keep authored pixels when possible; only the bundled WeChat history gesture has a known portable equivalent. */
internal fun WorkflowSwipe.forViewport(width: Int, height: Int, stockWechatHistory: Boolean): WorkflowSwipe {
    if (!stockWechatHistory || start != (540 to 800) || end != (540 to 2100) || width > 540 && height > 2100) return this
    require(width > 1 && height > 1) { "微信虚拟屏尺寸无效" }
    val top = height * WECHAT_CHAT_BODY_TOP / 999
    val bottom = height * 915 / 999
    val overlap = (bottom - top) / 4
    return copy(start = width / 2 to top + overlap, end = width / 2 to bottom - 1 - overlap)
}

internal fun savedWorkflowSwipe(raw: JsonObject, automatic: Boolean): WorkflowSwipe {
    val fixedOperation = (raw["operation_mode"] as? JsonPrimitive)?.content == "swipe"
    if (automatic && !fixedOperation) {
        val direction = (raw["direction"] as? JsonPrimitive)?.content?.trim()?.lowercase()
        require(direction in setOf("up", "down", "left", "right")) { "滑动方向须为 up、down、left 或 right" }
    }
    fun coord(key: String) = (raw[key] as? JsonPrimitive)?.intOrNull ?: error("滑动缺少已保存的坐标 $key")
    val start = coord("start_x") to coord("start_y")
    val end = coord("end_x") to coord("end_y")
    if (!automatic) return WorkflowSwipe(start, end)
    if (fixedOperation) {
        val duration = raw["duration_ms"]?.let {
            (it as? JsonPrimitive)?.intOrNull?.takeIf { millis -> millis in 80..5000 }
                ?: error("固定滑动的时长须为 80 至 5000 毫秒")
        } ?: 450
        return WorkflowSwipe(start, end, duration.toLong())
    }
    val duration = (raw["duration_ms"] as? JsonPrimitive)?.intOrNull?.takeIf { it in 550..1600 }
        ?: error("滑动缺少有效的已保存时长 duration_ms")
    return WorkflowSwipe(start, end, duration.toLong())
}
