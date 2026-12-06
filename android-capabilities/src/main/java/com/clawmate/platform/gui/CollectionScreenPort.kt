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
}
