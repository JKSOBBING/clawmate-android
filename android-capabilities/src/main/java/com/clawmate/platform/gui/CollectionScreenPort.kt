package com.clawmate.platform.gui

import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.VisibleTextLine

internal interface CollectionScreenPort : ScreenPort {
    val lastObservedWindow: Int?
    suspend fun readTextRegion(left: Int, top: Int, right: Int, bottom: Int, darkInk: Boolean): List<VisibleTextLine>
    suspend fun captureFinalWorkflowImage()
    suspend fun standaloneScreenshot(): Pair<ByteArray, ScreenSnapshot>
    suspend fun workflowSwipe(gesture: WorkflowSwipe, stockWechatHistory: Boolean = false): ActionResult
    suspend fun tapObservedPoint(window: Int, x: Int, y: Int): ActionResult
    suspend fun typeInObservedEditor(window: Int, text: String, visualPoint: Pair<Int, Int>?): ActionResult
    suspend fun positionCollection(last: Boolean) {}

    fun chatImageKey(jpeg: ByteArray, bottom: Int): String {
        val bitmap = requireNotNull(android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)) { "聊天截图解码失败" }
        try {
            val width = bitmap.width
            val height = bitmap.height
            // Sample the conversation body on the same image, excluding the header, clock and composer.
            val crc = java.util.zip.CRC32()
            val pixels = IntArray(width)
            val first = height * 90 / 999
            val last = height * (bottom - 5) / 999
            for (y in first until last step maxOf(1, (last - first) / 180)) {
                bitmap.getPixels(pixels, 0, width, 0, y, width, 1)
                for (x in pixels.indices step maxOf(1, width / 128)) {
                    val color = pixels[x]
                    crc.update((android.graphics.Color.red(color) + 2 * android.graphics.Color.green(color) +
                        android.graphics.Color.blue(color)) / 32)
                }
            }
            return crc.value.toString(16)
        } finally { bitmap.recycle() }
    }
}
