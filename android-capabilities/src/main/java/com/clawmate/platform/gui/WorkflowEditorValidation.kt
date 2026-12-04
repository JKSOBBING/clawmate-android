package com.clawmate.platform.gui

import com.clawmate.app.task.json.WorkflowEditValidator
import com.clawmate.app.task.runner.WorkflowVariableResolver
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Validates the saved graph in the editor, before a device or model session exists. */
fun workflowValidateEditor(raw: String): String = WorkflowEditValidator.error(raw) { document, step ->
    if (step["type"] != JsonPrimitive("gui_task")) return@error null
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
