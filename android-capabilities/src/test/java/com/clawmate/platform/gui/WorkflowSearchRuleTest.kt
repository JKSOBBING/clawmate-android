package com.clawmate.platform.gui

import com.wangzan101.mika.core.uistate.VisibleTextLine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowSearchRuleTest {
    private fun configured(value: String) = requireNotNull(
        WorkflowSearchRule.from(Json.parseToJsonElement("""{"search_result":$value}""").jsonObject),
    )

    private fun row(text: String, x: Int, y: Int) = VisibleTextLine(text, listOf(x, y, x + 100, y + 20))

    @Test fun configuredSectionSelectsExactNameAndExcludesSameNameWebResult() {
        val search = configured(
            """{"text":"订单123","sections":["订单"],"excluded_sections":["网络"],"section_region":[0,100,130,800]}""",
        )
        val inOrders = row("订单123", 180, 180)
        val headings = listOf(row("订单", 30, 130), row("网络", 30, 225))
        assertEquals(WorkflowSearchRow.Found(inOrders.bounds, "visible_text", 0),
            search.match(headings + listOf(row("订单1234", 180, 165), inOrders, row("订单123", 180, 280))))
        assertEquals(WorkflowSearchRow.Missing("search_result_section_unverified"),
            search.match(headings + row("订单123", 180, 280)))
    }

    @Test fun aSearchWithoutSectionsRequiresAnExplicitResultRegion() {
        assertThrows(IllegalArgumentException::class.java) { configured("""{"text":"Alice"}""") }
        val search = configured("""{"text":"Alice","label_region":[100,150,999,900]}""")
        val query = row("Alice", 160, 80)
        val result = row("Alice", 180, 225)
        assertEquals(WorkflowSearchRow.Missing("search_result_name_not_found"), search.match(listOf(query)))
        assertEquals(WorkflowSearchRow.Found(result.bounds, "visible_text"), search.match(listOf(query, result)))
    }

    @Test fun disjointExactLabelsAreAmbiguousEvenWhenTheyShareARow() {
        val search = configured("""{"text":"Alice","label_region":[0,150,999,900]}""")
        val result = row("Alice", 180, 225)
        val duplicateOcr = row("Alice", 182, 228)
        assertTrue(search.match(listOf(result, duplicateOcr)) is WorkflowSearchRow.Found)
        assertEquals(WorkflowSearchRow.Missing("search_result_ambiguous"),
            search.match(listOf(result, row("Alice", 530, 225))))
    }

    @Test fun aSectionHeaderCannotBeSelectedAsAResult() {
        val search = configured(
            """{"text":"服务","sections":["联系人"],"excluded_sections":["服务"],"section_region":[0,0,145,900]}""",
        )
        val contacts = row("联系人", 25, 140)
        val service = row("服务", 25, 275)
        assertEquals(WorkflowSearchRow.Missing("search_result_name_not_found"), search.match(listOf(contacts, service)))
        assertTrue(search.match(listOf(contacts, service, row("服务", 180, 185))) is WorkflowSearchRow.Found)
    }

    @Test fun aHeaderCanRestrictWhoMatchesAndHowFarBelowItTheRowMayBe() {
        val search = configured(
            """{"text":"Alice","sections":[{"header":"服务","only_text":"Alice","label_left":[160,350],"max_gap":60}]}""",
        )
        val headers = listOf(row("服务", 25, 140))
        assertTrue(search.match(headers + row("Alice", 160, 181)) is WorkflowSearchRow.Found)
        assertEquals(WorkflowSearchRow.Missing("search_result_section_unverified"),
            search.match(headers + row("Alice", 160, 235)))
        assertEquals(WorkflowSearchRow.Missing("search_result_section_unverified"),
            search.match(headers + row("Alice", 150, 181)))
    }
}
