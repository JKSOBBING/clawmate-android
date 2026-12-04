package com.clawmate.platform.gui

import com.wangzan101.mika.core.uistate.VisibleTextLine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class WorkflowArrivalRuleTest {
    private fun parse(value: String) = requireNotNull(WorkflowArrivalRule.from(Json.parseToJsonElement(value).jsonObject))

    private fun row(label: String, x: Int, y: Int) =
        VisibleTextLine(label, listOf(x, y, x + 80, y + 20))

    @Test fun pageNeedsItsHeadingAndBothTabsWithinTheSameRow() {
        val rule = parse("""
            {"arrival":{"all":[
              {"text":"历史记录","region":[0,0,999,150]},
              {"same_row":[{"text":"全部","match":"token"},{"text":"视频","match":"token"}],
               "region":[0,50,999,235],"tolerance":30}
            ]}}
        """.trimIndent())
        val title = row("历史记录", 460, 20)
        val all = row("全部", 24, 90)
        val video = row("视频", 130, 96)
        assertEquals(WorkflowArrivalResult(2, listOf(2)), rule.result(listOf(title, all)))
        assertFalse(rule.result(listOf(title, all, row("视频", 130, 160))).matched)
        assertFalse(rule.result(listOf(title, all, row("观看视频", 130, 96))).matched)
        assertTrue(rule.result(listOf(title, all, video)).matched)
        assertTrue(rule.result(listOf(title, row("全部 视频 直播", 24, 90))).matched)
        assertEquals(WorkflowArrivalResult(2, listOf(1)), rule.result(listOf(row("历史记录", 460, 210), all, video)))
    }

    @Test fun mergedStatusTabsCountAndAnyTextRequiresOnlyOneAlternative() {
        val rule = parse("""
            {"arrival":{"all":[{"same_row":[
              {"text":"全部订单","match":"contains"},
              {"any_text":["待评价","待收货","退款"],"match":"contains"}
            ],"region":[0,0,999,235]}]}}
        """.trimIndent())
        assertTrue(rule.result(listOf(row("全部订单 待收货/使用", 30, 120))).matched)
        assertFalse(rule.result(listOf(row("全部订单", 30, 120), row("退款", 800, 205))).matched)
        assertFalse(rule.result(listOf(row("我的订单", 30, 120), row("待评价", 600, 120))).matched)
    }

    @Test fun centeredMarkerRejectsAResultRowAndDoesNotLeakTheNameIntoDiagnostics() {
        val rule = parse("""
            {"arrival":{"all":[{"text":"私有会话名","region":[210,0,790,105],"center_x":[430,570]}]}}
        """.trimIndent())
        assertFalse(rule.result(listOf(row("私有会话名", 230, 35))).matched)
        assertFalse(rule.result(listOf(row("私有会话名", 440, 94))).matched)
        val proof = rule.result(listOf(row("私 有 会 话 名", 440, 35)))
        assertTrue(proof.matched)
        assertEquals(1, proof.matchedConditions)
        assertEquals("""{"status":"verified","required_conditions":1,"matched_conditions":1,"unmatched_conditions":[]}""",
            proof.diagnostic().toString())
    }

    @Test fun invalidConfiguredRulesCannotFallBackToAnUnconfiguredArrival() {
        assertNull(WorkflowArrivalRule.from(Json.parseToJsonElement("""{"ready_text":"订单"}""").jsonObject))
        for (bad in listOf(
            """{"arrival":null}""",
            """{"arrival":{"all":[]}}""",
            """{"arrival":{"all":[{"text":" "} ]}}""",
            """{"arrival":{"all":[{"text":"订单","region":[0,300,500,200]}]}}""",
            """{"arrival":{"all":[{"text":"订单","center_x":[600,200]}]}}""",
            """{"arrival":{"all":[{"text":"订单","center_x":["200",600]}]}}""",
            """{"arrival":{"all":[{"text":"订单","match":"approximate"}]}}""",
            """{"arrival":{"all":[{"text":"订单","regoin":[0,0,999,999]}]}}""",
            """{"arrival":{"all":[{"same_row":[{"text":"订单"}]}]}}""",
        )) assertThrows(bad, IllegalArgumentException::class.java) { parse(bad) }
    }
}
