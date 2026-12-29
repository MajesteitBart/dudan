package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import java.nio.file.Files
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.chat.HistoryMapper
import nl.bartvandermeeren.dudan.chat.Role
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.ui.DudanRoot
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Only tools/mock-hermes with MOCK_SECRETS=1 accepts this synthetic fixture. */
@OptIn(ExperimentalTestApi::class)
class SecretJourneyTest {
    private val profile = Files.createTempDirectory("dudan-secret-test").toFile()
    private val originalLocale = Locale.getDefault()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val store = DesktopSettings(profile)
    private val reader = HermesApi(OkHttpClient()) { store.current().server }
    private val session = "dudan_secret_test"
    private val name = "DEMO_TOKEN"
    private val marker = "dudan-synthetic-secret-7421"
    private var dutch = false

    @Before
    fun setup() {
        val url = System.getProperty("dudan.mock").orEmpty()
        assumeTrue(url.matches(Regex("http://127[.]0[.]0[.]1:[0-9]+")))
        val chat = runBlocking {
            store.saveSetup(url, "dev-key-dudan-0000000000", "Alex", "Nova", Harness.Booper)
            reader.listSessions(null).singleOrNull { it.id == session }
        }
        assumeTrue("Requires MOCK_SECRETS=1", chat != null)
        dutch = chat?.title == "Verbinding controleren"
        Locale.setDefault(if (dutch) Locale.forLanguageTag("nl-NL") else Locale.US)
    }

    @After
    fun close() {
        scope.cancel()
        profile.deleteRecursively()
        Locale.setDefault(originalLocale)
    }

    private fun label(en: String, nl: String) = if (dutch) nl else en
    private val remove get() = label("Remove $name", "$name verwijderen")
    private val prefix get() = "secret-" + label("en", "nl")

    private fun ComposeUiTest.noValueOnScreen() {
        assertTrue("A value was exposed", onAllNodes(hasText(marker, substring = true), useUnmergedTree = true)
            .fetchSemanticsNodes().isEmpty())
    }

    private fun ComposeUiTest.attach(capture: Boolean) {
        onNodeWithContentDescription(label("Add", "Toevoegen")).performClick()
        val add = label("Add secret", "Geheim toevoegen")
        waitForText(add)
        if (capture) shot("$prefix-menu")
        onNodeWithText(add).performClick()
        val field = onNodeWithTag("secret-value")
        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        field.performTextInput("$name=$marker")
        noValueOnScreen()
        onNodeWithTag("secret-name").assertTextContains(name)
        if (capture) shot("$prefix-masked")
        onNodeWithText(label("Attach", "Bijvoegen")).performClick()
        onNodeWithContentDescription(remove).assertIsDisplayed()
        onNodeWithText(name).assertIsDisplayed()
        noValueOnScreen()
    }

    @Test
    fun removeThenSendAndReopen() = runDesktopComposeUiTest(width = 1240, height = 840) {
        val vm = MainViewModel(store, scope)
        val overlay = OverlayHost()
        setContent { DudanRoot(vm, overlay, ChatHostActions({}, {}), shortcutTaken = false) }
        val title = label("Check the connection", "Verbinding controleren")
        val request = label("Check this test connection.", "Controleer deze testverbinding.")
        val receipt = label("Test attachment received: ", "Testbijlage ontvangen: ") + name
        val publicLine = "🔒 $name"
        val initial = runBlocking { reader.sessionMessages(session).messages.size }
        waitUntil(timeoutMillis = 10_000) { vm.engine.sessions.value.secretAttachments }
        waitForListed(title)
        onNodeWithText(title).performClick()
        waitUntil(timeoutMillis = 10_000) { vm.conversation.value.let { it.sessionId == session && it.loaded } }
        attach(capture = true)
        composer().assertIsFocused().performTextInput(request)
        onNodeWithContentDescription(remove).performClick()
        onNodeWithContentDescription(remove).assertDoesNotExist()
        onNodeWithText(name).assertDoesNotExist()
        assertEquals(request, vm.composerText)
        attach(capture = false)
        shot("$prefix-attached")
        onNodeWithContentDescription(label("Send", "Versturen")).performClick()
        waitUntil(timeoutMillis = 20_000) { vm.engine.completedTurns.value?.sessionId == session }
        waitForText(receipt)
        onNodeWithContentDescription(remove).assertDoesNotExist()
        noValueOnScreen()

        // Check a separate reader's transcript, then the open chat again after navigation.
        val rows = runBlocking { reader.sessionMessages(session).messages }
        assertFalse("A value reached history", rows.toString().contains(marker))
        val turns = HistoryMapper.map(rows.drop(initial))
        assertEquals(listOf(Role.User, Role.Assistant), turns.map { it.role })
        assertEquals(listOf(request, publicLine), turns.first().text.lines().filter(String::isNotBlank))
        assertEquals(receipt, turns.last().text)
        val other = label("Autumn school break", "Herfstvakantie regio Midden")
        waitForListed(other)
        onNodeWithText(other).performClick()
        waitUntil(timeoutMillis = 10_000) { vm.conversation.value.sessionId == "dudan_seed_herfst" }
        waitForListed(title)
        onNodeWithText(title).performClick()
        waitForText(publicLine)
        waitForText(receipt)
        noValueOnScreen()
        onNodeWithContentDescription(remove).assertDoesNotExist()
        shot("$prefix-reopened")
    }
}
