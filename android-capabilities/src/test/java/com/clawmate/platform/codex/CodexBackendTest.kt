package com.clawmate.platform.codex

import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * End-to-end delegation flow against a scripted bridge.
 *
 * These cover the ordering guarantees rather than only the happy path: the turn is submitted
 * exactly once, a lost turn response is reconciled by a read, an unusable delta causes a full
 * resync, and a delivered file is hash-verified before it reaches the user.
 *
 * The bridge stamps each task with the caller's `requestId`, so the scripted responses echo
 * whatever the turn POST carried — that is what the not-resend guard compares against.
 */
class CodexBackendTest {

    private lateinit var server: MockWebServer
    private lateinit var dir: File
    private val token = "a".repeat(43)
    private val origin: String get() = "http://127.0.0.1:${server.port}"
    private val json = Json { ignoreUnknownKeys = true }

    private class RecordingStorage : CodexSecretStorage {
        val data = LinkedHashMap<String, String>()
        override fun readAll(): Map<String, String> = data.toMap()
        override fun write(id: String, value: String) { data[id] = value }
        override fun remove(id: String) { data.remove(id) }
    }

    private class RecordingHandlers : ChatHandlers {
        val statuses = mutableListOf<String>()
        val artifacts = mutableListOf<ChatArtifact>()
        val runIds = mutableListOf<String>()
        override fun onDelta(text: String) = Unit
        override fun onTrace(line: String) = Unit
        override fun onStatus(status: String, notice: String) { statuses += status }
        override fun onArtifact(artifact: ChatArtifact) { artifacts += artifact }
        override fun onRunCreated(runId: String) { runIds += runId }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        dir = Files.createTempDirectory("codex-backend").toFile()
    }

    @After
    fun tearDown() {
        server.shutdown()
        dir.deleteRecursively()
    }

    private fun store(): CodexCredentialStore =
        CodexCredentialStore(RecordingStorage()) { 1000L }.apply {
            save(CodexConnection(origin = "https://placeholder.example", token = token))
        }

    /** A backend whose transport talks to the mock after every `configure`. */
    private fun backend(credentials: CodexCredentialStore = store()): CodexBackend {
        val transport = CodexTransport(clientFactory = {
            OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).build()
        })
        transport.onConfigureForTest = { transport.useHttpOriginForTest(origin) }
        return CodexBackend(transport, credentials, CodexArtifactStore(dir)).apply {
            selector = CodexBackend.TargetSelector { saved, _, _ -> CodexBackend.Target(saved.id, "app") }
        }
    }

    private fun info(taskUpdates: Boolean = false, artifactsSupported: Boolean = true) = """
        {"protocol":1,"name":"我的开发机","ready":true,
         "workspaces":[{"id":"app","name":"项目"}],
         "models":[{"id":"m1","model":"gpt-5","displayName":"GPT-5","defaultReasoningEffort":"medium","isDefault":true},
                   {"id":"m2","model":"alternate","defaultReasoningEffort":"low",
                    "supportedReasoningEfforts":[{"reasoningEffort":"low"},{"reasoningEffort":"high"}]}],
         "artifactsSupported":$artifactsSupported,"permissionSettingsSupported":true,
         "taskUpdatesSupported":$taskUpdates,"taskDeltaSupported":$taskUpdates,"artifactChunkBytes":262144}
    """.trimIndent()

    private fun task(
        status: String = "running",
        revision: Long = 1,
        requestId: String = "req-1",
        turnId: String = "turn-1",
        artifacts: String = "[]",
        items: String = "[]",
        id: String = "task-1",
        approvals: String = "[]",
    ) = """
        {"task":{"id":"$id","title":"t","status":"$status","workspaceId":"app","model":"gpt-5",
          "effort":"medium","mode":"workspace-write","turnId":"$turnId","items":$items,"approvals":$approvals,
          "updatedAt":1,"revision":$revision,"error":"","lastRequestId":"$requestId","artifacts":$artifacts}}
    """.trimIndent()

    private fun ok(body: String) = MockResponse().setResponseCode(200).setBody(body)

    /**
     * A dispatcher that mirrors the bridge: it records the turn's request id and echoes it on
     * every later read.
     */
    private fun scripted(
        updates: Boolean = false,
        artifactsSupported: Boolean = true,
        onTask: (RecordedRequest, String) -> MockResponse,
    ): Dispatcher = object : Dispatcher() {
        @Volatile
        var requestId: String = "-"

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty().substringBefore('?')
            return when {
                path == "/v1/info" -> ok(info(updates, artifactsSupported))
                path == "/v1/tasks" -> ok(task(status = "idle", revision = 0, turnId = "", requestId = "-"))
                path.endsWith("/turns") -> {
                    val body = json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                    requestId = body["requestId"]!!.jsonPrimitive.content
                    ok(task(revision = 1, requestId = requestId))
                }
                else -> onTask(request, requestId)
            }
        }
    }

    private fun executedPaths(): List<String> =
        generateSequence { server.takeRequest(0, java.util.concurrent.TimeUnit.SECONDS) }
            .toList().map { it.path!!.substringBefore('?') }

    private class ReceiptStore : CodexBackend.CodexRunStore {
        private val records = mutableMapOf<String, CodexBackend.RunRecord>()
        override fun load(id: String): CodexBackend.RunRecord? = synchronized(records) { records[id]?.copy() }
        override fun save(run: CodexBackend.RunRecord) { synchronized(records) { records[run.id] = run.copy() } }
    }

    private fun reserve(credentials: CodexCredentialStore, runs: ReceiptStore): CodexBackend.RunRecord =
        CodexBackend.RunRecord(
            id = UUID.randomUUID().toString(), sessionId = "s1", connectionId = credentials.list().single().id,
            workspaceId = "app", requestId = UUID.randomUUID().toString(), taskText = "准备一份文档",
            createdAt = 1, status = "reserved", durable = true,
            connectionIdentity = CodexBackend.connectionIdentity(checkNotNull(credentials.load())),
        ).also(runs::save)

    @Test
    fun `a lost create response records uncertainty before the first POST and never opens a second task`() = runBlocking {
        val credentials = store()
        val runs = ReceiptStore()
        val run = reserve(credentials, runs)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/v1/info" -> ok(info())
                "/v1/tasks" -> {
                    val saved = checkNotNull(runs.load(run.id))
                    check(saved.creatingTask && !saved.submitted && saved.taskId.isEmpty())
                    MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val backend = backend(credentials).apply { runStore = runs }
        assertTrue(runCatching { backend.startReserved(run, RecordingHandlers()) }.isFailure)
        val saved = checkNotNull(runs.load(run.id))
        assertEquals("submissionUnknown", saved.status)
        assertTrue(saved.taskId.isEmpty())
        assertFalse(saved.submitted)
        assertTrue(runCatching { backend.startReserved(saved, RecordingHandlers()) }.isFailure)
        assertEquals(listOf("/v1/info", "/v1/tasks"), executedPaths())
    }

    @Test
    fun `attachment retry resumes the known empty task and reuses only acknowledged uploads`() = runBlocking {
        val credentials = store()
        val runs = ReceiptStore()
        val imageDir = File(dir.canonicalFile, "chat-sessions/assets/s1").apply { mkdirs() }
        val one = File(imageDir, "one.jpg").apply { writeBytes(byteArrayOf(-1, -40, -1, 1)) }
        val two = File(imageDir, "two.jpg").apply { writeBytes(byteArrayOf(-1, -40, -1, 2)) }
        val sources = CodexImageSource.seal(dir, "s1", listOf("file://" + one.path, two.path))
        val run = reserve(credentials, runs).copy(images = sources).also(runs::save)
        server.dispatcher = object : Dispatcher() {
            var secondAttempts = 0
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/v1/info" -> ok(info())
                "/v1/tasks", "/v1/tasks/task-1" -> ok(task(status = "idle", turnId = "", requestId = ""))
                "/v1/uploads" -> {
                    val body = json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    when (body["name"]!!.jsonPrimitive.content) {
                        "one.jpg" -> ok("""{"attachment":{"id":"image-1","name":"one.jpg","image":true,"size":4}}""")
                        "two.jpg" -> if (++secondAttempts == 1) MockResponse().setResponseCode(408)
                            else ok("""{"attachment":{"id":"image-2","name":"two.jpg","image":true,"size":4}}""")
                        else -> MockResponse().setResponseCode(400)
                    }
                }
                "/v1/tasks/task-1/turns" -> {
                    val body = json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    check(body["attachments"].toString() == """["image-1","image-2"]""")
                    check(body["requestId"]?.jsonPrimitive?.content == run.requestId)
                    ok(task(status = "completed", requestId = run.requestId))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        assertTrue(runCatching {
            backend(credentials).apply { runStore = runs }.startReserved(run, RecordingHandlers())
        }.isFailure)
        val failed = checkNotNull(runs.load(run.id))
        assertEquals("uploadFailed", failed.status)
        assertFalse(failed.submitted)
        assertEquals(listOf("image-1"), failed.uploadedAttachmentIds)
        assertEquals(listOf("/v1/info", "/v1/tasks", "/v1/uploads", "/v1/uploads"), executedPaths())

        backend(credentials).apply { runStore = runs }.startReserved(failed, RecordingHandlers())
        val completed = checkNotNull(runs.load(run.id))
        assertEquals("completed", completed.status)
        assertTrue(completed.submitted)
        assertFalse(completed.canStart())
        assertEquals(listOf("/v1/info", "/v1/tasks/task-1", "/v1/uploads", "/v1/tasks/task-1", "/v1/tasks/task-1/turns"),
            executedPaths())
    }

    @Test
    fun `classroom packages use the same durable receipt to retry missing non-image uploads`() = runBlocking {
        val credentials = store()
        val runs = ReceiptStore()
        val bytes = "abc".encodeToByteArray()
        val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val sources = (1..2).map { index ->
            val file = File(dir.canonicalFile, "classroom.zip.00$index").apply { writeBytes(bytes) }
            CodexClassroomPart(file.path, file.name, bytes.size, digest)
        }
        val run = reserve(credentials, runs).copy(sessionId = "classroom-lesson", classroomParts = sources).also(runs::save)
        val uploaded = mutableListOf<String>()
        var secondAttempts = 0
        var turns = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/v1/info" -> ok(info())
                "/v1/tasks", "/v1/tasks/task-1" -> ok(task(status = "idle", turnId = "", requestId = ""))
                "/v1/uploads" -> {
                    val body = json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    val fileName = body["name"]!!.jsonPrimitive.content
                    check(body["image"]!!.jsonPrimitive.content == "false")
                    check(body["base64"]!!.jsonPrimitive.content == "YWJj")
                    uploaded += fileName
                    if (fileName.endsWith("002") && ++secondAttempts == 1) MockResponse().setResponseCode(408)
                    else ok("""{"attachment":{"id":"part-${fileName.takeLast(1)}","name":"$fileName","image":false,"size":3}}""")
                }
                "/v1/tasks/task-1/turns" -> {
                    val body = json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    check(body["attachments"].toString() == """["part-1","part-2"]""")
                    check(body["requestId"]?.jsonPrimitive?.content == run.requestId)
                    turns++
                    ok(task(status = "completed", requestId = run.requestId))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val backend = backend(credentials).apply { runStore = runs }
        assertTrue(runCatching { backend.startReserved(run, RecordingHandlers()) }.isFailure)
        val retry = checkNotNull(runs.load(run.id))
        assertEquals("uploadFailed", retry.status)
        assertEquals(listOf("part-1"), retry.uploadedAttachmentIds)
        assertFalse(retry.submitted)
        backend.startReserved(retry, RecordingHandlers())
        val complete = checkNotNull(runs.load(run.id))
        assertEquals("completed", complete.status)
        assertEquals(run.sessionId, complete.sessionId)
        assertEquals(listOf("classroom.zip.001", "classroom.zip.002", "classroom.zip.002"), uploaded)
        assertEquals(1, turns)
        assertEquals(1, executedPaths().count { it == "/v1/tasks" })
    }

    @Test
    fun `sealing accepts only images of the owning session and binds their exact bytes`() {
        val owner = File(dir.canonicalFile, "chat-sessions/assets/s1").apply { mkdirs() }
        val other = File(dir.canonicalFile, "chat-sessions/assets/s2").apply { mkdirs() }
        val original = byteArrayOf(-1, -40, -1, 4)
        val one = File(owner, "one.jpg").apply { writeBytes(original) }
        val duplicate = File(owner, "duplicate.jpg").apply { writeBytes(original) }
        val foreign = File(other, "two.jpg").apply { writeBytes(original) }
        val text = File(owner, "text.jpg").apply { writeText("just text") }
        val sealed = CodexImageSource.seal(dir, "s1", listOf("file://" + one.path, duplicate.path, one.path))
        assertEquals(1, sealed.size)
        assertTrue(sealed.single().verifiedBytes().contentEquals(original))
        assertTrue(runCatching { CodexImageSource.seal(dir, "s1", listOf(foreign.path)) }.isFailure)
        assertTrue(runCatching { CodexImageSource.seal(dir, "s1", listOf(text.path)) }.isFailure)
        assertTrue(runCatching { CodexImageSource.seal(dir, "s1", List(7) { one.path }) }.isFailure)
        one.writeBytes(byteArrayOf(-1, -40, -1, 5))
        assertTrue(runCatching { sealed.single().verifiedBytes() }.isFailure)
    }

    @Test
    fun `replacing a pairing at the same address prevents the reserved run from reaching that server`() = runBlocking {
        val credentials = store()
        val runs = ReceiptStore()
        val reserved = reserve(credentials, runs)
        val replacement = credentials.save(CodexConnection("https://placeholder.example", "b".repeat(43)))
        assertEquals(reserved.connectionId, replacement.id)

        val backend = backend(credentials).apply { runStore = runs }
        assertTrue(runCatching { backend.startReserved(reserved, RecordingHandlers()) }.isFailure)
        assertEquals("failed", checkNotNull(runs.load(reserved.id)).status)
        assertTrue(executedPaths().isEmpty())
    }

    @Test
    fun `valid text at the bridge limit is retained and escaped oversized JSON is rejected`() {
        val text = "中".repeat(20_000)
        val id = UUID.randomUUID().toString()
        val body = CodexBackend.turnBody(id, text, emptyList(), "gpt-5", "medium")
        assertEquals(text, body.text)
        val tooLong = runCatching { CodexBackend.turnBody(id, text + "字", emptyList(), "gpt-5", "medium") }
        assertTrue(tooLong.exceptionOrNull()?.message.orEmpty().contains("20,000"))
        val tooLarge = runCatching { CodexBackend.turnBody(id, "\u0000".repeat(20_000), emptyList(), "gpt-5", "medium") }
        assertTrue(tooLarge.exceptionOrNull()?.message.orEmpty().contains("64,000"))
    }

    @Test
    fun `a restarted receipt reads only the pinned turn and retains pending approvals and files`() = runBlocking {
        val credentials = store()
        val runs = ReceiptStore()
        val reserved = reserve(credentials, runs)
        val subject = """[{"id":"a","kind":"assistant","text":"今日选题：Android 本地推理","turnId":"turn-1"}]"""
        val approvals = """[{"id":"approval-1","kind":"command","title":"确认命令"}]"""
        val sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val artifacts = """[{"id":"file-1","turnId":"turn-1","name":"summary.md","size":3,"mimeType":"text/markdown","sha256":"$sha256"}]"""
        var remoteTurnId = "turn-1"
        var remoteStatus = "waitingApproval"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path?.substringBefore('?')) {
                "/v1/info" -> ok(info())
                "/v1/tasks" -> ok(task(status = "idle", revision = 0, turnId = ""))
                "/v1/tasks/task-1/turns" -> {
                    val saved = checkNotNull(runs.load(reserved.id))
                    check(saved.submitted && saved.taskId == "task-1" && saved.turnId.isEmpty())
                    ok(task(status = remoteStatus, requestId = saved.requestId, items = subject, approvals = approvals, artifacts = artifacts))
                }
                "/v1/tasks/task-1" -> ok(task(status = remoteStatus, revision = 2, requestId = reserved.requestId,
                    turnId = remoteTurnId, items = subject, approvals = approvals, artifacts = artifacts))
                "/v1/tasks/task-1/artifacts/file-1" -> ok("""{"artifactChunk":{"id":"file-1","offset":0,"total":3,"sha256":"$sha256","base64":"YWJj"}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        backend(credentials).apply { runStore = runs }.startReserved(reserved, RecordingHandlers())
        val waiting = checkNotNull(runs.load(reserved.id))
        assertEquals("waitingApproval", waiting.status)
        assertEquals("turn-1", waiting.turnId)
        assertEquals("Android 本地推理", waiting.dailySubject)
        assertEquals("approval-1", waiting.approvals.single().id)
        assertEquals("", waiting.files.single().localPath)
        assertEquals(listOf("/v1/info", "/v1/tasks", "/v1/tasks/task-1/turns"), executedPaths())

        remoteTurnId = "turn-2"
        val restarted = backend(credentials).apply { runStore = runs }
        restarted.refreshReserved(waiting, RecordingHandlers(), approval = CodexApprovalBody("approval-1", "accept"))
        val disconnected = checkNotNull(runs.load(reserved.id))
        assertEquals("disconnected", disconnected.status)
        assertEquals("turn-1", disconnected.turnId)
        assertEquals(listOf("/v1/info", "/v1/tasks/task-1"), executedPaths())

        remoteTurnId = "turn-1"
        remoteStatus = "completed"
        restarted.refreshReserved(disconnected, RecordingHandlers())
        val completed = checkNotNull(runs.load(reserved.id))
        assertEquals("completed", completed.status)
        assertTrue(completed.approvals.isEmpty())
        assertEquals("abc", File(completed.files.single().localPath).readText())
        assertEquals(listOf("/v1/info", "/v1/tasks/task-1", "/v1/tasks/task-1/artifacts/file-1"), executedPaths())
    }

    @Test
    fun `answer follows the approved turn without starting another one`() = runBlocking {
        val credentials = store()
        val runs = ReceiptStore()
        val run = reserve(credentials, runs).apply {
            taskId = "task-1"
            turnId = "turn-1"
            status = "waitingApproval"
            submitted = true
        }
        val approvals = """[{"id":"approval-1","kind":"command","title":"确认命令"}]"""
        server.dispatcher = object : Dispatcher() {
            private var approved = false
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/v1/info" -> ok(info())
                "/v1/tasks/task-1" -> if (approved) ok(task(status = "completed", revision = 3, requestId = run.requestId))
                    else ok(task(status = "waitingApproval", requestId = run.requestId, approvals = approvals))
                "/v1/tasks/task-1/approvals" -> {
                    check(request.method == "POST")
                    approved = true
                    ok(task(status = "running", revision = 2, requestId = run.requestId))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        backend(credentials).apply { runStore = runs }.refreshReserved(
            run, RecordingHandlers(), approval = CodexApprovalBody("approval-1", "accept"),
        )
        assertEquals("completed", checkNotNull(runs.load(run.id)).status)
        assertEquals(listOf("/v1/info", "/v1/tasks/task-1", "/v1/tasks/task-1/approvals", "/v1/tasks/task-1"), executedPaths())
    }

    @Test
    fun `a full run creates one task submits one turn and returns the answer`() = runBlocking {
        server.dispatcher = scripted { _, requestId ->
            ok(task(status = "completed", revision = 2, requestId = requestId,
                items = """[{"id":"a","kind":"assistant","text":"done","turnId":"turn-1"}]"""))
        }

        val handlers = RecordingHandlers()
        val result = backend().run(ChatRequest("s1", "修复登录"), handlers)

        assertTrue("error: ${result.error}", result.ok)
        assertEquals("completed", result.status)
        assertEquals("done", result.answer)
        assertEquals(1, handlers.runIds.size)

        val paths = executedPaths()
        assertEquals(1, paths.count { it == "/v1/tasks" })
        assertEquals(1, paths.count { it.endsWith("/turns") })
    }

    @Test
    fun `a saved completed run continues with a new turn on the same task`() = runBlocking {
        val postedSettings = mutableListOf<Pair<String, String>>()
        val records = mutableMapOf<String, CodexBackend.RunRecord>()
        val runs = object : CodexBackend.CodexRunStore {
            override fun load(id: String) = records[id]?.copy()
            override fun save(run: CodexBackend.RunRecord) { records[run.id] = run.copy() }
        }
        server.dispatcher = object : Dispatcher() {
            private var reply = task(status = "idle", revision = 0, turnId = "")
            private var turns = 0
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "POST") {
                    val body = json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                    postedSettings += body.getValue("model").jsonPrimitive.content to body.getValue("effort").jsonPrimitive.content
                }
                return when (request.path) {
                    "/v1/info" -> ok(info())
                    "/v1/tasks", "/v1/tasks/task-1" -> ok(reply)
                    "/v1/tasks/task-1/turns" -> {
                        val body = json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        val requestId = body.getValue("requestId").jsonPrimitive.content
                        val saved = records.values.single { it.requestId == requestId }
                        check(saved.submitted && saved.taskId == "task-1")
                        turns++
                        val turn = "turn-$turns"
                        reply = task(status = "completed", revision = turns.toLong(), requestId = requestId, turnId = turn,
                            items = """[{"id":"answer-$turns","kind":"assistant","text":"reply-$turns","turnId":"$turn"}]""")
                        ok(reply)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val credentials = store()
        val original = backend(credentials).apply {
            runStore = runs
            selector = CodexBackend.TargetSelector { saved, _, _ -> CodexBackend.Target(saved.id, "app", "alternate", "high") }
        }.run(ChatRequest("s1", "第一轮"), RecordingHandlers())
        val continued = backend(credentials).apply { runStore = runs }.run(
            ChatRequest("s1", "请继续修改", continueRunId = original.runId), RecordingHandlers(),
        )
        assertEquals("reply-2", continued.answer)
        assertEquals(listOf("alternate" to "high", "alternate" to "high", "alternate" to "high"), postedSettings)
        assertEquals("completed", records.getValue(continued.runId).status)
        val paths = executedPaths()
        assertEquals(1, paths.count { it == "/v1/tasks" })
        assertEquals(2, paths.count { it.endsWith("/turns") })
    }

    @Test
    fun `model default sends empty effort while older callers use the advertised default`() = runBlocking {
        server.dispatcher = scripted { _, id -> ok(task(status = "completed", requestId = id)) }
        for (explicit in listOf(false, true)) {
            val backend = backend()
            if (explicit) backend.selector = CodexBackend.TargetSelector { saved, _, _ ->
                CodexBackend.Target(saved.id, "app", "alternate", "")
            }
            backend.run(ChatRequest("s1", "默认设置"), RecordingHandlers())
            val posts = generateSequence { server.takeRequest(0, java.util.concurrent.TimeUnit.SECONDS) }
                .filter { it.method == "POST" }.map { json.parseToJsonElement(it.body.readUtf8()).jsonObject }.toList()
            assertEquals(2, posts.size)
            for (body in posts) {
                assertEquals(if (explicit) "alternate" else "gpt-5", body.getValue("model").jsonPrimitive.content)
                assertEquals(if (explicit) "" else "medium", body.getValue("effort").jsonPrimitive.content)
            }
        }
    }

    @Test
    fun `unavailable model or effort stops before creating a task`() = runBlocking {
        server.dispatcher = scripted { _, _ -> ok(task()) }
        for ((model, effort) in listOf("removed" to "", "alternate" to "removed")) {
            val backend = backend().apply {
                selector = CodexBackend.TargetSelector { saved, _, _ -> CodexBackend.Target(saved.id, "app", model, effort) }
            }
            try {
                backend.run(ChatRequest("s1", "测试"), RecordingHandlers())
                fail("expected unavailable settings to be refused")
            } catch (e: CodexRunException) {
                assertTrue(e.message.orEmpty().contains("已变更"))
            }
            assertEquals(listOf("/v1/info"), executedPaths())
        }
    }

    @Test
    fun `a lost turn response is reconciled by reading not resending`() = runBlocking {
        // The turn POST drops at the socket level; every subsequent read succeeds.
        server.dispatcher = object : Dispatcher() {
            @Volatile
            var requestId: String = "-"

            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore('?')
                return when {
                    path == "/v1/info" -> ok(info())
                    path == "/v1/tasks" -> ok(task(status = "idle", revision = 0, turnId = "", requestId = "-"))
                    path.endsWith("/turns") -> {
                        // Capture the id even though the response is lost, as the bridge would.
                        val body = json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        requestId = body["requestId"]!!.jsonPrimitive.content
                        MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
                    }
                    else -> ok(task(status = "completed", revision = 2, requestId = requestId,
                        items = """[{"id":"a","kind":"assistant","text":"recovered","turnId":"turn-1"}]"""))
                }
            }
        }

        val result = backend().run(ChatRequest("s1", "任务"), RecordingHandlers())

        assertEquals("recovered", result.answer)
        assertEquals("the turn POST must not be repeated", 1, executedPaths().count { it.endsWith("/turns") })
    }

    @Test
    fun `an unusable delta triggers a full resync`() = runBlocking {
        var polls = 0
        server.dispatcher = object : Dispatcher() {
            @Volatile
            var requestId: String = "-"

            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore('?')
                return when {
                    path == "/v1/info" -> ok(info(taskUpdates = true))
                    path == "/v1/tasks" -> ok(task(status = "idle", revision = 0, turnId = "", requestId = "-"))
                    path.endsWith("/turns") -> {
                        val body = json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        requestId = body["requestId"]!!.jsonPrimitive.content
                        ok(task(revision = 5, requestId = requestId))
                    }
                    else -> {
                        polls += 1
                        if (polls == 1) {
                            ok(
                                """{"taskDelta":{"baseRevision":2,"task":{"id":"task-1","workspaceId":"app",
                                "revision":6,"lastRequestId":"$requestId","status":"running","turnId":"turn-1"},
                                "items":[],"itemOrder":[]}}""",
                            )
                        } else {
                            ok(task(status = "completed", revision = 7, requestId = requestId,
                                items = """[{"id":"a","kind":"assistant","text":"resynced","turnId":"turn-1"}]"""))
                        }
                    }
                }
            }
        }

        val result = backend().run(ChatRequest("s1", "任务"), RecordingHandlers())

        assertEquals("resynced", result.answer)
        assertEquals("completed", result.status)
    }

    @Test
    fun `a failed info negotiation stops before creating a task`() = runBlocking {
        server.dispatcher = scripted(artifactsSupported = false) { _, _ -> ok(task()) }

        try {
            backend().run(ChatRequest("s1", "任务"), RecordingHandlers())
            fail("expected the run to be refused")
        } catch (e: ChatBackendUnavailableException) {
            assertTrue(e.message!!.contains("连接器"))
        }
        assertFalse(executedPaths().any { it == "/v1/tasks" })
    }

    @Test
    fun `an unpaired device reports an actionable error`() = runBlocking {
        val backend = CodexBackend(CodexTransport(clientFactory = { OkHttpClient() }),
            CodexCredentialStore(RecordingStorage()), CodexArtifactStore(dir))
        try {
            backend.run(ChatRequest("s1", "任务"), RecordingHandlers())
            fail("expected unavailable")
        } catch (e: ChatBackendUnavailableException) {
            assertTrue(e.message!!.contains("配对"))
        }
    }

    @Test
    fun `a delivered file is verified and saved with the original chat result`() = runBlocking {
        val content = "报告内容".toByteArray(Charsets.UTF_8)
        val sha = digest(content)
        val base64 = java.util.Base64.getEncoder().encodeToString(content)
        val artifacts = """[{"id":"art1","turnId":"turn-1","name":"report.txt","size":${content.size},
            "mimeType":"text/plain","sha256":"$sha","createdAt":1}]"""

        server.dispatcher = scripted { request, requestId ->
            val path = request.path.orEmpty().substringBefore('?')
            if (path.endsWith("/artifacts/art1")) {
                ok("""{"artifactChunk":{"id":"art1","offset":0,"total":${content.size},"sha256":"$sha","base64":"$base64"}}""")
            } else {
                ok(task(status = "completed", revision = 2, requestId = requestId, artifacts = artifacts,
                    items = """[{"id":"a","kind":"assistant","text":"交付完成，公式：${'$'}x^2${'$'}","turnId":"turn-1"}]"""))
            }
        }

        val handlers = RecordingHandlers()
        val records = mutableMapOf<String, String>()
        val runs = object : CodexBackend.CodexRunStore {
            override fun load(id: String) = records[id]?.let { json.decodeFromString(CodexBackend.RunRecord.serializer(), it) }
            override fun save(run: CodexBackend.RunRecord) {
                records[run.id] = json.encodeToString(CodexBackend.RunRecord.serializer(), run)
            }
        }
        val result = backend().apply { runStore = runs }.run(ChatRequest("s1", "做一个报告"), handlers)

        assertTrue("errors: ${result.error}", result.ok)
        assertEquals(1, result.files.size)
        val saved = File(result.files.single().localPath)
        assertTrue(saved.isFile)
        assertEquals(String(content, Charsets.UTF_8), saved.readText())
        assertEquals(1, handlers.artifacts.size)
        val record = requireNotNull(runs.load(result.runId))
        assertEquals("s1", record.sessionId)
        assertEquals("交付完成，公式：\$x^2\$", record.answer)
        assertEquals(result.files.single(), record.files.single())
        assertEquals(sha, record.files.single().sha256)
        assertEquals("turn-1", record.files.single().turnId)
        assertEquals(1L, record.files.single().createdAt)
        val legacy = JsonObject(json.parseToJsonElement(records.getValue(result.runId)).jsonObject - "files")
        assertTrue(json.decodeFromString(CodexBackend.RunRecord.serializer(), legacy.toString()).files.isEmpty())
    }

    @Test
    fun `a file with a wrong digest is rejected`() = runBlocking {
        val content = "内容".toByteArray(Charsets.UTF_8)
        // The advertised digest matches the chunk but not the bytes, emulating corruption.
        val announced = digest(content)
        val corrupted = content.copyOf()
        corrupted[0] = (corrupted[0].toInt() xor 0xff).toByte()
        val base64 = java.util.Base64.getEncoder().encodeToString(corrupted)
        val artifacts = """[{"id":"art1","turnId":"turn-1","name":"r.txt","size":${content.size},
            "mimeType":"text/plain","sha256":"$announced","createdAt":1}]"""

        server.dispatcher = scripted { request, requestId ->
            val path = request.path.orEmpty().substringBefore('?')
            if (path.endsWith("/artifacts/art1")) {
                ok("""{"artifactChunk":{"id":"art1","offset":0,"total":${content.size},"sha256":"$announced","base64":"$base64"}}""")
            } else {
                ok(task(status = "completed", revision = 2, requestId = requestId, artifacts = artifacts))
            }
        }

        val result = backend().run(ChatRequest("s1", "任务"), RecordingHandlers())

        assertFalse(result.ok)
        assertTrue(result.files.isEmpty())
        assertTrue("error: ${result.error}", result.error.contains("校验"))
    }

    @Test
    fun `a failed run reports whether the remote outcome is known`() = runBlocking {
        server.dispatcher = scripted { _, _ ->
            MockResponse().setResponseCode(500).setBody("""{"error":"boom"}""")
        }

        try {
            backend().run(ChatRequest("s1", "任务"), RecordingHandlers())
            fail("expected the run to fail")
        } catch (e: CodexRunException) {
            assertTrue("the remote may still be running", e.outcomeUnknown)
            assertTrue(e.runId.isNotEmpty())
        }
    }

    @Test
    fun `the interrupt body matches the bridge contract`() = runBlocking {
        val interruptBodies = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            @Volatile
            var requestId: String = "-"

            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore('?')
                return when {
                    path == "/v1/info" -> ok(info())
                    path == "/v1/tasks" -> ok(task(status = "idle", revision = 0, turnId = "", requestId = "-"))
                    path.endsWith("/turns") -> {
                        val body = json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        requestId = body["requestId"]!!.jsonPrimitive.content
                        ok(task(revision = 1, requestId = requestId))
                    }
                    path.endsWith("/interrupt") -> {
                        synchronized(interruptBodies) { interruptBodies += request.body.readUtf8() }
                        ok(task(status = "interrupted", revision = 3, requestId = requestId))
                    }
                    else -> ok(task(status = "running", revision = 1, requestId = requestId))
                }
            }
        }

        val backend = backend()
        val handlers = RecordingHandlers()
        val stopping = object : ChatHandlers by handlers {
            override fun onRunCreated(runId: String) {
                handlers.onRunCreated(runId)
                backend.cancel(runId)
            }
        }
        backend.run(ChatRequest("s1", "任务"), stopping)

        val body = synchronized(interruptBodies) { interruptBodies.firstOrNull() }
        assertNotNull("the interrupt request was never sent", body)
        val fields = json.parseToJsonElement(body!!).jsonObject.keys
        assertTrue("body: $body", fields.containsAll(setOf("id", "decision", "answers")))
    }

    @Test
    fun `every call the backend makes fits inside one platform bridge call`() {
        // The platform bridge gives up well before a minute, so nothing the backend issues
        // may ask for longer than that. A long poll waits waitMs=12000 on the server.
        val ceiling = CodexTransport.CALL_TIMEOUT_MS
        assertTrue("the poll deadline must fit one bridge call", CodexBackend.POLL_TIMEOUT_MS < ceiling)
        assertTrue("the short deadline must fit one bridge call", CodexBackend.SHORT_TIMEOUT_MS < ceiling)
        assertTrue(
            "a long poll must outlast the server-side wait",
            CodexBackend.POLL_TIMEOUT_MS > 12_000,
        )
    }

    private fun digest(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

