package com.clawmate.platform.gui

import org.junit.Assert.*
import org.junit.Test
import com.wangzan101.mika.core.gate.ConfirmationRequest
import com.wangzan101.mika.core.risk.IrrevAction

class PhoneSendGrantTest {
    @Test fun onlyTheNamedAppRecipientAndLiteralBodyAreApproved() {
        val grant = requireNotNull(PhoneSendGrant.from("打开示例应用，给「演示联系人」发消息「三点开会」"))
        val req = ConfirmationRequest(IrrevAction.send, "演示联系人", "三点开会", null, "example.chat")
        assertTrue(grant.matches(req, "example.chat"))
        assertFalse(grant.matches(req.copy(target = "另一位"), "example.chat"))
        assertFalse(grant.matches(req.copy(content = "不同内容"), "example.chat"))
        assertFalse(grant.matches(req, "other.app"))
        assertFalse(grant.matches(req.copy(action = IrrevAction.pay), "example.chat"))
    }
    @Test fun readOnlyAndNegativeRequestsDoNotAuthorizeSending() {
        assertNull(PhoneSendGrant.from("读取当前页的消息"))
        assertNull(PhoneSendGrant.from("不要给「演示联系人」发消息「三点开会」"))
    }
}
