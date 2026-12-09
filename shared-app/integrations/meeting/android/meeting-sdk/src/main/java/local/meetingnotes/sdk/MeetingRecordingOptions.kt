package local.meetingnotes.sdk

import org.json.JSONObject

data class MeetingRecordingOptions(
    val language: String = "auto",
    val liveTranscribe: Boolean = true,
    val separateSpeakers: Boolean = false,
    val finishTranscription: Boolean = false,
) {
    init {
        require(language in setOf("auto", "zh", "en", "ja", "ko", "yue")) { "不支持的 SenseVoice 音频语言" }
    }

    fun toJson(): String = JSONObject().put("engine", "sensevoice").put("language", language)
        .put("liveTranscribe", liveTranscribe).put("separateSpeakers", separateSpeakers)
        .put("finishTranscription", finishTranscription).toString()

    companion object {
        fun fromJson(raw: String): MeetingRecordingOptions {
            require(raw.length <= 512) { "录音设置过长" }
            val value = JSONObject(raw)
            require(value.optString("engine", "sensevoice") == "sensevoice") {
                "Android 系统模型无法确认会读取本 App 的录音，请选择 SenseVoice"
            }
            return MeetingRecordingOptions(value.optString("language", "auto"), value.optBoolean("liveTranscribe", true),
                value.optBoolean("separateSpeakers", false), value.optBoolean("finishTranscription", false))
        }
    }
}
