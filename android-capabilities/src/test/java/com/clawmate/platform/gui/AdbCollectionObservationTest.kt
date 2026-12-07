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

    @Test fun actionFirstArrivalCheckWaitsForAnAppliedAction() {
        val initial = WorkflowVisualObservation(
            1, ScreenSnapshot("initial", "example.app", emptyList(), 100, 100),
            null, FrameGrid(10, 10, IntArray(100)), emptyList(), 1L,
        )
        val frames = CollectionArrivalFrames(checkBeforeAction = false)
        assertFalse(frames.shouldInspect(initial))
        assertFalse(frames.shouldInspect(initial.copy(capturedAtNanos = 2L)))

        frames.recordTap(listOf(10, 20, 80, 90))
        frames.recordAction()
        assertTrue(frames.shouldInspect(initial.copy(capturedAtNanos = 3L)))
        assertFalse(frames.shouldInspect(initial.copy(capturedAtNanos = 4L)))
    }

    @Test fun bundledArrivalMarkersRequireTheExactNavigationAndItsApp() {
        val bili = defaultCollectionArrivalMarker("tv.danmaku.bili", "请打开「我的 → 历史记录」。")
        assertTrue(bili.contains("同一排") && bili.contains("全部") && bili.contains("视频"))
        assertTrue(defaultCollectionArrivalMarker("tv.danmaku.bili", "进入个人中心，打开历史记录页面，查看浏览记录")
            .contains("历史记录"))
        assertTrue(defaultCollectionArrivalMarker("com.xingin.xhs", "请打开「我 → 浏览记录」。").contains("无浏览记录"))
        assertTrue(defaultCollectionArrivalMarker("ctrip.android.view", "请打开「我的 → 待付款 → 全部」。").contains("已选中"))
        assertEquals("", defaultCollectionArrivalMarker("com.xingin.xhs", "请打开「我的 → 历史记录」。"))
        assertEquals("", defaultCollectionArrivalMarker("com.xingin.xhs", "搜索公开笔记并阅读浏览记录"))
        assertEquals("", defaultCollectionArrivalMarker("ctrip.android.view", "打开待付款订单，查看支付方式"))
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

    @Test fun ranksAlreadyReadRowsForHistoryWithoutTreatingPinnedTopicsAsRanked() {
        val fields = CollectionFields.parse(Json.parseToJsonElement("""{
            "rank":{"type":"integer"},"title":{"type":"string"},"heat":{"type":"string"}
        }"""))
        val board = RankedCollectionRows(50, 2)
        val page = parseCollectionObservation("""{
            "matches":true,"items":[{"text":"置顶条目"},{"text":"第 2 名：第二个标题"},
            {"text":"第一个条目","fields":{"rank":1,"title":"第一个标题","heat":"100万"}}]
        }""", fields)
        assertTrue(board.append(page.entries))
        assertTrue(board.finished)
        val record = board.record(GuiCollection("com.sina.weibo", "微博", 0L, emptyList(), false), 1)
        assertTrue(record.partial)
        assertEquals(listOf("第一个标题", "第二个标题"), record.weibo?.entries?.map(WeiboTopic::title))
        assertEquals(listOf(1, 2), record.weibo?.entries?.map(WeiboTopic::rank))
        assertEquals("第一个标题", record.items.first().text("title"))
    }

    @Test fun unmatchedPageMayOmitItemsButMatchedPageMustSupplyThem() {
        assertFalse(parseCollectionObservation("""{"matches":false}""").matches)
        assertThrows(IllegalStateException::class.java) { parseCollectionObservation("""{"matches":true}""") }
    }

    @Test fun conditionCanUseRankEvidenceFromTheSameRead() {
        val page = """{
            "matches":true,"items":[{"title":"榜尾条目","rank":50}],"end":true,
            "condition_decision":{"state":"matched","reason":"可见榜单第 50 名","matched_rank":50}
        }"""
        val result = parseCollectionObservation(page, expectCondition = true)
        assertEquals(50, result.conditionMatchedRank)
        assertEquals("matched", result.conditionWithVerifiedRank(setOf(49, 50))?.state)
        assertEquals("unknown", result.conditionWithVerifiedRank(setOf(49))?.state)
        assertEquals(null, parseCollectionObservation(page).conditionDecision)
    }

    @Test fun omittedMalformedOrUnverifiedConditionResultsAreUnknown() {
        val result = parseCollectionObservation("""{"matches":true,"items":[],"end":true}""", expectCondition = true)
        assertTrue(result.end)
        assertEquals("unknown", result.conditionDecision?.state)
        val mismatched = parseCollectionObservation("""{
            "matches":false,"condition_decision":{"state":"matched","reason":"当前页有榜尾"}
        }""", expectCondition = true)
        assertEquals("unknown", mismatched.conditionDecision?.state)
        assertEquals("unknown", parseCollectionConditionDecision("""{"state":true,"reason":"可见"}""").state)
        assertEquals("unknown", parseCollectionConditionDecision("""{"state":"matched","reason":""}""").state)
        assertEquals("not_matched", parseCollectionConditionDecision("""{"state":"not_matched","reason":"仅见第 10 至 20 名"}""").state)
    }

    @Test fun requestedRankMustBePresentEvenIfDeciderSaysAnotherRankMatches() {
        val requestedRank = readConditionExpectedRank("已读到微博实时热搜主榜上明确标为第 50 名的条目。")
        val page = parseCollectionObservation("""{
            "matches":true,"items":[{"title":"可见条目","rank":43}],"end":false,
            "condition_decision":{"matched":true,"reason":"看到第 43 名","matched_rank":43}
        }""", expectCondition = true)
        assertEquals(50, requestedRank)
        assertEquals("not_matched", page.conditionWithVerifiedRank(setOf(43), requestedRank)?.state)
        assertEquals("matched", page.conditionWithVerifiedRank(setOf(43, 50), requestedRank)?.state)
        assertEquals(null, readConditionExpectedRank("累计读到 50 条"))
        assertEquals(null, readConditionExpectedRank("看到第 43 名或第 50 名"))
    }

    @Test fun tinyCombinedConditionSchemaKeepsAllExtractedRows() {
        val page = parseCollectionObservation("""{
            "matches":true,"items":[{"title":"倒数第二条","rank":49},{"title":"榜尾条目","rank":50}],"end":true,
            "condition_decision":{"matched":true,"reason":"已看到第 50 名","matched_rank":50}
        }""", expectCondition = true)
        assertEquals(listOf(49, 50), page.entries.map(CollectionEntry::rank))
        assertEquals("matched", page.conditionWithVerifiedRank(setOf(49, 50))?.state)
        assertEquals("not_matched", parseCollectionConditionDecision("""{"matched":false,"reason":"仅见第 20 名"}""").state)
        assertEquals("unknown", parseCollectionConditionDecision("""{"matched":"true","reason":"并非真正的布尔值"}""").state)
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
