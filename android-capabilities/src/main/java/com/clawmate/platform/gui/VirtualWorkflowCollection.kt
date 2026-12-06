package com.clawmate.platform.gui

import android.app.Activity
import com.clawmate.app.task.runner.WorkflowModelRequest
import com.clawmate.app.task.runner.WorkflowModelTool
import com.clawmate.platform.mika.MikaVisionConfig
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.json.JSONObject

internal const val WECHAT_CHAT_BODY_TOP = 84

internal fun wechatChatBodyBottom(screen: ScreenSnapshot): Int =
    screen.elements.filter { it.editable && it.bounds.size == 4 && it.bounds[1] in 510..980 }
        .minOfOrNull { it.bounds[1] }?.coerceAtMost(923) ?: 915

internal fun collectionPrerequisite(labels: List<String>): String? {
    val login = labels.any { it in setOf("手机号登录/注册", "手机号码登录/注册", "淘宝用户快速登录", "手机号快捷登录") } ||
        labels.any { it == "其他登录方式" } && labels.any { it.contains("登录") && it != "其他登录方式" }
    return if (login) "目标应用要求登录，请在目标应用中自行登录后重试" else null
}

internal class CollectionDeclined : IllegalStateException("已取消本次采集，未保存")

internal class WechatCaptureTarget(val requested: String? = null) {
    var reached = ""

    suspend fun requirePage(verify: suspend (String) -> Unit) {
        val title = requested ?: reached
        if (title.isNotEmpty()) verify(title)
    }
}

/** All screen reads and actions use the same target-bound virtual display. Model reads use the approved collection service. */
internal class VirtualWorkflowCollection(private val activity: Activity, private val authorization: WorkflowModelTool,
    private val review: DailyReview? = null,
    private val directChatCapture: Boolean = false,
) {
    val results = CollectionResults(review)
    val savedRecord get() = results.savedRecord

    fun isNamedChatResult(target: String, result: com.clawmate.app.task.runner.WorkflowRunResult): Boolean =
        directChatCapture && review == null && target == "com.tencent.mm" &&
            chatTarget.reached.isNotEmpty() && result.steps.any { it.output?.get("capture_only") == JsonPrimitive(true) }

    private val namedChat get() = directChatCapture && review == null

    internal data class HistoryReceipt(val partial: Boolean, val message: String)

    internal fun historyReceipt(result: com.clawmate.app.task.runner.WorkflowRunResult): HistoryReceipt? {
        if (!namedChat) return null
        val pages = result.steps.mapNotNull { step ->
            (step.output?.get("structured_output") as? JsonObject)?.takeIf { "continue_history" in it }
        }
        if (pages.isEmpty()) return null
        val missed = pages.count { it["unreadable_page"] == JsonPrimitive(true) }
        val reason = when (pages.last()["history_end"]?.jsonPrimitive?.contentOrNull) {
            "older_date" -> "已翻到今天以前的消息"
            "no_movement" -> "连续两次向前翻页后画面未移动"
            "no_today_messages" -> "当前页未确认有今天的消息"
            else -> ""
        }
        val partial = missed > 0 || reason.isEmpty() || result.status != com.clawmate.app.task.runner.RunStatus.SUCCESS
        val scanned = pages.count { it["unchanged_page"] != JsonPrimitive(true) }
        val stop = reason.ifEmpty {
            if (result.status == com.clawmate.app.task.runner.RunStatus.SUCCESS) "达到翻页上限" else result.message
        }
        val note = if (missed > 0) "，其中 $missed 页未能读清" else ""
        val state = if (partial) "部分采集" else "采集完成"
        return HistoryReceipt(partial, "$state：检查了 $scanned 页$note；$stop")
    }

    suspend fun saveSummary(target: String, label: String, result: com.clawmate.app.task.runner.WorkflowRunResult, history: HistoryReceipt? = null): Boolean {
        val saveNamedChat = isNamedChatResult(target, result)
        val lines = if (saveNamedChat) result.summaryEntries.flatMap { wechatTranscriptMessages(it.text) }
        else if (review == null) result.resultSummary.lines().filter(String::isNotBlank)
        else if (target == "com.tencent.mm") result.steps.flatMap { step ->
            val output = step.output
            if (step.status != com.clawmate.app.task.runner.RunStatus.SUCCESS || output == null ||
                output["capture_only"] != JsonPrimitive(true)) return@flatMap emptyList()
            val capturedDay = (output["capture_day"] as? JsonPrimitive)?.contentOrNull?.let { date ->
                runCatching { java.time.LocalDate.parse(date) }.getOrNull()
            } ?: return@flatMap emptyList()
            review.chat((output["response"] as? JsonPrimitive)?.content.orEmpty().lines(), capturedDay.atStartOfDay(review.zone))
        }.distinct() else review.confirmedScreenshotRows(result.steps)
        val pages = result.steps.count { step ->
            val output = step.output
            step.status == com.clawmate.app.task.runner.RunStatus.SUCCESS && output?.get("capture_only") == JsonPrimitive(true) &&
                (output["structured_output"] as? JsonObject)?.get("unchanged_page") != JsonPrimitive(true)
        }.coerceAtLeast(1)
        val source = if (saveNamedChat) "$label · ${chatTarget.reached}" else label
        val extractionFailed = result.steps.any { it.output?.get("result_extraction_error") != null }
        return results.save(activity, GuiCollection(target, source, System.currentTimeMillis(), lines,
            partial = history?.partial == true || result.hasSummaryReadFailure || extractionFailed,
            pages = pages, reviewDay = review?.day?.toString().orEmpty(),
            summary = history?.message ?: if (saveNamedChat && lines.isEmpty()) "本次未采集到可核实的文字消息" else ""))
    }

    val requests = AtomicInteger()
    val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .readTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            if (chain.request().method == "POST") requests.incrementAndGet()
            chain.proceed(chain.request())
        }.build()
    internal val chatTarget = WechatCaptureTarget()

    suspend fun config(reason: String): MikaVisionConfig {
        val response = authorization.evaluate(WorkflowModelRequest("", "collection_authorize", reason, "", null))
        if (response == "cancel") throw CollectionDeclined()
        val credentials = JSONObject(response)
        return requireNotNull(MikaVisionConfig.parse(credentials.getString("url"), credentials.getString("model"), credentials.optString("key"),
            MikaVisionConfig.workflowHttpOrigin(activity))) {
            "请为本次接管配置 HTTPS 模型"
        }
    }
}
