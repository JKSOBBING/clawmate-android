package com.clawmate.platform.gui

import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.visual.FrameGrid
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbCollectionObservationTest {
    @Test fun arrivalCheckReusesUnchangedFramesAndResumesAfterVisibleChanges() {
        val initial = WorkflowVisualObservation(
            1, ScreenSnapshot("first", "example.app", emptyList(), 100, 100),
            null, FrameGrid(10, 10, IntArray(100)), emptyList(), 1L,
        )
        val frames = CollectionArrivalFrames()
        assertTrue(frames.shouldInspect(initial))
        assertFalse(frames.shouldInspect(initial.copy(capturedAtNanos = 2L)))

        val search = initial.copy(window = 2, capturedAtNanos = 3L)
        val searchBox = listOf(60, 20, 920, 180)
        frames.recordTap(searchBox)
        assertTrue(frames.shouldInspect(search))
        assertFalse(frames.shouldInspect(search.copy(capturedAtNanos = 4L)))

        frames.recordTap(searchBox)
        assertTrue(frames.shouldInspect(search.copy(capturedAtNanos = 5L)))
        frames.recordTap(searchBox)
        assertFalse(frames.shouldInspect(search.copy(capturedAtNanos = 6L)))

        val changed = search.copy(grid = FrameGrid(10, 10, IntArray(100) { 128 }), capturedAtNanos = 7L)
        assertTrue(frames.shouldInspect(changed))
        frames.recordTap(searchBox)
        assertTrue(frames.shouldInspect(changed.copy(capturedAtNanos = 8L)))
        frames.invalidate()
        assertTrue(frames.shouldInspect(changed.copy(capturedAtNanos = 9L)))
    }

    @Test fun matchesDoNotAcceptQuotedBooleans() {
        assertThrows(IllegalStateException::class.java) {
            parseCollectionObservation("""{"matches":"true","items":[],"end":false}""")
        }
    }

    @Test fun rejectsLinesWhenDeciderDoesNotConfirmThePage() {
        val result = parseCollectionObservation("""{
            "matches":false,"items":[{"text":"另一个会话的文字","date":"今天","rank":1}],"end":false
        }""")
        assertFalse(result.matches)
        assertTrue(result.entries.isEmpty())
    }

    @Test fun preservesVisibleEvidenceWithoutInventingRanks() {
        val result = parseCollectionObservation("""{
            "matches":true,"items":[{"text":" 可见标题 ","date":"今天 12:18","rank":1,"heat":"100万"},
            {"text":"无排名标题","rank":58},{"text":"可见标题","date":"今天 12:18","rank":1,"heat":"100万"}],"end":true
        }""")
        assertTrue(result.end)
        assertEquals(listOf(CollectionEntry("可见标题", "今天 12:18", 1, "100万"),
            CollectionEntry("无排名标题", "", null, "")), result.entries)
    }

    @Test fun readsRankedEntriesFromTheDeciderEnvelope() {
        val result = parseCollectionObservation("""{
            "action":"done","parameters":{"matches":true,"records":[{"title":"热搜标题","position":3,"heat":123}]}
        }""")
        assertEquals(listOf(CollectionEntry("热搜标题", "", 3, "123")), result.entries)
    }

    @Test fun unmatchedPageMayOmitItemsButMatchedPageMustSupplyThem() {
        assertFalse(parseCollectionObservation("""{"matches":false}""").matches)
        assertThrows(IllegalStateException::class.java) { parseCollectionObservation("""{"matches":true}""") }
    }

    @Test fun retainsOnlyRequestedTypedScalarsIncludingNestedFields() {
        val fields = CollectionFields.parse(Json.parseToJsonElement("""{
            "编号":{"type":"integer"},"名称":{"type":"string"},"完整":{"type":"boolean"},"金额":{"type":"number"}
        }"""))
        val result = parseCollectionObservation("""{
            "matches":true,"items":[{"text":"测试条目","fields":{"编号":"3","名称":"示例","完整":true,"金额":9.5,"多余":"丢弃"}},
            {"text":"不完整","fields":{"编号":"2.5","完整":"否定","金额":"看不清"}}],"end":true
        }""", fields)
        assertEquals(mapOf("编号" to JsonPrimitive(3), "名称" to JsonPrimitive("示例"), "完整" to JsonPrimitive(true),
            "金额" to JsonPrimitive(9.5)), result.entries[0].fields)
        assertTrue(result.entries[1].fields.isEmpty())
    }

    @Test fun rejectsUnsupportedFieldSchema() {
        assertThrows(IllegalArgumentException::class.java) {
            CollectionFields.parse(Json.parseToJsonElement("""{"标题":{"type":"array"}}"""))
        }
    }
}
