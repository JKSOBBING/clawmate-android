package com.clawmate.platform.gui

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/** Scalar fields requested for each visible entry in a page-reading node. */
internal class CollectionFields private constructor(private val schema: JsonObject) {
    val isEmpty: Boolean get() = schema.isEmpty()
    val ranked: Boolean get() = schema.keys == setOf("rank", "title", "heat") &&
        type("rank") == "integer" && type("title") == "string" && type("heat") == "string"

    fun prompt(): String = if (isEmpty) "" else
        "\n每个 items 条目也应按下面的字段定义返回结构化字段，可放在 fields 对象中；只填画面中能核实的字段。\n$schema"

    fun read(row: JsonObject): JsonObject {
        val nested = row["fields"] as? JsonObject
        return JsonObject(buildMap {
            for (name in schema.keys) {
                val value = (nested?.get(name) ?: row[name]) as? JsonPrimitive ?: continue
                val normalized = when (type(name)) {
                    "string" -> value.content.takeIf { value.isString }?.trim()?.take(500)
                        ?.takeIf(String::isNotBlank)?.let(::JsonPrimitive)
                    "integer" -> value.longOrNull?.let(::JsonPrimitive)
                    "number" -> value.doubleOrNull?.takeIf(Double::isFinite)?.let { number ->
                        value.longOrNull?.let(::JsonPrimitive) ?: JsonPrimitive(number)
                    }
                    "boolean" -> value.booleanOrNull?.let(::JsonPrimitive)
                    else -> null
                }
                normalized?.let { put(name, it) }
            }
        })
    }

    private fun type(name: String): String = (schema[name] as? JsonObject)?.text("type").orEmpty()

    companion object {
        val NONE = CollectionFields(JsonObject(emptyMap()))

        fun parse(raw: JsonElement?): CollectionFields {
            if (raw == null) return NONE
            require(raw is JsonObject && raw.size <= 12 && raw.toString().length <= 8_000) { "结构化字段须为最多 12 项的 JSON 对象" }
            for ((name, value) in raw) {
                require(name.length in 1..40 && name.all { it.isLetterOrDigit() || it == '_' }) { "结构化字段名称无效：$name" }
                require(value is JsonObject && value.keys.all { it in setOf("type", "description") } &&
                    value.text("type") in setOf("string", "integer", "number", "boolean")) { "结构化字段 $name 的类型无效" }
                val description = value["description"]
                require(description == null || description is JsonPrimitive && description.isString && description.content.length <= 300) {
                    "结构化字段 $name 的说明无效"
                }
            }
            return CollectionFields(raw)
        }
    }
}
