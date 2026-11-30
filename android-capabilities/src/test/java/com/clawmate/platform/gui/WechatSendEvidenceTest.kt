package com.clawmate.platform.gui

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WechatSendEvidenceTest {
    private val earlier = WechatSendLine("上一条消息", false)
    private val outgoing = WechatSendLine("7", true)

    private fun evidence(vararg lines: WechatSendLine) = WechatSendEvidence(15, 1080, 2374, 910, lines.toList())

    @Test fun literalSendWithUnquotedRecipientIsRecognizedForReadbackOnly() {
        val command = "打开微信，给DEMOUSER发送“7”"
        assertEquals(WechatSendTarget("DEMOUSER", "7"), WechatSendTarget.from(command))
        assertNull(PhoneSendGrant.from(command))
        assertEquals(WechatSendTarget("演示联系人", "确认"), WechatSendTarget.from("向「演示联系人」发消息「确认」"))
        assertNull(WechatSendTarget.from("如果到了就给DEMOUSER发送“7”"))
        assertNull(WechatSendTarget.from("给DEMOUSER发送“7”，然后打开日历"))
    }

    @Test fun newOutgoingBubbleCanFollowAnIdenticalEarlierMessage() {
        val before = evidence(earlier, outgoing)
        assertTrue(evidence(earlier, outgoing, outgoing).showsNewOutgoingComparedTo(before))
        assertFalse(evidence(earlier, outgoing).showsNewOutgoingComparedTo(before))
        assertFalse(evidence(earlier, outgoing, WechatSendLine("7", false)).showsNewOutgoingComparedTo(before))
    }

    @Test fun differentWindowOrMissingBaselineDoesNotConfirmSend() {
        val before = evidence(earlier)
        val after = evidence(earlier, outgoing)
        assertFalse(after.copy(window = 16).showsNewOutgoingComparedTo(before))
        assertFalse(after.copy(composerTop = 660).showsNewOutgoingComparedTo(before))
        assertFalse(evidence(WechatSendLine("另一句", false), outgoing).showsNewOutgoingComparedTo(before))
        assertFalse(evidence(outgoing).showsNewOutgoingComparedTo(evidence()))
    }

    @Test fun normalWechatOutgoingColorsAreDistinctFromInputAndIncomingBackgrounds() {
        assertTrue(wechatOutgoingGreen(149, 236, 105))
        assertTrue(wechatOutgoingGreen(35, 114, 69))
        assertFalse(wechatOutgoingGreen(240, 240, 240))
        assertFalse(wechatOutgoingGreen(46, 47, 45))
    }

    @Test fun readbackEndsAfterProofOrOneAdditionalRead() = runBlocking {
        val before = evidence(earlier)
        val sent = evidence(earlier, outgoing)
        var reads = 0
        assertTrue(verifyWechatSendReadback(before) { reads++; sent })
        assertEquals(1, reads)
        reads = 0
        assertTrue(verifyWechatSendReadback(before) { if (++reads == 1) before else sent })
        assertEquals(2, reads)
        reads = 0
        assertFalse(verifyWechatSendReadback(before) { reads++; before })
        assertEquals(2, reads)
        assertFalse(verifyWechatSendReadback(null) { error("A missing baseline cannot confirm send") })
    }
}
