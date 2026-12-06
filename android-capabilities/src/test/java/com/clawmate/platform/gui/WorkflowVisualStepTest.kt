package com.clawmate.platform.gui

import com.clawmate.app.task.runner.WorkflowStepDiagnosticException
import com.wangzan101.mika.core.action.ActionExecutor
import com.wangzan101.mika.core.action.ActionRecorder
import com.wangzan101.mika.core.action.Origin
import com.wangzan101.mika.core.action.execution
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.cap.phone.PHONE
import com.wangzan101.mika.core.guard.OperationGuards
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.record.RunSink
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.Verification
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.math.roundToInt
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.VisibleTextLine
import com.wangzan101.mika.core.visual.FrameGrid
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class WorkflowVisualStepTest {
    private val screen = ScreenSnapshot("adb-1", "test.app", emptyList(), 1080, 1920)
    private val orders = VisibleTextLine("订单记录", listOf(140, 200, 370, 255))
    private val delete = VisibleTextLine("删除", listOf(720, 200, 880, 255))
    private val frame = FrameGrid(2, 2, intArrayOf(30, 30, 30, 30))

    private fun proposal(label: String, left: Int, right: Int) = buildJsonObject {
        put("target_element", label)
        put("bbox", buildJsonArray { add(left); add(198); add(right); add(255) })
    }

    @Test fun ordinaryTapUsesTheProposedCenterWithoutIgnoringSensitiveTextAtThatPoint() {
        val step = WorkflowVisualStep("进入订单记录", "")
        val rows = listOf(orders, delete)
        val field = step.field("click", proposal("订单记录", 100, 360), 1, screen, rows)
        assertTrue(field.ordinaryClick)
        assertTrue(field.ocrMatched)
        assertEquals(230, field.x)
        assertEquals(226, field.y)
        val hiddenTarget = step.field("click", buildJsonObject {
            put("target_element", "普通按钮")
            put("coords", buildJsonArray { add(510); add(520) })
        }, 1, screen, rows)
        assertTrue(hiddenTarget.ordinaryClick)
        assertFalse(hiddenTarget.ocrMatched)
        assertEquals(510, hiddenTarget.x)
        val sameRow = step.field("click", proposal("普通按钮", 435, 585), 1, screen, rows)
        assertEquals(510, sameRow.x)
        assertFalse(sameRow.ocrMatched)
        val broadBox = step.field("click", proposal("订单记录", 0, 999), 1, screen, rows)
        assertEquals(499, broadBox.x)
        assertFalse(broadBox.ocrMatched)
        val target = assertThrows(WorkflowVisualBlocked::class.java) {
            step.field("click", proposal("订单记录", 700, 890), 1, screen, rows)
        }
        assertEquals("target_point_ocr", target.evidenceSource)
        assertEquals("delete", target.riskAction)
        val nearby = assertThrows(WorkflowVisualBlocked::class.java) {
            step.field("click", proposal("普通按钮", 691, 735), 1, screen, rows)
        }
        assertEquals("near_target_point_ocr", nearby.evidenceSource)
        val declared = assertThrows(WorkflowVisualBlocked::class.java) {
            step.field("click", proposal("删除", 435, 585), 1, screen, rows)
        }
        assertEquals("proposed_target", declared.evidenceSource)
    }

    @Test fun aWideControlStillBlocksWhenItsMatchedLabelIsOffCenter() {
        val step = WorkflowVisualStep("进入订单记录", "")
        val failure = assertThrows(WorkflowVisualBlocked::class.java) {
            step.field("click", proposal("The 'Delete' button", 450, 890), 1, screen, listOf(delete.copy(text = "Delete")))
        }
        assertEquals("matched_target", failure.evidenceSource)
        assertEquals("delete", failure.riskAction)
    }

    @Test fun aButtonBoxWithOnlyOneSensitiveLabelBlocksEvenWhenTheProposalIsGeneric() {
        val step = WorkflowVisualStep("进入订单记录", "")
        val failure = assertThrows(WorkflowVisualBlocked::class.java) {
            step.field("click", proposal("普通按钮", 530, 880), 1, screen, listOf(delete))
        }
        assertEquals("unique_label_in_target_box", failure.evidenceSource)
        val broad = step.field("click", proposal("普通按钮", 0, 999), 1, screen, listOf(delete))
        assertFalse(broad.ocrMatched)
    }

    @Test fun blockedControlReceiptRecordsTheEvidenceWithoutTheOcrLine() = runTest {
        val native = PixelScreen(delete)
        val navigation = WorkflowVisualNavigation(native, { native.observation() },
            WorkflowVisualStep("进入订单记录", ""), RunSink.NONE)
        val failure = try {
            navigation.run(1, false, {}) { _, _ ->
                WorkflowDecider.Proposal(buildJsonObject {
                    put("action", "click")
                    put("parameters", proposal("普通按钮", 700, 890))
                }, screen.width, screen.height)
            }
            error("敏感点击不得执行")
        } catch (failure: WorkflowStepDiagnosticException) {
            failure
        }

        assertTrue(failure.needsUser)
        assertTrue(native.taps.isEmpty())
        val event = failure.diagnostics.getValue("events").jsonArray.last().jsonObject
        assertEquals(JsonPrimitive("control_needs_user"), event["code"])
        assertEquals(JsonPrimitive("resolve_control"), event["phase"])
        assertEquals(JsonPrimitive("target_point_ocr"), event["evidence_source"])
        assertEquals(JsonPrimitive("delete"), event["risk_action"])
        assertFalse(failure.diagnostics.toString().contains(delete.text))
    }


    @Test fun descriptiveEnglishAndChineseLabelsCanStillMatchLocalOcr() {
        val step = WorkflowVisualStep("Tap INCREMENT FIXTURE once. Verify the counter reads Count: 1.", "Count: 1")
        val count = VisibleTextLine("Count:0", listOf(440, 120, 550, 155))
        val button = VisibleTextLine("INCREMENTFIX TURE", listOf(360, 210, 645, 238))
        val rows = listOf(count, button)
        for (label in listOf("Increment Fixture", "The 'Increment Fixture' button", "Button labeled INCREMENT FIXTURE",
                             "the counter increment button", "增加计数的按钮")) {
            val field = step.field("click", proposal(label, 0, 999), 7, screen, rows)
            assertTrue(label, field.ocrMatched)
            assertEquals(499, field.x)
        }
        val next = VisibleTextLine("Count：1", count.bounds)
        step.observe(7, frame, rows)
        assertNull(step.arrival(rows))
        step.acted("click", null, frame, 7, rows)
        step.observe(7, frame, listOf(next, button))
        assertEquals(next.text, step.arrival(listOf(next, button)))

        val initial = WorkflowVisualStep("Tap INCREMENT FIXTURE once", "Count: 1")
        initial.observe(7, frame, listOf(next, button))
        assertNull(initial.arrival(listOf(next, button)))
        initial.acted("click", null, frame, 7, listOf(next, button))
        initial.observe(7, frame, listOf(next, button))
        assertNull(initial.arrival(listOf(next, button)))
    }

    @Test fun inputStillRejectsAmbiguousOrMisplacedOcrTargets() {
        val step = WorkflowVisualStep("Tap INCREMENT FIXTURE once.", "")
        val button = VisibleTextLine("INCREMENT FIXTURE", listOf(365, 210, 640, 240))
        val adjacent = VisibleTextLine("DECREMENT FIXTURE", listOf(655, 210, 910, 240))
        val rows = listOf(button, adjacent)
        fun rejected(params: JsonObject, evidence: List<VisibleTextLine>) {
            val failure = assertThrows(WorkflowControlProblem::class.java) {
                step.field("click_input", params, 3, screen, evidence)
            }
            assertEquals("ocr_match_failed", failure.code)
        }
        rejected(proposal("Increment Fixture", 0, 999), rows)
        rejected(proposal("Increment Fixture", 0, 999), listOf(button, adjacent.copy(text = button.text)))
        rejected(proposal("Increment Fixture", 635, 925), rows)
        rejected(proposal("the Decrement Fixture button", 360, 645), rows)
        val send = VisibleTextLine("S E ND", button.bounds)
        assertThrows(WorkflowVisualBlocked::class.java) {
            step.field("click", proposal("普通按钮", 360, 645), 3, screen, listOf(send))
        }
    }

    @Test fun completionRequiresActualPageEvidenceAndEffectForAnExplicitAction() {
        val step = WorkflowVisualStep("点击订单记录", "订单明细")
        val heading = listOf(VisibleTextLine("订单明细", listOf(350, 10, 650, 100)))
        assertThrows(IllegalStateException::class.java) { step.completion("订单明细", heading) }
        step.acted("click", null, frame, 1, listOf(orders))
        step.observe(2, frame, heading)
        assertEquals("订单明细", step.completion("irrelevant model claim", heading))
        assertThrows(IllegalArgumentException::class.java) { step.completion("订单明细", listOf(orders)) }

        val read = WorkflowVisualStep("查看当前订单", "")
        assertEquals("订单记录", read.completion("订单记录", listOf(orders)))
        assertThrows(IllegalArgumentException::class.java) { read.completion("任务完成", listOf(orders)) }
        assertThrows(IllegalArgumentException::class.java) { read.completion("订单记录", listOf(orders, orders)) }
    }

    @Test fun realExecutorResolvesTheOcrTargetAndClicksTheBoundWindowOnce() = runBlocking {
        val step = WorkflowVisualStep("Tap INCREMENT FIXTURE once", "Count: 1")
        val button = VisibleTextLine("INCREMENT FIXTURE", listOf(320, 200, 680, 254))
        val native = PixelScreen(button).apply {
            croppedText = listOf(button.copy(text = "INCREMENT"), button.copy(text = "FIXTURE"))
        }
        val port = ObservedWorkflowActions(native, step) { native.observation() }
        val tools = toolDispatcher(port, allowedToolNames = setOf("phone_tap")).apply { expand(PHONE) }
        val executor = ActionExecutor(tools, OperationGuards(), null, gate = { native.checkAppAccess() },
            recorder = ActionRecorder(RunSink.NONE))

        val initial = native.snapshot()
        assertTrue(initial.elements.isEmpty())
        val params = proposal("Increment fixture button", 0, 999)
        val field = step.field("click", params, 7, initial, native.readVisibleText())
        val (tool, args) = step.action("click", params, field)
        assertNull(port.bind(native.observation(), field))
        val result = executor.run(Part.ToolCall("click-1", tool, args.toString()), Origin.Model(1)).execution().content
        assertEquals(result.toString(), JsonPrimitive(true), result["ok"])
        assertEquals(listOf((field.x * (screen.width - 1) / 999.0).roundToInt() to
            (field.y * (screen.height - 1) / 999.0).roundToInt()), native.taps)
        assertEquals("Count: 1", native.readVisibleText().first().text)

        // A subsequent action cannot borrow the preceding call's verified target.
        val repeated = executor.run(Part.ToolCall("click-2", tool, args.toString()), Origin.Model(2)).execution().content
        assertEquals(JsonPrimitive(false), repeated["ok"])
        assertEquals(1, native.taps.size)
    }

    @Test fun realExecutorRefusesANewlySensitiveTargetEvenIfTheGridHasNotChanged() = runBlocking {
        val step = WorkflowVisualStep("Tap INCREMENT FIXTURE once", "")
        val button = VisibleTextLine("INCREMENT FIXTURE", listOf(320, 200, 680, 254))
        val native = PixelScreen(button)
        val port = ObservedWorkflowActions(native, step) { native.observation() }
        val executor = ActionExecutor(toolDispatcher(port, allowedToolNames = setOf("phone_tap")).apply { expand(PHONE) },
            OperationGuards(), null, gate = { native.checkAppAccess() }, recorder = ActionRecorder(RunSink.NONE))
        val initial = native.snapshot()
        val params = proposal("INCREMENT FIXTURE", 0, 999)
        val field = step.field("click", params, 7, initial, native.readVisibleText())
        assertNull(port.bind(native.observation(), field))
        native.button = button.copy(text = "DELETE")
        val (tool, args) = step.action("click", params, field)
        val result = executor.run(Part.ToolCall("stale", tool, args.toString()), Origin.Model(1)).execution().content
        assertEquals(JsonPrimitive(false), result["ok"])
        assertEquals("control_needs_user", port.blockedBeforeInput?.code)
        assertEquals("target_point_ocr", port.blockedBeforeInput?.evidenceSource)
        assertTrue(native.taps.isEmpty())
    }

    @Test fun ordinaryClickCanDispatchWhenAnUnrelatedSensitiveLabelAppearsOnTheSameRow() = runTest {
        val native = PixelScreen(orders)
        val step = WorkflowVisualStep("进入订单记录", "")
        val actions = ObservedWorkflowActions(native, step) { native.observation() }
        val before = native.observation()
        val field = step.field("click", proposal("普通按钮", 435, 585), before.window, screen, before.rows)
        assertNull(actions.bind(before, field))
        native.additionalRows = listOf(delete)
        val x = (field.x * (screen.width - 1) / 999.0).roundToInt()
        val y = (field.y * (screen.height - 1) / 999.0).roundToInt()

        assertTrue(actions.tapXY(x, y) is ActionResult.Ok)
        assertEquals(listOf(x to y), native.taps)
    }

    @Test fun dispatchRejectsAPopupThatAppearsAfterTheOrdinaryClickWasBound() = runBlocking {
        val button = VisibleTextLine("INCREMENT FIXTURE", listOf(320, 200, 680, 254))
        val native = PixelScreen(button)
        val step = WorkflowVisualStep("Tap INCREMENT FIXTURE", "")
        val port = ObservedWorkflowActions(native, step) { native.observation() }
        val params = proposal("Increment fixture", 0, 999)
        val field = step.field("click", params, 7, screen, native.readVisibleText())
        fun px(n: Int, size: Int) = (n * (size - 1) / 999.0).roundToInt()
        val x = px(field.x, screen.width)
        val y = px(field.y, screen.height)
        assertEquals(ActionResult.Failed("stale_snapshot_no_bound_target"), port.tapXY(x, y))
        assertNull(port.bind(native.observation(), field))
        assertTrue(port.peek().elements.isNotEmpty())
        native.additionalRows = listOf(
            VisibleTextLine("版本更新", listOf(350, 330, 650, 380)),
            VisibleTextLine("有新版本可用", listOf(260, 410, 740, 455)),
            VisibleTextLine("稍后", listOf(365, 520, 635, 590)),
        )
        assertEquals(ActionResult.Failed("stale_snapshot_dispatch_popup_appeared"), port.tapXY(x, y))
        assertTrue(native.taps.isEmpty())
    }

    @Test fun cancelledSecondPeekKeepsTheBoundEvidenceAndNeverRepeatsOcr() = runBlocking {
        val button = VisibleTextLine("INCREMENT FIXTURE", listOf(320, 200, 680, 254))
        val native = PixelScreen(button)
        val step = WorkflowVisualStep("Tap INCREMENT FIXTURE", "")
        val port = ObservedWorkflowActions(native, step) { native.observation() }
        val field = step.field("click", proposal("INCREMENT FIXTURE", 0, 999), 7, screen, native.readVisibleText())
        assertNull(port.bind(native.observation(), field))
        val readsAtBind = native.ocrReads
        assertTrue(port.peek().elements.any { it.name == button.text })
        native.nextPeek = { awaitCancellation() }
        val probe = launch(start = CoroutineStart.UNDISPATCHED) { port.peek() }
        assertTrue(probe.isActive)
        probe.cancelAndJoin()

        val x = (field.x * (screen.width - 1) / 999.0).roundToInt()
        val y = (field.y * (screen.height - 1) / 999.0).roundToInt()
        assertEquals(readsAtBind, native.ocrReads)
        assertTrue(port.tapXY(x, y) is ActionResult.Ok)
        assertEquals(readsAtBind + 1, native.ocrReads)
        assertEquals(listOf(x to y), native.taps)
        assertEquals(ActionResult.Failed("stale_snapshot_no_bound_target"), port.tapXY(x, y))
    }

    @Test fun ordinaryClickStillRejectsAChangedWindow() = runBlocking {
        val button = VisibleTextLine("INCREMENT FIXTURE", listOf(320, 200, 680, 254))
        val native = PixelScreen(button)
        val step = WorkflowVisualStep("Tap INCREMENT FIXTURE", "")
        val port = ObservedWorkflowActions(native, step) { native.observation() }
        val field = step.field("click", proposal("INCREMENT FIXTURE", 0, 999), 7, screen, native.readVisibleText())
        val x = (field.x * (screen.width - 1) / 999.0).roundToInt()
        val y = (field.y * (screen.height - 1) / 999.0).roundToInt()
        assertNull(port.bind(native.observation(), field))
        native.lastObservedWindow = 8
        assertTrue(port.peek().elements.isEmpty())
        native.lastObservedWindow = 7
        assertEquals(ActionResult.Failed("stale_snapshot_guard_window_changed"), port.tapXY(x, y))
        assertTrue(native.taps.isEmpty())
    }

    @Test fun ordinaryClickCanDispatchInTheSameWindowDespiteLargePixelChanges() = runTest {
        val button = VisibleTextLine("我的", listOf(775, 900, 865, 945))
        val native = PixelScreen(button)
        val step = WorkflowVisualStep("点击我的", "")
        val actions = ObservedWorkflowActions(native, step) { native.observation() }
        val before = native.observation()
        val field = step.field("click", buildJsonObject {
            put("target_element", button.text)
            put("bbox", buildJsonArray { button.bounds.forEach { add(it) } })
        }, 7, screen, before.rows)
        val x = (field.x * (screen.width - 1) / 999.0).roundToInt()
        val y = (field.y * (screen.height - 1) / 999.0).roundToInt()

        assertNull(actions.bind(before, field))
        native.pageLabel = "新一轮轮播文案"
        native.grid = FrameGrid(2, 2, intArrayOf(120, 190, 160, 210))
        assertTrue(actions.tapXY(x, y) is ActionResult.Ok)
        assertEquals(listOf(x to y), native.taps)
    }

    @Test fun inputStillRejectsChangesInTheTargetRegionBeforeDispatch() = runTest {
        val input = VisibleTextLine("搜索联系人", listOf(320, 200, 680, 254))
        val native = PixelScreen(input)
        val step = WorkflowVisualStep("输入联系人", "")
        val actions = ObservedWorkflowActions(native, step) { native.observation() }
        val before = native.observation()
        val field = step.field("click_input", proposal(input.text, 330, 650), 7, screen, before.rows)
        val x = (field.x * (screen.width - 1) / 999.0).roundToInt()
        val y = (field.y * (screen.height - 1) / 999.0).roundToInt()

        assertFalse(field.ordinaryClick)
        assertNull(actions.bind(before, field))
        native.grid = FrameGrid(2, 2, intArrayOf(120, 190, 160, 210))
        assertEquals(ActionResult.Failed("stale_snapshot_dispatch_target_region_changed"), actions.typeAt(x, y, "联系人"))
    }

    @Test fun aRotatingBannerDoesNotVerifyAnAlreadySentTap() {
        val step = WorkflowVisualStep("点击订单记录", "")
        val banner = VisibleTextLine("今日推荐", listOf(350, 78, 650, 121))
        val rows = listOf(banner, orders)
        val field = step.field("click", proposal("订单记录", 100, 380), 7, screen, rows)
        val before = FrameGrid(10, 20, IntArray(200) { 30 })
        val after = FrameGrid(10, 20, IntArray(200) { if (it / 10 in 1..2) 160 else 30 })
        step.acted("click", field, before, 7, rows)
        val updated = listOf(banner.copy(text = "明日活动"), orders)
        assertEquals(false, step.observe(7, after, updated))
        assertTrue(step.repeatsUnconfirmedAction("click", field))
        val relabeled = step.field("click", proposal("另一个描述", 100, 380), 7, screen, rows)
        assertTrue(step.repeatsUnconfirmedAction("click", relabeled))
        assertThrows(IllegalStateException::class.java) { step.completion("订单记录", updated) }
    }

    @Test fun aTapRippleWithoutAChangeInOcrDoesNotPermitRepeatingTheSamePoint() {
        val step = WorkflowVisualStep("点击订单记录", "")
        val rows = listOf(orders)
        val field = step.field("click", proposal("订单记录", 100, 380), 7, screen, rows)
        val before = FrameGrid(10, 20, IntArray(200) { 30 })
        val ripple = FrameGrid(10, 20, IntArray(200) { if (it == 42 || it == 52) 180 else 30 })

        step.acted("click", field, before, 7, rows)

        assertEquals(false, step.observe(7, ripple, rows))
        val relabeled = step.field("click", proposal("订单入口", 100, 380), 7, screen, rows)
        assertTrue(step.repeatsUnconfirmedAction("click", relabeled))
    }

    @Test fun navigationDispatchesLegalCoordinatesWithoutMatchingOcrThenVerifiesTheNextPage() = runTest {
        val native = PixelScreen(orders)
        val heading = VisibleTextLine("历史记录", listOf(350, 40, 650, 92))
        val navigation = WorkflowVisualNavigation(native, {
            val observation = native.observation()
            if (native.taps.isEmpty()) observation else observation.copy(rows = listOf(heading))
        }, WorkflowVisualStep("进入历史记录", "历史记录"), RunSink.NONE)

        val output = navigation.run(3, false, {}) { _, _ ->
            WorkflowDecider.Proposal(buildJsonObject {
                put("action", "click")
                put("parameters", buildJsonObject {
                    put("coords", buildJsonArray { add(722); add(811) })
                })
            }, screen.width, screen.height)
        }

        val x = (722 * (screen.width - 1) / 999.0).roundToInt()
        val y = (811 * (screen.height - 1) / 999.0).roundToInt()
        assertEquals(listOf(x to y), native.taps)
        assertTrue(output.getValue("response").jsonPrimitive.content.contains(heading.text))
        val diagnostics = output.getValue("gui_diagnostics").jsonObject
        assertEquals(JsonPrimitive(1), diagnostics["model_requests"])
        assertEquals(JsonPrimitive(1), diagnostics["inputs_accepted"])
        assertEquals(JsonPrimitive(1), diagnostics["coordinate_only_clicks"])
        assertTrue(diagnostics.getValue("events").jsonArray.any { it.jsonObject["code"] == JsonPrimitive("ocr_match_failed") })
    }

    @Test fun invalidCoordinatesNeverDispatchAndTheReceiptDistinguishesTheFailure() = runTest {
        val native = PixelScreen(orders)
        val navigation = WorkflowVisualNavigation(native, { native.observation() },
            WorkflowVisualStep("进入历史记录", "历史记录"), RunSink.NONE)

        val failure = try {
            navigation.run(6, false, {}) { _, _ ->
                WorkflowDecider.Proposal(buildJsonObject {
                    put("action", "click")
                    put("parameters", buildJsonObject {
                        put("target_element", orders.text)
                        put("coords", buildJsonArray { add(1001); add(220) })
                    })
                }, screen.width, screen.height)
            }
            error("Invalid coordinates must not finish navigation")
        } catch (failure: WorkflowStepDiagnosticException) {
            failure
        }

        assertTrue(native.taps.isEmpty())
        assertEquals(JsonPrimitive("invalid_coordinates"), failure.diagnostics["code"])
        assertEquals(JsonPrimitive(0), failure.diagnostics["inputs_accepted"])
        assertTrue(failure.diagnostics.getValue("events").jsonArray.none { it.jsonObject["code"] == JsonPrimitive("ocr_match_failed") })
    }

    @Test fun sameNodeRecoversFromMissingFrameAndGenericPopupBeforeNavigating() = runTest {
        val native = PixelScreen(VisibleTextLine("历史记录", listOf(300, 300, 680, 365)))
        val first = native.observation()
        val popup = listOf(
            VisibleTextLine("青少年模式", listOf(350, 330, 650, 380)),
            VisibleTextLine("合理安排使用时间", listOf(260, 410, 740, 455)),
            VisibleTextLine("我知道了", listOf(365, 520, 635, 590)),
        )
        val current = first.copy(rows = popup)
        val heading = first.copy(window = 8, rows = listOf(VisibleTextLine("历史记录", listOf(350, 40, 650, 92))))
        var missing = true
        val navigation = WorkflowVisualNavigation(native, {
            when {
                missing -> { missing = false; throw WorkflowObservationFailure("frame_unavailable") }
                native.taps.size == 0 -> current
                native.taps.size == 1 -> first
                else -> heading.also { native.lastObservedWindow = 8 }
            }
        }, WorkflowVisualStep("进入历史记录", "历史记录"), RunSink.NONE)

        val output = navigation.run(3, false, {}) { _, _ ->
            WorkflowDecider.Proposal(buildJsonObject {
                put("action", "click")
                put("parameters", buildJsonObject {
                    put("target_element", "历史记录")
                    put("bbox", buildJsonArray { listOf(300, 300, 680, 365).forEach { add(it) } })
                })
            }, 1080, 1920)
        }
        assertEquals(2, native.taps.size)
        val diagnostics = output.getValue("gui_diagnostics").jsonObject
        assertEquals(1, diagnostics.getValue("popup_close_attempts").jsonPrimitive.int)
        assertEquals(1, diagnostics.getValue("model_requests").jsonPrimitive.int)
        assertEquals(1, diagnostics.getValue("retries").jsonPrimitive.int)
        assertTrue(diagnostics.getValue("events").jsonArray.any {
            it.jsonObject["code"] == JsonPrimitive("popup_recovered")
        })
        assertFalse(diagnostics.toString().contains("青少年"))
    }

    @Test fun configuredArrivalUsesLocalEvidenceWhenFullOcrIsEmpty() = runTest {
        val title = VisibleTextLine("目标页面", listOf(380, 65, 620, 113))
        val native = PixelScreen(title)
        native.croppedText = listOf(title)
        val rule = WorkflowArrivalRule.from(Json.parseToJsonElement("""{
            "arrival":{"all":[{"text":"目标页面","region":[0,0,999,130]}],
             "ocr_fallback":[{"region":[220,0,780,130],"mode":"color"}]}
        }""").jsonObject)
        val navigation = WorkflowVisualNavigation(native, {
            native.observation().copy(rows = emptyList(), ocrIssue = "ocr_empty")
        }, WorkflowVisualStep("定位页面", ""), RunSink.NONE, arrivalRule = rule)
        val output = navigation.run(2, false, {}) { _, _ -> error("已用局部证据确认到达") }
        val diagnostics = output.getValue("gui_diagnostics").jsonObject
        val check = diagnostics.getValue("ocr_checks").jsonObject.getValue("arrival").jsonObject
        assertEquals(JsonPrimitive("ocr_empty"), check["trigger_reason"])
        assertEquals(JsonPrimitive("verified"), check["verification"])
        assertEquals(JsonPrimitive(1), check["recognized_lines"])
        assertFalse(diagnostics.toString().contains(title.text))
        assertTrue(native.taps.isEmpty())
    }

    @Test fun arrivalWithCompleteFullOcrDoesNotReadConfiguredCrops() = runTest {
        val title = VisibleTextLine("目标页面", listOf(380, 65, 620, 113))
        val native = PixelScreen(title)
        val rule = WorkflowArrivalRule.from(Json.parseToJsonElement("""{
            "arrival":{"all":[{"text":"目标页面"}],"ocr_fallback":[{"region":[220,0,780,130]}]}
        }""").jsonObject)
        val navigation = WorkflowVisualNavigation(native, { native.observation() },
            WorkflowVisualStep("定位页面", ""), RunSink.NONE, arrivalRule = rule)
        val output = navigation.run(2, false, {}) { _, _ -> error("已用整屏证据确认到达") }
        assertFalse(output.getValue("gui_diagnostics").jsonObject.containsKey("ocr_fallback_count"))
    }

    @Test fun emptyFullOcrDuringClickGuardRequiresAnotherObservation() = runTest {
        val native = PixelScreen(orders)
        val before = native.observation()
        val step = WorkflowVisualStep("进入订单记录", "")
        val field = step.field("click", proposal("订单记录", 100, 360), before.window, before.screen, before.rows)
        val actions = ObservedWorkflowActions(native, step) {
            before.copy(rows = emptyList(), ocrIssue = "ocr_empty")
        }
        assertEquals("guard_ocr_empty", actions.bind(before, field))
        assertTrue(native.taps.isEmpty())
    }

    @Test fun coordinateToolsRefreshTheirSnapshotWhenTheVerifiedWindowResizes() = runTest {
        val native = PixelScreen(orders)
        val resized = screen.copy(snapshotId = "adb-2", width = 900, height = 1400)
        val rule = WorkflowArrivalRule.from(Json.parseToJsonElement("""{"arrival":{"all":[{"text":"目标页面"}]}}""").jsonObject)
        val navigation = WorkflowVisualNavigation(native, {
            if (native.taps.size == 1) {
                native.lastObservedWindow = 8
                native.currentScreen = resized
            }
            if (native.taps.size == 2) native.pageLabel = "目标页面"
            native.observation()
        }, WorkflowVisualStep("进入订单记录", ""), RunSink.NONE, arrivalRule = rule)
        val output = navigation.run(3, false, {}) { _, _ ->
            WorkflowDecider.Proposal(buildJsonObject {
                put("action", "click")
                put("parameters", proposal("订单记录", 100, 360))
            }, native.currentScreen.width, native.currentScreen.height)
        }
        assertEquals(listOf(
            (230 * (screen.width - 1) / 999.0).roundToInt() to (226 * (screen.height - 1) / 999.0).roundToInt(),
            (230 * (resized.width - 1) / 999.0).roundToInt() to (226 * (resized.height - 1) / 999.0).roundToInt(),
        ), native.taps)
        assertTrue(output.getValue("gui_diagnostics").jsonObject["events"]!!.jsonArray.any {
            it.jsonObject["code"] == JsonPrimitive("action_viewport_refreshed")
        })
    }

    @Test fun navigationRequiresConfiguredArrivalEvidenceAndFeedsWaitsIntoTheNextDecision() = runTest {
        val shortcut = VisibleTextLine("历史记录", listOf(350, 90, 650, 125))
        val header = shortcut.copy(bounds = listOf(350, 40, 650, 75))
        val tabs = listOf(
            VisibleTextLine("全部", listOf(70, 135, 155, 161)),
            VisibleTextLine("视频", listOf(270, 135, 350, 161)),
        )
        val native = PixelScreen(shortcut)
        val navigation = WorkflowVisualNavigation(native, {
            val observation = native.observation()
            if (native.taps.isEmpty()) observation.copy(rows = listOf(shortcut))
            else observation.copy(rows = listOf(header) + tabs)
        }, WorkflowVisualStep("打开历史记录", "历史记录"), RunSink.NONE, arrivalEvidence = { rows ->
            "历史记录".takeIf { rows.containsAll(listOf(header) + tabs) }
        })
        var requests = 0
        val output = navigation.run(4, false, {}) { _, history ->
            val action = when (++requests) {
                1 -> buildJsonObject {
                    put("action", "done")
                    put("parameters", buildJsonObject {
                        put("status", "success")
                        put("result", "历史记录")
                    })
                }
                2, 3 -> buildJsonObject {
                    put("action", "wait")
                    put("parameters", buildJsonObject {
                        put("reason_code", if (requests == 2) "screen_loading" else "private screen text")
                    })
                }
                4 -> {
                    assertTrue(history.any { it.contains("wait 已等待 1 秒") && it.contains("页面仍在加载") })
                    assertTrue(history.any { it.contains("连续等待 2 次") })
                    assertFalse(history.any { it.contains("private screen text") })
                    buildJsonObject {
                        put("action", "click")
                        put("parameters", buildJsonObject {
                            put("target_element", shortcut.text)
                            put("bbox", buildJsonArray { shortcut.bounds.forEach { add(it) } })
                        })
                    }
                }
                else -> error("History should be verified locally on the frame after the click")
            }
            WorkflowDecider.Proposal(action, screen.width, screen.height)
        }

        assertEquals(4, requests)
        assertEquals(1, native.taps.size)
        val diagnostics = output.getValue("gui_diagnostics").jsonObject
        val events = diagnostics.getValue("events").jsonArray.map { it.jsonObject }
        assertEquals(JsonPrimitive(2), diagnostics["model_waits"])
        assertEquals(listOf(JsonPrimitive("screen_loading"), JsonPrimitive("reason_not_provided")),
            events.filter { it["code"] == JsonPrimitive("model_wait") }.map { it["reason"] })
        assertTrue(events.any { it["code"] == JsonPrimitive("arrival_evidence_missing") })
        assertTrue(events.any { it["code"] == JsonPrimitive("arrival_verified") })
        assertFalse(diagnostics.toString().contains("private screen text"))
    }

    @Test fun configuredSearchUsesRegionalEvidenceOnlyWhenTheWholeScreenIsInsufficient() = runTest {
        val rule = requireNotNull(WorkflowSearchRule.from(Json.parseToJsonElement("""{
            "search_result":{"text":"测试结果","sections":["联系人"],"excluded_sections":["网络结果"],
              "section_region":[0,75,145,999],"label_region":[145,76,800,918],
              "ocr_fallback":[{"region":[145,160,700,265],"mode":"dark_ink"}]}
        }""").jsonObject))
        val contact = VisibleTextLine("联系人", listOf(20, 125, 100, 152))
        val result = VisibleTextLine("测试结果", listOf(191, 200, 331, 229))
        val web = VisibleTextLine("网络结果", listOf(20, 295, 100, 320))
        val screenRows = listOf(contact, web, result.copy(bounds = listOf(190, 350, 330, 380)))
        val native = PixelScreen(orders).apply { croppedText = listOf(result) }
        val reports = mutableListOf<JsonObject>()
        val found = rule.find(native, screen, visibleRows = screenRows, baseline = frame, onOcr = { reports += it })
        assertEquals(WorkflowSearchRow.Found(result.bounds, "configured_crop", 0), found)
        assertEquals(1, native.cropReads)
        assertEquals(JsonPrimitive("search_result_section_unverified"), reports.single()["trigger_reason"])
        assertEquals(JsonPrimitive("verified"), reports.single()["verification"])
        assertEquals(JsonPrimitive("dark_ink"), reports.single()["probes"]?.jsonArray?.single()?.jsonObject?.get("mode"))
        assertFalse(reports.single().toString().contains("测试结果"))

        reports.clear()
        val direct = rule.find(native, screen, visibleRows = screenRows + result, baseline = frame, onOcr = { reports += it })
        assertEquals(WorkflowSearchRow.Found(result.bounds, "visible_text", 0), direct)
        assertEquals(1, native.cropReads)
        assertTrue(reports.isEmpty())
    }

    @Test fun configuredSearchDoesNotAcceptTextClippedByACrop() = runTest {
        val rule = requireNotNull(WorkflowSearchRule.from(Json.parseToJsonElement("""{
            "search_result":{"text":"公司","label_region":[100,140,999,900],
              "ocr_fallback":[{"region":[140,170,250,260]}]}
        }""").jsonObject))
        val native = PixelScreen(orders).apply {
            croppedText = listOf(VisibleTextLine("公司", listOf(180, 200, 249, 229)))
        }
        val reports = mutableListOf<JsonObject>()
        assertEquals(WorkflowSearchRow.Missing("search_result_name_not_found"),
            rule.find(native, screen, visibleRows = emptyList(), baseline = frame, onOcr = { reports += it }))
        assertEquals(JsonPrimitive("unverified"), reports.single()["verification"])
    }

    @Test fun existingWechatRuleReportsItsDynamicHighlightProbe() = runTest {
        val rule = WorkflowSearchRule.legacyWechat("文件传输助手")
        val feature = VisibleTextLine("功能", listOf(25, 130, 83, 152))
        val web = VisibleTextLine("搜索网络结果", listOf(25, 265, 134, 285))
        val result = VisibleTextLine("文件传输助手", listOf(185, 190, 395, 215))
        val native = PixelScreen(orders).apply {
            ocrProbeRows = { probe ->
                when {
                    probe.region[0] == 0 -> listOf(feature, web)
                    probe.mode == WorkflowOcrMode.GREEN_HIGHLIGHT -> listOf(result)
                    else -> emptyList()
                }
            }
        }
        val reports = mutableListOf<JsonObject>()
        val found = rule.find(native, screen, visibleRows = listOf(feature, web), baseline = frame, onOcr = { reports += it })
        assertEquals(WorkflowSearchRow.Found(result.bounds, "result_highlight_crop", 3), found)
        assertEquals(listOf("color", "color", "green_highlight"),
            reports.map { it["probes"]?.jsonArray?.single()?.jsonObject?.get("mode")?.jsonPrimitive?.content })
        assertEquals(JsonPrimitive("verified"), reports.last()["verification"])
    }

    @Test fun genericSearchRequiresTheVerifiedRowBeforeFinishing() = runTest {
        val field = VisibleTextLine("搜索框", listOf(40, 140, 300, 175))
        val native = PixelScreen(field)
        val raw = Json.parseToJsonElement("""{
            "arrival":{"all":[{"text":"详情页"}]},
            "search_result":{"text":"试验条目","sections":["本地结果"],"excluded_sections":["网络结果"],
             "section_region":[0,185,150,999],"label_region":[0,240,999,999]}
        }""").jsonObject
        native.onType = { text ->
            assertEquals("试验条目", text)
            native.additionalRows = listOf(
                VisibleTextLine("本地结果", listOf(30, 200, 105, 222)),
                VisibleTextLine("试验条目", listOf(190, 265, 330, 283)),
                VisibleTextLine("网络结果", listOf(30, 370, 105, 396)),
                VisibleTextLine("试验条目", listOf(190, 432, 330, 452)),
            )
            ActionResult.Ok(verification = Verification.MATCH)
        }
        val navigation = WorkflowVisualNavigation(native, {
            if (native.taps.isNotEmpty()) native.pageLabel = "详情页"
            native.observation()
        }, WorkflowVisualStep("搜索试验条目并打开结果", ""), RunSink.NONE,
            arrivalRule = WorkflowArrivalRule.from(raw), searchRule = WorkflowSearchRule.from(raw))
        val proposals = listOf(
            """{"action":"done","parameters":{"status":"success"}}""",
            """{"action":"click_input","parameters":{"target_element":"搜索框","bbox":[40,140,300,175],"text":"试验条目"}}""",
            """{"action":"click","parameters":{"target_element":"试验条目","coords":[250,440]}}""",
            """{"action":"click","parameters":{"target_element":"试验条目","coords":[250,275]}}""",
        ).iterator()
        val output = navigation.run(5, false, {}) { _, _ ->
            WorkflowDecider.Proposal(Json.parseToJsonElement(proposals.next()).jsonObject, screen.width, screen.height)
        }
        assertEquals(1, native.taps.size)
        val diagnostics = output.getValue("gui_diagnostics").jsonObject
        val events = diagnostics.getValue("events").jsonArray.map { it.jsonObject }
        assertEquals(JsonPrimitive("matched"), diagnostics["search_result_check"]?.jsonObject?.get("status"))
        assertEquals(JsonPrimitive("verified"), diagnostics["arrival_check"]?.jsonObject?.get("status"))
        for (code in listOf("search_result_not_selected", "search_query_verified", "search_result_point_mismatch",
            "search_result_click_accepted", "arrival_verified")) {
            assertTrue(events.any { it["code"] == JsonPrimitive(code) })
        }
        assertFalse(diagnostics.toString().contains("试验条目"))
    }

    @Test fun persistentModalStopsAfterAConfirmationWithoutRepeatingTheTap() = runTest {
        val native = PixelScreen(orders)
        val popup = native.observation().copy(rows = listOf(
            VisibleTextLine("版本更新", listOf(350, 330, 650, 380)),
            VisibleTextLine("有新版本可用", listOf(260, 410, 740, 455)),
            VisibleTextLine("稍后", listOf(365, 520, 635, 590)),
        ))
        val navigation = WorkflowVisualNavigation(native, { popup }, WorkflowVisualStep("进入历史记录", ""), RunSink.NONE)
        val failure = try {
            navigation.run(3, false, {}) { _, _ -> error("不得调用 Decider") }
            error("应结束阻塞的步骤")
        } catch (failure: WorkflowStepDiagnosticException) {
            failure
        }
        assertTrue(failure.needsUser)
        assertEquals(JsonPrimitive("popup_still_visible"), failure.diagnostics["code"])
        assertEquals(JsonPrimitive(3), failure.diagnostics["retries"])
        assertEquals(1, native.taps.size)
    }

    private inner class PixelScreen(var button: VisibleTextLine) : CollectionScreenPort {
        var currentScreen = screen
        var croppedText: List<VisibleTextLine>? = null
        var cropReads = 0
        var ocrProbeRows: ((WorkflowOcrProbe) -> List<VisibleTextLine>)? = null
        var additionalRows = emptyList<VisibleTextLine>()
        override var lastObservedWindow = 7
        var nextPeek: (suspend () -> Unit)? = null
        var ocrReads = 0
        var pageLabel: String? = null
        var grid = frame
        var onType: ((String) -> ActionResult)? = null
        val taps = mutableListOf<Pair<Int, Int>>()
        override suspend fun snapshot() = currentScreen
        override suspend fun peek(): ScreenSnapshot {
            val pending = nextPeek
            nextPeek = null
            pending?.invoke()
            return currentScreen
        }
        override suspend fun frameGrid() = grid
        suspend fun observation() = WorkflowVisualObservation(
            lastObservedWindow, currentScreen, byteArrayOf(1), grid, readVisibleText(), 0,
        )
        override suspend fun readVisibleText(): List<VisibleTextLine> {
            ocrReads++
            return listOf(VisibleTextLine(pageLabel ?: "Count: ${taps.size}", listOf(350, 78, 650, 121)), button) + additionalRows
        }
        override suspend fun readTextRegion(left: Int, top: Int, right: Int, bottom: Int, darkInk: Boolean): List<VisibleTextLine> {
            cropReads++
            return croppedText ?: readVisibleText().filter { it.bounds[0] <= right && it.bounds[2] >= left && it.bounds[1] <= bottom && it.bounds[3] >= top }
        }
        override suspend fun readWorkflowOcrBatch(
            screen: ScreenSnapshot, window: Int, probes: List<WorkflowOcrProbe>, baseline: FrameGrid?,
            evidenceRegions: List<List<Int>>,
        ): WorkflowOcrBatch {
            val rowsForProbe = ocrProbeRows ?: return super.readWorkflowOcrBatch(screen, window, probes, baseline, evidenceRegions)
            return WorkflowOcrBatch(samples = probes.map { probe ->
                val rows = rowsForProbe(probe)
                WorkflowOcrSample(probe, if (rows.isEmpty()) "no_text" else "recognized", rows)
            })
        }
        override suspend fun tapObservedPoint(window: Int, x: Int, y: Int): ActionResult {
            check(window == lastObservedWindow)
            taps.add(x to y)
            return ActionResult.Ok(changed = true)
        }
        override suspend fun screenshotPng(): ByteArray? = null
        override suspend fun waitStable(timeoutMs: Long) = true
        override suspend fun listApps() = listOf("test.app" to "Fixture")
        override suspend fun captureFinalWorkflowImage(): Unit = error("unused")
        override suspend fun standaloneScreenshot(): Pair<ByteArray, ScreenSnapshot> = error("unused")
        override suspend fun workflowSwipe(gesture: WorkflowSwipe, stockWechatHistory: Boolean): ActionResult = error("unused")
        override suspend fun typeInObservedEditor(window: Int, text: String, visualPoint: Pair<Int, Int>?): ActionResult =
            onType?.invoke(text) ?: error("unused")
        override suspend fun tapRef(ref: String, snapshotId: String): ActionResult = error("unexpected node action")
        override suspend fun tapXY(x: Int, y: Int): ActionResult = error("unexpected unbound tap")
        override suspend fun typeText(ref: String?, snapshotId: String?, text: String): ActionResult = error("unused")
        override suspend fun clearText(ref: String?, snapshotId: String?): ActionResult = error("unused")
        override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult = error("unused")
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): ActionResult = error("unused")
        override suspend fun back(): ActionResult = error("unused")
        override suspend fun pressKey(keyCode: Int): ActionResult = error("unused")
        override suspend fun openApp(packageName: String, cold: Boolean): ActionResult = error("unused")
    }
}
