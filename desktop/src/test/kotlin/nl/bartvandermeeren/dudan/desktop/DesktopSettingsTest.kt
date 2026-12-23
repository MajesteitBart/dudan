package nl.bartvandermeeren.dudan.desktop

import nl.bartvandermeeren.dudan.data.Harness
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import nl.bartvandermeeren.dudan.data.ModelChoice
import nl.bartvandermeeren.dudan.data.ModelProfile
import nl.bartvandermeeren.dudan.data.ReasoningEffort
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopSettingsTest {
    private val dir: File = Files.createTempDirectory("dudan-settings").toFile()

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun legacyFastAndProviderTiersSurviveRestart() = runBlocking {
        File(dir, "settings.json").writeText("""{"model":{"fast":true}}""")
        val store = DesktopSettings(dir)
        assertEquals("priority", store.current().model.serviceTier)
        val advanced = ModelChoice(effort = ReasoningEffort.Ultra, serviceTier = "ultrafast")
        store.setModel(ModelProfile.Chats, advanced)
        assertEquals(advanced, DesktopSettings(dir).current().model)
        store.setModel(ModelProfile.Chats, ModelChoice())
        assertNull(DesktopSettings(dir).current().model.serviceTier)
    }

    @Test
    fun aLegacyHermesConnectionKeepsItsUploadSidecarAndProfile() = runBlocking {
        assertEquals(Harness.Booper, DesktopSettings(dir).current().harness)
        assertEquals("", Harness.Booper.defaultUrl)
        assertEquals("http://my-server:8652", Harness.Booper.exampleUrl)
        File(dir, "settings.json").writeText("""{"serverUrl":"http://existing:8642","assistantName":"Scout"}""")
        val store = DesktopSettings(dir)
        assertEquals(Harness.Hermes, store.current().harness)
        assertEquals("http://existing:8645", store.current().uploads.baseUrl.trimEnd('/'))
        store.saveSetup("http://booper.example:8652", "", "", "Clark", Harness.Booper)
        assertEquals("http://existing:8642", DesktopSettings(dir).current().connectionFor(Harness.Hermes).url)
    }

    @Test
    fun eachHarnessKeepsItsConnectionAcrossRestarts() = runBlocking {
        // A profile saved before harness selection existed.
        File(dir, "settings.json").writeText("""{"serverUrl":"http://existing:8652","assistantName":"My Clark"}""")
        val store = DesktopSettings(dir)
        assertEquals(Harness.Booper, store.current().harness)
        val original = store.current().connectionFor(Harness.Booper)
        assertEquals("http://existing:8652", original.url)
        assertEquals("My Clark", original.assistant)

        store.saveSetup("http://other:8642", "", "Bart", "Scout", Harness.Hermes)
        val restored = DesktopSettings(dir)
        assertEquals(Harness.Hermes, restored.current().harness)
        assertEquals(original, restored.current().connectionFor(Harness.Booper))
        restored.saveSetup(original.url, original.key, "Bart", original.assistant, Harness.Booper)

        val active = DesktopSettings(dir).current()
        assertEquals(Harness.Booper, active.harness)
        assertEquals(original, active.connectionFor(active.harness))
        assertEquals("Scout", active.connectionFor(Harness.Hermes).assistant)
        assertEquals("http://other:8642", active.connectionFor(Harness.Hermes).url)
    }

    @Test
    fun theKeyIsStoredEncryptedAndReadBackAfterARestart() = runBlocking {
        DesktopSettings(dir).saveSetup(" http://clark:8642/ ", " secret-key ", "Bart", "")
        val raw = File(dir, "settings.json").readText()
        assertFalse(raw, "secret-key" in raw)

        val again = DesktopSettings(dir).current()
        assertEquals("secret-key", again.apiKey)
        assertEquals("http://clark:8642", again.serverUrl)
        // A blank assistant name is the default one.
        assertEquals("Clark", again.assistantName)
        assertTrue(again.isConfigured)
        // Nothing on the PC acts for Hermes; rich replies are on, as on the phone.
        assertFalse(again.phoneControl)
        assertTrue(again.richReplies)
    }

    @Test
    fun modelChoicesKeepLeavingTheEffortToHermesApartFromTheDefault() = runBlocking {
        val store = DesktopSettings(dir)
        // Untouched, the quick model starts on Low, as on the phone.
        assertEquals(ReasoningEffort.Low, store.current().assistantModel.effort)
        assertNull(store.current().model.effort)

        store.setModel(ModelProfile.Assistant, ModelChoice("openai", "gpt-6-luna", "GPT-6 Luna", effort = null, serviceTier = "priority"))
        store.setModel(ModelProfile.Chats, ModelChoice("anthropic", "claude-opus-5-5", "Opus 5.5", ReasoningEffort.High))

        val again = DesktopSettings(dir).current()
        assertEquals(ModelChoice("openai", "gpt-6-luna", "GPT-6 Luna", effort = null, serviceTier = "priority"), again.assistantModel)
        assertEquals(ModelChoice("anthropic", "claude-opus-5-5", "Opus 5.5", ReasoningEffort.High), again.model)
    }

    @Test
    fun anotherServerForgetsTheModelsPickedOnTheLastOne() = runBlocking {
        val store = DesktopSettings(dir)
        store.saveSetup("http://one:8642", "k", "", "")
        store.setModel(ModelProfile.Chats, ModelChoice("anthropic", "claude-opus-5-5", "Opus 5.5"))
        store.saveSetup("http://one:8642", "k2", "", "")
        assertEquals("claude-opus-5-5", store.current().model.model)
        store.saveSetup("http://two:8642", "k2", "", "")
        assertEquals(ModelChoice(), store.current().model)
    }

    @Test
    fun aKeyWithCharactersOutsideAsciiComesBackTheSame() = runBlocking {
        DesktopSettings(dir).saveSetup("http://clark:8642", "sleutel-€-ü", "", "")
        assertEquals("sleutel-€-ü", DesktopSettings(dir).current().apiKey)
    }

    @Test
    fun richRepliesStartOnAlsoAfterAVersionThatStoredThemOff() = runBlocking {
        // Before OpenUI was drawn here, every save wrote richReplies = false without the user choosing it.
        File(dir, "settings.json").writeText("""{"serverUrl": "http://clark:8642", "richReplies": false}""")
        val store = DesktopSettings(dir)
        assertTrue(store.current().richReplies)
        store.setRichReplies(false)
        assertFalse(DesktopSettings(dir).current().richReplies)
    }

    @Test
    fun windowsOnlySettingsSurviveARestart() = runBlocking {
        val store = DesktopSettings(dir)
        store.setTextScale(1.18f)
        store.setThreadSort(ThreadSort.Title)
        store.setReadAloud(true)
        store.setEnglishVoice("bm_george")
        store.setOtherVoice("F3")
        store.setShortcut(ShortcutAction.NewChat, KeyCombo(ShortcutKey.T, ctrl = true))
        store.setShortcut(ShortcutAction.ReadAloud, null)

        val again = DesktopSettings(dir).prefs.value
        // Text sizes snap to the steps Settings offers.
        assertEquals(1.2f, again.textScale)
        assertEquals(ThreadSort.Title, again.threadSort)
        assertTrue(again.readAloud)
        assertEquals("bm_george", again.englishVoice)
        assertEquals("F3", again.otherVoice)
        assertEquals(KeyCombo(ShortcutKey.T, ctrl = true), again.shortcut(ShortcutAction.NewChat))
        assertNull(again.shortcut(ShortcutAction.ReadAloud))
        assertEquals(ShortcutAction.QuickAsk.defaultFor(HostOs.current), again.shortcut(ShortcutAction.QuickAsk))

        store.resetShortcuts()
        assertEquals(ShortcutAction.NewChat.defaultFor(HostOs.current), DesktopSettings(dir).prefs.value.shortcut(ShortcutAction.NewChat))
    }

    /** The shortcuts in settings.json, without the white space. */
    private fun savedShortcuts() =
        Regex("\"shortcuts\": (\\{[^}]*})").find(File(dir, "settings.json").readText())!!.groupValues[1].replace(Regex("\\s"), "")

    @Test
    fun onlyShortcutsThatDifferFromThisSystemsDefaultsAreSaved() = runBlocking {
        val store = DesktopSettings(dir)
        ShortcutAction.entries.forEach { store.setShortcut(it, KeyCombo(ShortcutKey.F2, ctrl = true)) }
        ShortcutAction.entries.forEach { store.setShortcut(it, it.defaultFor(HostOs.current)) }
        assertEquals("{}", savedShortcuts())
        // The same bytes on every system, and a choice with Ctrl stays, on a Mac too.
        store.setShortcut(ShortcutAction.NewChat, KeyCombo(ShortcutKey.T, ctrl = true, shift = true))
        assertEquals("""{"new_chat":"Ctrl+Shift+T"}""", savedShortcuts())
        assertEquals("Ctrl+Shift+T", DesktopSettings(dir).prefs.value.shortcut(ShortcutAction.NewChat).toString())
    }

    /** What happens to the default they are differs per system; the file and the user's own choices don't. */
    @Test
    fun aChoiceOnAnotherActionsDefaultStaysInTheFileAsItIs() = runBlocking {
        val taken = ShortcutAction.NewChat.defaultFor(HostOs.current)!!
        File(dir, "settings.json").writeText("""{"shortcuts": {"settings": "$taken"}}""")
        val store = DesktopSettings(dir)
        assertEquals(taken, store.prefs.value.shortcut(ShortcutAction.OpenSettings))
        assertEquals(taken.takeIf { HostOs.current != HostOs.MacOS }, store.prefs.value.shortcut(ShortcutAction.NewChat))
        store.setTextScale(1.2f)
        assertEquals("""{"settings":"$taken"}""", savedShortcuts())
        // Asked for by name, the default comes back, next to the other choice.
        store.setShortcut(ShortcutAction.NewChat, taken)
        val again = DesktopSettings(dir).prefs.value
        listOf(ShortcutAction.OpenSettings, ShortcutAction.NewChat).forEach { assertEquals(taken, again.shortcut(it)) }
    }

    @Test
    fun aQuickQuestionShortcutSwitchedOffBeforeStaysOffUntilKeysAreSet() = runBlocking {
        // The version before shortcuts could change had an on/off switch.
        File(dir, "settings.json").writeText("""{"serverUrl": "http://clark:8642", "quickAskShortcut": false}""")
        val store = DesktopSettings(dir)
        assertNull(store.prefs.value.shortcut(ShortcutAction.QuickAsk))
        store.setShortcut(ShortcutAction.QuickAsk, ShortcutAction.QuickAsk.defaultFor(HostOs.current))
        assertEquals(ShortcutAction.QuickAsk.defaultFor(HostOs.current), DesktopSettings(dir).prefs.value.shortcut(ShortcutAction.QuickAsk))
    }

    @Test
    fun unknownVoicesAndSizesFallBackToTheDefaults() {
        File(dir, "settings.json").writeText("""{"textScale": 7.0, "englishVoice": "nobody", "threadSort": "random"}""")
        val prefs = DesktopSettings(dir).prefs.value
        assertEquals(1f, prefs.textScale)
        assertEquals("af_heart", prefs.englishVoice)
        assertEquals(ThreadSort.Activity, prefs.threadSort)
    }

    @Test
    fun aDamagedFileStartsFromScratch() {
        File(dir, "settings.json").writeText("{ not json")
        assertFalse(DesktopSettings(dir).current().isConfigured)
    }

    @Test
    fun switchingAccountsOrHarnessesNeverLeaksAnExplicitUploadUrl() = runBlocking {
        val store = DesktopSettings(dir)
        store.saveSetup("http://account-a:8652", "key-a", "Alex", "Nova", Harness.Booper)
        store.setUploadUrl("http://uploads-a:9000")
        assertEquals("http://uploads-a:9000", store.current().uploads.baseUrl.trimEnd('/'))

        // Changing server URL on the same harness clears the explicit upload host.
        store.saveSetup("http://account-b:8652", "key-b", "Alex", "Nova", Harness.Booper)
        assertEquals("http://account-b:8652", store.current().uploads.baseUrl.trimEnd('/'))
        assertEquals("", store.current().uploadUrl)

        // Setting an upload host on Booper and switching to Hermes isolates both harnesses.
        store.setUploadUrl("http://uploads-b:9001")
        store.saveSetup("http://hermes-c:8642", "key-c", "Alex", "Hermes", Harness.Hermes)
        assertEquals("http://hermes-c:8645", store.current().uploads.baseUrl.trimEnd('/'))
        assertEquals("", DesktopSettings(dir).current().uploadUrl)

        // Switching back to Booper on the same server restores Booper's own upload URL.
        store.saveSetup("http://account-b:8652", "key-b", "Alex", "Nova", Harness.Booper)
        assertEquals("http://uploads-b:9001", DesktopSettings(dir).current().uploads.baseUrl.trimEnd('/'))
    }
}
