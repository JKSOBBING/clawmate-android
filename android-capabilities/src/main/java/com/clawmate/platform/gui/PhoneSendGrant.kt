package com.clawmate.platform.gui

import com.wangzan101.mika.core.gate.ConfirmationRequest

/** The normal action gate still checks the actual app, recipient and draft before the click. */
internal data class PhoneSendGrant(val recipient: String, val body: String) {
    fun matches(request: ConfirmationRequest, app: String): Boolean =
        request.action.name == "send" && request.app == app && request.target == recipient && request.content == body

    companion object {
        private val literal = Regex("""(?:给|向)\s*[「“"]([^」”"]+)[」”"]\s*(?:发送|发)(?:一条)?(?:消息|信息)?\s*[：:]?\s*[「“"]([^」”"]+)[」”"]""")
        fun from(goal: String): PhoneSendGrant? {
            if (Regex("不要|禁止|别发|草拟|仅起草|如果|假如").containsMatchIn(goal)) return null
            val match = literal.findAll(goal).singleOrNull() ?: return null
            return PhoneSendGrant(match.groupValues[1], match.groupValues[2])
        }
    }
}
