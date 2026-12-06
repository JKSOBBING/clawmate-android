package com.clawmate.platform.gui

import com.wangzan101.mika.core.gate.IrreversibleDetector
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.normalize
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Translate a verified Decider proposal into a control action within an observed window. */
internal object WorkflowDeciderStep {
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
