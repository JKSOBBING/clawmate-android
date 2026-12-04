package com.clawmate.platform.gui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowEditorValidationTest {
    private fun validate(rule: String, context: String = "{}"): String = workflowValidateEditor("""
        {"context":$context,"steps":[{"id":"loop","type":"loop","steps":[{"id":"if","type":"if",
        "else_steps":[{"id":"verify","type":"gui_task",$rule}]}]}]}
    """.trimIndent())

    private val contact = "\${context.contact_name}"
    private val section = "\${steps.2.output.section}"
    private val mode = "\${context.read_mode}"

    @Test fun deferredContactAndRuntimeHeadingsKeepStaticRulesEditable() {
        val rule = """
            "arrival":{"all":[{"text":"$contact","match":"${'$'}{steps.2.output.match}"}]},
            "search_result":{"text":"$contact","sections":["$section","联系人"],
            "ocr_fallback":[{"region":[0,15,240,300],"mode":"$mode"}]}
        """.trimIndent()
        assertEquals("", validate(rule))
        assertEquals("", validate(rule, """{"contact_name":""}"""))
        assertTrue(validate(rule, """{"read_mode":"unknown"}""").contains("mode"))
        assertTrue(validate(rule.replace("\"$section\",\"联系人\"", "\"$section\",\"$section\"")).contains("重复"))
    }

    @Test fun invalidSameRowAndStaticOcrInsideDynamicRulesBlockSavingWithNestedPath() {
        val both = """
            "arrival":{"all":[{"text":"$contact","same_row":[{"text":"A"},{"text":"B"}]}]},
            "search_result":{"text":"$contact","sections":["$section"]}
        """.trimIndent()
        val error = validate(both)
        assertTrue(error, error.contains("steps[0].steps[0].else_steps[0] arrival"))
        assertTrue(error, error.contains("同排"))
        val inverted = """
            "arrival":{"all":[{"text":"$contact"}]},
            "search_result":{"text":"$contact","sections":["$section"],"ocr_fallback":[{"region":[100,10,90,500]}]}
        """.trimIndent()
        val ocr = validate(inverted)
        assertTrue(ocr, ocr.contains("search_result") && ocr.contains("区域"))
    }

    @Test fun staticContextIsResolvedAndSameTypeRulesRemainStrict() {
        val allowed = """"search_result":{"text":"$contact","sections":["${'$'}{context.group.name}"],"excluded_sections":["联系人"]}"""
        assertTrue(validate(allowed, """{"group":{"name":"联系人"}}""").contains("重复"))
        assertEquals("", validate(allowed, """{"group":{"name":"群聊"}}"""))
        val coordinate = """"arrival":{"all":[{"text":"标题","region":["${'$'}{context.left}",0,30,30]}]}"""
        assertTrue(validate(coordinate, """{"left":1}""").contains("整数"))
    }

    @Test fun workflowStructureAndUnconfiguredLegacyNodesUseTheExistingContract() {
        assertEquals("", workflowValidateEditor("""{"steps":[{"id":"s","type":"gui_task","task_description":"打开应用","future_key":42}]}"""))
        assertTrue(workflowValidateEditor("""{"steps":[{"id":1,"type":"if","then_steps":[{},{}]}]}""")
            .contains("then_steps[0].id"))
    }

    @Test fun stockWorkflowsSaveBeforeAnyRuntimeInputIsProvided() {
        val configs = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "entry/src/main/resources/rawfile/workflows/configs") }.first { it.isDirectory }
        val stock = configs.listFiles().orEmpty().filter { it.extension == "json" }
        assertTrue(stock.isNotEmpty())
        for (file in stock) assertEquals(file.name, "", workflowValidateEditor(file.readText()))
    }
}
