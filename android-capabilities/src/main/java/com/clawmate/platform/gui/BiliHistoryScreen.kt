package com.clawmate.platform.gui

import com.clawmate.app.task.model.WorkflowDefinition
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenDiagnosis
import com.wangzan101.mika.core.uistate.ScreenFacts
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.VisibleTextLine
import kotlinx.coroutines.delay

/** Only the previously distributed, bounded account-history graph uses this adapter. */
internal fun visualAccountPackage(definition: WorkflowDefinition): String? {
    if (definition.steps.firstOrNull()?.type != GuiCollectionWorkflow.TYPE) return null
    val graph = try { GuiCollectionWorkflow.validate(definition) } catch (_: IllegalArgumentException) { return null }
    return graph.target.takeIf {
        it == AccountCollectionPage.BILI.pkg && graph.preview != null &&
            graph.instructions.trim() in setOf("请打开「我的 → 历史记录」。", "我的 → 历史记录")
    }
}

internal object BiliHistoryScreen {
    const val DEFAULT_NAVIGATION_GOAL = "进入个人中心，打开历史记录页面，查看浏览记录"

    private fun String.label() = filterNot(Char::isWhitespace)
    private fun VisibleTextLine.midY() = (bounds[1] + bounds[3]) / 2
    private val emptyLabels = setOf("暂无历史记录", "还没有历史记录", "暂无观看记录", "这里还没有内容哦")
    private val endLabels = setOf("没有更多了", "没有更多记录", "到底啦")
    private val profileLabels = setOf("离线缓存", "我的收藏", "稍后再看", "创作中心", "我的服务")

    data class Page(val titles: List<String>, val empty: String?, val end: Boolean, val uncertainRows: Boolean)

    private data class Header(val title: VisibleTextLine, val tabsBottom: Int)

    fun arrivalEvidence(lines: List<VisibleTextLine>): String? = header(lines)?.title?.text?.trim()

    private fun header(lines: List<VisibleTextLine>): Header? {
        val title = lines.singleOrNull { it.bounds.size == 4 && it.text.label() == "历史记录" && it.bounds[1] < 150 }
            ?: return null
        val tabs = lines.filter { it.bounds.size == 4 && it.midY() >= title.bounds[3] && it.midY() < 235 }
        fun tab(label: String) = tabs.firstOrNull { line ->
            line.text.trim().split(Regex("\\s+")).contains(label) || line.text.label() == label
        }
        val all = tab("全部") ?: return null
        val video = tab("视频") ?: return null
        if (kotlin.math.abs(all.midY() - video.midY()) > 30) return null
        return Header(title, maxOf(all.bounds[3], video.bounds[3]))
    }

    fun parse(lines: List<VisibleTextLine>): Page? {
        val header = header(lines) ?: return null
        val body = lines.filter { it.bounds.size == 4 && it.bounds[1] > header.tabsBottom }.sortedBy { it.bounds[1] }
        val empty = body.singleOrNull { it.text.label() in emptyLabels && it.bounds[0] < 550 && it.bounds[2] > 450 }
        val end = body.any { it.text.label() in endLabels && it.bounds[0] < 550 && it.bounds[2] > 450 }
        // The history layout puts the title to the right of the thumbnail, above the smaller byline/progress.
        val candidates = body.filter { it.bounds[0] in 390..480 && it.bounds[3] - it.bounds[1] >= 12 &&
            it.text.isNotBlank() && it.text.label() !in emptyLabels && it.text.label() !in endLabels }
        val titles = mutableListOf<String>()
        var lastBottom = -1
        var uncertainRows = false
        for (line in candidates) {
            if (line.bounds[1] <= lastBottom) continue
            val byline = body.firstOrNull { it.bounds[0] in 420..620 && it.bounds[1] - line.bounds[3] in 2..60 &&
                it.bounds[3] - it.bounds[1] < line.bounds[3] - line.bounds[1] && it.text.isNotBlank() }
            if (byline == null) {
                uncertainRows = true
                continue
            }
            val continuation = candidates.firstOrNull { it.bounds[1] - line.bounds[3] in 0..10 &&
                it.bounds[3] < byline.bounds[1] && kotlin.math.abs(it.bounds[0] - line.bounds[0]) <= 15 }
            titles += listOfNotNull(line.text.trim(), continuation?.text?.trim()).joinToString(" ")
            lastBottom = byline.bounds[3]
        }
        if (empty != null && candidates.isNotEmpty()) return null
        return Page(titles.distinct(), empty?.text?.trim(), end || empty != null, uncertainRows)
    }

    private data class Frame(val screen: ScreenSnapshot, val window: Int, val lines: List<VisibleTextLine>)

    private suspend fun frame(port: CollectionScreenPort, snapshot: suspend () -> ScreenSnapshot): Frame {
        val before = snapshot()
        val window = checkNotNull(port.lastObservedWindow) { "无法核验历史任务窗口" }
        val lines = port.readVisibleText().orEmpty()
        val after = snapshot()
        check(window == port.lastObservedWindow && before.width == after.width && before.height == after.height) {
            "读取历史页面时窗口已变化"
        }
        val labels = lines.map { it.text.trim() }
        val diagnosis = ScreenDiagnosis.classify(ScreenFacts(before.packageName, before.hasWindow, lines.size,
            false, emptyList(), labels, false))
        val prerequisite = collectionPrerequisite(labels.map { it.label() })
        check(!diagnosis.needsHuman && prerequisite == null) { prerequisite ?: "请自行处理登录、验证或支付页面" }
        return Frame(after, window, lines)
    }

    private fun navigation(lines: List<VisibleTextLine>): VisibleTextLine? {
        val profile = lines.any { it.text.label() in profileLabels }
        if (profile) return lines.singleOrNull { it.text.label() == "历史记录" && it.midY() in 100..860 }
        return lines.singleOrNull { it.text.label() == "我的" && it.midY() > 810 && it.bounds[0] > 600 }
    }

    suspend fun open(port: CollectionScreenPort, snapshot: suspend () -> ScreenSnapshot) {
        val tapped = mutableSetOf<String>()
        repeat(15) {
            val observed = frame(port, snapshot)
            if (parse(observed.lines) != null) return
            val entry = navigation(observed.lines)
            if (entry != null && entry.text.label() !in tapped) {
                val fresh = frame(port, snapshot)
                val same = navigation(fresh.lines)
                if (fresh.window == observed.window && same != null && same.bounds == entry.bounds && same.text.label() == entry.text.label()) {
                    val b = entry.bounds
                    val result = port.tapObservedPoint(fresh.window, (b[0] + b[2]) * (fresh.screen.width - 1) / 1998,
                        (b[1] + b[3]) * (fresh.screen.height - 1) / 1998)
                    check(result is ActionResult.Ok) { "历史记录入口已变化" }
                    tapped += entry.text.label()
                }
            } else if (entry == null && tapped.isEmpty()) {
                CollectionSplash.dismiss(port, observed.screen, observed.lines, snapshot)
            }
            delay(300)
        }
        error("未核实到达哔哩哔哩历史记录列表")
    }

    suspend fun collect(port: CollectionScreenPort, snapshot: suspend () -> ScreenSnapshot, first: GuiCollection,
        limit: Int, down: Boolean, expectedWindow: Int): GuiCollection {
        val result = GuiCollectionAccumulator()
        var incomplete = false
        for (index in 0 until limit) {
            port.waitStable(1400)
            val observed = frame(port, snapshot)
            check(observed.window == expectedWindow) { "历史记录窗口已变化" }
            val page = checkNotNull(parse(observed.lines)) { "未核实当前历史记录列表" }
            if (page.empty != null) {
                check(index == 0) { "翻页时历史记录变为空列表" }
                return first.copy(lines = listOf(page.empty), pages = 1)
            }
            if (page.titles.isEmpty()) {
                check(result.entryCount > 0) { "未能核实历史记录标题或空列表" }
                break
            }
            incomplete = incomplete || page.uncertainRows
            val added = result.append(first.copy(lines = page.titles))
            if (page.end && down) return result.record(first, incomplete = incomplete)
            if (!added || !result.hasCapacity || index + 1 == limit) break
            val move = port.scroll(null, observed.screen.snapshotId, down)
            if (move !is ActionResult.Ok) break
        }
        return result.record(first, incomplete = true)
    }
}
