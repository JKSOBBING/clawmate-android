package com.clawmate.platform.gui

import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.VisibleTextLine
import com.wangzan101.mika.core.visual.FrameGrid
import java.lang.reflect.Proxy
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class WorkflowOcrFallbackTest {
    private val screen = ScreenSnapshot("test", "app.example", emptyList(), 1080, 1920)
    private val region = listOf(0, 0, 270, 200)
    private val line = VisibleTextLine("界面私有文字", listOf(20, 40, 190, 80))
    private val blank = FrameGrid(12, 12, IntArray(144))

    @Test fun parsesOptionalBoundedProbesAndTheirModes() {
        assertNull(WorkflowOcrFallback.from(Json.parseToJsonElement("{}").jsonObject))
        val probes = WorkflowOcrFallback.from(Json.parseToJsonElement(
            """{"ocr_fallback":[{"region":[0,0,270,200]},{"region":[150,130,750,295],"mode":"green_highlight"}]}""",
        ).jsonObject)
        assertEquals(listOf(WorkflowOcrProbe(region), WorkflowOcrProbe(listOf(150, 130, 750, 295), WorkflowOcrMode.GREEN_HIGHLIGHT)), probes)
        for (bad in listOf(
            """[{"region":[0,0,270,200],"mode":"unknown"}]""",
            """[{"region":[0,0,1000,200]}]""",
            """[{"region":[270,0,0,200]}]""",
            """[{"region":[0,0,270,200],"unused":true}]""",
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                WorkflowOcrFallback.from(Json.parseToJsonElement("""{"ocr_fallback":$bad}""").jsonObject)
            }
        }
    }

    @Test fun toleratesMotionOutsideProbeAndReceiptOmitsRecognizedText() = runTest {
        val port = Fixture(screen, blank)
        port.onRead = { port.grid = changed { x, _ -> x >= 8 } }
        val read = WorkflowOcrFallback.read(port, screen, listOf(WorkflowOcrProbe(region)), "missing_markers", baseline = blank)
        assertEquals(listOf(line), read.rows)
        val receipt = read.diagnostic(true)
        assertEquals(JsonPrimitive("missing_markers"), receipt["trigger_reason"])
        assertEquals(JsonPrimitive("verified"), receipt["verification"])
        assertEquals(JsonPrimitive("color"), receipt.getValue("probes").jsonArray.single().jsonObject["mode"])
        assertFalse(receipt.toString().contains(line.text))
    }

    @Test fun rejectsChangedWindowOrRegionWithoutReturningText() = runTest {
        val port = Fixture(screen, blank)
        val probes = listOf(WorkflowOcrProbe(region))
        port.onRead = { port.lastObservedWindow++ }
        val wrongWindow = WorkflowOcrFallback.read(port, screen, probes, "search_result_name_not_found")
        assertEquals("window_changed", wrongWindow.status)
        assertEquals("discarded", wrongWindow.samples.single().status)
        assertEquals(emptyList<VisibleTextLine>(), wrongWindow.rows)
        port.onRead = { port.grid = changed { x, y -> x <= 4 && y <= 4 } }
        val moved = WorkflowOcrFallback.read(port, screen, probes, "missing_markers", baseline = blank)
        assertEquals("region_changed", moved.status)
        assertEquals(emptyList<VisibleTextLine>(), moved.rows)
    }

    @Test fun previouslyReadEvidenceCanBeCheckedOutsideTheProbe() = runTest {
        val port = Fixture(screen, blank)
        port.onRead = { port.grid = changed { x, _ -> x >= 8 } }
        val read = WorkflowOcrFallback.read(port, screen, listOf(WorkflowOcrProbe(region)), "search_result_section_unverified",
            baseline = blank, evidenceRegions = listOf(listOf(720, 10, 950, 180)))
        assertEquals("region_changed", read.status)
        assertEquals(emptyList<VisibleTextLine>(), read.rows)
    }

    private fun changed(predicate: (Int, Int) -> Boolean) =
        FrameGrid(12, 12, IntArray(144) { if (predicate(it % 12, it / 12)) 100 else 0 })

    private inner class Fixture(
        private val screen: ScreenSnapshot,
        var grid: FrameGrid,
    ) : CollectionScreenPort by unusedPort() {
        override var lastObservedWindow = 4
        var onRead: () -> Unit = {}

        override suspend fun peek() = screen
        override suspend fun frameGrid() = grid
        override suspend fun readTextRegion(left: Int, top: Int, right: Int, bottom: Int, darkInk: Boolean): List<VisibleTextLine> {
            onRead()
            return listOf(line)
        }

        override suspend fun readWorkflowOcrBatch(screen: ScreenSnapshot, window: Int, probes: List<WorkflowOcrProbe>,
                                                  baseline: FrameGrid?, evidenceRegions: List<List<Int>>) =
            super<CollectionScreenPort>.readWorkflowOcrBatch(screen, window, probes, baseline, evidenceRegions)
    }
}

private fun unusedPort(): CollectionScreenPort = Proxy.newProxyInstance(
    CollectionScreenPort::class.java.classLoader, arrayOf(CollectionScreenPort::class.java),
) { _, method, _ -> error("Unexpected screen call: ${method.name}") } as CollectionScreenPort
