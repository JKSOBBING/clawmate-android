package com.clawmate.platform.gui

private val messageStart = Regex(
    """(?m)^[ \t]*(?:(?:[-*]|\d+[.)、])[ \t]+)?位置[ \t]*[:：]\s*(?:左侧|右侧)(?:\s*[｜|，,;；]\s*|\s+)发送人\s*[:：]"""
)
private val conversationHeading = Regex("""^(?:会话类型|会话名称)\s*[:：]""")

internal fun wechatTranscriptMessages(transcript: String): List<String> {
    val starts = messageStart.findAll(transcript).map { it.range.first }.toList()
    if (starts.isEmpty()) {
        val text = transcript.lineSequence().filterNot { conversationHeading.containsMatchIn(it.trim()) }
            .joinToString("\n").trim()
        return listOfNotNull(text.takeIf(String::isNotEmpty))
    }
    return starts.mapIndexed { index, start ->
        transcript.substring(start, starts.getOrElse(index + 1) { transcript.length }).trim()
    }
}
