package com.clawmate.platform.gui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.util.AtomicFile
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.RequiresApi
import java.io.File
import java.io.FileNotFoundException
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

internal const val GUI_COLLECTION_PAGE_LIMIT = 3
internal const val WORKFLOW_TEXT_COLLECTION_PAGE_LIMIT = 10
internal enum class CollectionDirection {
    DOWN, UP;

    val action get() = if (this == DOWN) ACTION_SCROLL_DOWN else ACTION_SCROLL_UP
}
private const val MAX_COLLECTION_LINES = 80
private const val MAX_COLLECTION_CHARS = 6000

@Serializable
internal data class GuiCollection(
    val sourcePackage: String,
    val sourceLabel: String,
    val capturedAt: Long,
    val lines: List<String>,
    val partial: Boolean,
    val pages: Int = 1,
    val weibo: WeiboSnapshot? = null,
    val summary: String = "",
    val floating: FloatingExcerpt? = null,
    val reviewDay: String = "",
    val reviewTask: String = "",
    val reviewIds: Map<String, String> = emptyMap(),
    val items: List<JsonObject> = emptyList(),
) {
    // Older captures include the engine name in this app-generated source suffix.
    val displaySourceLabel: String
        get() = if (sourceLabel.endsWith(" · Mika")) sourceLabel.removeSuffix(" · Mika") + " · 页面采集" else sourceLabel

    fun previewLines(): List<String> = weibo?.lead?.let {
        listOf("第 1 名 · ${it.title}\n公开内容摘录 · ${it.excerpt}") + lines
    } ?: lines

    fun displayDay(zone: java.time.ZoneId): java.time.LocalDate =
        reviewDay.takeIf(String::isNotEmpty)?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() }
            ?: java.time.Instant.ofEpochMilli(capturedAt).atZone(zone).toLocalDate()

    fun title(): String = "$displaySourceLabel · ${DateFormat.getDateTimeInstance().format(Date(capturedAt))}"

    fun preview(context: Context): FrameLayout = FrameLayout(context).apply {
        val metrics = resources.displayMetrics
        val maxHeight = minOf((240 * metrics.density).toInt(), metrics.heightPixels / 3)
        addView(ScrollView(context).apply {
            addView(TextView(context).apply {
                setPadding(32, 16, 32, 24)
                text = floating?.let {
                    listOf("摘录", it.content.joinToString("\n"), "无障碍原文", lines.joinToString("\n"),
                        "本机 OCR 原文 · ${it.ocrStatus}", it.ocrLines.joinToString("\n")).filter(String::isNotBlank).joinToString("\n\n")
                } ?: lines.joinToString("\n")
            })
        }, FrameLayout.LayoutParams(MATCH_PARENT, maxHeight))
    }

    fun description(): String = weibo?.let { snapshot ->
        "${snapshot.date} · $pages 页 · ${snapshot.entries.size} 条\n" +
            if (snapshot.complete) "已核对主榜第 1 至 50 名" else "部分采集 · ${snapshot.endReason}"
    } ?: "$sourcePackage\n$pages 页 · ${lines.size} 条可见文字" +
        (if (partial) "（仅包含已读部分）" else "") + (if (summary.isEmpty()) "" else "\n\n$summary")

    companion object {
        @RequiresApi(34)
        fun read(
            scope: CoroutineScope,
            root: AccessibilityNodeInfo,
            bounds: Rect,
            sourcePackage: String,
            sourceLabel: String,
            scroll: CollectionDirection?,
        ): GuiCollectionPage {
            val deadline = SystemClock.elapsedRealtime() + 2000
            val lines = linkedSetOf<String>()
            val nodeBounds = Rect()
            var textSize = 0
            var remaining = 250
            var partial = false
            var scrollNode: AccessibilityNodeInfo? = null
            var ambiguousScroll = false
            fun visit(node: AccessibilityNodeInfo, depth: Int) {
                scope.ensureActive()
                if (!node.isVisibleToUser || node.packageName?.toString() != sourcePackage ||
                    node.isPassword || node.isEditable || node.isAccessibilityDataSensitive
                ) return
                node.getBoundsInScreen(nodeBounds)
                if (!Rect.intersects(bounds, nodeBounds)) return
                if (scroll != null && !ambiguousScroll && node.canScrollCollection(sourcePackage, bounds, scroll)) {
                    if (scrollNode == null) {
                        scrollNode = node
                    } else if (scrollNode != node) {
                        ambiguousScroll = true
                    }
                }

                val raw = node.text?.takeUnless { it.isBlank() } ?: node.contentDescription
                if (raw != null) {
                    val line = raw.take(600).toString().trim()
                    partial = partial || raw.length > 600
                    if (line.isNotEmpty() && line !in lines) {
                        if (lines.size >= MAX_COLLECTION_LINES || textSize + line.length > MAX_COLLECTION_CHARS) {
                            remaining = 0
                            partial = true
                            return
                        }
                        lines.add(line)
                        textSize += line.length
                    }
                }
                for (index in 0 until node.childCount) {
                    scope.ensureActive()
                    if (remaining <= 0 || depth >= 40 || SystemClock.elapsedRealtime() >= deadline) {
                        partial = true
                        break
                    }
                    remaining--
                    node.getChild(index)?.let { visit(it, depth + 1) }
                }
            }
            visit(root, 0)
            scope.ensureActive()
            return GuiCollectionPage(
                GuiCollection(sourcePackage, sourceLabel, System.currentTimeMillis(), lines.toList(), partial),
                scrollNode.takeUnless { ambiguousScroll || partial },
            )
        }
    }
}

internal data class GuiCollectionPage(val record: GuiCollection, val scrollNode: AccessibilityNodeInfo?)

@RequiresApi(34)
internal fun AccessibilityNodeInfo.canScrollCollection(sourcePackage: String, area: Rect, scroll: CollectionDirection): Boolean =
    packageName?.toString() == sourcePackage && isVisibleToUser && isEnabled && isScrollable &&
        !isPassword && !isEditable && !isAccessibilityDataSensitive && scroll.action in actionList &&
        Rect.intersects(area, Rect().also(::getBoundsInScreen))

/** Keeps first-seen order and applies the existing record limits across all pages. */
internal class GuiCollectionAccumulator {
    private val lines = linkedSetOf<String>()
    private var chars = 0
    var pages = 0
        private set
    var truncated = false
        private set
    val entryCount: Int
        get() = lines.size
    val hasCapacity: Boolean
        get() = lines.size < MAX_COLLECTION_LINES && chars < MAX_COLLECTION_CHARS

    fun append(page: GuiCollection): Boolean {
        val before = lines.size
        for (line in page.lines) {
            if (line in lines) continue
            if (lines.size >= MAX_COLLECTION_LINES || chars + line.length > MAX_COLLECTION_CHARS) {
                truncated = true
                break
            }
            lines.add(line)
            chars += line.length
        }
        truncated = truncated || page.partial
        val added = lines.size > before
        if (added) pages++
        return added
    }

    fun record(first: GuiCollection, incomplete: Boolean): GuiCollection =
        first.copy(lines = lines.toList(), partial = incomplete || truncated, pages = pages)
}

/** Serializes UI writes and model-side reads of the app-private collection file. */
internal object GuiCollectionHistory {
    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "gui-collections.json"))

    @Synchronized fun read(context: Context): List<GuiCollection> {
        val bytes = try {
            file(context).readFully()
        } catch (_: FileNotFoundException) {
            return emptyList()
        }
        return Json.decodeFromString(bytes.toString(Charsets.UTF_8))
    }

    @Synchronized fun save(context: Context, value: GuiCollection) {
        val records = read(context)
        val isBoard = value.weibo != null
        check(records.count { (it.weibo != null) == isBoard } < 200) {
            if (isBoard) "微博榜单已保存 200 批，请先删除旧批次" else "本机采集已保存 200 条，请先删除旧记录"
        }
        write(context, listOf(value) + records)
    }

    @Synchronized fun saveReview(context: Context, incoming: GuiCollection): Pair<Int, List<String>> {
        val records = read(context)
        val (updated, added) = mergeReview(records, incoming)
        if (updated !== records) {
            check(updated.size <= records.size || distinctCaptures(updated, java.time.ZoneId.systemDefault()).count { (it.weibo != null) == (incoming.weibo != null) } <= 200) { "采集记录已达上限，请先整理旧记录" }
            write(context, updated)
        }
        // A retry after a failed daily-log write must receive the same canonical text for this order.
        val canonical = updated.filter { it.reviewDay == incoming.reviewDay && it.reviewTask == incoming.reviewTask &&
            it.sourcePackage == incoming.sourcePackage && it.displaySourceLabel == incoming.displaySourceLabel }
            .flatMap { it.reviewIds.entries }.associate { it.value to it.key }
        return added to incoming.lines.map { line -> incoming.reviewIds[line]?.let(canonical::get) ?: line }
    }

    internal fun mergeReview(records: List<GuiCollection>, incoming: GuiCollection): Pair<List<GuiCollection>, Int> {
        require(incoming.reviewDay.isNotEmpty() && incoming.reviewTask.isNotEmpty())
        val same = records.filter { it.reviewDay == incoming.reviewDay && it.reviewTask == incoming.reviewTask &&
            it.sourcePackage == incoming.sourcePackage && it.displaySourceLabel == incoming.displaySourceLabel }
        val board = incoming.weibo
        if (board != null) {
            val old = same.firstOrNull { it.weibo != null }
            if (old?.weibo == board) return records to 0
            val existingTitles = old?.weibo?.entries.orEmpty().map { it.title }.toSet()
            return (listOf(incoming) + records.filterNot { it === old }) to board.entries.count { it.title !in existingTitles }
        }
        val seen = same.flatMap { record -> record.lines.map { record.reviewIds[it] ?: it } }.toHashSet()
        fun heading(s: String) = incoming.sourcePackage == "com.tencent.mm" && (s.startsWith("会话名称：") || s.startsWith("会话类型："))
        val added = incoming.lines.distinct().filter { (incoming.reviewIds[it] ?: it) !in seen && !heading(it) }.toSet()
        if (added.isEmpty()) return records to 0
        val lines = incoming.lines.distinct().filter { it in added || heading(it) }
        val indexedItems = incoming.lines.zip(incoming.items).toMap()
        val items = if (indexedItems.keys.containsAll(lines)) lines.map(indexedItems::getValue) else emptyList()
        return (listOf(incoming.copy(lines = lines, reviewIds = incoming.reviewIds.filterKeys(added::contains), items = items)) +
            records) to added.size
    }

    internal fun distinctCaptures(records: List<GuiCollection>, zone: java.time.ZoneId): List<GuiCollection> =
        records.distinctBy { record ->
            if (record.reviewDay.isNotEmpty() || record.floating != null) record
            else record.copy(capturedAt = java.time.Instant.ofEpochMilli(record.capturedAt).atZone(zone).toLocalDate().toEpochDay())
        }

    @Synchronized private fun delete(context: Context, record: GuiCollection) =
        write(context, read(context).toMutableList().apply { remove(record) })

    private fun write(context: Context, records: List<GuiCollection>) {
        val bytes = Json.encodeToString(records).toByteArray(Charsets.UTF_8)
        val file = file(context)
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
        check(file.readFully().contentEquals(bytes)) { "采集记录写入校验失败" }
    }

    private fun showMatchingTasks(activity: Activity, record: GuiCollection) {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main)
        scope.launch {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { FloatingExcerpts.matches(activity, record.sourcePackage).map { it.first }.distinct() }
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            val message = result.fold({ tasks -> if (tasks.isEmpty()) "当前没有为这个应用启用采集任务。"
                else tasks.joinToString("\n") }, { "暂时无法读取任务列表，请重试。" })
            AlertDialog.Builder(activity, com.clawmate.platform.R.style.ClawMateDialog)
                .setTitle("${record.displaySourceLabel} · 相关采集任务").setMessage(message)
                .setPositiveButton("关闭", null).create().also {
                    it.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    it.show()
                }
        }
    }

    fun show(activity: Activity, scene: Int? = null, pkg: String = "", onDeleted: () -> Unit = {}) {
        fun records() = read(activity).filter { scene == null || it.floating?.scene == scene && it.sourcePackage == pkg }
        val group = if (scene == null) null else "${records().firstOrNull()?.displaySourceLabel ?: "本机"} · 悬浮摘录"
        GuiCollectionHistoryDialog(activity, group, ::records, { record ->
            delete(activity, record)
            onDeleted()
        }, { record -> showMatchingTasks(activity, record) }).show()
    }
}
