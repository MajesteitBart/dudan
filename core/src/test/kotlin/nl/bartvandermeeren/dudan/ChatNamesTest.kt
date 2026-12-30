package nl.bartvandermeeren.dudan

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.ChatSubject
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.SessionSummary
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ChatNamesTest {
    private lateinit var server: MockWebServer
    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private lateinit var engine: ChatEngine
    private val requests = CopyOnWriteArrayList<String>()
    private val chat = SessionSummary("a", null, "Hey Clark", "dudan", 1.0, 3.0, false, 6)

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
        val settings = AppSettings(serverUrl = server.url("/").toString(), apiKey = "secret-key-1234567")
        engine = ChatEngine(HermesApi(OkHttpClient()) { settings.server }, scope) { settings }
    }

    @After fun tearDown() {
        scope.cancel()
        dispatcher.close()
        server.shutdown()
    }

    private fun script(answer: (RecordedRequest) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request.method + " " + request.path!!.substringBefore('?')
                return answer(request)
            }
        }
    }

    private suspend fun name() = withContext(dispatcher) { engine.sessions.value.items.first().displayTitle }
    private suspend fun waitForName(name: String) = withTimeout(8000) { engine.sessions.first { it.items.firstOrNull()?.displayTitle == name } }

    @Test fun fallbackNamesAreShortSubjects() {
        for ((said, name) in listOf(
            "Zoek ideeën voor het kinderfeestje van mijn dochter, ze wordt zes." to "Ideeën voor het kinderfeestje",
            "Hey Clark, can you help me find a venue for a birthday party?" to "Venue for a birthday party",
            "Kun je de factuur voor juni controleren?" to "Factuur voor juni controleren",
            "Goedemorgen! Wat is het weer in Utrecht?" to "Weer in Utrecht",
            "Plan the garden" to "Plan the garden",
            "Great! Plan the garden" to "Plan the garden",
            "Great Britain in the spring" to "Great Britain in the spring",
            "Compare the fixed energy contracts for me" to "Compare the fixed energy contracts",
        )) assertEquals(name, ChatSubject.of(said))
        for (vague in listOf("Hey Clark", "Hoi!", "Bedankt, dank je wel", "Can you help me?", "Kun je me ergens mee helpen?", "", "👍",
            "Great!", "Perfect 👍", "Great, thanks!", "Goed idee, doe maar.", "<annotated_image>\nBundle: x")) {
            assertNull(vague, ChatSubject.of(vague))
        }
    }

    @Test fun onlyChatsNobodyNamedGetAnotherName() {
        for (name in listOf("Ok", "Hello", "Update", "Nieuw gesprek", "heartbeat")) {
            assertEquals(name, chat.copy(title = name, preview = "Compare three energy contracts").displayTitle)
            assertFalse(chat.copy(title = name).needsSubject)
        }
        // Hermes fills in names itself. One that only repeats the greeting was nobody's choice.
        assertTrue(chat.copy(title = "Hey Clark", source = "api_server").needsSubject)
        assertEquals("Ok", chat.copy(title = "Ok", source = "api_server").displayTitle)
        assertEquals("Ok", chat.copy(title = "Ok", preview = "Ok, compare these invoices", source = "api_server").displayTitle)
        assertFalse(chat.copy(title = "Ok", preview = "Ok, compare these invoices", source = "api_server").needsSubject)
        assertEquals("Kinderfeestje", chat.copy(title = "Hey Clark", source = "api_server", subject = "Kinderfeestje").displayTitle)
        assertEquals("Hey Clark", chat.displayTitle)
    }

    @Test fun theHeartbeatTaskReadsAsANameAndKeepsItsId() {
        val task = chat.copy(title = "heartbeat", jobId = "heartbeat")
        assertEquals("Heartbeat", task.displayTitle)
        assertEquals(listOf("heartbeat", "heartbeat"), listOf(task.title, task.jobId))
        for (own in listOf("My heartbeat", "HEARTBEAT", "Ok")) assertEquals(own, task.copy(title = own).displayTitle)
        assertFalse(task.needsSubject)
    }

    @Test fun aChatStaysWithThePartyWhenTheTalkMovesToVenues() = runBlocking {
        val said = mutableListOf("Hey Clark")
        script { req ->
            if (req.path!!.contains("/messages")) MockResponse().setBody("""{"session_id":"a","pagination":{"order":"oldest","offset":0,"limit":20},"data":[""" +
                said.mapIndexed { i, text -> """{"id":"$i","role":"user","content":"$text"}""" }.joinToString() + "]}")
            else MockResponse().setBody("""{"data":[{"id":"a","source":"dudan","preview":"Hey Clark","run_count":${said.size},"last_active":${said.size}}]}""")
        }
        suspend fun refresh() {
            withContext(dispatcher) { engine.refreshSessions() }
            withTimeout(8000) { engine.sessions.first { !it.loading && it.items.firstOrNull()?.runCount == said.size } }
            withContext(dispatcher) { repeat(3) { engine.findSubject(engine.sessions.value.items.first()) } }
        }
        refresh()
        withTimeout(8000) { while (requests.count { "/messages" in it } < 1) kotlinx.coroutines.delay(5) }
        kotlinx.coroutines.delay(100)
        assertEquals("Hey Clark", name())
        refresh()
        said += "Zoek ideeën voor het kinderfeestje van mijn dochter"
        refresh()
        waitForName("Ideeën voor het kinderfeestje")
        said += "Welke zaal in Utrecht is zaterdag vrij?"
        refresh()
        assertEquals("Ideeën voor het kinderfeestje", name())
        assertEquals(2, requests.count { "/messages" in it })
    }

    @Test fun aServerThatCannotReadFromTheStartIsAskedOnce() = runBlocking {
        script { MockResponse().setBody("""{"data":[{"id":"1","role":"user","content":"Plan the garden"}]}""") }
        withContext(dispatcher) { engine.findSubject(chat) }
        withTimeout(8000) { while (requests.isEmpty()) kotlinx.coroutines.delay(5) }
        kotlinx.coroutines.delay(150)
        withContext(dispatcher) { engine.findSubject(chat.copy(id = "b")) }
        kotlinx.coroutines.delay(100)
        assertEquals(1, requests.size)
        assertTrue(engine.subjects.value.isEmpty())
    }

    @Test fun aListThatWasAlreadyOnItsWayNeverUndoesARename() = runBlocking {
        val release = CountDownLatch(1)
        var title = "null"
        var lists = 0
        script { req ->
            if (req.method == "PATCH") {
                assertEquals("""{"title":"Ok"}""", req.body.readUtf8())
                title = "\"Ok\""
                return@script MockResponse().setBody("""{"session":{"id":"a","title":"Ok"}}""")
            }
            val before = title
            if (++lists == 2) release.await(8, TimeUnit.SECONDS)
            MockResponse().setBody("""{"data":[{"id":"a","source":"dudan","preview":"Plan the garden","title":$before,"message_count":$lists}]}""")
        }
        withContext(dispatcher) { engine.refreshSessions() }
        waitForName("Plan the garden")
        withContext(dispatcher) { engine.refreshSessions() }
        withTimeout(8000) { while (lists < 2) kotlinx.coroutines.delay(5) }
        withContext(dispatcher) { engine.renameSession("a", "Ok") }
        withTimeout(8000) { while (requests.none { it.startsWith("PATCH") }) kotlinx.coroutines.delay(5) }
        release.countDown()
        val stale = withTimeout(8000) { engine.sessions.first { it.items.first().messageCount == 2 } }
        assertEquals("Ok", stale.items.first().displayTitle)
        title = "\"From the PC\""
        kotlinx.coroutines.delay(50)
        withContext(dispatcher) { engine.refreshSessions() }
        waitForName("From the PC")
        Unit
    }

    @Test fun aRefusedRenameShowsTheOldNameAndSaysSo() = runBlocking {
        script { req ->
            if (req.method == "PATCH") MockResponse().setResponseCode(404).setBody("{}")
            else MockResponse().setBody("""{"data":[{"id":"a","source":"dudan","title":"Garden","title_generated":true}]}""")
        }
        withContext(dispatcher) { engine.refreshSessions() }
        waitForName("Garden")
        val refused = CountDownLatch(1)
        withContext(dispatcher) { engine.renameSession("a", "Shed") { refused.countDown() } }
        assertTrue(refused.await(8, TimeUnit.SECONDS))
        assertEquals("Garden", name())
        assertTrue(engine.sessions.value.items.first().generated)
    }

    @Test fun aBetterGeneratedNameReplacesAnOlderOneButNeverTheUsers() = runBlocking {
        var lists = 0
        script {
            val better = ++lists > 1
            MockResponse().setBody("""{"titles_pending":${!better},"data":[
              {"id":"a","source":"dudan","preview":"p","title":"${if (better) "Birthday party" else "Search venue Utrecht"}","title_generated":true},
              {"id":"b","source":"dudan","preview":"p","title":"${if (better) "Wrong" else "Ok"}"}]}""")
        }
        withContext(dispatcher) { engine.refreshSessions() }
        waitForName("Birthday party")
        assertEquals("Ok", engine.sessions.value.items[1].title)
    }
}
