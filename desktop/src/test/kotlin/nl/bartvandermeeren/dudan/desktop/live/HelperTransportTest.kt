package nl.bartvandermeeren.dudan.desktop.live

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HelperTransportTest {
    @get:Rule val folder = TemporaryFolder()

    @Test(timeout = 15_000) fun realControlChannelBypassesIncompleteStdinWithoutDesktopServices() = runBlocking {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val exe = listOf("native", "desktop/native")
            .map { File(it, "dudan-live-win/target/release/dudan-live-helper.exe") }.first(File::isFile)
        // A legacy helper could ignore both switches and install real hooks.
        check(exe.readText(Charsets.ISO_8859_1).contains("dudan-synthetic-smoke-v1"))
        val post = HelperTransport.windowsControl()
        val process = ProcessBuilder(exe.absolutePath, "--synthetic-smoke", "--priority-control").start()
        val transport = HelperTransport(process, post, { _, _, _ -> }, { _, _ -> })
        try {
            val ready = transport.start()
            assertEquals("dudan-synthetic-smoke-v1", ready.getValue("fixture").jsonPrimitive.content)
            process.outputStream.write("""{"cmd":"ping","id":10""".toByteArray())
            process.outputStream.flush()
            transport.revoke(22, 7)
            assertTrue(process.isAlive)
        } finally {
            assertTrue(transport.stop())
        }
    }

    // Real blocking streams, no windows, hooks or desktop services.
    private class FakeProcess(val tid: Int) : Process() {
        private val stdout = PipedInputStream()
        private val control = PipedInputStream()
        val replies = PipedOutputStream(stdout)
        private val events = PipedOutputStream(control)
        val commands = CopyOnWriteArrayList<String>()
        val revoked = CopyOnWriteArrayList<Long>()
        val stalled = CompletableDeferred<Unit>()
        val gate = CountDownLatch(1)
        private val exit = CountDownLatch(1)
        @Volatile var block = false
        @Volatile var drop: String? = null
        @Volatile var reject: Pair<String, String>? = null
        @Volatile var rejectionDetails = ""
        @Volatile var surviveShutdown = false

        init {
            replies.line("""{"event":"ready","control_thread":$tid,"guard_version":1,"capabilities":["target_guard","target_region","frame_privacy","authorize_turn"]}""")
        }

        private fun PipedOutputStream.line(text: String) {
            write((text + "\n").toByteArray())
            flush()
        }

        fun emit(text: String) = events.line(text)

        fun post(gen: Long, request: Long): Boolean {
            revoked.add(gen)
            if (request != 0L) emit("""{"event":"revoked","gen":$gen,"request":$request}""")
            return true
        }

        private val stdin = object : ByteArrayOutputStream() {
            override fun flush() {
                if (size() == 0) return
                if (block) {
                    stalled.complete(Unit)
                    check(gate.await(5, TimeUnit.SECONDS))
                }
                val request = Json.parseToJsonElement(toString("UTF-8")).jsonObject
                reset()
                val cmd = request.getValue("cmd").jsonPrimitive.content
                commands.add(cmd)
                if (drop == cmd) return
                val id = request.getValue("id")
                val error = reject?.takeIf { it.first == cmd }?.second
                if (error != null) {
                    replies.line("""{"id":$id,"ok":false,"error":"$error"$rejectionDetails}""")
                    return
                }
                val gen = request["gen"]
                val data = when (cmd) {
                    "authorize_turn" -> """{"lease_id":42,"gen":$gen,"stream_source":${request["source_frame"]}}"""
                    "inspect_target" -> """{"token":16,"gen":$gen,"hwnd":12,"foreground":12,"leaf":"Icon","name":"Depth","role":"button","dialog":"","runtime_id":7,"rect":{"x":4,"y":2,"width":20,"height":20}}"""
                    "desktop_unlocked" -> """{"unlocked":true}"""
                    else -> "{}"
                }
                replies.line("""{"id":$id,"ok":true,"data":$data}""")
            }

            override fun close() = destroy()
        }

        override fun getOutputStream() = stdin
        override fun getInputStream() = stdout
        override fun getErrorStream() = control
        override fun waitFor(): Int { exit.await(); return 0 }
        override fun waitFor(timeout: Long, unit: TimeUnit) = !surviveShutdown && exit.await(timeout, unit)
        override fun exitValue(): Int = if (exit.count == 0L) 0 else throw IllegalThreadStateException()
        override fun destroy() {
            if (surviveShutdown) return
            gate.countDown()
            replies.close()
            events.close()
            exit.countDown()
        }
    }

    private fun client(vararg processes: FakeProcess): NativeHelperClient {
        val next = AtomicInteger()
        return NativeHelperClient(
            spawn = { processes.getOrNull(next.getAndIncrement()) },
            openControl = { { thread, gen, id -> processes.single { it.tid == thread }.post(gen, id) } },
        )
    }

    @Test(timeout = 10_000) fun onlyAReplacementReaderRecordsARestart() = runBlocking {
        val first = FakeProcess(31)
        val client = client(first, FakeProcess(32))
        val trace = LiveTrace(this, folder.root)
        trace.start(LivePrefs())
        client.frameTrace = trace
        val restarts = AtomicInteger()
        client.onReaderRestart = { restarts.incrementAndGet() }
        try {
            assertTrue(client.start())
            assertEquals(0, restarts.get())
            val ready = async(start = CoroutineStart.UNDISPATCHED) { client.events.first { it is HelperEvent.Ready } }
            first.replies.close()
            withTimeout(3_000) { ready.await() }
            assertTrue(client.start())
            assertEquals(1, restarts.get())
        } finally {
            client.close()
            trace.stop("done")?.join()
        }
        val events = trace.latest.value!!.resolve("events.jsonl").readLines()
        assertEquals(1, events.count { it.contains("helper.reader.restart") })
    }

    @Test(timeout = 10_000) fun rejectedStreamFrameDropsTheOldLeaseButAllowsFreshEvidence() = runBlocking {
        val pipe = FakeProcess(33)
        val client = client(pipe)
        try {
            assertTrue(client.start())
            client.setActing(true, 7)
            val old = client.authorizeTurn(7)
            pipe.reject = "authorize_turn" to "capture_transient"
            val event = async(start = CoroutineStart.UNDISPATCHED) { client.events.first { it is HelperEvent.CaptureTransient } }
            val failure = runCatching { client.authorizeTurn(7, sourceFrame = 12) }.exceptionOrNull()
            assertTrue(failure is HelperCaptureTransientException)
            assertEquals(HelperEvent.CaptureTransient("authorize_turn"), withTimeout(1_000) { event.await() })
            assertTrue(runCatching { client.guardedLeaseStep(old, 7) { } }.isFailure)
            pipe.reject = null
            val fresh = client.authorizeTurn(7, sourceFrame = 13)
            assertTrue(client.guardedLeaseStep(fresh, 7) { true })
        } finally {
            client.close()
        }
    }

    @Test(timeout = 10_000) fun slowInspectionDropsTheTicketButAllowsFreshEvidenceForTheSameInstruction() = runBlocking {
        val pipe = FakeProcess(22)
        val client = client(pipe)
        try {
            assertTrue(client.start())
            client.setActing(true, 9)
            val lease = client.authorizeTurn(9)
            val processed = async(start = CoroutineStart.UNDISPATCHED) { client.events.first { it is HelperEvent.HotkeyUp } }
            pipe.emit("""{"event":"worker_restart","worker":"target","reason":"timeout","revoked":false,"gen":9}""")
            pipe.emit("""{"event":"hotkey_up"}""")
            withTimeout(2_000) { processed.await() }
            pipe.reject = "inspect_target" to "stale frame: input target changed"
            val failure = withContext(GoalExecution(1) { true }) {
                runCatching {
                    client.guardedLeaseStep(lease, 9) { client.click(12, 14, "left", 1, CursorSpeed.Normal, 9) }
                }.exceptionOrNull()
            }
            assertEquals("stale frame: input target changed", failure?.message)
            assertFalse("click" in pipe.commands)
            assertTrue(pipe.revoked.isEmpty())
            assertTrue(runCatching { client.guardedLeaseStep(lease, 9) { } }.isFailure)
            val fresh = client.authorizeTurn(9)
            pipe.reject = null
            val target = LiveInputTarget(16, 9, 1, 1, "Cell", "Cell", "item", "", HelperRect(0, 0, 30, 30))
            withContext(GoalExecution(1) { true }) {
                withInputTarget(target) {
                    client.guardedLeaseStep(fresh, 9) { client.click(12, 14, "left", 1, CursorSpeed.Normal, 9) }
                }
            }
            assertEquals(1, pipe.commands.count { it == "click" })
        } finally {
            client.close()
        }
    }

    @Test(timeout = 10_000) fun nativeRejectionTracesOnlyKnownReasonsAndAnchors() = runBlocking {
        val pipe = FakeProcess(38)
        val client = client(pipe)
        val trace = LiveTrace(this, folder.root)
        try {
            assertTrue(client.start())
            client.setActing(true, 9)
            trace.start(LivePrefs())
            withContext(checkNotNull(trace.span(1)).context() + GoalExecution(1) { true }) {
                pipe.reject = "press" to "stale frame: input target changed"
                for ((reason, anchor) in listOf(
                    "anchor_runtime" to "document", "anchor_name" to "row", "private-reason" to "private-anchor",
                )) {
                    pipe.rejectionDetails = ""","target_reason":"$reason","target_anchor":"$anchor""""
                    val lease = client.authorizeTurn(9)
                    val failure = runCatching {
                        client.guardedLeaseStep(lease, 9) { client.press("home", 9) }
                    }.exceptionOrNull()
                    assertEquals("stale frame: input target changed", failure?.message)
                }
            }
        } finally {
            client.close()
            trace.stop("done")?.join()
        }
        val events = trace.latest.value!!.resolve("events.jsonl").readText()
        assertTrue(events.contains("\"targetReason\":\"anchor_runtime\""))
        assertTrue(events.contains("\"targetAnchor\":\"document\""))
        assertTrue(events.contains("\"targetAnchor\":\"row\""))
        assertFalse(events.contains("private-reason"))
        assertFalse(events.contains("private-anchor"))
    }

    @Test(timeout = 15_000) fun proposalToClickRequestUsesOnePointProbeAndNoSnapshot() = runBlocking {
        // Real JSONL transport and trace timestamps. The in-memory peer adds
        // no UIA latency and cannot construct a native desktop service.
        val pipe = FakeProcess(35)
        val client = client(pipe)
        val trace = LiveTrace(this, folder.root)
        val frame = HelperFrame(frameId = 21, foregroundHwnd = 12)
        val element = HelperUiElement(7, "Depth", "button", HelperRect(4, 2, 20, 20),
            centerX = 14, centerY = 12, hwnd = 12, runtimeId = 7)
        val command = LiveCommand.ClickElement(element.id)
        val count = 100
        try {
            assertTrue(client.start())
            client.setActing(true, 9)
            trace.start(LivePrefs())
            val span = checkNotNull(trace.span(1))
            withContext(span.context() + GoalExecution(1) { true }) {
                repeat(count) {
                    val lease = client.authorizeTurn(9, maxSteps = 1, sourceFrame = frame.frameId)
                    span.event("command.proposed", "line" to "click_el 7")
                    val target = client.plannedInputTarget(command, frame, listOf(element), 14 to 12, 9,
                        InputObservation(frame.frameId, 9, null))
                    client.guardedLeaseStep(lease, 9) {
                        withInputTarget(target) { client.click(14, 12, "left", 1, CursorSpeed.Normal, 9) }
                    }
                }
            }
        } finally {
            client.close()
            trace.stop("done")?.join()
        }
        assertEquals(count, pipe.commands.count { it == "inspect_target" })
        assertEquals(count, pipe.commands.count { it == "click" })
        assertFalse(pipe.commands.any { it == "snapshot" || it == "validate_ui_element" })
        val events = trace.latest.value!!.resolve("events.jsonl").readLines().map { Json.parseToJsonElement(it).jsonObject }
        val proposed = events.filter { it["event"] == JsonPrimitive("command.proposed") }
        val clicks = events.filter { it["event"] == JsonPrimitive("helper.request") &&
            it.getValue("payload").jsonObject["cmd"] == JsonPrimitive("click") }
        assertEquals(count, proposed.size)
        assertEquals(count, clicks.size)
        val gaps = proposed.zip(clicks) { start, end ->
            assertEquals(JsonPrimitive(16), end.getValue("payload").jsonObject["target_token"])
            assertEquals(JsonPrimitive(frame.frameId), end.getValue("payload").jsonObject["source_frame"])
            assertEquals(JsonPrimitive(42), end.getValue("payload").jsonObject["lease_id"])
            end.getValue("offsetMs").jsonPrimitive.long - start.getValue("offsetMs").jsonPrimitive.long
        }.sorted()
        println("Synthetic proposal to click request ms n=$count mean=${gaps.average()} " +
            "median=${gaps[49]} p95=${gaps[94]} max=${gaps.last()}")
        assertTrue(gaps.toString(), gaps.first() >= 0 && gaps[94] < 15)
    }

    @Test(timeout = 10_000) fun launchTimeoutAfterActivationIsUncertainAndNeverRepeated() = runBlocking {
        val pipe = FakeProcess(23)
        val client = client(pipe)
        try {
            assertTrue(client.start())
            client.setActing(true, 9)
            val lease = client.authorizeTurn(9)
            pipe.reject = "launch_app" to "launch_uncertain"
            val failure = withContext(GoalExecution(1) { true }) {
                runCatching { client.guardedLeaseStep(lease, 9) { client.launchApp("Fixture", 9) } }.exceptionOrNull()
            }
            val issue = ExecutionIssue.from(failure as Exception, "launch Fixture")
            assertEquals("launch_uncertain", issue.reason)
            assertTrue(issue.uncertain)
            assertEquals(1, pipe.commands.count { it == "launch_app" })
            assertTrue(pipe.revoked.contains(9L))
        } finally {
            client.close()
        }
    }

    @Test(timeout = 10_000) fun oneAttachedTimeoutReplacesTheHelperEvenWhenItSurvivesShutdown() = runBlocking {
        val pipe = FakeProcess(24).apply { surviveShutdown = true }
        val fresh = FakeProcess(25)
        val client = client(pipe, fresh)
        val trace = LiveTrace(this, folder.root)
        trace.start(LivePrefs())
        client.frameTrace = trace
        try {
            assertTrue(client.start())
            client.setActing(true, 5)
            val ready = async(start = CoroutineStart.UNDISPATCHED) { client.events.first { it is HelperEvent.Ready } }
            pipe.emit("""{"event":"worker_restart","worker":"window","reason":"timeout","attached":true,"recycle":true,"gen":5}""")
            withTimeout(3_000) { ready.await() }
            assertTrue(pipe.isAlive)
            assertTrue(pipe.revoked.contains(Long.MAX_VALUE))
            assertTrue(client.start())
            assertTrue(runCatching { client.setActing(true, 5) }.isFailure)
            client.setActing(true, 6)
            assertEquals(listOf("set_acting"), fresh.commands.toList())
        } finally {
            client.close()
            pipe.surviveShutdown = false
            pipe.destroy()
            trace.stop("done")?.join()
        }
        val events = trace.latest.value!!.resolve("events.jsonl").readText()
        assertTrue(events.contains("helper.abandoned"))
        assertTrue(events.contains("focus_attached"))
    }

    @Test(timeout = 10_000) fun replacementReturnsTheControllerToIdleWithoutReopeningCapture() = runBlocking {
        val first = FakeProcess(20)
        val fresh = FakeProcess(21)
        val client = client(first, fresh)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val http = OkHttpClient.Builder().addInterceptor { error("Unexpected network request") }.build()
        val prefs = LivePrefs(enabled = true, activationMode = LiveActivationMode.PushToTalk)
        val live = LiveSessionController(
            scope, client, LocalHeuristicDecisionBackend(), StreamingPlanner(http), SpeechTranscriber(http),
            prefsProvider = { prefs },
        )
        try {
            live.applyPrefs(prefs)
            withTimeout(3_000) { live.state.first { it.helperRunning } }
            val ready = async(start = CoroutineStart.UNDISPATCHED) { client.events.first { it is HelperEvent.Ready } }
            first.replies.close()
            withTimeout(3_000) {
                ready.await()
                live.state.first { it.helperRunning && it.phase == LivePhase.Idle }
            }
            assertFalse(live.conversation.active)
            assertTrue("configure" in fresh.commands)
            assertFalse(fresh.commands.any { it == "set_acting" || it == "start_stream" })
        } finally {
            live.stopService()
            scope.cancel()
        }
    }

    @Test(timeout = 10_000) fun stalledWriteDoesNotBlockUndispatchedCancelTakeoverOrClose() = runBlocking {
        val pipe = FakeProcess(14)
        val client = client(pipe)
        try {
            assertTrue(client.start())
            client.setActing(true, 7)
            pipe.block = true
            val stuck = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.listWindows() } }
            withTimeout(2_000) { pipe.stalled.await() }
            val queued = List(64) {
                async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.listWindows() } }
            }
            assertEquals("Helper queue full", runCatching { client.listWindows() }.exceptionOrNull()?.message)
            val takeover = async(start = CoroutineStart.UNDISPATCHED) {
                client.events.first { it is HelperEvent.UserTakeover }
            }
            val cancel = launch(start = CoroutineStart.UNDISPATCHED) { client.cancel() }
            pipe.emit("""{"event":"user_takeover","reason":"mouse"}""")
            withTimeout(1_000) { cancel.join(); takeover.await() }
            assertEquals(listOf(7L), pipe.revoked.toList())
            assertFalse(stuck.isCompleted)
            client.close()
            assertFalse(client.isRunning)
            assertTrue(withTimeout(1_000) { stuck.await() }.isFailure)
            assertTrue(withTimeout(1_000) { queued.awaitAll().all { it.isFailure } })
            assertTrue(pipe.waitFor(2, TimeUnit.SECONDS))
        } finally {
            pipe.gate.countDown()
            client.close()
        }
    }

    @Test(timeout = 10_000) fun queuedWindowInputIsRecheckedAfterTheWriterUnblocks() = runBlocking {
        val pipe = FakeProcess(19)
        val client = client(pipe)
        try {
            assertTrue(client.start())
            client.setActing(true, 7)
            val lease = client.authorizeTurn(7)
            pipe.block = true
            val stuck = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.listWindows() } }
            withTimeout(2_000) { pipe.stalled.await() }
            val input = async(GoalExecution(1) { true }, start = CoroutineStart.UNDISPATCHED) {
                runCatching { client.guardedLeaseStep(lease, 7) { client.focusWindow("Fixture", 7) } }
            }
            client.cancel(7)
            pipe.gate.countDown()
            withTimeout(2_000) { stuck.await() }
            assertEquals("Revoked instruction", withTimeout(2_000) { input.await().exceptionOrNull()?.message })
            assertFalse("focus_window" in pipe.commands)
            client.setActing(true, 8)
            assertTrue(client.isRunning)
        } finally {
            pipe.gate.countDown()
            client.close()
        }
    }

    @Test(timeout = 10_000) fun timeoutIncludesTheBlockedFlushAndRecoversWithoutAReplay() = runBlocking {
        val pipe = FakeProcess(11)
        val fresh = FakeProcess(12)
        val client = client(pipe, fresh)
        try {
            assertTrue(client.start())
            pipe.block = true
            val ready = async(start = CoroutineStart.UNDISPATCHED) { client.events.first { it is HelperEvent.Ready } }
            val request = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.inputActivity(2) } }
            withTimeout(1_000) { pipe.stalled.await() }
            val failure = withTimeout(1_500) { request.await().exceptionOrNull() }
            assertTrue(failure is IOException)
            assertEquals("Helper request timed out", failure?.message)
            assertTrue(pipe.revoked.contains(Long.MAX_VALUE))
            withTimeout(3_000) { ready.await() }
            assertEquals(true, client.isDesktopUnlocked())
            assertEquals(listOf("desktop_unlocked"), fresh.commands.toList())
        } finally {
            client.close()
            pipe.gate.countDown()
        }
    }

    @Test(timeout = 10_000) fun deadReaderRevokesUncertainInputAndRestartsWithFreshTickets() = runBlocking {
        val pipe = FakeProcess(15)
        val fresh = FakeProcess(16)
        val client = client(pipe, fresh)
        val trace = LiveTrace(this, folder.root)
        trace.start(LivePrefs())
        client.frameTrace = trace
        try {
            assertTrue(client.start())
            client.configure("none", 1, 2, 3)
            client.setActing(true, 5)
            val lease = client.authorizeTurn(5)
            pipe.drop = "focus_window"
            val request = async(GoalExecution(1) { true }, start = CoroutineStart.UNDISPATCHED) {
                runCatching { client.guardedLeaseStep(lease, 5) { client.focusWindow("Fixture", 5) } }
            }
            withTimeout(2_000) { while ("focus_window" !in pipe.commands) delay(5) }
            val ready = async(start = CoroutineStart.UNDISPATCHED) { client.events.first { it is HelperEvent.Ready } }
            pipe.replies.close() // EOF while the fake process is still alive
            assertTrue(withTimeout(1_000) { request.await() }.exceptionOrNull() is IOException)
            withTimeout(3_000) { ready.await() }
            assertTrue(pipe.revoked.contains(Long.MAX_VALUE))
            assertFalse(pipe.isAlive)
            assertTrue(client.isRunning)
            assertTrue(runCatching { client.setActing(true, 5) }.isFailure)
            assertTrue(runCatching { client.guardedLeaseStep(lease, 5) { } }.isFailure)
            assertEquals(listOf("configure"), fresh.commands.toList())
            client.setActing(true, 6)
            val newLease = client.authorizeTurn(6)
            assertEquals(lease.leaseId, newLease.leaseId)
            assertTrue(client.guardedLeaseStep(newLease, 6) { true })
        } finally {
            client.close()
            trace.stop("done")?.join()
        }
        val events = trace.latest.value!!.resolve("events.jsonl").readText()
        assertTrue(events.contains("helper.restart"))
        assertTrue(events.contains("stdout"))
    }

    @Test(timeout = 10_000) fun workerRestartFencesPendingTicketsWithoutReplayingOrStoppingTheNewGeneration() = runBlocking {
        val pipe = FakeProcess(18)
        val client = client(pipe)
        val trace = LiveTrace(this, folder.root)
        trace.start(LivePrefs())
        client.frameTrace = trace
        try {
            assertTrue(client.start())
            client.setActing(true, 9)
            val oldLease = client.authorizeTurn(9)
            suspend fun restart() {
                val processed = async(start = CoroutineStart.UNDISPATCHED) { client.events.first { it is HelperEvent.HotkeyUp } }
                pipe.emit("""{"event":"worker_restart","worker":"target","reason":"timeout","epoch":2,"gen":9}""")
                pipe.emit("""{"event":"hotkey_up"}""")
                withTimeout(2_000) { processed.await() }
            }
            restart()
            assertTrue(runCatching { client.guardedLeaseStep(oldLease, 9) { } }.isFailure)
            assertTrue(runCatching { client.authorizeTurn(9) }.isFailure)
            client.setActing(true, 10)
            val newLease = client.authorizeTurn(10)
            restart()
            assertTrue(client.guardedLeaseStep(newLease, 10) { true })
        } finally {
            client.close()
            trace.stop("done")?.join()
        }
        assertTrue(trace.latest.value!!.resolve("events.jsonl").readText().contains("helper.worker_restart"))
    }
}
