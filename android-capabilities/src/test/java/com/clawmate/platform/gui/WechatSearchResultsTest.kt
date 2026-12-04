package com.clawmate.platform.gui

import com.wangzan101.mika.core.uistate.VisibleTextLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WechatSearchResultsTest {
    private val transfer = "文件传输助手"
    private val feature = VisibleTextLine("功 能", listOf(40, 145, 110, 163))
    private val web = VisibleTextLine("搜索网络结果", listOf(120, 271, 332, 291))
    private val result = VisibleTextLine(transfer, listOf(178, 199, 420, 221))
    private val search = WorkflowSearchRule.legacyWechat(transfer)

    @Test fun verifiesOnlyTheBuiltInTransferConversationInFeatures() {
        val duplicate = result.copy(bounds = listOf(178, 308, 420, 329))
        assertEquals(WorkflowSearchRow.Found(result.bounds, "visible_text", 3), search.match(listOf(feature, web, result, duplicate)))
        assertTrue(search.match(listOf(feature, web, duplicate)) is WorkflowSearchRow.Missing)
        assertTrue(search.match(listOf(result)) is WorkflowSearchRow.Missing)
        assertTrue(WorkflowSearchRule.legacyWechat("其他功能").match(listOf(feature, result.copy(text = "其他功能")))
            is WorkflowSearchRow.Missing)
    }

    @Test fun missingWebHeaderDoesNotAuthorizeALowerOrWebLabel() {
        assertTrue(search.match(listOf(feature, result.copy(bounds = listOf(178, 308, 420, 329))))
            is WorkflowSearchRow.Missing)
        assertTrue(search.match(listOf(feature, result.copy(bounds = listOf(122, 209, 380, 230))))
            is WorkflowSearchRow.Missing)
    }

    @Test fun ordinaryContactsStillRequireAnAllowedConversationSection() {
        val contacts = VisibleTextLine("联系人", listOf(43, 141, 169, 163))
        val contact = result.copy(text = "张三")
        val rule = WorkflowSearchRule.legacyWechat(contact.text)
        assertTrue(rule.match(listOf(contacts, contact)) is WorkflowSearchRow.Found)
        assertTrue(rule.match(listOf(feature, contact)) is WorkflowSearchRow.Missing)
    }
}
