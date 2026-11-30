package com.clawmate.platform.gui

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal const val DRAFT_NOT_VERIFIED_AFTER_PASTE = "draft_not_verified_replace_before_send"

/** The recipient and body to look for in a single-message task. This does not grant permission to send. */
internal data class WechatSendTarget(val recipient: String, val body: String) {
    companion object {
        private val command = Regex(
            """^(?:打开微信\s*[，,、。]\s*)?(?:给|向)\s*(?:[「“"]([^」”"\r\n]+)[」”"]|([\p{L}\p{N}_.-]+?))\s*(?:发送|发)(?:一条)?(?:消息|信息)?\s*[：:]?\s*[「“"]([^」”"\r\n]+)[」”"]\s*[。！.!]?$""",
        )

        fun from(goal: String): WechatSendTarget? {
            val match = command.matchEntire(goal.trim()) ?: return null
            val recipient = match.groupValues[1].ifEmpty { match.groupValues[2] }.trim()
            val body = match.groupValues[3]
            if (recipient.isEmpty() || body.isBlank()) return null
            return WechatSendTarget(recipient, body)
        }
    }
}

internal data class WechatSendLine(val text: String, val matchesOutgoing: Boolean)

internal data class WechatSendEvidence(
    val window: Int,
    val width: Int,
    val height: Int,
    val composerTop: Int,
    val lines: List<WechatSendLine>,
) {
    fun showsNewOutgoingComparedTo(before: WechatSendEvidence): Boolean {
        if (window != before.window || width != before.width || height != before.height ||
            kotlin.math.abs(composerTop - before.composerTop) > 35) return false
        if (lines.lastOrNull()?.matchesOutgoing != true) return false
        if (lines.count(WechatSendLine::matchesOutgoing) != before.lines.count(WechatSendLine::matchesOutgoing) + 1) return false
        val previousLast = before.lines.lastOrNull() ?: return false
        return lines.getOrNull(lines.lastIndex - 1) == previousLast
    }
}

internal fun wechatOutgoingGreen(red: Int, green: Int, blue: Int): Boolean =
    green >= 75 && green - red >= 20 && green - blue >= 20

internal suspend fun verifyWechatSendReadback(before: WechatSendEvidence?, read: suspend () -> WechatSendEvidence?): Boolean {
    if (before == null) return false
    return withTimeoutOrNull(1_800) {
        if (read()?.showsNewOutgoingComparedTo(before) == true) return@withTimeoutOrNull true
        delay(150)
        read()?.showsNewOutgoingComparedTo(before) == true
    } == true
}
