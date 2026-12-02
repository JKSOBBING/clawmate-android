package com.clawmate.platform.gui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class FloatingExcerptTest {
    @Test fun keepsOriginalArithmeticAndNewCanvasTextAheadOfControls() {
        val lines = FloatingExcerpts.content(listOf("清除", "7", "返回", "86,170", "网页正文"),
            listOf("86,147+23", "86,170", "网页 正文", "画布中的正文"), setOf("返回"))
        assertEquals(listOf("86,147+23", "86,170", "网页正文", "画布中的正文"), lines)
        assertEquals(4, FloatingExcerpts.scene("com.coloros.calculator", lines, emptyList()))
        assertEquals(8, FloatingExcerpts.scene("com.android.chrome", lines, emptyList()))
    }

    @Test fun acceptsOnlyCompleteArithmeticFromTheCalculatorDisplay() {
        assertEquals("86,147+23", FloatingExcerpts.arithmetic("86,147+23"))
        assertNull(FloatingExcerpts.arithmetic("note: 86,147+23"))
        assertNull(FloatingExcerpts.arithmetic("123456"))
        assertNull(FloatingExcerpts.arithmetic("123+456secret"))
    }

    @Test fun matchesAnActualCollectionStepAndItsConfiguredPackage() {
        val open = """{"id":1,"type":"gui_task","action":"collection_open_app","package_name":"org.example.browser"}"""
        val read = """{"id":2,"type":"gui_task","action":"collection_model_read"}"""
        val workflow = """{"steps":[$open,$read]}"""
        assertTrue(FloatingExcerpts.targets(workflow, "org.example.browser"))
        assertFalse(FloatingExcerpts.targets(workflow, "org.example"))
        assertFalse(FloatingExcerpts.targets("""{"steps":[$open]}""", "org.example.browser"))
        assertFalse(FloatingExcerpts.targets("""{"steps":[$read]}""", "org.example.browser"))
        assertEquals(5, FloatingExcerpts.scene("com.sina.weibo", emptyList(), listOf("读取微博热搜" to 5)))
    }

    @Test fun matchesBundledCollectionGraphsOnlyToTheirExplicitAppAndCapturedWindow() {
        val directory = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "entry/src/main/resources/rawfile/workflows/configs") }.first { it.isDirectory }
        val targets = mapOf(
            "alipay_bill" to "com.eg.android.AlipayGphone", "ele_order" to "me.ele", "bilibili_history" to "tv.danmaku.bili",
            "tencent_video_history" to "com.tencent.qqlive", "weixin_chat" to "com.tencent.mm", "weixin_today_chat" to "com.tencent.mm",
            "dianping_order" to "com.dianping.v1", "meituan_order" to "com.sankuai.meituan", "weibo_hot_search" to "com.sina.weibo",
            "xhs_public_notes" to "com.xingin.xhs", "xiaohongshu_history" to "com.xingin.xhs", "ctrip_order" to "ctrip.android.view",
        )
        for ((id, pkg) in targets) {
            val raw = File(directory, "default_$id.json").readText()
            assertTrue(id, FloatingExcerpts.targets(raw, pkg))
            assertFalse(id, FloatingExcerpts.targets(raw, "org.example.unrelated"))
        }
        val order = File(directory, "default_ele_order.json").readText()
        assertTrue(FloatingExcerpts.targets(order.replace("打开饿了么", "打开淘宝闪购"), "me.ele"))
        assertFalse(FloatingExcerpts.targets(order.replace("打开饿了么", "打开饿了么助手"), "me.ele"))
        assertFalse(FloatingExcerpts.targets(order.replace("steps.3.output.image_b64", "steps.2.output.image_b64"), "me.ele"))
        val switched = order.replaceFirst(Regex("点击[^\"]+"), "打开微信")
        assertNotEquals(order, switched)
        assertFalse(FloatingExcerpts.targets(switched, "me.ele"))
    }
}
