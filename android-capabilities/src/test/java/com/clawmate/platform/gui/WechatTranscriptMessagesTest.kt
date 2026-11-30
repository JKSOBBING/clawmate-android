package com.clawmate.platform.gui

import org.junit.Assert.assertEquals
import org.junit.Test

class WechatTranscriptMessagesTest {
    @Test fun oneBubbleCanSpanLinesAndIdenticalMessagesKeepTheirOwnEntries() {
        val digit = "位置：右侧｜发送人：我｜聊天对象：测试｜时间原文：10:00｜原文：9"
        val list = "位置：左侧｜发送人：测试｜聊天对象：我｜时间原文：10:00｜原文：清单\n第一项\n第二项"
        val page = "会话类型：私聊\n会话名称：测试\n$digit\n$digit\n$list"
        assertEquals(listOf(digit, digit, list), wechatTranscriptMessages(page))
    }
}
