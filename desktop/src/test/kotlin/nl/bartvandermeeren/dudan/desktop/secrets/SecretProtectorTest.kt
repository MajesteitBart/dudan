package nl.bartvandermeeren.dudan.desktop.secrets

import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.bartvandermeeren.dudan.chat.FollowUpQueue
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.desktop.DesktopFollowUpStore
import nl.bartvandermeeren.dudan.desktop.DesktopSettings
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.desktop.secrets.SecretProtector.Companion.PROFILE_LABEL
import nl.bartvandermeeren.dudan.desktop.secrets.SecretStoreException.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SecretProtectorTest {
    @get:Rule val folder = TemporaryFolder()
    private val dir get() = folder.root
    private val windows = HostOs.current == HostOs.Windows

    @Test
    fun aStoredSecretIsBase64OfItsProtectedUtf8() {
        val bare = object : SecretProtector {
            override fun protect(plain: ByteArray, label: String) = plain
            override fun unprotect(blob: ByteArray, label: String) = blob
        }
        assertEquals("c2xldXRlbC3igqwtw7w=", bare.protectText("sleutel-€-ü"))
        assertEquals("sleutel-€-ü", bare.unprotectText("c2xldXRlbC3igqwtw7w="))
        // Nothing stays nothing, without asking the store.
        val never = object : SecretProtector {
            override fun protect(plain: ByteArray, label: String) = "asked".toByteArray()
            override fun unprotect(blob: ByteArray, label: String) = "asked".toByteArray()
        }
        assertEquals("", never.protectText(""))
        assertEquals("", never.unprotectText(""))
        // What can't be read back is nothing: another protector's blob, damaged Base64, or no store at all.
        assertEquals("", TestProtector.unprotectText("c2xldXRlbC3igqwtw7w="))
        assertEquals("", TestProtector.unprotectText("not Base64!"))
        assertEquals("", Unsupported.unprotectText("c2xldXRlbC3igqwtw7w="))
    }

    @Test
    fun windowsReadsAndWritesTheFilesOfOlderVersions() {
        assumeTrue(windows)
        assertSame(Dpapi, SecretProtector.system(dir))
        olderVersionsShareTheFiles(SecretProtector.system(dir), { Crypt32Util.cryptProtectData(it) }, { Crypt32Util.cryptUnprotectData(it) })
        assertEquals(Kind.Unreadable, assertThrows(SecretStoreException::class.java) { Dpapi.unprotect(ByteArray(64), PROFILE_LABEL) }.kind)
    }

    @Test
    fun theFilesKeepTheirShapeOnEverySystem() =
        olderVersionsShareTheFiles(TestProtector, { TestProtector.protect(it, PROFILE_LABEL) }, { TestProtector.unprotect(it, PROFILE_LABEL) })

    /**
     * Writes a profile as every version before SecretProtector did, opens it, changes it, and reads the result as such
     * a version would. [seal] and [open] are the bare calls those versions made; no app code comes in between.
     */
    private fun olderVersionsShareTheFiles(secrets: SecretProtector, seal: (ByteArray) -> ByteArray, open: (ByteArray) -> ByteArray) = runBlocking {
        fun old(secret: String) = Base64.getEncoder().encodeToString(seal(secret.toByteArray(Charsets.UTF_8)))
        fun JsonObject.old(name: String) = String(open(Base64.getDecoder().decode(getValue(name).jsonPrimitive.content)), Charsets.UTF_8)
        fun JsonObject.at(name: String) = getValue(name).jsonObject
        fun saved(name: String) = Json.parseToJsonElement(File(dir, name).readText()).jsonObject

        File(dir, "settings.json").writeText(
            """{"harness":"Booper","serverUrl":"http://clark:8652","apiKey":"${old("sleutel-€-ü")}",
                "otherConnections":{"Hermes":{"url":"http://hermes:8642","encryptedKey":"${old("second")}","assistant":"Scout"}},
                "live":{"openAiApiKey":"${old("openai")}","chatGpt":{"refreshToken":"${old("refresh")}"}}}""",
        )
        // SHA-256 of "me\nchat", written out so a changed key derivation can't pass by agreeing with itself.
        val queue = "a4a7056826bc48820d4a4f8edd04916dfa520596cef687dbfad121649322cd83"
        val draft = "draft:$queue"
        assertEquals(draft, DesktopFollowUpStore(dir, secrets).apply { account = "me" }.draftKey("chat"))
        File(dir, "followups.json").writeText(
            """{"queues":{"$queue":"${old("""{"items":[{"id":"1","text":"Wacht €"}]}""")}"},"drafts":{"$draft":"${old("Concept ü")}"}}""",
        )

        val store = DesktopSettings(dir, secrets)
        assertEquals("sleutel-€-ü", store.current().apiKey)
        assertEquals("second", store.current().connectionFor(Harness.Hermes).key)
        assertEquals("openai", store.prefs.value.live.openAiApiKey)
        assertEquals("refresh", store.prefs.value.live.chatGpt.refreshToken)
        assertEquals("", store.prefs.value.live.geminiApiKey)
        val chats = DesktopFollowUpStore(dir, secrets).apply { account = "me" }
        assertEquals("Concept ü", chats.readDraft(draft))
        assertEquals("Wacht €", chats.read("chat")!!.items.single().text)

        store.saveSetup("http://clark:8652", "nieuw-€", "Bart", "Clark")
        store.setLivePrefs { it.copy(geminiApiKey = "gemini") }
        val settings = saved("settings.json")
        assertEquals(
            "harness otherConnections serverUrl apiKey userName assistantName reduceTransparency accent themeMode sky uploadUrl " +
                "showAllChannels openUiReplies model assistantModel quickAskShortcut textScale shortcuts threadSort readAloud " +
                "callApprovals callVoices callLanguage callMicrophone callSpeaker englishVoice otherVoice live",
            settings.keys.joinToString(" "),
        )
        assertEquals("nieuw-€", settings.old("apiKey"))
        assertEquals("second", settings.at("otherConnections").at("Hermes").old("encryptedKey"))
        val live = settings.at("live")
        assertEquals("openai", live.old("openAiApiKey"))
        assertEquals("gemini", live.old("geminiApiKey"))
        assertEquals("", live.getValue("sttApiKey").jsonPrimitive.content)
        assertEquals("refresh", live.at("chatGpt").old("refreshToken"))

        chats.writeDraft(draft, "Nieuw concept €")
        chats.write("chat", FollowUpQueue(runId = "run-ü"))
        val followUps = saved("followups.json")
        assertEquals("queues drafts", followUps.keys.joinToString(" "))
        assertEquals("Nieuw concept €", followUps.at("drafts").old(draft))
        assertEquals("""{"runId":"run-ü"}""", followUps.at("queues").old(queue))
    }

    @Test
    fun aSecretThatCannotBeProtectedLeavesTheSavedSettingsAlone() = runBlocking {
        DesktopSettings(dir, TestProtector).saveSetup("http://clark:8652", "old-key", "Bart", "")
        val before = File(dir, "settings.json").readText()
        val store = DesktopSettings(dir, Unsupported)
        assertThrows(SecretStoreException::class.java) { runBlocking { store.saveSetup("http://other:8652", "new-key", "Sanne", "") } }
        assertEquals("Bart", store.current().userName)
        assertEquals(before, File(dir, "settings.json").readText())
    }

    @Test
    fun typingAndTurnsGoOnWhenNothingCanBeProtected() {
        var refuses = false
        val secrets = object : SecretProtector by TestProtector {
            override fun protect(plain: ByteArray, label: String) = (if (refuses) Unsupported else TestProtector).protect(plain, label)
        }
        val store = DesktopFollowUpStore(dir, secrets).apply { account = "me" }
        val draft = store.draftKey("chat")!!
        store.writeDraft(draft, "First version")
        store.write("chat", FollowUpQueue().enqueue("1", "Sent by now"))
        refuses = true
        store.writeDraft(draft, "Second version")
        store.write("chat", FollowUpQueue(runId = "run"))
        assertEquals("switching chats still shows what was typed", "Second version", store.readDraft(draft))

        val reopened = DesktopFollowUpStore(dir, secrets).apply { account = "me" }
        assertEquals("First version", reopened.readDraft(draft))
        assertNull("the older queue would send its message again", reopened.read("chat"))
        assertFalse("Second version" in File(dir, "followups.json").readText())

        refuses = false
        store.writeDraft(draft, "Third version")
        assertEquals("Third version", store.readDraft(draft))
        assertEquals("Third version", DesktopFollowUpStore(dir, secrets).readDraft(draft))
        refuses = true
        store.writeDraft(draft, "Fourth version")
        store.writeDraft(draft, "")
        assertEquals("a sent message leaves no draft", "", store.readDraft(draft))
        store.writeDraft(draft, "Fifth version")
        store.forget("chat")
        assertEquals("a deleted chat leaves no draft", "", store.readDraft(draft))
    }

    @Test
    fun whatCouldNotBeProtectedIsSavedOnceItCanBe() {
        var refuses = false
        val secrets = object : SecretProtector by TestProtector {
            override fun protect(plain: ByteArray, label: String) = (if (refuses) Unsupported else TestProtector).protect(plain, label)
        }
        fun reopened() = DesktopFollowUpStore(dir, secrets).apply { account = "me" }
        val store = reopened()
        val draft = store.draftKey("chat")!!
        store.write("chat", FollowUpQueue().enqueue("1", "First"))
        refuses = true
        store.writeDraft(draft, "Typed while it failed")
        store.write("chat", FollowUpQueue().enqueue("1", "First").enqueue("2", "Second"))
        assertEquals("the chat still sees both", listOf("First", "Second"), store.read("chat")!!.items.map { it.text })
        assertNull("the file holds no queue that could send twice", reopened().read("chat"))

        refuses = false
        store.flush()
        assertEquals("no new edit was needed", "Typed while it failed", reopened().readDraft(draft))
        assertEquals(listOf("First", "Second"), reopened().read("chat")!!.items.map { it.text })

        refuses = true
        store.write("chat", FollowUpQueue().enqueue("3", "Third"))
        store.write("chat", FollowUpQueue())
        store.writeDraft(draft, "Gone again")
        store.forget("chat")
        refuses = false
        store.flush()
        assertNull("a queue that emptied meanwhile doesn't come back", reopened().read("chat"))
        assertEquals("nor does the draft of a deleted chat", "", reopened().readDraft(draft))
    }

    @Test
    fun offWindowsTestsStayAwayFromTheSystemsStore() {
        assumeFalse(windows)
        assertSame(TestProtector, SecretProtector.system(dir))
        // First an UnsatisfiedLinkError, then a NoClassDefFoundError. Neither gets past a catch for exceptions.
        repeat(2) {
            assertEquals(Kind.Unavailable, assertThrows(SecretStoreException::class.java) { Dpapi.protect(ByteArray(1), PROFILE_LABEL) }.kind)
        }
    }
}
