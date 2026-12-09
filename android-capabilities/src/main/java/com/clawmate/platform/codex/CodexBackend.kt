package com.clawmate.platform.codex

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlinx.serialization.json.Json

/**
 * Runs one Codex turn on the user's paired computer.
 *
 * Android counterpart of `CodexChatService.ets`. The ordering is the valuable part:
 *
 *  1. connect and require `/v1/info` to advertise permission settings and artifacts;
 *  2. create an independent task, or re-verify the previous task before continuing it;
 *  3. upload attachments, bounded per turn;
 *  4. mark the run submitted **before** POSTing the turn, so an ambiguous response is
 *     reconciled by reading the task and never by resending;
 *  5. follow with bounded long-polling, applying snapshots or deltas with revision checks;
 *  6. after `completed`, download each delivered file and verify offset, length and SHA-256.
 *
 * A run whose turn was submitted but whose outcome could not be confirmed reports
 * [ChatRunResult.outcomeUnknown]; the work may still be running on the PC.
 */
class CodexBackend(
    private val transport: CodexTransport,
    private val credentials: CodexCredentialStore,
    private val artifacts: CodexArtifactStore,
    private val followTimeoutMs: Long = FOLLOW_TIMEOUT_MS,
    private val now: () -> Long = { System.currentTimeMillis() },
) : ChatBackend {

    override val id: ChatBackendId = ChatBackendId.CODEX

    private val json = Json { ignoreUnknownKeys = true }

    /** Supplies the computer/workspace picker implemented by the UI layer. */
    @Volatile
    var selector: TargetSelector? = null

    /** Optional persistence for delegation records, supplied by the chat layer. */
    @Volatile
    var runStore: CodexRunStore? = null

    /**
     * Resolves the workspace for a delegation the user did not pick one for.
     *
     * The chat path cannot open a directory picker mid-conversation, so it supplies the
     * workspace to use once `/v1/info` is known. Returning empty is an error, never a guess.
     */
    @Volatile
    var defaultWorkspace: ((CodexEnvelope) -> String)? = null

    private class ActiveRun(val id: String) {
        @Volatile var stopRequested: Boolean = false
        @Volatile var stopSent: Boolean = false
        @Volatile var task: CodexTask? = null
        @Volatile var submitted: Boolean = false
    }

    /** One run at a time: a chat may hold a single delegation. */
    @Volatile
    private var active: ActiveRun? = null

    @Volatile
    private var pendingStopId: String = ""

    @Volatile
    private var info: CodexEnvelope? = null

    override fun capabilities() = ChatBackendCapabilities(
        tools = setOf(TOOL_NAME),
        images = true,
        maxRounds = 1,
        resumable = true,
        deliversFiles = true,
        requiresApproval = true,
    )

    override suspend fun run(request: ChatRequest, handlers: ChatHandlers): ChatRunResult =
        runRequest(request, handlers)

    suspend fun startReserved(run: RunRecord, handlers: ChatHandlers) {
        check(run.canStart())
        runRequest(ChatRequest(run.sessionId, run.taskText), handlers, run)
    }

    private suspend fun runRequest(
        request: ChatRequest,
        handlers: ChatHandlers,
        reserved: RunRecord? = null,
    ): ChatRunResult {
        check(active == null) { "本聊天已有 Codex 委托，请等待或停止后再试" }
        val previous = if (request.continueRunId.isNotEmpty()) loadRun(request.continueRunId, request.sessionId) else null
        val saved = if (reserved == null) resolveConnection(previous) else null
        val target = (reserved ?: previous)?.let { Target(it.connectionId, it.workspaceId, it.model, it.effort) }
            ?: run {
                val picker = selector ?: throw ChatBackendUnavailableException("请先在 Codex 页选择电脑和工作目录")
                picker.select(checkNotNull(saved), request.text, request.imagePaths.size)
                    ?: throw CodexValidationException("用户取消委托")
            }

        val current = ActiveRun(reserved?.id ?: newRunId())
        active = current
        if (pendingStopId == current.id) current.stopRequested = true
        handlers.onRunCreated(current.id)
        val run = reserved ?: RunRecord(
            id = current.id,
            sessionId = request.sessionId,
            connectionId = target.connectionId,
            workspaceId = target.workspaceId,
            requestId = newRunId(),
            taskText = request.text,
            createdAt = now(),
        )
        try {
            connect(target.connectionId, previous?.connectionIdentity ?: run.connectionIdentity)
            // An empty workspace means "the caller could not ask"; resolve it from /v1/info.
            if (run.workspaceId.isEmpty()) {
                val resolved = defaultWorkspace?.invoke(info ?: CodexEnvelope())
                    ?: throw CodexValidationException("请先在 Codex 页选择电脑和工作目录")
                if (resolved.isEmpty()) throw CodexValidationException("电脑端尚未提供可用的工作目录")
                run.workspaceId = resolved
            }
            val workspace = info?.workspaces?.firstOrNull { it.id == run.workspaceId }
                ?: throw CodexValidationException("电脑端已移除此工作目录，请重新选择")
            val models = info?.models.orEmpty()
            if (models.isEmpty()) throw CodexValidationException("电脑端尚未提供可用的 Codex 模型")
            val model = if (target.model.isEmpty()) {
                models.firstOrNull { it.isDefault } ?: models.first()
            } else {
                models.firstOrNull { it.model.ifEmpty { it.id } == target.model }
                    ?: throw CodexValidationException("电脑端可用的模型已变更，请重新发起委托并选择")
            }
            if (target.effort.isNotEmpty()) {
                val advertised = model.supportedReasoningEfforts.any { it.reasoningEffort == target.effort }
                // Older connectors may report the default without enumerating the supported efforts.
                val legacyDefault = (previous != null || run.durable && run.taskId.isNotEmpty()) &&
                    model.supportedReasoningEfforts.isEmpty() &&
                    target.effort == model.defaultReasoningEffort
                if (target.model.isEmpty() || (!advertised && !legacyDefault)) {
                    throw CodexValidationException("电脑端可用的思考强度已变更，请重新发起委托并选择")
                }
            }
            run.computerName = info?.name?.ifEmpty { "Codex 电脑" } ?: "Codex 电脑"
            run.workspaceName = workspace.name
            run.model = model.model.ifEmpty { model.id }
            run.effort = if (target.model.isEmpty()) model.defaultReasoningEffort else target.effort
            transport.setArtifactChunkBytes(info?.artifactChunkBytes ?: 0L)
            val initialTurn = turnBody(run.requestId, request.text, emptyList(), run.model, run.effort)

            val taskId = if (run.durable && run.taskId.isNotEmpty()) {
                // A failed upload has a known empty desktop session. Resume that session,
                // never an unrelated desktop session or one that somebody already used.
                readEmptyReservedTask(run)
                run.taskId
            } else if (previous != null) {
                run.taskId = previous.taskId
                val envelope = transport.get("/v1/tasks/${previous.taskId}", timeoutMs = POLL_TIMEOUT_MS)
                val task = envelope.task
                if (task == null || task.id != previous.taskId || task.workspaceId != previous.workspaceId ||
                    task.lastRequestId != previous.requestId || task.turnId != previous.turnId ||
                    task.status != "completed"
                ) {
                    throw CodexValidationException("原会话已被其他端更新或仍在执行，请同步原结果或新建委托")
                }
                current.task = task
                task.id
            } else {
                if (run.durable) {
                    coroutineContext.ensureActive()
                    stopBeforeSubmission(run, current)
                    run.creatingTask = true
                    run.status = "starting"
                    saveRun(run)
                }
                val created = transport.postTyped(
                    "/v1/tasks",
                    CodexCreateBody(workspaceId = run.workspaceId, model = run.model, effort = run.effort),
                )
                if (run.durable && created.task?.workspaceId != run.workspaceId) {
                    throw CodexValidationException("电脑返回的新会话未能核实工作目录")
                }
                created.task?.id ?: throw CodexValidationException("电脑未返回有效的新会话")
            }
            if (!CodexTypes.isValidTaskId(taskId)) throw CodexValidationException("电脑返回的会话编号无效")
            run.taskId = taskId
            if (run.durable) {
                run.creatingTask = false
                saveRun(run)
                stopBeforeSubmission(run, current)
            }

            val attachments = if (run.durable && run.attachments.isNotEmpty()) {
                uploadReservedAttachments(run, current, handlers).also {
                    // A desktop user may have changed the session while attachments were in flight.
                    readEmptyReservedTask(run)
                    stopBeforeSubmission(run, current)
                }
            } else uploadImages(run, request.imagePaths)
            val turnBody = if (attachments.isEmpty()) initialTurn
                else turnBody(run.requestId, request.text, attachments, run.model, run.effort)
            coroutineContext.ensureActive()
            // Record intent before the POST so a lost answer is reconciled by reading.
            run.status = "starting"
            run.error = ""
            run.submitted = true
            saveRun(run)
            current.submitted = true
            handlers.onStatus("starting", "任务正在下发，若断线将同步原任务")
            val turn = try {
                transport.postTyped("/v1/tasks/$taskId/turns", turnBody)
            } catch (e: CodexTransportException) {
                // Only a read may recover from a lost turn response.
                transport.get("/v1/tasks/$taskId", timeoutMs = POLL_TIMEOUT_MS)
            }
            accept(turn, run, current, handlers)
            val finished = follow(run, current, handlers)
            if (run.durable) return settleDurable(finished, run, current, handlers)
            val result = resultOf(finished, run.turnId, current, handlers)
            run.answer = result.answer
            run.error = result.error
            run.status = result.status
            run.files = result.files
            saveRun(run)
            return result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (run.durable && current.stopRequested && !run.submitted && !run.creatingTask) {
                run.status = "cancelled"
                run.error = "任务尚未下发"
                saveRun(run)
            }
            if (run.durable) recordProblem(run, e)
            when (e) {
                is ChatBackendUnavailableException -> throw e
                is CodexValidationException, is CodexTransportException ->
                    throw CodexRunException(e.message ?: "Codex 委托失败", current.submitted, current.id)
                else -> throw e
            }
        } finally {
            active = null
        }
    }

    private fun stopBeforeSubmission(run: RunRecord, current: ActiveRun) {
        if (!current.stopRequested) return
        run.status = "cancelled"
        run.error = "任务尚未下发"
        saveRun(run)
        throw CodexValidationException(run.error)
    }

    override fun cancel(runId: String) {
        if (runId.isNotEmpty()) pendingStopId = runId
        active?.let { run -> if (runId.isEmpty() || run.id == runId) run.stopRequested = true }
        transport.cancelTaskUpdates()
        transport.cancelUploads()
    }

    private suspend fun connect(connectionId: String, expectedIdentity: String = "") {
        val connection = credentials.load(connectionId)
            ?: throw CodexValidationException("原电脑连接已删除，请先在 Codex 页重新配对")
        if (expectedIdentity.isNotEmpty() && connectionIdentity(connection) != expectedIdentity) {
            throw CodexValidationException("原配对已变更，请到原电脑查看此任务")
        }
        transport.configure(connection)
        val envelope = transport.get("/v1/info", timeoutMs = SHORT_TIMEOUT_MS)
        if (envelope.ready != true || envelope.permissionSettingsSupported != true ||
            envelope.artifactsSupported != true
        ) {
            throw ChatBackendUnavailableException("请更新并启动 PC Codex 连接器，需支持权限设置和文件回传")
        }
        info = envelope
        transport.setArtifactChunkBytes(envelope.artifactChunkBytes ?: 0L)
    }

    private suspend fun uploadImages(run: RunRecord, paths: List<String>): List<String> {
        if (paths.isEmpty()) return emptyList()
        if (paths.size > MAX_IMAGES) throw CodexValidationException("一次最多委托 $MAX_IMAGES 张当前消息的图片")
        val ids = ArrayList<String>(paths.size)
        for (path in paths) {
            coroutineContext.ensureActive()
            val file = File(path)
            if (!file.isFile || file.length() !in 1..CodexTypes.MAX_FILE_BYTES) {
                throw CodexValidationException("单张图片需小于 8 MB")
            }
            val encoded = java.util.Base64.getEncoder().encodeToString(file.readBytes())
            val envelope = transport.postTyped(
                CodexTransport.UPLOAD_ROUTE,
                CodexUploadBody(workspaceId = run.workspaceId, name = file.name, base64 = encoded, image = true),
            )
            ids += envelope.attachment?.id ?: throw CodexValidationException("电脑未确认图片上传")
        }
        return ids
    }

    private suspend fun readEmptyReservedTask(run: RunRecord) {
        if (!CodexTypes.isValidTaskId(run.taskId)) throw CodexValidationException("电脑返回的会话编号无效")
        val task = transport.get("/v1/tasks/${run.taskId}", timeoutMs = SHORT_TIMEOUT_MS).task
        if (task == null || task.id != run.taskId || task.workspaceId != run.workspaceId ||
            task.status != "idle" || task.turnId.isNotEmpty() || !task.lastRequestId.isNullOrEmpty()
        ) {
            run.status = "failed"
            throw CodexValidationException("电脑端会话已变化，任务未下发")
        }
    }

    private suspend fun uploadReservedAttachments(run: RunRecord, current: ActiveRun, handlers: ChatHandlers): List<String> {
        val ids = run.uploadedAttachmentIds.toMutableList()
        val attachments = run.attachments
        if (ids.size > attachments.size || ids.any { !CodexTypes.isValidTaskId(it) } || ids.toSet().size != ids.size) {
            throw CodexValidationException("已上传附件的回执无效，任务未下发")
        }
        run.status = "uploading"
        run.error = ""
        saveRun(run)
        for (index in ids.size until attachments.size) {
            coroutineContext.ensureActive()
            stopBeforeSubmission(run, current)
            handlers.onStatus("uploading", "正在上传附件 ${index + 1}/${attachments.size}")
            val source = attachments[index]
            val bytes = source.verifiedBytes()
            stopBeforeSubmission(run, current)
            val upload = transport.postTyped(
                CodexTransport.UPLOAD_ROUTE,
                CodexUploadBody(run.workspaceId, source.name, java.util.Base64.getEncoder().encodeToString(bytes), image = source.image),
            ).attachment
            if (upload == null || !CodexTypes.isValidTaskId(upload.id) || upload.id in ids ||
                upload.name != source.name || upload.size != source.size.toLong() || upload.image != source.image
            ) throw CodexValidationException("电脑未确认附件上传，任务未下发")
            ids += upload.id
            run.uploadedAttachmentIds = ids.toList()
            saveRun(run)
        }
        return ids
    }

    /**
     * Drives the task until it leaves a busy state.
     *
     * A stop is only shown as requested; it becomes "stopped" when the PC confirms.
     */
    private suspend fun follow(run: RunRecord, current: ActiveRun, handlers: ChatHandlers): CodexTask {
        var failures = 0
        val deadline = now() + followTimeoutMs
        while (true) {
            coroutineContext.ensureActive()
            var task = current.task ?: throw CodexValidationException("未收到任务状态")
            if (current.stopRequested && !current.stopSent) {
                if (run.durable) {
                    task = accept(
                        transport.get("/v1/tasks/${run.taskId}", timeoutMs = POLL_TIMEOUT_MS), run, current, handlers,
                    )
                    if (!CodexTypes.taskIsBusy(task.status) || run.turnId.isEmpty()) return task
                }
                current.stopSent = true
                handlers.onStatus("stopping", "正在停止任务，等待电脑端确认")
                val envelope = try {
                    transport.post("/v1/tasks/${task.id}/interrupt", emptyPatch(), timeoutMs = SHORT_TIMEOUT_MS)
                } catch (e: CodexTransportException) {
                    throw CodexValidationException("停止请求未确认，远端可能仍在运行，请同步后重试停止")
                }
                accept(envelope, run, current, handlers)
                continue
            }
            if (!CodexTypes.taskIsBusy(task.status) || run.durable && task.status == "waitingApproval") {
                handlers.onStatus(task.status, task.error)
                return task
            }
            if (now() > deadline) {
                throw CodexTransportException("远端任务尚未确认结束，可在本条卡片继续同步或请求停止")
            }
            val suffix = if (info?.taskUpdatesSupported == true) {
                "?revision=${task.revision}&waitMs=12000" +
                    if (info?.taskDeltaSupported == true) "&sync=delta" else ""
            } else {
                ""
            }
            try {
                // A long poll waits up to waitMs on the server, so the caller-side timeout
                // must exceed that but still fit inside one platform bridge call.
                val envelope = transport.get("/v1/tasks/${task.id}$suffix", timeoutMs = POLL_TIMEOUT_MS)
                try {
                    accept(envelope, run, current, handlers)
                } catch (e: CodexStaleDeltaException) {
                    // An unusable delta means a full resync, never a resend of the turn.
                    accept(
                        transport.get("/v1/tasks/${task.id}", timeoutMs = POLL_TIMEOUT_MS),
                        run, current, handlers,
                    )
                }
                failures = 0
                if (suffix.isEmpty()) delay(1200)
            } catch (e: CodexTransportException) {
                failures += 1
                if (failures >= MAX_FOLLOW_FAILURES) throw e
                handlers.onStatus("running", "连接不稳定，正在同步原任务（$failures/$MAX_FOLLOW_FAILURES）")
                delay(failures * 1500L)
            }
        }
    }

    /** Refresh one pinned turn. A plain refresh only sends GETs, including file downloads. */
    suspend fun refreshReserved(
        run: RunRecord,
        handlers: ChatHandlers,
        approval: CodexApprovalBody? = null,
        interrupt: Boolean = false,
    ) {
        check(run.durable && run.submitted && CodexTypes.isValidTaskId(run.taskId))
        val current = ActiveRun(run.id)
        current.submitted = true
        active = current
        if (pendingStopId == current.id) current.stopRequested = true
        try {
            connect(run.connectionId, run.connectionIdentity)
            var task = accept(transport.get("/v1/tasks/${run.taskId}", timeoutMs = POLL_TIMEOUT_MS), run, current, handlers)
            val shouldInterrupt = interrupt || current.stopRequested
            if (approval != null || shouldInterrupt) {
                require(task.turnId.isNotEmpty() && task.turnId == run.turnId && CodexTypes.taskIsBusy(task.status)) {
                    "原任务当前没有可操作的执行轮次"
                }
                if (shouldInterrupt) {
                    current.stopSent = true
                    task = accept(
                        transport.post("/v1/tasks/${task.id}/interrupt", emptyPatch(), timeoutMs = SHORT_TIMEOUT_MS),
                        run, current, handlers,
                    )
                } else if (approval != null) {
                    validateApproval(task, approval)
                    accept(transport.postTyped("/v1/tasks/${task.id}/approvals", approval), run, current, handlers)
                    task = follow(run, current, handlers)
                }
            }
            settleDurable(task, run, current, handlers)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            recordProblem(run, error)
        } finally {
            active = null
        }
    }

    private fun validateApproval(task: CodexTask, action: CodexApprovalBody) {
        val approval = task.approvals.firstOrNull { it.id == action.id }
            ?: throw CodexValidationException("该申请已经关闭，请查看同步结果")
        val valid = when (action.decision) {
            "accept" -> approval.kind != "question" && approval.canAccept && action.answers.isEmpty()
            "decline" -> approval.kind != "question" && action.answers.isEmpty()
            "answer" -> approval.kind == "question" &&
                action.answers.size == approval.questions.size &&
                action.answers.map { it.id }.toSet() == approval.questions.map { it.id }.toSet() &&
                action.answers.all { it.text.isNotBlank() && it.text.length <= 4000 }
            else -> false
        }
        if (!valid) throw CodexValidationException("本次审批或回答无效")
    }

    private fun accept(
        envelope: CodexEnvelope,
        run: RunRecord,
        current: ActiveRun,
        handlers: ChatHandlers,
    ): CodexTask {
        // A long poll that times out without a change answers `unchanged` with no task. That
        // is the normal steady state while the PC works, not an error.
        if (envelope.unchanged && envelope.task == null && envelope.taskDelta == null) {
            return current.task ?: throw CodexValidationException("未收到任务状态")
        }
        val merged = CodexTypes.mergeTask(current.task, envelope)
            ?: throw CodexValidationException("未收到任务状态")
        if (merged.id != run.taskId || merged.workspaceId != run.workspaceId ||
            merged.lastRequestId != run.requestId || merged.status == "unknown" ||
            (run.durable && (merged.lastRequestConfirmed == false ||
                (run.turnId.isNotEmpty() && merged.turnId != run.turnId) || merged.revision < run.revision))
        ) {
            throw CodexValidationException("远端执行状态尚未确认或会话已变化，请手动同步，勿重复下发")
        }
        // A concurrent long poll may have already applied a newer revision.
        val existing = current.task
        if (existing != null && merged.revision < existing.revision) return existing
        current.task = merged
        if (merged.turnId.isNotEmpty()) run.turnId = merged.turnId
        if (run.durable) recordSnapshot(merged, run) else run.status = merged.status
        if (merged.status == "waitingApproval") {
            handlers.onStatus("waitingApproval", "有操作等待你的确认，请查看对话中的申请")
        }
        return merged
    }

    private fun recordSnapshot(task: CodexTask, run: RunRecord) {
        val offered = task.artifacts.filter { run.turnId.isNotEmpty() && it.turnId == run.turnId }
        CodexTypes.validateTurnArtifacts(offered)
        val local = run.files.filter { it.localPath.isNotEmpty() }.associateBy { it.id }
        val currentItems = task.items.filter { item ->
            run.turnId.isNotEmpty() && item.kind == "assistant" && (item.turnId ?: item.id.substringBefore(':')) == run.turnId
        }
        run.revision = task.revision
        run.approvals = if (run.turnId.isNotEmpty() && CodexTypes.taskIsBusy(task.status)) task.approvals else emptyList()
        val answer = currentItems.joinToString("\n\n") { it.text }
        if (answer.isNotBlank()) run.answer = answer
        val subject = currentItems.asReversed().firstNotNullOfOrNull { item ->
            val line = item.text.trimStart().lineSequence().first().trimEnd()
            val value = line.removePrefix("今日选题：").trim()
            value.takeIf { line.startsWith("今日选题：") && it.length in 1..80 && it.none { c -> c in "{}`" } }
        }
        if (subject != null) run.dailySubject = subject
        run.files = offered.map { artifact ->
            val existing = local[artifact.id]?.takeIf { it.sha256 == artifact.sha256 && File(it.localPath).isFile }
            existing ?: artifact.asChatArtifact()
        } + local.values.filter { saved -> offered.none { it.id == saved.id } && File(saved.localPath).isFile }
        run.status = if (task.status == "interrupted") "cancelled" else task.status
        run.error = task.error
        saveRun(run)
    }

    private suspend fun settleDurable(task: CodexTask, run: RunRecord, current: ActiveRun, handlers: ChatHandlers): ChatRunResult {
        if (!CodexTypes.taskIsBusy(task.status)) {
            val offered = task.artifacts.filter { run.turnId.isNotEmpty() && it.turnId == run.turnId }
            val failures = mutableListOf(task.error, task.artifactWarning)
            for (artifact in offered) {
                coroutineContext.ensureActive()
                try {
                    run.status = "receiving"
                    saveRun(run)
                    val path = artifacts.receive(task.id, artifact, transport)
                    val saved = artifact.asChatArtifact(path)
                    run.files = run.files.map { if (it.id == saved.id) saved else it }
                    saveRun(run)
                    handlers.onArtifact(saved)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    failures += "${artifact.name}：${error.message ?: "接收失败"}"
                }
            }
            run.error = failures.filter { it.isNotEmpty() }.joinToString("\n")
            run.status = if (task.status == "interrupted") "cancelled" else task.status
            saveRun(run)
        }
        return ChatRunResult(run.status == "completed" && run.error.isEmpty(), run.status, current.id, run.answer, run.files, run.error)
    }

    private fun CodexArtifact.asChatArtifact(path: String = "") =
        ChatArtifact(id, name, mimeType, size, path, sha256, turnId, createdAt)

    private fun recordProblem(run: RunRecord, error: Exception) {
        if (run.status == "cancelled") return
        run.status = when {
            run.creatingTask && run.taskId.isEmpty() -> "submissionUnknown"
            run.submitted && run.status !in setOf("completed", "failed") -> "disconnected"
            run.submitted -> run.status
            run.status == "uploading" || run.status == "uploadFailed" -> "uploadFailed"
            else -> "failed"
        }
        run.error = error.message ?: "Codex 委托连接中断"
        saveRun(run)
    }

    private suspend fun resultOf(
        task: CodexTask,
        turnId: String,
        current: ActiveRun,
        handlers: ChatHandlers,
    ): ChatRunResult {
        val answer = task.items
            .filter { it.kind == "assistant" && (it.turnId ?: it.id.substringBefore(':')) == turnId }
            .joinToString("\n\n") { it.text }
        if (task.status != "completed") {
            return ChatRunResult(
                ok = false,
                status = if (task.status == "interrupted") "cancelled" else task.status,
                runId = current.id,
                answer = answer,
                error = task.error,
            )
        }
        val delivered = task.artifacts.filter { turnId.isNotEmpty() && it.turnId == turnId }
        CodexTypes.validateTurnArtifacts(delivered)
        handlers.onStatus("receiving", "正在接收交付文件")
        val saved = ArrayList<ChatArtifact>(delivered.size)
        val failures = StringBuilder()
        for (artifact in delivered) {
            coroutineContext.ensureActive()
            try {
                val path = artifacts.receive(task.id, artifact, transport) { received, total ->
                    val percent = if (total > 0) received * 100 / total else 0
                    handlers.onStatus("receiving", "接收 ${artifact.name} · $percent%")
                }
                val chatArtifact = ChatArtifact(
                    id = artifact.id,
                    name = artifact.name,
                    mimeType = artifact.mimeType,
                    size = artifact.size,
                    localPath = path,
                    sha256 = artifact.sha256,
                    turnId = artifact.turnId,
                    createdAt = artifact.createdAt,
                )
                saved += chatArtifact
                handlers.onArtifact(chatArtifact)
            } catch (e: Exception) {
                if (failures.isNotEmpty()) failures.append('\n')
                failures.append(artifact.name).append("：").append(e.message)
            }
        }
        return ChatRunResult(
            ok = saved.size == delivered.size && task.artifactWarning.isEmpty() && failures.isEmpty(),
            status = "completed",
            runId = current.id,
            answer = answer,
            files = saved,
            error = listOf(task.artifactWarning, failures.toString()).filter { it.isNotEmpty() }.joinToString("\n"),
        )
    }

    private fun resolveConnection(previous: RunRecord? = null): CodexSavedConnection =
        if (previous != null) {
            credentials.list().firstOrNull { it.id == previous.connectionId }
                ?: throw CodexValidationException("原电脑连接已删除或身份已变更，请先在 Codex 页重新配对")
        } else {
            credentials.list().firstOrNull()
                ?: throw ChatBackendUnavailableException("尚未配对任何电脑，请先在 Codex 页创建连接")
        }

    private fun saveRun(run: RunRecord) {
        run.updatedAt = now()
        try {
            runStore?.save(run)
        } catch (_: Exception) {
            throw CodexValidationException("无法保存手机端 Codex 委托状态")
        }
    }

    private fun loadRun(id: String, sessionId: String): RunRecord {
        if (!CodexTypes.isValidRunId(id)) throw CodexValidationException("委托编号无效")
        val run = runStore?.load(id) ?: throw CodexValidationException("未找到该 Codex 委托，请从本聊天选择有效的委托编号")
        if (run.sessionId != sessionId) throw CodexValidationException("只能继续本聊天中已完成的 Codex 委托")
        if (run.status != "completed" || !run.submitted || !CodexTypes.isValidTaskId(run.taskId)) {
            throw CodexValidationException("只能继续本聊天中已完成的 Codex 委托；状态不明时请先同步原卡片")
        }
        return run
    }

    private fun emptyPatch() = json.parseToJsonElement(EMPTY_PATCH)

    private fun newRunId(): String = java.util.UUID.randomUUID().toString()

    /** Which computer and workspace a run targets. */
    data class Target(val connectionId: String, val workspaceId: String, val model: String = "", val effort: String = "")

    fun interface TargetSelector {
        /** @return the chosen target, or `null` when the user dismissed the picker. */
        suspend fun select(connection: CodexSavedConnection, task: String, imageCount: Int): Target?
    }

    /** One persisted delegation, mirroring `CodexChatRun`. */
    @kotlinx.serialization.Serializable
    data class RunRecord(
        val id: String,
        val sessionId: String,
        val connectionId: String,
        var workspaceId: String,
        val requestId: String,
        val taskText: String,
        val createdAt: Long,
        var computerName: String = "",
        var workspaceName: String = "",
        var model: String = "",
        var effort: String = "",
        var taskId: String = "",
        var submitted: Boolean = false,
        var turnId: String = "",
        var status: String = "starting",
        var answer: String = "",
        var error: String = "",
        var updatedAt: Long = 0,
        var files: List<ChatArtifact> = emptyList(),
        val durable: Boolean = false,
        val connectionIdentity: String = "",
        var creatingTask: Boolean = false,
        var revision: Long = 0,
        var approvals: List<CodexApproval> = emptyList(),
        var dailySubject: String = "",
        val images: List<CodexImageSource> = emptyList(),
        @kotlinx.serialization.SerialName("uploadedImageIds")
        var uploadedAttachmentIds: List<String> = emptyList(),
        val classroomParts: List<CodexClassroomPart> = emptyList(),
    ) {
        val attachments: List<CodexReservedAttachment>
            get() = if (classroomParts.isNotEmpty()) classroomParts else images

        fun canStart(): Boolean = durable && !creatingTask && !submitted &&
            (status == "reserved" ||
                (attachments.isNotEmpty() && status in setOf("uploadFailed", "uploading", "starting") &&
                    CodexTypes.isValidTaskId(taskId)))
    }

    /** Storage for delegation records, implemented in the app layer. */
    interface CodexRunStore {
        fun load(id: String): RunRecord?
        fun save(run: RunRecord)
    }

    companion object {
        /** Digest of the paired credentials. A re-pair at the same origin cannot retarget a receipt. */
        fun connectionIdentity(connection: CodexConnection): String = MessageDigest.getInstance("SHA-256")
            .digest("${connection.origin}\u0000${connection.caCertificate}\u0000${connection.token}".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

        internal const val MAX_TURN_TEXT = 20_000
        internal const val MAX_TURN_BYTES = 64_000
        private val turnEncoder = Json { encodeDefaults = true }

        fun turnBody(requestId: String, text: String, attachments: List<String>, model: String, effort: String): CodexTurnBody {
            if (text.length > MAX_TURN_TEXT) throw CodexValidationException("委托内容超过 20,000 字符，请缩短后再发送")
            val body = CodexTurnBody(requestId, text, attachments, model, effort)
            fun size(value: CodexTurnBody): Int = turnEncoder.encodeToString(CodexTurnBody.serializer(), value)
                .toByteArray(Charsets.UTF_8).size
            if (size(body) > MAX_TURN_BYTES) throw CodexValidationException("委托请求超过 64,000 字节，请减少附带的内容")
            if (text.length + DELIVERY_INSTRUCTIONS.length > MAX_TURN_TEXT) return body
            val guided = body.copy(text = text + DELIVERY_INSTRUCTIONS)
            return if (size(guided) > MAX_TURN_BYTES) body else guided
        }

        const val TOOL_NAME: String = "run_codex_task"
        const val MAX_IMAGES: Int = 6
        const val MAX_FOLLOW_FAILURES: Int = 3
        /**
         * Timeout for one task-update exchange.
         *
         * A long poll may wait `waitMs=12000` on the server, and the platform bridge call
         * gives up around 60 s, so this leaves room for a slow network without ever
         * exceeding the bridge.
         */
        const val POLL_TIMEOUT_MS: Long = 35_000
        /** Deadline for a request that is expected to answer immediately. */
        const val SHORT_TIMEOUT_MS: Long = 20_000
        const val FOLLOW_TIMEOUT_MS: Long = 30L * 60 * 1000
        private const val EMPTY_PATCH = """{"id":"","decision":"","answers":[]}"""
        private const val DELIVERY_INSTRUCTIONS =
            "\n\n交付要求：完成后简述结果和验证情况；只为最终交付文件提供绝对路径 Markdown 链接，" +
                "成品优先保存到工作目录 outputs/。不要链接临时文件、凭据或依赖。"
    }
}

/** A Codex run that ended abnormally, carrying whether the remote outcome is known. */
class CodexRunException(
    message: String,
    val outcomeUnknown: Boolean,
    val runId: String,
) : Exception(message)

