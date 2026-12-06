package com.clawmate.app.task.runner

import com.clawmate.app.task.json.WorkflowJsonParser
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class WorkflowModelToolTest {
    private fun definition(inputs: String = """{"question":"q","image":"file:///fixture.jpg"}""", extra: String = "") =
        (WorkflowJsonParser.parse("""{"context":{"q":"resolved"},"steps":[{"id":1,"type":"tool","tool_name":"vlm_qa","inputs":$inputs}$extra]}""") as WorkflowJsonParser.Result.Ok).definition
    @Test fun disabledHostRemainsNotConfigured() = runBlocking {
        assertEquals(RunStatus.NOT_CONFIGURED, WorkflowRunnerImpl().run(definition()).status)
    }
    @Test fun answerResolvesInputsAndRetainsRealOutputWithoutDailyLog() = runBlocking {
        var writes = 0
        val result = WorkflowRunnerImpl(modelTool = WorkflowModelTool {
            assertEquals("resolved", it.question); assertEquals("answer", it.mode); "real answer"
        }, dailyLogSink = WorkflowDailyLogSink { _,_,_,_ -> writes++; "path" }).run(definition("""{"question":"${'$'}{context.q}","image":"file:///fixture.jpg"}"""))
        assertEquals(RunStatus.SUCCESS, result.status); assertEquals("", result.resultSummary)
        assertEquals("real answer", (result.steps[0].output?.get("response") as JsonPrimitive).content)
        assertEquals(0, writes)
    }
    @Test fun summaryWritesOnlyAfterEntireRunSucceeds() = runBlocking {
        var writes = 0
        val runner = WorkflowRunnerImpl(modelTool = WorkflowModelTool { "real summary" }, dailyLogSink = WorkflowDailyLogSink { _,_,text,_ ->
            assertEquals("real summary", text); writes++; "path"
        })
        val input = """{"mode":"summary","question":"q","image":"file:///fixture.jpg"}"""
        assertEquals(RunStatus.SUCCESS, runner.run(definition(input)).status); assertEquals(1, writes)
        assertEquals(RunStatus.BLOCKED, runner.run(definition(input, """,{"id":2,"type":"gui_action","action":"screenshot"}""")).status)
        assertEquals(1, writes)
    }
    @Test fun failedScreenshotReadKeepsEarlierSummariesForBlockingAndDeferredReads() = runBlocking {
        for (blocking in listOf(true, false)) {
            val reads = mutableListOf<String>()
            val committed = mutableListOf<String>()
            val runner = WorkflowRunnerImpl(
                modelTool = WorkflowModelTool { request ->
                    reads += request.image
                    if (request.image.endsWith("last.jpg")) error("模型请求超时")
                    "来自首张截图的原文"
                },
                dailyLogSink = WorkflowDailyLogSink { _, _, text, _ -> committed += text; "daily-log" },
                runDateProvider = { "2026-11-30" },
            )
            val run = runner.run(definition(
                """{"mode":"summary","blocking":$blocking,"question":"q","image":"file:///first.jpg"}""",
                """,{"id":2,"type":"tool","tool_name":"vlm_qa","inputs":{"mode":"summary","blocking":$blocking,"question":"q","image":"file:///last.jpg"}}""",
            ))
            assertEquals(RunStatus.FAILED, run.status)
            assertTrue(run.hasSummaryReadFailure)
            assertEquals(listOf("file:///first.jpg", "file:///last.jpg"), reads)
            assertEquals(listOf("来自首张截图的原文"), committed)
            assertEquals(listOf(WorkflowSummaryEntry("2026-11-30", "来自首张截图的原文")), run.summaryEntries)
            assertEquals(JsonPrimitive("file:///last.jpg"), run.steps.last().output?.get("image"))
            assertTrue(run.message.contains("超时"))
        }
    }

    @Test fun terminalGuiResultUsesOrderedScreenshotsAndFallsBackWithoutChangingActionStatus() = runBlocking {
        val paths = listOf("workflows/runs/android-1-2/gui-1/result_screenshot_01.jpg",
            "workflows/runs/android-1-2/gui-1/result_screenshot_02.jpg")
        val workflow = definition(
            """{"mode":"summary","blocking":true,"question":"q","image":"first.jpg"}""",
            """,{"id":2,"type":"gui_task","task_description":"看列表","extract_result":true}""",
        )
        for (fails in listOf(false, true)) {
            var executions = 0
            var extractions = 0
            val committed = mutableListOf<String>()
            val runner = WorkflowRunnerImpl(
                modelTool = WorkflowModelTool { request ->
                    if (request.mode == "summary") "已取得的首张截图文字" else {
                        extractions++
                        assertEquals("gui_result", request.mode)
                        assertEquals(paths, request.resultImages)
                        assertTrue(request.question.contains("看列表"))
                        assertTrue(request.question.contains("Decider 已核对目标"))
                        if (fails) error("模型请求超时")
                        """{"outcome":"found","summary":"模型写出的结果","key_values":{"完成状态":"success"},"items":[{"name":"已读取"},3]}"""
                    }
                },
                guiTask = WorkflowGuiTask { _, _, _ ->
                    executions++
                    StepOutcome.Success(buildJsonObject {
                        put("response", "原始核验回执")
                        put("final_decider_reasoning", "Decider 已核对目标")
                        put("result_screenshot_path", paths.last())
                        put("result_screenshot_paths", JsonArray(paths.map(::JsonPrimitive)))
                    })
                },
                dailyLogSink = WorkflowDailyLogSink { _, _, text, _ -> committed += text; "daily-log" },
            )
            val run = runner.run(workflow)
            assertEquals(RunStatus.SUCCESS, run.status)
            assertEquals(1, executions)
            assertEquals(1, extractions)
            val output = requireNotNull(run.steps.last().output)
            val result = output.getValue("result").jsonObject
            assertEquals(JsonPrimitive(paths.last()), output["result_screenshot_path"])
            assertEquals(JsonPrimitive(if (fails) "uncertain" else "found"), result["outcome"])
            assertEquals(if (fails) 0 else 1, result.getValue("items").jsonArray.size)
            assertEquals(if (fails) JsonPrimitive("模型请求超时") else null, output["result_extraction_error"])
            assertEquals(JsonPrimitive(if (fails) "原始核验回执" else "模型写出的结果"), output["response"])
            assertEquals(if (fails) listOf("已取得的首张截图文字") else listOf("已取得的首张截图文字", "模型写出的结果"), committed)
        }
    }

    @Test fun cancellationDuringGuiExtractionDoesNotPublishFallbackOrWriteALog() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val result = async {
            WorkflowRunnerImpl(
                modelTool = WorkflowModelTool { request ->
                    if (request.mode == "gui_result") {
                        started.complete(Unit)
                        awaitCancellation()
                    } else "ordinary answer"
                },
                guiTask = WorkflowGuiTask { _, _, _ -> StepOutcome.Success(buildJsonObject {
                    put("response", "核验回执")
                    put("result_screenshot_paths", JsonArray(listOf(JsonPrimitive("fixture.jpg"))))
                }) },
                dailyLogSink = WorkflowDailyLogSink { _, _, _, _ -> error("取消后不能写日志") },
            ).run(definition(extra = """,{"id":2,"type":"gui_task","task_description":"读屏","extract_result":true}"""))
        }
        withTimeout(1000) { started.await() }
        result.cancelAndJoin()
        assertTrue(result.isCancelled)
    }

    @Test fun structuredResponseCanFeedLaterSummaryWithoutInterpretingReturnedExpressions() = runBlocking {
        val result = WorkflowRunnerImpl(modelTool = WorkflowModelTool { """{"summary":"literal ${'$'}{context.q}"}""" }).run(definition(
            """{"question":"q","image":"file:///fixture.jpg","json_schema":{"summary":{"type":"string"}}}""",
            """,{"id":2,"type":"tool","tool_name":"summary","inputs":{"text":"${'$'}{steps.1.output.structured_output.summary}"}}"""))
        assertEquals(RunStatus.SUCCESS, result.status); assertEquals("literal ${'$'}{context.q}", result.resultSummary)
    }
    @Test fun mailboxValidatesTheSameStructuredSummaryBeforeConsumingTheReply() = runBlocking {
        val box = WorkflowModelMailbox()
        val schema = buildJsonObject {
            put("summary", buildJsonObject { put("type", "string") })
            put("contains_today_chat", buildJsonObject { put("type", "boolean") })
        }
        val evaluation = async(start = CoroutineStart.UNDISPATCHED) {
            box.evaluate(request().copy(mode = "summary", schema = schema))
        }
        val id = requireNotNull(box.peek()).id
        assertTrue(box.summaryValidationError(id, """{"summary":"已读取"}""").contains("contains_today_chat"))
        assertTrue(box.summaryValidationError(id, """{"summary":null,"containsTodayChat":true}""").contains("summary"))
        assertTrue(box.summaryValidationError(id, """{"summary":"a","containsTodayChat":true,"contains_today_chat":false}""").contains("冲突"))
        val valid = """{"result":{"summary":"已读取","containsTodayChat":"no"}}"""
        assertEquals("", box.summaryValidationError(id, valid))
        assertEquals(id, box.peek()?.id)
        assertTrue(box.reply(id, valid, ""))
        assertEquals(valid, evaluation.await())
        box.close()
    }

    @Test fun readingSchemaShapedTranscriptReturnsTextAndTypedBranchValue() = runBlocking {
        val input = """{"mode":"summary","question":"q","image":"x","json_schema":{"summary":{"type":"string","description":"描述截图"},"contains_today_chat":{"type":"boolean"}}}"""
        val reply = """{"result":{"summary":{"type":"私聊","description":"蓝色样卡已经归档。"},"containsTodayChat":"no"}}"""
        val run = WorkflowRunnerImpl(modelTool = WorkflowModelTool { reply }).run(definition(input))
        assertEquals(RunStatus.SUCCESS, run.status)
        assertEquals("蓝色样卡已经归档。", run.resultSummary)
        val output = requireNotNull(run.steps.single().output)
        assertEquals(run.resultSummary, output.getValue("response").jsonPrimitive.content)
        assertEquals(JsonPrimitive(false), output.getValue("structured_output").jsonObject["contains_today_chat"])
        val echo = reply.replace("蓝色样卡已经归档。", "描述截图")
        assertEquals(RunStatus.FAILED, WorkflowRunnerImpl(modelTool = WorkflowModelTool { echo }).run(definition(input)).status)
    }

    @Test fun explicitRepeatConditionStopsTheLoopAndOmitsTheRepeatedSummary() = runBlocking {
        val graph = """{"steps":[{"id":1,"type":"loop","max_times":5,
            "break_if":{"left":"${'$'}{steps.1.output.structured_output.unchanged_page}","operator":"==","right":true},
            "steps":[{"id":1,"type":"tool","tool_name":"vlm_qa","inputs":{"mode":"summary",
            "time_context":"capture_only","question":"q","image":"x","json_schema":{"summary":{"type":"string"},
            "contains_today_chat":{"type":"boolean"},"unchanged_page":{"type":"boolean"}}}}]}]}"""
        val definition = (WorkflowJsonParser.parse(graph) as WorkflowJsonParser.Result.Ok).definition
        var calls = 0
        val run = WorkflowRunnerImpl(modelTool = WorkflowModelTool {
            """{"summary":"消息一","contains_today_chat":true,"unchanged_page":${++calls > 1}}"""
        }).run(definition)
        assertEquals(RunStatus.SUCCESS, run.status)
        assertEquals(2, calls)
        assertEquals(JsonPrimitive(2), run.steps.last().output?.get("break_iteration"))
        assertEquals("消息一", run.resultSummary)
        assertEquals(1, run.summaryEntries.size)
    }

    @Test fun explicitHistoryConditionStopsOnlyWhenConfiguredAndKeepsMatchingPages() = runBlocking {
        val graph = """{"steps":[{"id":1,"type":"loop","max_times":100,
            "break_if":{"left":"${'$'}{steps.1.output.structured_output.continue_history}","operator":"==","right":false},
            "steps":[{"id":1,"type":"tool","tool_name":"vlm_qa","inputs":{"mode":"summary",
            "time_context":"capture_only","question":"q","image":"x","json_schema":{"summary":{"type":"string"},
            "contains_today_chat":{"type":"boolean"},"continue_history":{"type":"boolean"},"unchanged_page":{"type":"boolean"}}}}]}]}"""
        val definition = (WorkflowJsonParser.parse(graph) as WorkflowJsonParser.Result.Ok).definition
        var calls = 0
        val run = WorkflowRunnerImpl(modelTool = WorkflowModelTool {
            calls++
            val repeated = calls == 3 || calls >= 8
            buildJsonObject {
                put("summary", "page $calls"); put("contains_today_chat", !repeated && calls != 2)
                put("unchanged_page", repeated); put("continue_history", calls < 9)
            }.toString()
        }).run(definition)
        assertEquals(RunStatus.SUCCESS, run.status)
        assertEquals(9, calls)
        assertEquals(JsonPrimitive(9), run.steps.last().output?.get("break_iteration"))
        assertEquals(listOf(1, 4, 5, 6, 7).map { "page $it" }, run.resultSummary.lines())
    }

    @Test fun captureOnlySummaryKeepsTheImageDateAndExcludesTheStoppingPage() = runBlocking {
        val inputs = """{"mode":"summary","time_context":"capture_only","question":"q","image":"chat.jpg","json_schema":{"summary":{"type":"string"},"contains_today_chat":{"type":"boolean"}}}"""
        for ((today, verifiedToday) in listOf(true to false, false to false, false to true)) {
            val runner = WorkflowRunnerImpl(runDateProvider = { "2026-11-20" }, modelTool = WorkflowModelTool { request ->
                assertTrue(request.captureOnly)
                assertEquals("2026-11-20", request.captureDay)
                """{"summary":"合成记录","contains_today_chat":$today,"verified_today_summary":$verifiedToday}"""
            })
            val result = runner.run(definition(inputs))
            assertEquals(RunStatus.SUCCESS, result.status)
            assertEquals(if (today || verifiedToday) "合成记录" else "", result.resultSummary)
            val output = requireNotNull(result.steps.single().output)
            assertEquals("chat.jpg", output.getValue("image").jsonPrimitive.content)
            assertEquals("2026-11-20", output.getValue("capture_day").jsonPrimitive.content)
        }
    }

    @Test fun malformedRequestsNeverReachHost() = runBlocking {
        var calls = 0
        val runner = WorkflowRunnerImpl(modelTool = WorkflowModelTool { calls++; "answer" })
        for (input in listOf("{}", """{"question":4,"image":"x"}""", """{"question":"${'$'}{unknown}","image":"x"}""",
            """{"question":"q","image":"x","mode":"shell"}""", """{"question":"q","image":"x","json_schema":[]}""",
            """{"question":"q","image":"x","secret":"x"}""")) assertEquals(RunStatus.FAILED, runner.run(definition(input)).status)
        assertEquals(0, calls)
    }
    @Test fun errorsEmptyOversizeAndInvalidStructuredRepliesCannotWriteLog() = runBlocking {
        var writes = 0
        for (reply in listOf("", "x".repeat(16001), "not json")) {
            val result = WorkflowRunnerImpl(modelTool = WorkflowModelTool { reply }, dailyLogSink = WorkflowDailyLogSink { _,_,_,_ -> writes++; "path" })
                .run(definition("""{"question":"q","image":"x","mode":"summary","json_schema":{}}"""))
            assertEquals(RunStatus.FAILED, result.status)
        }
        assertEquals(RunStatus.FAILED, WorkflowRunnerImpl(modelTool = WorkflowModelTool { error("provider failed") }).run(definition()).status)
        assertEquals(0, writes)
    }
    @Test fun waitingForModelHonorsDeadlineAndCancellation() = runBlocking {
        assertEquals(RunStatus.FAILED, WorkflowRunnerImpl(maxMillis = 20, modelTool = WorkflowModelTool { delay(1000); "late" }).run(definition()).status)
        assertEquals(RunStatus.CANCELLED, WorkflowRunnerImpl(modelTool = WorkflowModelTool { throw CancellationException("cancelled") }).run(definition()).status)
    }
    @Test fun loopRequestsUseCurrentIterationAndRetainUnmodifiedResponse() = runBlocking {
        val questions = mutableListOf<String>()
        val def = (WorkflowJsonParser.parse("""{"steps":[{"id":1,"type":"loop","times":2,"steps":[{"id":2,"type":"tool","tool_name":"vlm_qa","inputs":{"question":"${'$'}{loop.index}","image":"x"}}]}]}""") as WorkflowJsonParser.Result.Ok).definition
        val result = WorkflowRunnerImpl(modelTool = WorkflowModelTool { questions.add(it.question); "${'$'}{context.private}" }).run(def)
        assertEquals(RunStatus.SUCCESS, result.status); assertEquals(listOf("1","2"), questions)
        assertEquals("${'$'}{context.private}", (result.steps.last { it.type == "tool" }.output?.get("response") as JsonPrimitive).content)
    }
    @Test fun deferredSummaryLetsNextStepRunAndKeepsCaptureDateAndFullResponse() = runBlocking {
        val nextStep = CompletableDeferred<Unit>()
        var day = "2026-11-19"
        val large = "真实文字".repeat(1200)
        val runner = WorkflowRunnerImpl(
            runDateProvider = { day },
            clock = WorkflowRunnerImpl.StepClock { day = "2026-11-20"; nextStep.complete(Unit) },
            modelTool = WorkflowModelTool { request ->
                assertEquals("2026-11-19", request.captureDay)
                withTimeout(2000) { nextStep.await() }
                large
            },
        )
        val run = runner.run(definition("""{"question":"q","image":"file:///fixture.jpg","mode":"summary"}""",
            """,{"id":2,"type":"gui_action","action":"sleep","seconds":1}"""))
        assertEquals(RunStatus.SUCCESS, run.status)
        assertEquals(listOf(WorkflowSummaryEntry("2026-11-19", large)), run.summaryEntries)
        assertEquals(large, run.resultSummary)
        assertEquals(large, run.steps.first().output?.get("response")?.jsonPrimitive?.content)
    }

    @Test fun guiDoesNotBecomeEnabledByModelPort() = runBlocking {
        var calls = 0
        val def = (WorkflowJsonParser.parse("""{"steps":[{"id":1,"type":"gui_action","action":"screenshot"}]}""") as WorkflowJsonParser.Result.Ok).definition
        assertEquals(RunStatus.BLOCKED, WorkflowRunnerImpl(modelTool = WorkflowModelTool { calls++; "answer" }).run(def).status)
        assertEquals(0, calls)
    }
    private fun request() = WorkflowModelRequest("caller-id", "answer", "q", "file:///fixture.jpg", null)

    @Test fun explicitSummarySaveWaitsForDeferredOutcomesAndKeepsCaptureOrder() = runBlocking {
        val graph = """{"steps":[
            {"id":1,"type":"gui_action","action":"screenshot"},
            {"id":2,"type":"tool","tool_name":"vlm_qa","inputs":{"mode":"summary","question":"q",
             "image":"${'$'}{steps.1.output.image_b64}"}},
            {"id":3,"type":"gui_action","action":"screenshot"},
            {"id":4,"type":"tool","tool_name":"vlm_qa","inputs":{"mode":"summary","question":"q",
             "image":"${'$'}{steps.3.output.image_b64}"}},
            {"id":5,"type":"android_accessibility","action":"collection_preview","result_source":"summaries"}]}"""
        val definition = (WorkflowJsonParser.parse(graph) as WorkflowJsonParser.Result.Ok).definition
        for (secondFails in listOf(false, true)) {
            val secondStarted = CompletableDeferred<Unit>()
            val requested = mutableListOf<String>()
            var saved: WorkflowRunResult? = null
            val gui = object : WorkflowGuiTask {
                override suspend fun execute(step: com.clawmate.app.task.model.WorkflowStep, goal: String, openOnly: Boolean) =
                    error("Unexpected GUI task")

                override suspend fun action(step: com.clawmate.app.task.model.WorkflowStep): StepOutcome {
                    assertEquals("screenshot", step.action)
                    return StepOutcome.Success(buildJsonObject { put("image_path", "page-${step.id}.jpg") })
                }

                override suspend fun saveSummaries(step: com.clawmate.app.task.model.WorkflowStep, result: WorkflowRunResult): StepOutcome {
                    assertEquals("5", step.id)
                    assertNull(saved)
                    saved = result
                    return StepOutcome.Success(buildJsonObject { put("saved", true) })
                }
            }
            val result = withTimeout(2_000) {
                WorkflowRunnerImpl(guiTask = gui, modelTool = WorkflowModelTool { request ->
                    requested += request.image
                    if (request.image == "page-1.jpg") secondStarted.await() else {
                        secondStarted.complete(Unit)
                        if (secondFails) error("读屏失败")
                    }
                    "${request.image} 原文"
                }).run(definition)
            }
            val receipt = requireNotNull(saved)
            assertEquals(RunStatus.SUCCESS, result.status)
            assertEquals(listOf("page-1.jpg", "page-3.jpg"), requested)
            assertEquals(if (secondFails) listOf("page-1.jpg 原文") else listOf("page-1.jpg 原文", "page-3.jpg 原文"),
                receipt.summaryEntries.map { it.text })
            assertEquals(RunStatus.SUCCESS, receipt.steps.first { it.stepId == "2" }.status)
            assertEquals(if (secondFails) RunStatus.FAILED else RunStatus.SUCCESS, receipt.steps.first { it.stepId == "4" }.status)
            assertEquals(JsonPrimitive(true), result.steps.last().output?.get("saved"))
        }
    }

    @Test fun parallelMailboxRepliesToEachRequestIndependently() = runBlocking {
        val box = WorkflowModelMailbox(parallelism = 2)
        val first = async(start = CoroutineStart.UNDISPATCHED) { box.evaluate(request()) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { box.evaluate(request()) }
        val (one, two) = box.requests()
        assertTrue(box.reply(two.id, "second", ""))
        assertFalse(first.isCompleted)
        assertTrue(box.reply(one.id, "first", ""))
        assertEquals("second", second.await())
        assertEquals("first", first.await())
        box.close()
    }

    @Test fun mailboxRejectsForeignAndDuplicateReplies() = runBlocking {
        val box = WorkflowModelMailbox()
        val work = async(start = CoroutineStart.UNDISPATCHED) { box.evaluate(request()) }
        val id = box.peek()!!.id
        assertNotEquals("caller-id", id); assertFalse(box.reply("foreign", "bad", ""))
        assertTrue(box.reply(id, "actual", "")); assertNull(box.peek()); assertFalse(box.reply(id, "replay", ""))
        assertEquals("actual", work.await()); assertNull(box.peek())
        box.close(); assertFalse(box.reply(id, "late", ""))
    }
    @Test fun closedMailboxCancelsWaitAndRejectsNextRequest() = runBlocking {
        val box = WorkflowModelMailbox()
        val work = async(start = CoroutineStart.UNDISPATCHED) { runCatching { box.evaluate(request()) } }
        box.close(); assertTrue(work.await().exceptionOrNull() is CancellationException)
        assertTrue(runCatching { box.evaluate(request()) }.isFailure)
    }
    @Test fun cancelledWaitRemovesPendingAndNewRequestGetsNewIdentity() = runBlocking {
        val box = WorkflowModelMailbox()
        val work = async(start = CoroutineStart.UNDISPATCHED) { box.evaluate(request()) }; val old = box.peek()!!.id
        work.cancelAndJoin(); assertNull(box.peek())
        val next = async(start = CoroutineStart.UNDISPATCHED) { box.evaluate(request()) }; val id = box.peek()!!.id
        assertNotEquals(old, id); assertFalse(box.reply(old,"late","")); box.reply(id,"new","")
        assertEquals("new", next.await()); box.close()
    }
}
