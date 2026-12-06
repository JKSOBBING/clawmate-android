package com.clawmate.platform.gui

import com.clawmate.app.task.json.WorkflowEditValidator
import com.clawmate.app.task.runner.WorkflowVariableResolver
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/** Validates the saved graph in the editor, before a device or model session exists. */
fun workflowValidateEditor(raw: String): String = WorkflowEditValidator.error(raw) { document, step ->
    if (step["action"] == JsonPrimitive("collection_read_pages")) {
        val fields: CollectionFields
        try {
            fields = CollectionFields.parse(step["collection_fields"])
        } catch (invalid: IllegalArgumentException) {
            return@error invalid.message ?: "结构化字段无效"
        }
        val limit = step["item_limit"]
        if (limit != null && (limit as? JsonPrimitive)?.intOrNull?.let { it in 0..80 } != true) {
            return@error "采集条数上限须为 0 至 80"
        }
        val mode = step["result_mode"]
        if (mode != null && mode !in setOf(JsonPrimitive("inspect"), JsonPrimitive("replace"), JsonPrimitive("append"))) {
            return@error "采集结果处理方式无效"
        }
        val rank = step["rank_max"]
        if (rank != null && ((rank as? JsonPrimitive)?.intOrNull?.let { it in 1..MAX_RANKED_COLLECTION_ENTRIES } != true ||
                !fields.ranked || mode == JsonPrimitive("append"))) {
            return@error "榜单末位需要有效的排名、标题和热度字段，且不支持追加"
        }
    }
    if (step["action"] == JsonPrimitive("collection_preview")) {
        val source = step["result_source"]
        if (source != null && source !in setOf(JsonPrimitive("pages"), JsonPrimitive("summaries"))) {
            return@error "采集保存来源无效"
        }
    }
    if (step["type"] != JsonPrimitive("gui_task")) return@error null
    if (step["action"] == JsonPrimitive("gui_operation")) {
        val mode = step["operation_mode"]
        if (mode != null && mode !in setOf(JsonPrimitive("model"), JsonPrimitive("swipe"), JsonPrimitive("wait"), JsonPrimitive("position"))) {
            return@error "不支持的操作界面模式"
        }
        val position = step["position_at"]
        if (mode == JsonPrimitive("position") && position != null && position !in setOf(JsonPrimitive("first"), JsonPrimitive("last"))) {
            return@error "定位位置无效"
        }
        val allowText = step["allow_text_input"]
        if (allowText != null && (allowText as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == null) {
            return@error "允许输入文字须为布尔值"
        }
    }
    val context = document["context"] as? JsonObject ?: JsonObject(emptyMap())
    for (key in listOf("arrival", "search_result")) {
        val rule = step[key] ?: continue
        try {
            val resolved = EditorRuleVariables(context).resolve(rule)
            val node = JsonObject(mapOf(key to resolved))
            if (key == "arrival") WorkflowArrivalRule.from(node) else WorkflowSearchRule.from(node)
        } catch (invalid: IllegalArgumentException) {
            return@error "$key · ${invalid.message ?: "核实规则无效"}"
        }
    }
    null
}.orEmpty()

private class EditorRuleVariables(private val context: JsonObject) {
    private val deferred = mutableMapOf<String, JsonPrimitive>()

    fun resolve(value: JsonElement, key: String = "", depth: Int = 0): JsonElement {
        // Opaque extensions may be deeply nested. All interpreted rule leaves are within this bound.
        if (depth > 32) return value
        return when (value) {
            is JsonObject -> JsonObject(value.mapValues { (name, child) -> resolve(child, name, depth + 1) })
            is JsonArray -> JsonArray(value.map { resolve(it, key, depth + 1) })
            is JsonPrimitive -> if (value.isString && "\${" in value.content) resolveText(value, key) else value
        }
    }

    private fun resolveText(value: JsonPrimitive, key: String): JsonPrimitive {
        var hasDeferred = false
        val text = WorkflowVariableResolver.resolve(value.content) { expression ->
            val known = if (expression.startsWith("context.")) WorkflowVariableResolver.lookup(
                emptyMap(), context, JsonObject(emptyMap()), 0, false, expression
            ) else null
            if (known != null && !(known is JsonPrimitive && known.isString && known.content.isBlank())) known else {
                // A blank contact is normal on an unconfigured template. Keep separate expressions
                // distinguishable for the runtime parser's duplicate / excluded heading checks.
                hasDeferred = true
                deferred.getOrPut(expression) { JsonPrimitive("\uE000" + deferred.size) }
            }
        }
        // Validate the surrounding rule even when these string enum values are known only at run time.
        // Numeric coordinates remain strictly typed just as they do after execution-time interpolation.
        return JsonPrimitive(when {
            hasDeferred && key == "match" -> "exact"
            hasDeferred && key == "mode" -> "color"
            else -> text
        })
    }
}
