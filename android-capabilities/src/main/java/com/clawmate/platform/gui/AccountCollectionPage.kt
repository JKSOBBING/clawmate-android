package com.clawmate.platform.gui

import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.VisibleTextLine
import java.text.Normalizer

/** Read-only evidence for dates and titles on already captured history screenshots. */
internal enum class AccountCollectionPage(val pkg: String, private val heading: String) {
    BILI("tv.danmaku.bili", "历史记录"),
    XHS("com.xingin.xhs", "浏览记录");

    private fun String.nav() = Normalizer.normalize(this, Normalizer.Form.NFKC).filterNot(Char::isWhitespace)
    private fun List<Int>.top() = this[1]
    private fun List<Int>.width() = this[2] - this[0]
    private fun List<Int>.height() = this[3] - this[1]
    private fun List<Int>.midY() = (this[1] + this[3]) / 2

    fun onList(screen: ScreenSnapshot, ocr: List<VisibleTextLine>): Boolean {
        val lines = screen.elements.filter { !it.editable && !it.secret && it.name.isNotBlank() }
            .map { VisibleTextLine(it.name, it.bounds) }
        val toolbar = (lines + ocr).filter { it.bounds.top() < 235 }.map { it.text.nav() }.toSet()
        return heading in toolbar && when (this) {
            BILI -> "全部" in toolbar && "视频" in toolbar
            XHS -> "笔记" in toolbar && "直播" in toolbar
        }
    }

    fun records(screen: ScreenSnapshot, ocr: List<VisibleTextLine>): List<String> {
        val body = screen.elements.filter { !it.editable && !it.secret && it.name.isNotBlank() && it.bounds.midY() > 145 }
        val empty = (body.map { it.name } + ocr.map { it.text }).firstOrNull { it.nav() in when (this) {
            BILI -> setOf("暂无历史记录", "还没有历史记录", "暂无观看记录", "这里还没有内容哦")
            XHS -> setOf("暂无浏览记录", "还没有浏览记录", "暂无笔记浏览记录", "暂无记录")
        } }
        val titles = when (this) {
            XHS -> body.filter { it.clickable && it.bounds.width() in 380..530 && it.bounds.height() > 140 }
                .sortedWith(compareBy({ it.bounds.top() }, { it.bounds[0] })).map { it.name }
            BILI -> body.filter { it.role == "TextView" && !it.clickable && it.bounds[0] in 396..480 &&
                it.bounds[2] > 850 && it.bounds.height() >= 13 && it.name !in setOf("直播", "视频", "商品") }
                .sortedBy { it.bounds.top() }.map { it.name }
        }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return titles.ifEmpty { listOfNotNull(empty) }
    }
}
