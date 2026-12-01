package com.clawmate.app.task.runner

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.SerializationException
import com.clawmate.app.task.json.WorkflowJsonRepair
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import java.io.Closeable
import java.util.UUID

/** Host owns transport/consent; the reusable runner owns ordering and budgets. */
data class WorkflowModelRequest(
    val id: String,
    val mode: String,
    val question: String,
    val image: String,
    val schema: JsonObject?,
    val captureDay: String = "",
    val captureOnly: Boolean = false,
    val chatPage: JsonObject? = null,
    val resultImages: List<String> = emptyList(),
    val orderedHistory: Boolean = false,
)
fun interface WorkflowModelTool { suspend fun evaluate(request: WorkflowModelRequest): String }

/** Resolve provider field aliases and common response envelopes before conditions read the result. */
internal fun workflowStructuredOutput(response: String, schema: JsonObject, requireFields: Boolean = false): JsonObject {
    fun objectFrom(text: String) = Json.parseToJsonElement(WorkflowJsonRepair.stripFencing(text)) as? JsonObject
    val output = requireNotNull(objectFrom(response)) { "模型未返回要求的JSON对象" }
    require(!requireFields || output["action"] != JsonPrimitive("error")) {
        (output["reason"] as? JsonPrimitive)?.content ?: "模型请求失败"
    }
    if (schema.isEmpty()) return output
    fun key(name: String) = name.filterNot { it.isWhitespace() || it == '-' || it == '_' }.lowercase()
    val fields = schema.keys.associateBy(::key)
    fun matches(value: JsonObject) = value.keys.any { key(it) in fields }
    val source = if (matches(output)) output else sequenceOf("structured_output", "structuredOutput", "output", "result", "data", "response", "content", "message")
        .mapNotNull { name -> when (val nested = output[name]) {
            is JsonObject -> nested
            is JsonPrimitive -> runCatching { objectFrom(nested.content) }.getOrNull()
            else -> null
        } }.firstOrNull(::matches) ?: output
    val result = source.toMutableMap()
    for ((name, declaration) in schema) {
        val aliases = source.keys.filter { key(it) == key(name) }
        if (requireFields) {
            require(aliases.isNotEmpty()) { "模型结果缺少必要字段：$name" }
            require(aliases.size == 1) { "模型结果包含重复或冲突的字段别名：$name" }
        }
        val actual = aliases.firstOrNull { it == name } ?: aliases.firstOrNull() ?: continue
        val spec = declaration as? JsonObject ?: continue
        val type = (spec["type"] as? JsonPrimitive)?.content?.trim()?.lowercase()
        var value: JsonElement = source.getValue(actual)
        if (type == "string" && value is JsonObject) {
            // Some vision models put the transcription in the schema-shaped description field.
            value = value["value"] ?: value["description"]?.takeUnless { it == spec["description"] }
                ?: value["text"] ?: value["content"]
                ?: throw IllegalArgumentException("视觉模型仅回显字段定义: $name")
            require(value is JsonPrimitive && value.isString) { "视觉字段应为文本: $name" }
        }
        if (value is JsonPrimitive && (value != JsonNull || !requireFields)) {
            value = when (type) {
                "boolean" -> when (value.content.trim().lowercase()) {
                    "true", "yes", "y", "1" -> JsonPrimitive(true)
                    "false", "no", "n", "0" -> JsonPrimitive(false)
                    else -> value
                }
                "number", "integer" -> value.content.toLongOrNull()?.let(::JsonPrimitive)
                    ?: value.content.toDoubleOrNull()?.takeIf { it.isFinite() }?.let(::JsonPrimitive) ?: value
                "string" -> JsonPrimitive(value.content)
                else -> value
            }
        }
        if (requireFields) {
            val valid = when (type) {
                "string" -> value is JsonPrimitive && value.isString
                "boolean" -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
                "number", "integer" -> (value as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
                    ?.let { it.isFinite() && (type == "number" || it % 1.0 == 0.0) } == true
                "array" -> value is JsonArray
                "object" -> value is JsonObject
                else -> true
            }
            require(valid) { "模型结果字段类型不正确：$name（需要 $type）" }
        }
        if (actual != name) result.remove(actual)
        result[name] = value
    }
    return JsonObject(result)
}

/** A per-run mailbox with a bounded number of outstanding requests. */
class WorkflowModelMailbox(val parallelism: Int = 1) : WorkflowModelTool, Closeable {
    private data class Pending(val request: WorkflowModelRequest, val reply: CompletableDeferred<String>)
    private val turns = Semaphore(parallelism)
    private val pending = LinkedHashMap<String, Pending>()
    private var closed = false
    @Synchronized fun peek(): WorkflowModelRequest? = pending.values.firstOrNull { !it.reply.isCompleted }?.request
    @Synchronized fun peek(id: String): WorkflowModelRequest? = pending[id]?.takeUnless { it.reply.isCompleted }?.request
    @Synchronized fun requests(): List<WorkflowModelRequest> = pending.values.filterNot { it.reply.isCompleted }.map { it.request }
    fun summaryValidationError(id: String, response: String): String {
        val request = checkNotNull(peek(id)?.takeIf { it.mode == "summary" }) { "摘要所属请求已结束" }
        val schema = request.schema ?: return ""
        require(response.length in 1..16_000) { "模型返回为空或超出限制" }
        return try {
            workflowStructuredOutput(response, schema, requireFields = true)
            ""
        } catch (_: SerializationException) {
            "模型未返回可解析的 JSON 对象"
        } catch (invalid: IllegalArgumentException) {
            invalid.message.orEmpty().ifEmpty { "模型未返回有效摘要" }.take(340)
        }
    }
    @Synchronized fun reply(id: String, response: String, error: String): Boolean {
        val current = pending[id] ?: return false
        if (closed || current.reply.isCompleted) return false
        require(response.length <= 16000 && error.length <= 500) { "模型结果超出限制" }
        return if (error.isNotEmpty()) current.reply.completeExceptionally(IllegalStateException(error))
            else current.reply.complete(response)
    }
    override suspend fun evaluate(request: WorkflowModelRequest): String = turns.withPermit {
        val current = synchronized(this) {
            check(!closed) { "模型请求已取消" }
            val id = UUID.randomUUID().toString()
            Pending(request.copy(id = id), CompletableDeferred()).also { pending[id] = it }
        }
        try { current.reply.await() }
        finally { synchronized(this) { pending.remove(current.request.id) } }
    }
    @Synchronized override fun close() {
        closed = true
        pending.values.toList().forEach { it.reply.cancel() }
        pending.clear()
    }
}
