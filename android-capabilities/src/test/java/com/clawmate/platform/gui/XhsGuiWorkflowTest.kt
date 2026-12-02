package com.clawmate.platform.gui

import com.clawmate.app.task.json.WorkflowJsonParser
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class XhsGuiWorkflowTest {
    @Test fun theStockGraphUsesItsActualStepsAndEditedGraphsKeepTheirOwnExecution() {
        val path = "entry/src/main/resources/rawfile/workflows/configs/default_xhs_public_notes.json"
        val raw = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, path) }.first { it.isFile }.readText()
        val stock = WorkflowJsonParser.parseOrDefault(raw)
        assertTrue(XhsGuiWorkflow.matches(stock))
        val plan = XhsGuiWorkflow.plan(stock)
        assertEquals(stock.steps.first(), plan.open)
        assertEquals(stock.steps.last(), plan.collect)
        assertEquals("上海城市漫步", plan.keyword)
        assertEquals("全部", plan.category)
        assertEquals(XhsGuiWorkflow.DEFAULT_PROMPT, plan.prompt)
        val custom = raw.replace("上海城市漫步", "苏州园林").replace("全部", "综合结果").replace(XhsGuiWorkflow.DEFAULT_PROMPT, "只读取当前页")
        val configured = XhsGuiWorkflow.plan(WorkflowJsonParser.parseOrDefault(custom))
        assertEquals("苏州园林", configured.keyword)
        assertEquals("综合结果", configured.category)
        assertEquals("只读取当前页", configured.prompt)
        for (edited in listOf(raw.replace("打开小红书", "打开微信"), raw.replace("搜索「", "打开「"),
            raw.replace("\"stop\"", "\"continue\""), raw.replace("\"context\":", "\"defaults\":{},\"context\":"),
            raw.replace("\"id\": 2", "\"max_steps\":1,\"id\": 2"))) {
            assertFalse(XhsGuiWorkflow.matches(WorkflowJsonParser.parseOrDefault(edited)))
        }
        assertFalse(XhsGuiWorkflow.matches(stock.copy(steps = stock.steps.reversed())))
        assertFalse(XhsGuiWorkflow.matches(stock.copy(steps = stock.steps + stock.steps.last())))
        assertThrows(IllegalArgumentException::class.java) {
            XhsGuiWorkflow.plan(WorkflowJsonParser.parseOrDefault(raw.replace("上海城市漫步", " ")))
        }
    }

    @Test fun restrictsNodeToExplicitPublicSearchParameters() {
        fun validate(extra: String = "") = XhsGuiWorkflow.validate(WorkflowJsonParser.parseOrDefault(
            """{"steps":[{"id":1,"type":"android_accessibility","action":"xhs_public_notes","text":"城市漫步","task_description":"先读取再翻页"$extra}]}""",
        ).steps)
        assertEquals("城市漫步" to "先读取再翻页", validate())
        assertEquals(validate(), validate(""","target_text":"综合笔记""""))
        assertThrows(IllegalArgumentException::class.java) { validate(""","target_text":123""") }
        assertFalse(XhsGuiWorkflow.isPublicTab("用户"))
        assertThrows(IllegalArgumentException::class.java) { validate(""","package_name":"com.example.other"""") }
    }

    @Test fun modelOnlyReceivesAvailableActionsAndCannotSupplyActionArguments() {
        val actions = setOf("read_visible", "scroll_forward")
        val request = XhsGuiWorkflow.request("先读当前页", actions, 0, 0)
        assertEquals("", request.image)
        assertFalse(request.question.contains("\"finish\""))
        assertEquals("scroll_forward", XhsGuiWorkflow.choice("""{"action":"scroll_forward"}""", actions))
        assertThrows(IllegalArgumentException::class.java) { XhsGuiWorkflow.choice("""{"action":"finish"}""", actions) }
        assertThrows(IllegalArgumentException::class.java) { XhsGuiWorkflow.choice("""{"action":"read_visible","x":20}""", actions) }
    }
}
