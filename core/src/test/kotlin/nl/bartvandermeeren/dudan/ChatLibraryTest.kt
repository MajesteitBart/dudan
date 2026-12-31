package nl.bartvandermeeren.dudan

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import nl.bartvandermeeren.dudan.chat.*
import nl.bartvandermeeren.dudan.data.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class ChatLibraryTest {
    private fun api(server: MockWebServer) = HermesApi(OkHttpClient()) { HermesApi.ServerConfig(server.url("/").toString(), "fixture") }
    private fun row(json: String) = HermesMessage.from(HermesJson.parseToJsonElement(json).jsonObject)
    private fun MockWebServer.json(value: String) = enqueue(MockResponse().setBody(value))

    @Test fun appChatsStayInTheLibraryWhenOtherChannelsAreHidden() {
        fun chat(source: String?) = SessionSummary("chat", null, null, source, null, null, false, 1)
        for (source in listOf("api_server", "dudan", null)) assertTrue(chat(source).inLibrary(false))
        assertFalse(chat("telegram").inLibrary(false))
        assertTrue(chat("telegram").inLibrary(true))
    }

    @Test fun matchesSkillNamesAndKeepsDraft() {
        val skill = SkillInfo("cloud-ops", "Inspect storage", "Dev tools")
        assertTrue(matchesWords("  \$Cloud storage ", skill.name, skill.description))
        assertFalse(matchesWords("cloud missing", skill.name))
        val tagged = SkillTags.insert("Leave this\nintact", skill)
        assertEquals("\$cloud-ops Leave this\nintact", tagged)
        assertEquals(tagged, SkillTags.insert(tagged, skill))
    }

    @Test fun extractsUserDocumentsAndOnlyDecodesEmbeddedPhotos() {
        val message = row("""{"id":"u","role":"user","content":[
          {"type":"text","text":"budget [The user sent a document: 'report.pdf'. It is saved at: /private/test.pdf. Its text is not inlined here.]"},
          {"type":"image_url","image_url":{"url":"data:image/png;base64,abc"}},
          {"type":"image_url","image_url":{"url":"content://untrusted/image"}}]}""")
        val sources = mutableListOf<String>()
        val files = libraryFiles("a", "Work", message, 0) { _, value -> sources += value }
        assertEquals(listOf("report.pdf", null, null), files.map { it.name })
        assertTrue(files.first().matches("work REPORT"))
        assertTrue(files.none { it.matches("private") })
        assertEquals(3, files.map { it.key }.distinct().size)
        assertEquals(listOf("data:image/png;base64,abc"), sources)
        for (excluded in listOf(message.copy(displayKind = "hidden"), message.copy(role = "tool"))) {
            assertTrue(libraryFiles("a", "", excluded, 0) { _, _ -> fail() }.isEmpty())
        }
    }

    @Test fun sentVideoKeepsOnlyItsCacheDigest() {
        val message = row("""{"id":"u","role":"user","content":"[The user sent a video attachment: 'demo.mp4'. It is saved at: /private/test.mp4. Its content is not inlined here.]"}""")
        val item = libraryFiles("a", "Work", message, 0) { _, _ -> }.single()
        assertTrue(item.videoDigest.orEmpty().matches(Regex("[0-9a-f]{64}")))
        assertFalse(item.toString().contains("/private"))
    }

    @Test fun scheduledFilesKeepTheirChatAndDoNotDuplicateAcrossRows() {
        val file = OutboundAttachment("a", "result-1", 0, "graph.png", "image/png", 100, "a".repeat(64))
        val scheduled = row("""{"role":"assistant","display_kind":"scheduled_result","id":"r"}""")
            .copy(attachments = listOf(file, file.copy(sessionId = "b")))
        val item = libraryFiles("a", "", scheduled, 0) { _, _ -> }.single()
        assertTrue(item.photo)
        assertEquals(file, item.attachment)
        assertEquals(item.key, libraryFiles("a", "", scheduled.copy(id = "r2"), 1) { _, _ -> }.single().key)
    }

    @Test fun pagesChatsAndOlderMessagesAndRecoversPageBudgetOmissions() = runBlocking {
        MockWebServer().use { server ->
            val api = api(server)
            server.json("""{"data":[{"id":"a","last_active":3}],"has_more":true}""")
            server.json("""{"data":[{"id":"b","last_active":2}],"has_more":false}""")
            val chats = api.libraryChats("api_server").map { it.id to it.displayTitle }
            assertEquals(listOf("a", "b"), chats.map { it.first })
            server.takeRequest()
            assertTrue(server.takeRequest().path!!.contains("offset=1"))
            val pager = LibraryPager(api, null, "Untitled", "a" to "Work")
            server.json("""{"session_id":"a","pagination":{"order":"latest","offset":0,"limit":1},"data":[{"id":"new","role":"user","content":"Hi"}]}""")
            server.json("""{"session_id":"a","pagination":{"order":"latest","offset":1,"limit":40},"data":[{"id":"old","role":"user","content":"[Image not included in this page of the transcript (image/png, 50 KB)]"}]}""")
            server.json("""{"session_id":"a","pagination":{"order":"latest","offset":1,"limit":1},"data":[{"id":"old","role":"user","content":[{"type":"input_image","image_url":"data:image/png;base64,xyz"}]}]}""")
            val hits = mutableListOf<LibraryFile>()
            pager.load(true, { _, _ -> }) { hits += it }
            assertEquals("old", hits.single().row)
            assertFalse(pager.hasMore)
            assertTrue(server.takeRequest().path!!.startsWith("/api/sessions/a/messages"))
            assertTrue(server.takeRequest().path!!.contains("offset=1"))
            assertTrue(server.takeRequest().path!!.contains("limit=1"))
        }
    }

    @Test fun boundsFirstLoadAndResumesWithoutRescanning() = runBlocking {
        MockWebServer().use { server ->
            val pager = LibraryPager(api(server), "api_server", "Untitled")
            server.json("""{"data":[{"id":"a","last_active":3},{"id":"b"},{"id":"c"}],"has_more":true}""")
            server.json("""{"session_id":"a","pagination":{"order":"latest","limit":1},"data":[{"id":"u","role":"user","content":"hi"}]}""")
            for (id in listOf("b", "c")) server.json("""{"session_id":"$id","pagination":{"order":"latest"},"data":[]}""")
            pager.load(true, { _, _ -> }) {}
            assertTrue(pager.hasMore)
            assertEquals(4, server.requestCount)
            assertTrue(server.takeRequest().path!!.contains("limit=20"))
            for (id in listOf("a", "b", "c")) assertTrue(server.takeRequest().path!!.contains("/$id/messages"))
            server.json("""{"data":[{"id":"d"}],"has_more":false}""")
            server.enqueue(MockResponse().setResponseCode(404))
            server.json("""{"session_id":"a","pagination":{"order":"latest","offset":1},"data":[]}""")
            pager.load(false, { _, _ -> }) {}
            assertTrue(server.takeRequest().path!!.contains("offset=3"))
            assertTrue(server.takeRequest().path!!.contains("/d/messages"))
            assertTrue(server.takeRequest().path!!.contains("offset=1"))
            assertFalse(pager.hasMore)
            assertTrue(pager.incomplete)
        }
    }

    @Test fun findsOpeningFilesWithoutDownloadingLongTranscripts() = runBlocking {
        MockWebServer().use { server ->
            val api = api(server)
            val pager = LibraryPager(api, "api_server", "Untitled")
            server.json("""{"data":[{"id":"a"},{"id":"b"},{"id":"c"},{"id":"d"}]}""")
            val tail = (1..40).joinToString(",") { """{"id":"$it","role":"tool","content":"log"}""" }
            val note = """{"id":"open","role":"user","content":"[The user sent an audio file attachment: 'demo.m4a'. It is saved at: /private/test.m4a. Its content is not inlined here.]"}"""
            val image = """{"id":"photo","role":"user","content":[{"type":"image_url","image_url":{"url":"data:image/png;base64,abc"}}]}"""
            for ((chat, first) in listOf("a" to note, "b" to image, "c" to image.replace("photo", "1"))) {
                server.json("""{"session_id":"$chat","pagination":{"order":"latest","limit":40},"data":[$tail]}""")
                server.json("""{"session_id":"$chat","pagination":{"order":"oldest","limit":1},"data":[$first]}""")
            }
            val hits = mutableListOf<LibraryFile>()
            pager.load(true, { file, _ -> assertTrue(file.fromStart) }) { hits += it }
            assertEquals(listOf("demo.m4a", null), hits.map { it.name })
            assertTrue(hits.all { it.fromStart && it.offset == 0 })
            assertTrue(pager.hasMore)
            assertEquals(7, server.requestCount)
            server.takeRequest()
            repeat(3) {
                assertEquals("latest", server.takeRequest().requestUrl!!.queryParameter("order"))
                val probe = server.takeRequest().requestUrl!!
                assertEquals("oldest", probe.queryParameter("order"))
                assertEquals("1", probe.queryParameter("limit"))
            }
            server.json("""{"session_id":"b","pagination":{"order":"oldest"},"data":[$image]}""")
            assertEquals("h_photo", api.fileContext(hits.last()).single().id)
            assertEquals("oldest", server.takeRequest().requestUrl!!.queryParameter("order"))
            server.json("""{"session_id":"b","pagination":{"order":"latest"},"data":[$note]}""")
            assertTrue(api.libraryPage("b", 0, 1, fromStart = true).first.isEmpty())
            assertEquals(9, server.requestCount)
        }
    }

    @Test fun oneRecentPhotoDoesNotHideTheFourthChatsDocument() = runBlocking {
        MockWebServer().use { server ->
            val answers = mutableListOf<LibraryReply>()
            val caller = Thread.currentThread()
            val pager = LibraryPager(api(server), null, "Untitled") {
                assertEquals(caller, Thread.currentThread())
                answers += it
            }
            server.json("""{"data":[{"id":"a"},{"id":"b"},{"id":"c"},{"id":"d"}]}""")
            server.json("""{"pagination":{"order":"latest"},"data":[{"id":"p","role":"user","content":[{"type":"input_image","image_url":"data:image/png;base64,abc"}]}]}""")
            repeat(2) { server.json("""{"pagination":{"order":"latest"},"data":[]}""") }
            server.json("""{"pagination":{"order":"latest"},"data":[{"id":"r","role":"assistant","content":"```openui-lang\nroot = Document(\"plan\", \"Plan\", \"Go by train\")\n```"}]}""")
            pager.load(true, { _, _ -> }) {}
            assertEquals("d", answers.single().chat)
            assertFalse(pager.hasMore)
        }
    }

    @Test fun stopsAfterSixEmptyReadsAndResumesAtNextChat() = runBlocking {
        MockWebServer().use { server ->
            val pager = LibraryPager(api(server), null, "Untitled")
            val chats = (1..7).joinToString(",") { """{"id":"$it"}""" }
            server.json("""{"data":[$chats]}""")
            repeat(7) { server.json("""{"pagination":{"order":"latest"},"data":[]}""") }
            pager.load(true, { _, _ -> }) { assertTrue(it.isEmpty()) }
            assertEquals(7, server.requestCount)
            assertTrue(pager.hasMore)
            pager.load(false, { _, _ -> }) {}
            assertEquals(8, server.requestCount)
            assertFalse(pager.hasMore)
        }
    }

    @Test fun retryKeepsOriginalCursorAndRejectsMismatchedChat() = runBlocking {
        MockWebServer().use { server ->
            val pager = LibraryPager(api(server), null, "Untitled", "a" to "Work")
            server.json("""{"session_id":"wrong","data":[]}""")
            val failure = runCatching { pager.load(true, { _, _ -> }) {} }.exceptionOrNull()
            assertTrue(failure is java.io.IOException)
            server.json("""{"session_id":"a","pagination":{"order":"latest"},"data":[]}""")
            pager.load(true, { _, _ -> }) {}
            assertEquals(server.takeRequest().path, server.takeRequest().path)
            assertFalse(pager.hasMore)
        }
    }

    @Test fun opensOldMessageInContextWithoutSubstitutingAnotherPhoto() = runBlocking {
        MockWebServer().use { server ->
            val api = api(server)
            val file = LibraryFile("a", "Work", "target", null, null, "image/*", "", 0, 605)
            server.json("""{"session_id":"a","pagination":{"order":"latest","offset":603},"data":[
                {"id":"before","role":"assistant","content":"Before"},
                {"id":"target","role":"user","content":"Selected"},
                {"id":"after","role":"assistant","content":"After"}]}""")
            assertEquals(listOf("Before", "Selected", "After"), api.fileContext(file).map { it.text })
            assertTrue(server.takeRequest().path!!.contains("offset=603"))
            server.json("""{"session_id":"a","pagination":{"order":"latest","offset":603},"data":[{"id":"other","role":"user","content":"Different"}]}""")
            assertTrue(runCatching { api.fileContext(file) }.exceptionOrNull() is java.io.IOException)
        }
    }

    @Test fun readOnlyTaskRouteIsDistinctFromManagement() = runBlocking {
        MockWebServer().use { server ->
            server.json("""{"jobs":[{"id":"brief","name":"Brief","editable":false,"state":"running","session_id":"task-brief"}]}""")
            val result = api(server).taskSummaries().jobs.single()
            assertEquals("/v1/task-summaries", server.takeRequest().path)
            assertTrue(result.running)
            assertFalse(result.editable)
            assertEquals("task-brief", result.sessionId)
            assertNull(result.prompt)
        }
    }
}
