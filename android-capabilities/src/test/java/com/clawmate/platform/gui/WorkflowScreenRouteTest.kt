package com.clawmate.platform.gui

import com.clawmate.app.task.json.WorkflowJsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class WorkflowScreenRouteTest {
    private fun assertRoute(expected: WorkflowScreenRoute, raw: String, review: Boolean = false, direct: Boolean = false) {
        val definition = (WorkflowJsonParser.parse(raw) as WorkflowJsonParser.Result.Ok).definition
        assertEquals(expected, workflowScreenRoute(definition, review, direct))
        assertEquals(expected == WorkflowScreenRoute.SPECIALIZED, workflowRequiresAccessibility(raw, review, direct))
    }

    @Test fun ordinaryGuiNavigationAndCaptureUseAdbUnlessReviewNeedsItsReader() {
        val graph = """{"steps":[
            {"id":1,"type":"gui_task","task_description":"打开设置"},
            {"id":2,"type":"gui_task","task_description":"进入蓝牙页面","ready_text":"蓝牙"},
            {"id":3,"type":"gui_action","action":"screenshot"}
        ]}"""
        assertRoute(WorkflowScreenRoute.ADB, graph)
        assertRoute(WorkflowScreenRoute.SPECIALIZED, graph, review = true)
    }

    @Test fun resourceMarkersInEitherConditionalBranchInsideALoopNeedTheSpecializedReader() {
        val marker = """{"id":1,"type":"gui_task","task_description":"进入订单","ready_resource_id":"app:id/orders"}"""
        for (branch in listOf("then_steps", "else_steps")) {
            val graph = """{"steps":[{"id":1,"type":"loop","times":2,"steps":[
                {"id":1,"type":"if","condition":{"left":"yes","operator":"==","right":"yes"},"$branch":[$marker]}
            ]}]}"""
            assertRoute(WorkflowScreenRoute.SPECIALIZED, graph)
        }
    }

    @Test fun stockWechatReviewUsesAdbOnlyWithDirectApprovalAndMatchingConversationSteps() {
        val graph = """{"context":{"contact_name":"测试联系人"},"steps":[
            {"id":1,"type":"gui_task","task_description":"打开微信"},
            {"id":2,"type":"gui_task","task_description":"搜索${'$'}{context.contact_name}，进入聊天界面"}
        ]}"""
        assertRoute(WorkflowScreenRoute.ADB, graph, review = true, direct = true)
        assertRoute(WorkflowScreenRoute.SPECIALIZED, graph, review = true)
        assertRoute(WorkflowScreenRoute.SPECIALIZED, graph.replace("进入聊天界面", "查看搜索结果"), review = true, direct = true)
        assertThrows(IllegalArgumentException::class.java) {
            workflowRequiresAccessibility(graph.replace("测试联系人", ""), review = true, directChat = true)
        }
    }

    @Test fun onlyTheSupportedBiliAccountHistoryGraphUsesTheVisualAccountReader() {
        val graph = """{"steps":[
            {"id":1,"type":"android_accessibility","action":"collection_open_app","package_name":"tv.danmaku.bili","task_description":"我的 → 历史记录"},
            {"id":2,"type":"android_accessibility","action":"collection_read_pages","page_limit":3,"direction":"up"},
            {"id":3,"type":"android_accessibility","action":"collection_preview"}
        ]}"""
        assertRoute(WorkflowScreenRoute.ADB, graph)
        assertRoute(WorkflowScreenRoute.SPECIALIZED, graph, review = true)
        assertRoute(WorkflowScreenRoute.SPECIALIZED, graph.replace("我的 → 历史记录", "我的 → 我的收藏"))
        assertRoute(WorkflowScreenRoute.SPECIALIZED, graph.replace("tv.danmaku.bili", "example.other"))
    }

    @Test fun malformedAndOversizedConfigurationsCannotChooseAPermissionMode() {
        for (raw in listOf("[]", "x".repeat(256_001))) {
            assertThrows(IllegalArgumentException::class.java) {
                workflowRequiresAccessibility(raw, review = false, directChat = false)
            }
        }
    }
}
