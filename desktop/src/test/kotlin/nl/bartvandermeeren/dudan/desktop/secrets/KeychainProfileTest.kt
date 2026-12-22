package nl.bartvandermeeren.dudan.desktop.secrets

import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.desktop.DesktopFollowUpStore
import nl.bartvandermeeren.dudan.desktop.DesktopSettings
import nl.bartvandermeeren.dudan.desktop.live.ChatGptAuth
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.desktop.secrets.SecretStoreException.Kind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A profile whose secrets are sealed with a key from the login keychain: when macOS may ask, and what a refusal leaves alone. */
class KeychainProfileTest {
    @get:Rule val folder = TemporaryFolder()
    private val dir get() = folder.root
    private val file get() = File(dir, "settings.json")
    private val store = FakeStore()

    /** A start of dudan. */
    private fun start() = DesktopSettings(dir, Keychain(dir, store))

    /** A start whose question gets [status] for an answer. */
    private fun startRefused(status: Int = -128): DesktopSettings {
        store.onGet = { throw StoreError.of(status) }
        return start()
    }

    private suspend fun connect(settings: DesktopSettings, key: String = "sk-1") = settings.saveSetup("http://clark:8652", key, "Bart", "Clark")

    private suspend fun refusal(save: suspend () -> Unit): Kind? = try {
        save()
        null
    } catch (e: SecretStoreException) {
        e.kind
    }

    /** Every sealed text in the file, by where it is. */
    private fun sealed(): Map<String, String> {
        fun walk(at: String, element: JsonElement): List<Pair<String, String>> = when (element) {
            is JsonObject -> element.flatMap { (name, value) -> walk("$at/$name", value) }
            is JsonPrimitive -> if (Regex("(?i).*(apikey|encryptedkey|token)$").matches(at) && element.content.isNotEmpty()) listOf(at to element.content) else emptyList()
            else -> emptyList()
        }
        return walk("", Json.parseToJsonElement(file.readText())).toMap()
    }

    /** A profile with a secret in every place there is one. */
    @Before
    fun saveOne() = runBlocking {
        val first = start()
        assertNull(first.secretProblem.value)
        first.setTextScale(1.1f)
        first.setLivePrefs { it.copy(enabled = true) }
        first.saveSetup("http://hermes:8642", "", "Bart", "Scout", Harness.Hermes)
        assertEquals("a profile without a secret never asks", emptyList<String>(), store.calls)
        first.saveSetup("http://hermes:8642", "sk-hermes", "Bart", "Scout", Harness.Hermes)
        connect(first)
        first.setLivePrefs {
            it.copy(chatGpt = ChatGptAuth(clientId = "id", accessToken = "access", refreshToken = "refresh"), openAiApiKey = "openai", geminiApiKey = "gemini", decisionApiKey = "decision", sttApiKey = "stt")
        }
        first.setLivePrefs { it.copy(jevApiKey = "jev") }
        assertEquals("one key, asked for once", listOf("get", "set"), store.calls)
        assertEquals(9, sealed().size)
        store.calls.clear()
    }

    @Test
    fun aRestartAsksOnceForEverything() = runBlocking {
        val again = start()
        // Once dudan has the key, macOS can't refuse it any more until it quits.
        store.onGet = { throw StoreError.of(-128) }
        assertNull(again.secretProblem.value)
        assertEquals("sk-1", again.current().apiKey)
        assertEquals("sk-hermes", again.current().connectionFor(Harness.Hermes).key)
        assertEquals("refresh", again.prefs.value.live.chatGpt.refreshToken)
        assertEquals("stt", again.prefs.value.live.sttApiKey)
        assertEquals("jev", again.prefs.value.live.jevApiKey)

        // Drafts share the settings' protector, so they need no question of their own.
        val drafts = DesktopFollowUpStore(dir, again.secrets).apply { account = "me" }
        val draft = drafts.draftKey("chat")!!
        drafts.writeDraft(draft, "Half a sentence")
        assertEquals("Half a sentence", DesktopFollowUpStore(dir, again.secrets).readDraft(draft))
        var runs = 0
        again.setLivePrefs { runs++; it.copy(sttApiKey = "new") }
        assertEquals(1, runs)
        connect(again, "sk-2")
        assertNull(again.secretProblem.value)
        assertEquals(listOf("get"), store.calls)
    }

    @Test
    fun aDraftFromBeforeARefusedStartIsBackAfterTryAgain() = runBlocking {
        val first = DesktopFollowUpStore(dir, start().secrets).apply { account = "me" }
        val draft = first.draftKey("chat")!!
        first.writeDraft(draft, "Half a sentence")
        val saved = File(dir, "followups.json").readText()

        val refused = startRefused()
        val drafts = DesktopFollowUpStore(dir, refused.secrets)
        assertNull("without a connection there is no account to keep a draft for", drafts.draftKey("chat"))
        drafts.flush()
        store.onGet = {}
        refused.retrySecrets()
        drafts.account = "me"
        assertEquals("Half a sentence", drafts.readDraft(draft))
        assertEquals(saved, File(dir, "followups.json").readText())
    }

    @Test
    fun aSecretForLiveWaitsForTheConnectionThatMakesTheKey() = runBlocking {
        file.delete()
        store.items.clear()
        val settings = start()
        settings.setLivePrefs { it.copy(chatGpt = ChatGptAuth(clientId = "id")) }
        val text = file.readText()
        assertEquals(Kind.Unavailable, refusal { settings.setLivePrefs { it.copy(openAiApiKey = "openai") } })
        assertEquals("Live never asks", emptyList<String>(), store.calls)
        assertEquals(text, file.readText())
        connect(settings)
        settings.setLivePrefs { it.copy(openAiApiKey = "openai") }
        assertEquals(listOf("get", "set"), store.calls)
        assertEquals("openai", start().prefs.value.live.openAiApiKey)
    }

    @Test
    fun theJevKeyIsSealedLikeTheOtherLiveKeys() = runBlocking {
        val settings = start()
        val before = sealed()
        settings.setLivePrefs { it.copy(plannerModel = "another model") }
        assertEquals("a save that isn't about a key leaves every key's text alone", before, sealed())

        settings.setLivePrefs { it.copy(jevApiKey = "jev-2") }
        val after = sealed()
        val jev = after.getValue("/live/jevApiKey")
        assertNotEquals(before.getValue("/live/jevApiKey"), jev)
        assertTrue("sealed with dudan's key", settings.secrets.needsOpen(Base64.getDecoder().decode(jev)))
        assertEquals("only the changed key is written again", before - "/live/jevApiKey", after - "/live/jevApiKey")
        assertEquals("jev-2", start().prefs.value.live.jevApiKey)

        // A profile whose only secret is a Jev key waits for that key too.
        file.writeText("""{"serverUrl": "http://clark:8652", "live": {"jevApiKey": "$jev"}}""")
        store.calls.clear()
        val refused = startRefused()
        assertEquals(Kind.Denied, refused.secretProblem.value?.kind)
        assertEquals(listOf("get"), store.calls)
        assertEquals("", refused.prefs.value.live.jevApiKey)
        val bytes = file.readBytes()
        assertEquals(Kind.Denied, refusal { refused.setLivePrefs { it.copy(jevApiKey = "typed over") } })
        assertArrayEquals(bytes, file.readBytes())

        // Now macOS gives the key, but there is no connection to bring back: the Jev key stays hidden until Connect.
        // The key could seal a new one here, so only the hidden state refuses the edit.
        store.onGet = {}
        refused.retrySecrets()
        assertNull(refused.secretProblem.value)
        assertEquals(listOf("get", "get"), store.calls)
        assertEquals("", refused.prefs.value.live.jevApiKey)
        assertEquals(Kind.Unavailable, refusal { refused.setLivePrefs { it.copy(jevApiKey = "typed over") } })
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test
    fun aRefusedStartLeavesTheSecretsAloneUntilTryAgain() = runBlocking {
        val before = sealed()
        listOf(-128 to Kind.Denied, -25291 to Kind.Unavailable).forEach { (status, kind) ->
            store.calls.clear()
            val refused = startRefused(status)
            assertEquals(kind, refused.secretProblem.value?.kind)
            assertFalse(refused.current().isConfigured)
            assertEquals("what isn't secret still shows", "http://clark:8652", refused.current().serverUrl)
            assertTrue(refused.restores)

            // From here on macOS would allow it, but nobody pressed Try again.
            store.onGet = {}
            refused.setTextScale(if (kind == Kind.Denied) 1.35f else 0.9f)
            refused.setLivePrefs { it.copy(plannerModel = "model for $status", microphoneDevice = "Desk") }
            assertEquals("model for $status", refused.prefs.value.live.plannerModel)
            val text = file.readText()
            assertFalse(refused.openForSave())
            // What a blank form holds now, a new key, and the second connection.
            assertEquals(kind, refusal { connect(refused, "") })
            assertEquals(kind, refusal { connect(refused, "sk-new") })
            assertEquals(kind, refusal { refused.saveSetup("http://hermes:8642", "sk-new", "Bart", "Scout", Harness.Hermes) })
            // These come from fields that show nothing now, and would write that over the other keys.
            assertEquals(kind, refusal { refused.setLivePrefs { it.copy(openAiApiKey = "", sttApiKey = "new") } })
            assertEquals(kind, refusal { refused.setLivePrefs { it.copy(chatGpt = ChatGptAuth(clientId = "new")) } })
            assertEquals("asked only at the start", listOf("get"), store.calls)
            assertEquals(text, file.readText())
            assertEquals(before, sealed())
            assertEquals("", refused.current().apiKey)

            store.onGet = { throw StoreError.of(-128) }
            refused.retrySecrets()
            assertEquals(Kind.Denied, refused.secretProblem.value?.kind)
            assertEquals("", refused.current().apiKey)
            assertEquals(Kind.Denied, refusal { connect(refused, "") })
            store.onGet = {}
            refused.retrySecrets()
            assertNull(refused.secretProblem.value)
            assertFalse(refused.restores)
            assertEquals("once more for each", listOf("get", "get", "get"), store.calls)
            assertEquals("sk-1", refused.current().apiKey)
            assertEquals("sk-hermes", refused.current().connectionFor(Harness.Hermes).key)
            assertEquals("openai", refused.prefs.value.live.openAiApiKey)
            assertEquals("no restart needed, and nothing written", text, file.readText())
        }
    }

    @Test
    fun aLostKeyIsMadeAnewByTheNextSaveOnly() = runBlocking {
        store.items.clear()
        val lost = start()
        assertTrue(lost.secretProblem.value?.cause is StoreError.Missing)
        assertFalse(lost.restores)
        assertEquals("", lost.current().apiKey)
        lost.setTextScale(1f)
        val text = file.readText()
        assertEquals("a blank form doesn't write over what may come back", Kind.Unreadable, refusal { connect(lost, "") })
        assertEquals(text, file.readText())
        assertEquals(listOf("get"), store.calls)
        lost.retrySecrets()
        assertTrue("asking again finds nothing either", lost.secretProblem.value?.cause is StoreError.Missing)
        connect(lost, "sk-2")
        assertNull(lost.secretProblem.value)
        assertEquals(listOf("get", "get", "set"), store.calls)
        assertEquals("sk-2", start().current().apiKey)
    }

    @Test
    fun aKeyThatCameBackNeverShowsTheOldConnectionFirst() = runBlocking {
        val items = store.items.toMap()
        store.items.clear()
        val keychain = Keychain(dir, store)
        val saving = CountDownLatch(1)
        val saved = CountDownLatch(1)
        val settings = DesktopSettings(dir, object : SecretProtector by keychain {
            override fun protect(plain: ByteArray, label: String): ByteArray {
                saving.countDown()
                saved.await(10, TimeUnit.SECONDS)
                return keychain.protect(plain, label)
            }
        })
        val shown = CopyOnWriteArrayList<Pair<String, String>>()
        val watch = launch(Dispatchers.Unconfined) { settings.flow.collect { shown += it.serverUrl to it.apiKey } }
        store.items += items

        // A form that changed while macOS asked leaves it at this. Other saves then still don't bring the old one back.
        assertTrue(settings.openForSave())
        assertNull("the key is there", settings.secretProblem.value)
        settings.setTextScale(1.5f)
        assertEquals("", settings.prefs.value.live.openAiApiKey)
        // Nor do fields that show nothing write that over what is stored.
        val text = file.readText()
        assertEquals(Kind.Unavailable, refusal { settings.setLivePrefs { it.copy(sttApiKey = "new") } })
        assertEquals(Kind.Unavailable, refusal { connect(settings, "") })
        assertEquals(text, file.readText())

        // Nor does a save on its way, or one that fails.
        val blocked = File(dir, "settings.json.tmp").apply { mkdir() }
        val save = launch(Dispatchers.IO) { runCatching { settings.saveSetup("http://elsewhere:1", "sk-new", "Bart", "Clark") } }
        withTimeout(5_000) { while (saving.count > 0) delay(5) }
        assertEquals(listOf("http://clark:8652" to ""), shown)
        saved.countDown()
        save.join()
        assertEquals(listOf("http://clark:8652" to ""), shown)

        assertTrue(blocked.delete())
        settings.saveSetup("http://elsewhere:1", "sk-new", "Bart", "Clark")
        watch.cancel()
        assertNull(settings.secretProblem.value)
        assertEquals(listOf("http://clark:8652" to "", "http://elsewhere:1" to "sk-new"), shown)
        assertEquals("the rest is back with it", "openai", settings.prefs.value.live.openAiApiKey)
        assertEquals("http://elsewhere:1" to "sk-new", start().current().run { serverUrl to apiKey })
    }

    @Test
    fun aDamagedKeyIsToldAtStartAndUntilItIsDeleted() = runBlocking {
        val account = store.items.keys.single()
        store.items[account] = ByteArray(5)
        val before = sealed()
        val damaged = start()
        assertEquals("${store.service}, $account", (damaged.secretProblem.value?.cause as StoreError.Damaged).message)
        damaged.retrySecrets()
        assertEquals(Kind.Unreadable, refusal { connect(damaged, "sk-2") })
        assertTrue(damaged.secretProblem.value?.cause is StoreError.Damaged)
        assertEquals(before, sealed())
        store.items.clear()
        connect(damaged, "sk-2")
        assertNull(damaged.secretProblem.value)
        assertEquals("sk-2", start().current().apiKey)
    }

    @Test
    fun aGoodKeyIsNeverCalledDamaged() = runBlocking {
        val account = store.items.keys.single()
        store.items[account] = ByteArray(5)
        val before = sealed()
        val damaged = start()
        assertTrue(damaged.secretProblem.value?.cause is StoreError.Damaged)

        // The user deletes the item as told. Connect makes a good one, and then the settings can't be written.
        store.items.clear()
        val blocked = File(dir, "settings.json.tmp").apply { mkdir() }
        assertTrue(runCatching { connect(damaged, "sk-2") }.exceptionOrNull() is IOException)
        val made = store.items.getValue(account)
        assertNull("nothing asks to delete this one", damaged.secretProblem.value)
        assertEquals("", damaged.current().apiKey)
        assertEquals(before, sealed())

        // A restart finds the good key. What the damaged one sealed stays unreadable, and that is no problem to solve either.
        val again = start()
        assertNull(again.secretProblem.value)
        assertEquals("", again.current().apiKey)
        assertTrue(blocked.delete())
        connect(again, "sk-2")
        assertArrayEquals(made, store.items.getValue(account))
        assertEquals("sk-2", start().current().apiKey)
    }

    @Test
    fun tryAgainAfterARefusedSaveOnlyGetsTheKeyReady() = runBlocking {
        val items = store.items.toMap()
        // Whether making a key was refused, or reading one that is back only since the start.
        for (back in listOf(false, true)) {
            store.items.clear()
            store.onGet = {}
            val lost = start()
            val keys = CopyOnWriteArrayList<String>()
            val watch = launch(Dispatchers.Unconfined) { lost.flow.collect { keys += it.apiKey } }
            if (back) store.items += items
            val refuse: (String) -> Unit = { throw StoreError.of(-128) }
            if (back) store.onGet = refuse else store.onSet = refuse
            assertEquals(Kind.Denied, refusal { connect(lost, "sk-2") })
            assertFalse(lost.restores)

            store.items += items
            store.onGet = {}
            store.onSet = {}
            lost.retrySecrets()
            assertNull(lost.secretProblem.value)
            assertTrue(lost.secrets.isOpen(SecretProtector.PROFILE_LABEL))
            lost.setTextScale(if (back) 1.35f else 0.9f)
            assertEquals("", lost.current().apiKey)
            assertEquals("a blank form doesn't write over it", Kind.Unavailable, refusal { connect(lost, "") })
            assertEquals("", lost.current().apiKey)
            assertEquals(listOf(""), keys)
            watch.cancel()
            assertEquals("sk-1", start().current().apiKey)
        }
    }

    @Test
    fun aKeyThatIsGoneByTheTimeOfTryAgainFreesTheForm() = runBlocking {
        val items = store.items.toMap()
        val refused = startRefused()
        assertTrue(refused.restores)
        store.items.clear()
        store.onGet = {}
        refused.retrySecrets()
        assertTrue(refused.secretProblem.value?.cause is StoreError.Missing)
        assertFalse(refused.restores)

        // From here on someone may fill in another connection, so a later refusal doesn't bring the old one back.
        store.items += items
        store.onGet = { throw StoreError.of(-128) }
        assertEquals(Kind.Denied, refusal { connect(refused, "sk-2") })
        assertFalse(refused.restores)
        store.onGet = {}
        refused.retrySecrets()
        assertEquals("", refused.current().apiKey)
        connect(refused, "sk-2")
        assertEquals("sk-2", refused.current().apiKey)

        // Nor does a key bring a connection back when it only opens something else.
        file.writeText(file.readText().replace(Regex("\"apiKey\": \"[^\"]+\""), "\"apiKey\": \"\""))
        val other = startRefused()
        assertEquals(Kind.Denied, other.secretProblem.value?.kind)
        assertFalse(other.restores)
    }

    @Test
    fun aRefusedFirstSaveWaitsForTryAgainToo() = runBlocking {
        file.delete()
        store.items.clear()
        val settings = start()
        store.onSet = { throw StoreError.of(-25293) }
        assertEquals(Kind.Denied, refusal { connect(settings) })
        assertEquals(Kind.Denied, settings.secretProblem.value?.kind)
        assertFalse("nothing was saved that could come back", settings.restores)
        assertFalse(file.exists())
        store.onSet = {}
        assertEquals(Kind.Denied, refusal { connect(settings) })
        assertEquals(listOf("get", "set"), store.calls)
        // Nothing is stored yet, so there is nothing to miss a key for, and the form can connect.
        settings.retrySecrets()
        assertNull(settings.secretProblem.value)
        connect(settings)
        assertEquals("sk-1", start().current().apiKey)
    }

    @Test
    fun onlyDudansOwnValuesAreWorthAQuestion() = runBlocking {
        val own = sealed().getValue("/apiKey")
        fun base64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
        val foreign = listOf(
            base64(byteArrayOf(1, 0, 0, 0, 0xD0.toByte(), 0x8C.toByte(), 0x9D.toByte(), 0xDF.toByte()) + ByteArray(200)),
            "not Base64!",
            base64("DKC1".toByteArray() + ByteArray(27)),
        )
        store.items.clear()
        foreign.forEach { value ->
            file.writeText("""{"serverUrl": "http://clark:8652", "apiKey": "$value", "live": {"sttApiKey": "$value"}}""")
            val copied = start()
            assertNull(value, copied.secretProblem.value)
            assertEquals(value, emptyList<String>(), store.calls)
            assertEquals("", copied.current().apiKey)
        }
        file.writeText("""{"serverUrl": "http://clark:8652", "apiKey": "${foreign[0]}", "live": {"sttApiKey": "$own", "openAiApiKey": "${foreign[1]}"}}""")
        assertTrue(start().secretProblem.value?.cause is StoreError.Missing)
        assertEquals(listOf("get"), store.calls)
    }

    @Test
    fun whereNothingNeedsOpeningNothingIsOpened() = runBlocking {
        var opened = 0
        val secrets = object : SecretProtector by TestProtector {
            override fun open(label: String, create: Boolean) { opened++ }
        }
        listOf("on an empty profile", "after a restart").forEach { start ->
            if (start == "on an empty profile") file.delete()
            val settings = DesktopSettings(dir, secrets)
            var runs = 0
            settings.setLivePrefs { runs++; it.copy(openAiApiKey = start) }
            assertEquals(start, 1, runs)
            assertTrue(settings.openForSave())
            connect(settings)
            settings.retrySecrets()
            assertEquals(start, settings.prefs.value.live.openAiApiKey)
        }
        assertEquals(0, opened)
        assertFalse(Dpapi.needsOpen("DKC1".toByteArray() + ByteArray(80)))
        assertTrue(Dpapi.isOpen(SecretProtector.PROFILE_LABEL))
    }

    /** Runs [ask] until it waits in the keychain, then [meanwhile], and then lets the keychain answer. */
    private suspend fun whileMacOsAsks(ask: suspend () -> Unit, answer: (String) -> Unit = {}, meanwhile: suspend () -> Unit) = coroutineScope {
        val asked = CountDownLatch(1)
        val answered = CountDownLatch(1)
        lateinit var asking: Thread
        store.onGet = { asking = Thread.currentThread(); asked.countDown(); answered.await(10, TimeUnit.SECONDS); answer(it) }
        val question = launch { ask() }
        // The question gave this thread back, as it does with the UI's.
        withTimeout(5_000) { while (asked.count > 0) delay(5) }
        assertNotEquals(Thread.currentThread(), asking)
        meanwhile()
        assertEquals("the dialog is still open", 1, answered.count)
        answered.countDown()
        question.join()
    }

    @Test
    fun nothingElseWaitsWhileMacOsAsks() = runBlocking {
        val refused = startRefused()
        whileMacOsAsks({ refused.retrySecrets() }) {
            withTimeout(5_000) { refused.setTextScale(1.5f) }
            assertEquals("", refused.current().apiKey)
        }
        assertEquals("sk-1", refused.current().apiKey)
        assertEquals(1.5f, start().prefs.value.textScale)
    }

    @Test
    fun tryAgainTwiceIsOneQuestionWithOneAnswer() = runBlocking {
        listOf<Pair<(String) -> Unit, Kind?>>({ _: String -> throw StoreError.of(-25291) } to Kind.Unavailable, { _: String -> } to null).forEach { (answer, kind) ->
            val refused = startRefused()
            val problems = mutableListOf<Kind?>()
            val keys = mutableListOf<String>()
            val watch = launch(Dispatchers.Unconfined) { refused.secretProblem.collect { problems += it?.kind } }
            val watchKeys = launch(Dispatchers.Unconfined) { refused.flow.collect { keys += it.apiKey } }
            store.calls.clear()
            lateinit var second: Job
            whileMacOsAsks({ refused.retrySecrets() }, answer) {
                second = launch { refused.retrySecrets() }
                // A save meanwhile gets no question of its own either.
                launch { assertEquals(kind == null, refused.openForSave()) }
                delay(100)
                assertTrue(second.isActive)
            }
            second.join()
            watch.cancel()
            watchKeys.cancel()
            assertEquals(listOf("get"), store.calls)
            assertEquals(listOf(Kind.Denied, kind), problems)
            assertEquals(if (kind == null) listOf("", "sk-1") else listOf(""), keys)
        }
    }

    @Test
    fun aLateFailureNeverReplacesAKeyThatIsOpen() = runBlocking {
        // A Try again that finds nothing and takes its time, while Connect makes the key.
        val late = CountDownLatch(1)
        val asked = CountDownLatch(1)
        var open = false
        val secrets = object : SecretProtector by TestProtector {
            override fun isOpen(label: String) = open
            override fun needsOpen(blob: ByteArray) = true
            override fun open(label: String, create: Boolean) {
                if (create) { open = true; return }
                if (asked.count == 0L) late.await(10, TimeUnit.SECONDS)
                throw SecretStoreException(Kind.Unreadable, "gone", StoreError.Missing())
            }
        }
        val settings = DesktopSettings(dir, secrets)
        assertEquals(Kind.Unreadable, settings.secretProblem.value?.kind)
        asked.countDown()
        val retry = launch { settings.retrySecrets() }
        val save = launch { connect(settings, "sk-new") }
        withTimeoutOrNull(300) { save.join() }
        late.countDown()
        joinAll(retry, save)
        assertNull(settings.secretProblem.value)
        assertEquals("sk-new", settings.current().apiKey)
    }

    @Test
    fun anAnswerCountsEvenWhenWhoeverAskedIsGone() = runBlocking {
        val refused = startRefused()
        lateinit var form: Job
        whileMacOsAsks({ form = launch { refused.retrySecrets() }; form.join() }) { form.cancel() }
        form.join()
        assertNull(refused.secretProblem.value)
        assertEquals("sk-1", refused.current().apiKey)
    }

    @Test
    fun onlyAMacUsesTheKeychain() {
        assertSame(Dpapi, SecretProtector.of(HostOs.Windows, dir))
        assertSame(Unsupported, SecretProtector.of(HostOs.Other, dir))
        assertTrue(SecretProtector.of(HostOs.MacOS, dir) is Keychain)
    }
}
