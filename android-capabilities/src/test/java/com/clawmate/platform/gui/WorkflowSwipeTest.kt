package com.clawmate.platform.gui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class WorkflowSwipeTest {
    @Test fun onlyOversizedBundledChatHistoryCoordinatesAdaptToTheCurrentScreen() {
        val gesture = WorkflowSwipe(540 to 800, 540 to 2100)
        for ((w, h) in listOf(720 to 1600, 1080 to 1920)) {
            val adapted = gesture.forViewport(w, h, stockWechatHistory = true)
            assertEquals(w / 2, adapted.start.first)
            assertEquals(w / 2, adapted.end.first)
            org.junit.Assert.assertTrue(adapted.start.second in 1 until adapted.end.second && adapted.end.second < h)
            assertEquals(gesture, gesture.forViewport(w, h, stockWechatHistory = false))
            val different = gesture.copy(start = 541 to 800)
            assertEquals(different, different.forViewport(w, h, stockWechatHistory = true))
        }
        assertEquals(gesture, gesture.forViewport(1080, 2374, stockWechatHistory = true))
    }
    @Test fun automaticSwipeUsesTheStoredPixelsAndDurationVerbatim() {
        val step = Json.parseToJsonElement("""{"direction":"down","start_x":540,"start_y":690,"end_x":540,"end_y":1680,"duration_ms":785}""").jsonObject
        assertEquals(WorkflowSwipe(540 to 690, 540 to 1680, 785), savedWorkflowSwipe(step, automatic = true))
    }

    @Test fun directionalSwipeWithoutStoredParametersFailsBeforeDispatch() {
        val legacy = Json.parseToJsonElement("""{"direction":"down"}""").jsonObject
        assertThrows(IllegalStateException::class.java) { savedWorkflowSwipe(legacy, automatic = true) }
        val noDuration = Json.parseToJsonElement("""{"direction":"down","start_x":20,"start_y":80,"end_x":20,"end_y":160}""").jsonObject
        assertThrows(IllegalStateException::class.java) { savedWorkflowSwipe(noDuration, automatic = true) }
    }

    @Test fun explicitCoordinatesKeepTheirExistingFixedDuration() {
        val step = Json.parseToJsonElement("""{"start_x":28,"start_y":72,"end_x":140,"end_y":72}""").jsonObject
        assertEquals(WorkflowSwipe(28 to 72, 140 to 72, 450), savedWorkflowSwipe(step, automatic = false))
    }
}
