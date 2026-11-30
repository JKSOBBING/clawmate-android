package com.clawmate.platform.gui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class WorkflowSwipeTest {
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
