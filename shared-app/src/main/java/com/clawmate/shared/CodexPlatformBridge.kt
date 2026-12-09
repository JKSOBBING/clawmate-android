package com.clawmate.shared

import android.content.Context
import android.util.AtomicFile
import com.clawmate.platform.codex.ChatArtifact
import com.clawmate.platform.codex.ChatBackendUnavailableException
import com.clawmate.platform.codex.ChatHandlers
import com.clawmate.platform.codex.ChatRequest
import com.clawmate.platform.codex.ChatRunResult
import com.clawmate.platform.codex.CodexApproval
import com.clawmate.platform.codex.CodexApprovalBody
import com.clawmate.platform.codex.CodexArtifactStore
import com.clawmate.platform.codex.CodexAuthException
import com.clawmate.platform.codex.CodexBackend
import com.clawmate.platform.codex.CodexClassroomPackage
import com.clawmate.platform.codex.CodexClassroomSelection
import com.clawmate.platform.codex.CodexConnection
import com.clawmate.platform.codex.CodexCredentialStore
import com.clawmate.platform.codex.CodexHttpException
import com.clawmate.platform.codex.CodexImageSource
import com.clawmate.platform.codex.CodexNetworkException
import com.clawmate.platform.codex.CodexRunException
import com.clawmate.platform.codex.CodexTransport
import com.clawmate.platform.codex.CodexTypes
import com.clawmate.platform.codex.EncryptedCodexSecretStorage
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.ExperimentalSerializationApi
// codexRequest is one bounded HTTP exchange, so blocking the bridge thread is acceptable
// there; a delegation is not, and uses start/poll instead.
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * ArkTS-facing side of the Codex feature.
 *
 * The shared ArkTS page keeps all protocol logic; this class only supplies what needs the
 * Android platform:
 *
 *  - `codexRequest`: performs one HTTPS exchange through [CodexTransport], which refuses
 *    redirects and never resends on its own;
 *  - `codexCancel`: aborts the in-flight request with that id;
 *  - `codexConnection*`: encrypted credential storage;
 *  - `codexRunTask`: runs one chat delegation through [CodexBackend].
 *
 * Every method returns JSON and never throws across the bridge, so an ArkTS caller always
 * receives a structured error it can display.
 */
@OptIn(ExperimentalSerializationApi::class)
class CodexPlatformBridge(private val context: Context) {

    // encodeDefaults matters on the way out as well as in: a field left at its default is
    // omitted, and the page then sees `undefined` instead of the value. That silently made
    // `canAccept` disappear, so the approval card could not be accepted — the same class of
    // bug as the missing `attachments` in a turn body.
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    /** Runs delegations off the bridge thread; they outlive a single poll. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Delegations in flight, keyed by the id handed to ArkTS. */
    private val codexRuns = ConcurrentHashMap<String, CodexRunState>()

    /**
     * One in-flight HTTP exchange, so `codexRequest` never blocks the bridge thread.
     *
     * The value is settled exactly once and collected by the next poll.
     */
    private class ExchangeSlot(val requestId: String, val discardResult: (String) -> Unit = {}) {
        lateinit var job: Job
        @Volatile var result: String? = null
        private var abandoned = false

        @Synchronized
        fun complete(value: String) {
            if (abandoned) discardResult(value) else result = value
        }

        @Synchronized
        fun cancel() {
            abandoned = true
            result?.let(discardResult)
            result = null
            job.cancel()
        }
    }

    private val exchanges = ConcurrentHashMap<String, ExchangeSlot>()

    /**
     * Collects the answer to a [codexRequestStart].
     *
     * @return `{"status":"pending"}` until the exchange finishes, then the same JSON the
     *   blocking form used to return. An unknown ticket reports `expired`, which happens when
     *   the caller polled again after collecting.
     */
    fun codexRequestPoll(ticket: String): String {
        val slot = exchanges[ticket]
            ?: return buildJsonObject { put("status", "expired") }.toString()
        val done = slot.result
        if (done == null) {
            return buildJsonObject { put("status", "pending") }.toString()
        }
        return if (exchanges.remove(ticket, slot)) done else buildJsonObject { put("status", "expired") }.toString()
    }

    /** Cancels a pending exchange without resubmitting it. */
    fun codexRequestCancel(ticket: String): Boolean {
        exchanges.remove(ticket)?.cancel()
        return true
    }

    /** Releases running delegations; their remote tasks keep running on the PC. */
    fun close() {
        codexRuns.clear()
        scope.coroutineContext[Job]?.cancel()
        exchanges.keys.toList().forEach { ticket -> exchanges.remove(ticket)?.cancel() }
        transports.values.forEach { it.transport.close() }
        transports.clear()
    }

    private val credentials: CodexCredentialStore by lazy {
        CodexCredentialStore(EncryptedCodexSecretStorage.open(context.applicationContext))
    }

    private data class ActiveConnection(val credentials: CodexConnection, val transport: CodexTransport)
    private val transports = ConcurrentHashMap<String, ActiveConnection>()

    private fun newTransport(connection: CodexConnection): CodexTransport =
        CodexTransport(clientFactory = { ca -> CodexTransport.defaultClient(ca) }).apply { configure(connection) }

    private fun transportFor(connection: CodexConnection, authenticated: Boolean): CodexTransport {
        if (!authenticated) return newTransport(connection)
        return checkNotNull(transports.compute(connection.origin) { _, previous ->
            if (previous?.credentials == connection) previous
            else ActiveConnection(connection, newTransport(connection)).also { previous?.transport?.close() }
        }).transport
    }

    /**
     * Performs one request.
     *
     * @param raw JSON matching the ArkTS `CodexNativeRequest` shape.
     * @return JSON matching `CodexNativeResponse`; `failure` is set instead of throwing.
     */
    fun codexRequest(raw: String): String {
        val request = try {
            json.parseToJsonElement(raw).jsonObject
        } catch (e: Exception) {
            return failure("请求格式无效", transportFailure = false, gzipUnsupported = false)
        }
        val origin = request.text("origin")
        val route = request.text("route")
        val method = request.text("method").ifEmpty { "GET" }
        val id = request.text("id")
        if (origin.isEmpty() || route.isEmpty() || !route.startsWith("/")) {
            return failure("连接地址无效，请重新配对", transportFailure = false, gzipUnsupported = false)
        }
        return try {
            val authenticated = (request["authenticated"] as? JsonPrimitive)?.content != "false"
            val connection = CodexConnection(origin, request.text("token"), request.text("caCertificate"))
            val body = request["body"]?.jsonPrimitiveOrNull()?.content
            // Honour the caller's deadline: a bridge call cannot block indefinitely, and the
            // page already knows how long it is prepared to wait.
            val requestedTimeout = (request["timeoutMs"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
            // A long poll (waitMs=12000) plus network slack can occupy this thread for tens
            // of seconds. Blocking the bridge thread that long is what the system reports as
            // an ANR, so the exchange runs on a coroutine and the caller polls for it.
            val ticket = java.util.UUID.randomUUID().toString()
            val slot = ExchangeSlot(id)
            slot.job = scope.launch(start = CoroutineStart.LAZY) {
                val outcome = try {
                    val transport = transportFor(connection, authenticated)
                    val envelope = try {
                        if (method == "POST") {
                            transport.post(route, json.parseToJsonElement(body ?: "{}"), authenticated, requestedTimeout)
                        } else {
                            transport.get(route, authenticated, requestedTimeout)
                        }
                    } finally {
                        if (!authenticated) transport.close()
                    }
                    buildJsonObject {
                        put("status", 200)
                        put("text", json.encodeToString(com.clawmate.platform.codex.CodexEnvelope.serializer(), envelope))
                        put("gzipUnsupported", false)
                        put("failure", "")
                        put("transportFailure", false)
                    }.toString()
                } catch (e: Exception) {
                    failureJson(e)
                }
                slot.complete(outcome)
            }
            exchanges[ticket] = slot
            slot.job.start()
            return buildJsonObject { put("ticket", ticket) }.toString()
        } catch (e: Exception) {
            failureJson(e)
        }
    }

    /**
     * Turns an exchange failure into the reply the page expects.
     *
     * Network failures are reported independently of whether they can be retried.
     */
    private fun failureJson(e: Exception): String = when (e) {
        is CodexAuthException -> httpFailure(401, e)
        is CodexHttpException -> httpFailure(e.status, e)
        is CodexNetworkException -> failure(e.message.orEmpty(), transportFailure = true, gzipUnsupported = false)
        else -> failure(e.message ?: "Codex 请求失败", transportFailure = false, gzipUnsupported = false)
    }

    private fun httpFailure(status: Int, error: Exception): String = buildJsonObject {
        put("status", status)
        put("text", buildJsonObject { put("error", error.message.orEmpty()) }.toString())
    }.toString()

    /** Cancels the request with [id]. Safe to call for an unknown id. */
    fun codexCancel(id: String): Boolean {
        exchanges.entries.filter { it.value.requestId == id }.forEach { (ticket, _) ->
            codexRequestCancel(ticket)
        }
        return true
    }

    fun codexConnectionList(): String = runCatching {
        json.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(com.clawmate.platform.codex.CodexSavedConnection.serializer()),
            credentials.list(),
        )
    }.getOrElse { "[]" }

    fun codexConnectionLoad(id: String): String {
        val connection = runCatching { credentials.load(id) }.getOrNull() ?: return ""
        return json.encodeToString(CodexConnection.serializer(), connection)
    }

    fun codexConnectionSave(raw: String): String {
        val request = json.parseToJsonElement(raw).jsonObject
        val saved = credentials.save(
            CodexConnection(
                origin = request.text("origin"),
                token = request.text("token"),
                caCertificate = request.text("caCertificate"),
            ),
            request.text("name"),
        )
        return json.encodeToString(com.clawmate.platform.codex.CodexSavedConnection.serializer(), saved)
    }

    fun codexConnectionForget(id: String): Boolean {
        credentials.forget(id)
        return true
    }

    /**
     * Starts one chat delegation and returns its id immediately.
     *
     * A delegation can run for many minutes. Blocking the bridge thread that long would hit
     * the platform's call timeout (observed at 60 s), so this follows the same start/poll
     * shape as `imagePrepareStart`: work runs on a coroutine and the caller polls.
     *
     * @return `{"id": "<runId>"}` or `{"id": "", "failure": "..."}`.
     */
    fun codexRunTaskStart(raw: String): String {
        val request = try {
            json.parseToJsonElement(raw).jsonObject
        } catch (e: Exception) {
            return buildJsonObject { put("id", ""); put("failure", "委托参数无效") }.toString()
        }
        val text = request.text("task")
        if (text.isEmpty()) {
            return buildJsonObject { put("id", ""); put("failure", "task 不能为空") }.toString()
        }
        val continueRunId = request.text("continueRunId")
        val sessionId = request.text("sessionId").ifEmpty { "chat" }
        val expectedOrigin = request.text("expectedOrigin")
        val target = CodexBackend.Target(request.text("connectionId"), request.text("workspaceId"),
            request.text("model"), request.text("effort"))
        if (continueRunId.isNotEmpty() && (expectedOrigin.isNotEmpty() ||
                target.connectionId.isNotEmpty() || target.workspaceId.isNotEmpty() ||
                target.model.isNotEmpty() || target.effort.isNotEmpty())) {
            return buildJsonObject { put("id", ""); put("failure", "请在 Codex 直接提问以附加新的本机记录") }.toString()
        }
        val runId = java.util.UUID.randomUUID().toString()
        codexRuns[runId] = CodexRunState(running = true)
        scope.launch {
            val state = codexRuns[runId] ?: return@launch
            val result = try {
                executeDelegation(text, continueRunId, sessionId, runId, expectedOrigin, target)
            } catch (e: Exception) {
                outcome("failed", runId, "", e.message ?: "Codex 委托失败")
            }
            state.complete(result)
        }
        return buildJsonObject { put("id", runId); put("failure", "") }.toString()
    }

    /**
     * Polls a delegation.
     *
     * @return `{"v":1,"status":"running"}` or `{"v":1,"status":"done","result":{...}}`.
     */
    fun codexRunTaskPoll(id: String): String {
        val state = codexRuns[id]
            ?: return buildJsonObject { put("v", 1); put("status", "missing") }.toString()
        val result = state.result
        return if (result == null) {
            buildJsonObject { put("v", 1); put("status", "running") }.toString()
        } else {
            codexRuns.remove(id)
            buildJsonObject {
                put("v", 1)
                put("status", "done")
                put("result", result)
            }.toString()
        }
    }

    /** Loads only a local result owned by the conversation displaying the card. */
    fun codexRunCard(id: String, sessionId: String): String {
        if (!CodexTypes.isValidRunId(id) || sessionId.isEmpty()) return ""
        val run = runStore.load(id)?.takeIf { it.sessionId == sessionId && it.id == id } ?: return ""
        return buildJsonObject {
            put("status", run.status)
            put("answer", run.answer)
            put("error", run.error)
            put("workspaceName", run.workspaceName)
            put("files", json.encodeToJsonElement(ListSerializer(ChatArtifact.serializer()), run.files))
        }.toString()
    }

    /** Abandons a delegation; the remote task keeps running and must be resynced. */
    fun codexRunTaskCancel(id: String): Boolean {
        codexRuns.remove(id)
        return true
    }

    /** Reserve the receipt before the caller adds its id to the originating chat or card. */
    fun codexDelegationReserve(raw: String): String = reserve(raw, classroom = false) {}

    /** Package classroom files on the IO scope before making the durable receipt discoverable. */
    fun codexClassroomReserveStart(raw: String): String {
        val ticket = java.util.UUID.randomUUID().toString()
        val slot = ExchangeSlot("classroom-reservation") { result ->
            runCatching {
                val receipt = json.parseToJsonElement(result).jsonObject
                val id = receipt.text("id")
                val run = if (CodexTypes.isValidRunId(id)) runStore.load(id) else null
                if (run?.sessionId?.startsWith("classroom-") == true) codexDelegationForget(id, run.sessionId)
            }
        }
        synchronized(exchanges) {
            if (exchanges.values.any { it.requestId == slot.requestId }) {
                return buildJsonObject { put("failure", "已有课堂资料正在准备，请稍后再试") }.toString()
            }
            slot.job = scope.launch(start = CoroutineStart.LAZY) {
                val result = reserve(raw, classroom = true) { coroutineContext.ensureActive() }
                slot.complete(result)
            }
            exchanges[ticket] = slot
            slot.job.start()
        }
        return buildJsonObject { put("ticket", ticket) }.toString()
    }

    private fun reserve(raw: String, classroom: Boolean, checkActive: () -> Unit): String {
        var failure = ""
        var packageId = ""
        val id = try {
            require(raw.length <= 400_000) { "委托请求过长，请减少附带的内容" }
            val request = json.parseToJsonElement(raw).jsonObject
            val task = request.text("task")
            val sessionId = request.text("sessionId")
            val connectionId = request.text("connectionId")
            val workspaceId = request.text("workspaceId")
            require(task.isNotBlank() && sessionId.isNotBlank() && sessionId.length <= 256) {
                "委托任务或本地会话无效"
            }
            require(workspaceId.isNotBlank() && workspaceId.length <= 2048 && connectionId.isNotBlank()) {
                "请先选择电脑和工作目录"
            }
            val connection = credentials.load(connectionId) ?: error("原电脑连接已移除，请重新配对")
            val expectedOrigin = request.text("expectedOrigin")
            require(expectedOrigin.isEmpty() || expectedOrigin == connection.origin) { "Codex 电脑已变化，本机记录未发送" }
            require(classroom == sessionId.startsWith("classroom-") && classroom == (request["classroomSelection"] != null)) {
                "课堂委托请求无效"
            }
            if (classroom) require(expectedOrigin.isNotEmpty()) { "请确认发送课堂资料的电脑地址" }
            val runId = java.util.UUID.randomUUID().toString()
            val requestId = java.util.UUID.randomUUID().toString()
            val model = request.text("model")
            val effort = request.text("effort")
            val title = request.text("title").trim().replace(Regex("[\\s\\p{Cntrl}]+"), " ").take(40)
            // The connector uses the first turn's leading text as the new desktop session title.
            val titledTask = if (title.isNotEmpty() && task.lineSequence().firstOrNull() != title) "$title\n\n$task" else task
            val paths = request["imagePaths"]?.let { payload ->
                require(payload is JsonArray && payload.size <= CodexBackend.MAX_IMAGES) { "委托图片数量无效" }
                payload.map { item ->
                    require(item is JsonPrimitive && item.isString && item.content.length in 1..1024) { "委托图片路径无效" }
                    item.content
                }
            }.orEmpty()
            if (classroom) require(paths.isEmpty()) { "课堂委托只发送已选择的课堂资料" }
            val images = CodexImageSource.seal(context.filesDir, sessionId, paths)
            val classroomParts = if (classroom) {
                val selection = json.decodeFromJsonElement(CodexClassroomSelection.serializer(), request.getValue("classroomSelection"))
                packageId = runId
                CodexClassroomPackage.create(context.filesDir, runId, sessionId, selection, checkActive)
            } else emptyList()
            val attachmentBudget = List(images.size + classroomParts.size) { "a".repeat(128) }
            CodexBackend.turnBody(requestId, titledTask, attachmentBudget, model, effort)
            val saved = credentials.list().firstOrNull { it.id == connectionId }
            val now = System.currentTimeMillis()
            checkActive()
            runStore.save(CodexBackend.RunRecord(
                id = runId,
                sessionId = sessionId,
                connectionId = connectionId,
                workspaceId = workspaceId,
                requestId = requestId,
                taskText = titledTask,
                createdAt = now,
                updatedAt = now,
                computerName = saved?.name.orEmpty(),
                model = model,
                effort = effort,
                status = "reserved",
                durable = true,
                connectionIdentity = CodexBackend.connectionIdentity(connection),
                images = images,
                classroomParts = classroomParts,
            ))
            runId
        } catch (error: Exception) {
            if (packageId.isNotEmpty()) CodexClassroomPackage.discard(context.filesDir, packageId)
            failure = error.message ?: "无法保存 Codex 委托回执"
            ""
        }
        return buildJsonObject { put("id", id); put("failure", failure) }.toString()
    }

    fun codexDelegationRead(id: String, sessionId: String): String {
        val (run, busy) = synchronized(delegationJobs) {
            val record = ownedDelegation(id, sessionId) ?: return ""
            record to delegationJobs.containsKey(id)
        }
        val status = when {
            busy -> run.status
            run.creatingTask && run.taskId.isEmpty() && run.status != "cancelled" -> "submissionUnknown"
            run.status == "starting" && run.submitted -> "disconnected"
            run.status != "reserved" && run.canStart() -> "uploadFailed"
            run.status == "starting" && run.taskId.isNotEmpty() -> "failed"
            else -> run.status
        }
        val error = run.error.ifEmpty {
            when (status) {
                "submissionUnknown" -> "未能确认电脑端是否已创建会话，请先到原电脑核对"
                "disconnected" -> "委托状态未确认，可以同步原任务"
                "uploadFailed" -> "附件上传中断。已确认的附件已保留，可以重试未确认部分"
                "failed" -> "手机端在下发任务前中断"
                else -> ""
            }
        }
        val files = run.files.map { file ->
            if (file.localPath.isNotEmpty() && !File(file.localPath).isFile) file.copy(localPath = "") else file
        }
        return buildJsonObject {
            put("id", run.id)
            put("sessionId", run.sessionId)
            put("connectionId", run.connectionId)
            put("workspaceId", run.workspaceId)
            put("workspaceName", run.workspaceName)
            put("computerName", run.computerName)
            put("taskId", run.taskId)
            put("requestId", run.requestId)
            put("turnId", run.turnId)
            put("model", run.model)
            put("effort", run.effort)
            put("createdAt", run.createdAt)
            put("updatedAt", run.updatedAt)
            put("status", status)
            put("busy", busy)
            put("submitted", run.submitted)
            put("answer", run.answer)
            put("error", error)
            put("dailySubject", run.dailySubject)
            put("attachmentCount", run.attachments.size)
            put("uploadedAttachmentCount", run.uploadedAttachmentIds.size)
            put("classroomPackage", run.classroomParts.isNotEmpty())
            put("imageCount", run.images.size)
            put("uploadedImageCount", if (run.images.isEmpty()) 0 else run.uploadedAttachmentIds.size)
            put("approvals", json.encodeToJsonElement(ListSerializer(CodexApproval.serializer()), run.approvals))
            put("files", json.encodeToJsonElement(ListSerializer(ChatArtifact.serializer()), files))
            put("receivedIds", buildJsonArray { files.filter { it.localPath.isNotEmpty() }.forEach { add(JsonPrimitive(it.id)) } })
        }.toString()
    }

    fun codexDelegationStart(id: String, sessionId: String): Boolean = synchronized(delegationJobs) {
        val run = ownedDelegation(id, sessionId) ?: return false
        if (!run.canStart()) return false
        launchDelegation(run, followsTurn = true) { backend -> backend.startReserved(run, delegationHandlers) }
    }

    fun codexDelegationSync(id: String, sessionId: String): Boolean = synchronized(delegationJobs) {
        val run = ownedDelegation(id, sessionId) ?: return false
        if (!run.submitted || !CodexTypes.isValidTaskId(run.taskId)) return false
        launchDelegation(run) { backend -> backend.refreshReserved(run, delegationHandlers) }
    }

    fun codexDelegationAnswer(id: String, sessionId: String, raw: String): Boolean = synchronized(delegationJobs) {
        val run = ownedDelegation(id, sessionId) ?: return false
        if (!run.submitted || !CodexTypes.isValidTaskId(run.taskId) || run.turnId.isEmpty() || raw.length > 80_000) return false
        val action = runCatching { json.decodeFromString(CodexApprovalBody.serializer(), raw) }.getOrNull() ?: return false
        if (run.approvals.none { it.id == action.id } || action.decision !in setOf("accept", "decline", "answer")) return false
        launchDelegation(run, followsTurn = true) { backend -> backend.refreshReserved(run, delegationHandlers, approval = action) }
    }

    fun codexDelegationCancel(id: String, sessionId: String): Boolean = synchronized(delegationJobs) {
        val run = ownedDelegation(id, sessionId) ?: return false
        delegationJobs[id]?.let { operation ->
            if (!operation.followsTurn) return false
            operation.backend.cancel(id)
            return true
        }
        if (run.canStart()) {
            run.status = "cancelled"
            run.error = "任务尚未下发"
            run.updatedAt = System.currentTimeMillis()
            return runCatching { runStore.save(run); true }.getOrDefault(false)
        }
        if (!run.submitted || !CodexTypes.isValidTaskId(run.taskId)) return false
        launchDelegation(run) { backend -> backend.refreshReserved(run, delegationHandlers, interrupt = true) }
    }

    /** Remove a local receipt and this run's own managed files after the user deletes the card. */
    fun codexDelegationForget(id: String, sessionId: String): Boolean = synchronized(delegationJobs) {
        if (delegationJobs.containsKey(id)) return false
        val run = ownedDelegation(id, sessionId) ?: return false
        runCatching {
            val root = CodexArtifactStore.rootForOrigin(context.filesDir, artifactScope(run))
            val parent = File(context.filesDir, "codex/sessions").canonicalFile
            require(root.canonicalFile == File(parent, root.name)) { "本地文件路径无效" }
            if (root.exists()) Files.walk(root.toPath()).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { path -> Files.deleteIfExists(path) }
            }
            if (run.classroomParts.isNotEmpty()) CodexClassroomPackage.discard(context.filesDir, id)
            synchronized(runStoreLock) {
                val file = receiptFile(id)
                file.delete()
                !file.baseFile.exists()
            }
        }.getOrDefault(false)
    }

    private fun ownedDelegation(id: String, sessionId: String): CodexBackend.RunRecord? {
        if (!CodexTypes.isValidRunId(id) || sessionId.isEmpty()) return null
        return runStore.load(id)?.takeIf { it.id == id && it.durable && it.sessionId == sessionId }
    }

    private fun artifactScope(run: CodexBackend.RunRecord): String = "${run.connectionIdentity}#${run.id}"

    private fun launchDelegation(
        run: CodexBackend.RunRecord,
        followsTurn: Boolean = false,
        action: suspend (CodexBackend) -> Unit,
    ): Boolean {
        if (delegationJobs.containsKey(run.id)) return false
        val transport = CodexTransport(clientFactory = { ca -> CodexTransport.defaultClient(ca) })
        val backend = CodexBackend(transport, credentials, CodexArtifactStore.forOrigin(context.filesDir, artifactScope(run)))
            .apply { runStore = this@CodexPlatformBridge.runStore }
        val operation = DelegationOperation(backend, followsTurn)
        delegationJobs[run.id] = operation
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                action(backend)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // The backend saved the last confirmed state and the transport error in the receipt.
            }
        }
        job.invokeOnCompletion {
            transport.close()
            synchronized(delegationJobs) { delegationJobs.remove(run.id, operation) }
        }
        return job.start()
    }

    private val delegationHandlers = object : ChatHandlers {
        override fun onDelta(text: String) = Unit
        override fun onTrace(line: String) = Unit
    }

    private class DelegationOperation(val backend: CodexBackend, val followsTurn: Boolean)

    private companion object {
        // Two Activity instances may overlap during recreation. The run belongs to the app.
        val delegationJobs = mutableMapOf<String, DelegationOperation>()
        val runStoreLock = Any()
    }

    private class CodexRunState(running: Boolean) {
        @Volatile var result: String? = null
        init { if (!running) result = "" }
        fun complete(value: String) { result = value }
    }

    private suspend fun executeDelegation(
        text: String,
        continueRunId: String,
        sessionId: String,
        runId: String,
        expectedOrigin: String,
        target: CodexBackend.Target,
    ): String {
        val store = runStore
        val backend = CodexBackend(
            transport = CodexTransport(clientFactory = { ca -> CodexTransport.defaultClient(ca) }),
            credentials = credentials,
            artifacts = CodexArtifactStore(File(context.filesDir, "codex/sessions")),
        ).apply {
            selector = CodexBackend.TargetSelector { saved, _, _ ->
                val selected = if (target.connectionId.isEmpty()) saved
                    else credentials.list().firstOrNull { it.id == target.connectionId }
                        ?: throw ChatBackendUnavailableException("电脑连接已移除，请重新配对")
                check(expectedOrigin.isEmpty() || selected.origin == expectedOrigin) { "Codex 电脑已变化，本机记录未发送" }
                target.copy(connectionId = selected.id)
            }
            runStore = store
            defaultWorkspace = { envelope -> envelope.workspaces.firstOrNull()?.id.orEmpty() }
        }
        val handlers = object : ChatHandlers {
            override fun onDelta(text: String) = Unit
            override fun onTrace(line: String) = Unit
        }
        return try {
            val result = backend.run(ChatRequest(sessionId, text, continueRunId = continueRunId), handlers)
            val received = result.files.filter { it.localPath.isNotEmpty() }.map { it.id }
            outcomeJson(result, received)
        } catch (e: CodexRunException) {
            // outcomeUnknown means the PC may still be working: never imply it failed.
            outcome(
                if (e.outcomeUnknown) "disconnected" else "failed",
                e.runId,
                "",
                e.message.orEmpty(),
            )
        } catch (e: ChatBackendUnavailableException) {
            outcome("unavailable", "", "", e.message.orEmpty())
        } catch (e: Exception) {
            outcome("failed", "", "", e.message ?: "Codex 委托失败")
        }
    }

    private val runDirectory = File(context.filesDir, "codex/chat-tools").apply { mkdirs() }
    private fun receiptFile(id: String): AtomicFile = AtomicFile(File(runDirectory, "$id.json"))

    /** Persistence for both original chat runs and durable receipts, keyed by run id. */
    private val runStore = object : CodexBackend.CodexRunStore {
        override fun load(id: String): CodexBackend.RunRecord? = synchronized(runStoreLock) {
            runCatching {
                json.decodeFromString(CodexBackend.RunRecord.serializer(), receiptFile(id).readFully().toString(Charsets.UTF_8))
            }.getOrNull()
        }

        override fun save(run: CodexBackend.RunRecord) = synchronized(runStoreLock) {
            val file = receiptFile(run.id)
            val bytes = json.encodeToString(CodexBackend.RunRecord.serializer(), run).toByteArray(Charsets.UTF_8)
            val output = file.startWrite()
            try {
                output.write(bytes)
                file.finishWrite(output)
            } catch (e: Exception) {
                file.failWrite(output)
                throw e
            }
        }
    }

    private fun outcomeJson(result: ChatRunResult, received: List<String>): String = buildJsonObject {
        put("ok", result.ok)
        put("status", result.status)
        put("runId", result.runId)
        put("computer", "")
        put("answer", result.answer)
        put("error", result.error)
        put("receivedIds", buildJsonArray { received.forEach { add(JsonPrimitive(it)) } })
        put("files", buildJsonArray {
            result.files.forEach { file ->
                add(buildJsonObject {
                    put("id", file.id)
                    put("name", file.name)
                    put("mimeType", file.mimeType)
                })
            }
        })
    }.toString()

    /** A structured non-success outcome, shaped like [ChatRunResult] for the ArkTS layer. */
    private fun outcome(status: String, runId: String, computer: String, message: String): String =
        buildJsonObject {
            put("ok", false)
            put("status", status)
            put("runId", runId)
            put("computer", computer)
            put("answer", "")
            put("error", message)
            put("receivedIds", buildJsonArray { })
            put("files", buildJsonArray { })
        }.toString()

    private fun failure(
        message: String,
        transportFailure: Boolean,
        gzipUnsupported: Boolean,
        text: String = "",
    ): String = buildJsonObject {
        put("status", 0)
        put("text", text)
        put("gzipUnsupported", gzipUnsupported)
        put("failure", message)
        put("transportFailure", transportFailure)
    }.toString()

    private fun JsonObject.text(key: String): String =
        (this[key] as? JsonPrimitive)?.content.takeUnless { it == null || it == "null" }.orEmpty()

    private fun JsonElement.jsonPrimitiveOrNull(): JsonPrimitive? = this as? JsonPrimitive
}

