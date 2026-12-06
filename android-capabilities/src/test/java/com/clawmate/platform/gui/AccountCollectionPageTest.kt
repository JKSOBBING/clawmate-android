package com.clawmate.platform.gui

import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.UiElement
import org.junit.Assert.*
import org.junit.Test

class AccountCollectionPageTest {
    private fun node(name: String, box: List<Int>, click: Boolean = false, role: String = "TextView") =
        UiElement(name, role, name, 0, 0, box, null, click, false, false)
    private fun screen(vararg fields: UiElement) = ScreenSnapshot("s", null, fields.toList(), 1080, 2200)

    @Test fun profileShortcutIsNotHistoryAndToolbarLabelsAreNotRecords() {
        val page = AccountCollectionPage.XHS
        assertFalse(page.onList(screen(node("浏览记录", listOf(200, 460, 500, 570))), emptyList()))
        val list = screen(node("浏览记录", listOf(400, 45, 600, 70)),
            node("笔记", listOf(130, 125, 220, 145)), node("直播", listOf(730, 125, 820, 145)),
            node("真实标题", listOf(10, 200, 490, 590), true, "ViewGroup"),
            node("作者", listOf(30, 525, 290, 555), true, "ViewGroup"))
        assertTrue(page.onList(list, emptyList()))
        assertEquals(listOf("真实标题"), page.records(list, emptyList()))
    }

    @Test fun recognizesBiliTitlesAndExplicitEmptyState() {
        val page = AccountCollectionPage.BILI
        val list = screen(node("历史记录", listOf(420, 50, 620, 77)), node("视频", listOf(200, 100, 345, 131)),
            node("全部", listOf(70, 100, 160, 131)), node("标题", listOf(440, 310, 960, 348)),
            node("作者", listOf(505, 370, 850, 395)))
        assertTrue(page.onList(list, emptyList()))
        assertEquals(listOf("标题"), page.records(list, emptyList()))
        assertEquals(listOf("暂无历史记录"), page.records(screen(node("暂无历史记录", listOf(330, 480, 660, 520))), emptyList()))
    }
}
