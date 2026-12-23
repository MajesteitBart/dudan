package nl.bartvandermeeren.dudan.desktop

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.HarnessConnection
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.ModelChoice
import nl.bartvandermeeren.dudan.data.ModelProfile
import nl.bartvandermeeren.dudan.data.ReasoningEffort
import nl.bartvandermeeren.dudan.desktop.live.ChatGptAuth
import nl.bartvandermeeren.dudan.desktop.live.CursorSpeed
import nl.bartvandermeeren.dudan.desktop.live.DecisionProvider
import nl.bartvandermeeren.dudan.desktop.live.LiveActivationMode
import nl.bartvandermeeren.dudan.desktop.live.LivePrefs
import nl.bartvandermeeren.dudan.desktop.live.SttProvider
import nl.bartvandermeeren.dudan.desktop.platform.AppDirs
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.desktop.secrets.SecretProtector
import nl.bartvandermeeren.dudan.desktop.secrets.SecretStoreException
import nl.bartvandermeeren.dudan.desktop.secrets.StoreError
import nl.bartvandermeeren.dudan.desktop.secrets.needsOpen
import nl.bartvandermeeren.dudan.desktop.secrets.protectText
import nl.bartvandermeeren.dudan.desktop.secrets.unprotectText
import nl.bartvandermeeren.dudan.voice.Kokoro
import nl.bartvandermeeren.dudan.voice.Supertonic

/** How the chat list orders the chats in each of its groups. Pinned chats come first in all of them. */
enum class ThreadSort(val id: String) {
    Activity("activity"), Created("created"), Title("title");

    companion object {
        fun fromId(id: String): ThreadSort = entries.firstOrNull { it.id == id } ?: Activity
    }
}

/** Windows device names for a call. Empty follows Windows, and so does a device that isn't plugged in. */
data class CallAudio(val microphone: String = "", val speaker: String = "")

/** The settings only the Windows app has: shortcuts, the text size, the chat list's order and reading aloud. */
data class DesktopPrefs(
    /** Multiplies every text size; see [DesktopSettings.TEXT_SCALES]. */
    val textScale: Float = 1f,
    /** Every action's combo; null is none. */
    val shortcuts: Map<ShortcutAction, KeyCombo?> = Shortcuts.resolve(emptyMap()),
    /** The keys an action would have if another didn't have them. */
    val shortcutsLost: Map<ShortcutAction, KeyCombo> = emptyMap(),
    val threadSort: ThreadSort = ThreadSort.Activity,
    /** Read each new answer aloud as it comes in. */
    val readAloud: Boolean = false,
    /** The Kokoro voice for English replies. */
    val englishVoice: String = Kokoro.DEFAULT,
    /** The Supertonic voice for Dutch and the other languages Kokoro can't read. */
    val otherVoice: String = Supertonic.DEFAULT,
    /** Dudan Live settings and DPAPI-protected direct API keys. */
    val live: LivePrefs = LivePrefs(),
    val callApprovals: Set<String> = emptySet(),
    /** The Live voice for each connection. A connection without one uses the server's default. */
    val callVoices: Map<String, String> = emptyMap(),
    /** "nl", "en", or empty to let the call follow the speaker. */
    val callLanguage: String = "",
    val callAudio: CallAudio = CallAudio(),
) {
    fun shortcut(action: ShortcutAction): KeyCombo? = shortcuts[action]
}

/**
 * The desktop app's settings, in settings.json under %APPDATA%\dudan (or DUDAN_HOME, for a test
 * profile; see [AppDirs]). [secrets] encrypts the API key, on Windows with DPAPI and on a Mac with a key from the
 * login keychain, so only this account can read it back, as the phone keeps it under an Android Keystore key.
 *
 * On a Mac the first read may open a macOS dialog, and creating this waits for it. The app does that before it has a
 * window or a lock to hold up.
 */
class DesktopSettings(val dir: File = defaultDir(), val secrets: SecretProtector = SecretProtector.system(dir)) {
    @Serializable
    private data class StoredModel(
        val provider: String? = null,
        val model: String? = null,
        val label: String? = null,
        /** Hermes' wire name, "default" to leave it to Hermes, or null for the profile's default. */
        val effort: String? = null,
        val fast: Boolean = false, // Older settings stored priority as a switch.
        val serviceTier: String? = null,
    )

    @Serializable
    private data class StoredConnection(
        val url: String,
        val encryptedKey: String,
        val assistant: String,
        val uploadUrl: String = "",
    )

    @Serializable
    private data class StoredChatGpt(
        val clientId: String = "",
        val subject: String = "",
        val email: String = "",
        val name: String = "",
        /** DPAPI-encrypted, Base64. */
        val accessToken: String = "",
        /** DPAPI-encrypted, Base64. */
        val refreshToken: String = "",
        val expiresAtMs: Long = 0L,
        val scopes: List<String> = emptyList(),
    )

    @Serializable
    private data class StoredLive(
        val enabled: Boolean = false,
        val activationMode: String = LiveActivationMode.PushToTalk.id,
        val hotkey: String = LivePrefs.DEFAULT_HOTKEY,
        val chatGpt: StoredChatGpt = StoredChatGpt(),
        /** DPAPI-encrypted, Base64. */
        val openAiApiKey: String = "",
        /** DPAPI-encrypted, Base64. */
        val geminiApiKey: String = "",
        val decisionProvider: String = DecisionProvider.OpenAiDecisions.id,
        val decisionEndpoint: String = "",
        /** DPAPI-encrypted, Base64. */
        val decisionApiKey: String = "",
        /** DPAPI-encrypted, Base64. */
        val jevApiKey: String = "",
        val sttProvider: String = SttProvider.OpenAi.id,
        /** DPAPI-encrypted, Base64. */
        val sttApiKey: String = "",
        val plannerModel: String = LivePrefs.DEFAULT_PLANNER_MODEL,
        val plannerServiceTier: String = LivePrefs.DEFAULT_PLANNER_TIER,
        val plannerReasoningEffort: String = LivePrefs.DEFAULT_PLANNER_REASONING_EFFORT,
        val plannerBaseUrl: String = LivePrefs.DEFAULT_OPENAI_BASE_URL,
        val decisionModel: String = LivePrefs.DEFAULT_DECISION_MODEL,
        val cursorSpeed: String = CursorSpeed.Fast.id,
        val confirmIrreversible: Boolean = true,
        val overlayAccentHex: String = "#0285FF",
        val overlayBgHex: String = "#12151C",
        val overlayInkHex: String = "#F3F5F8",
        val rollingContextDir: String = "",
        val microphoneDevice: String = "",
        val shareScreenOnStart: Boolean = true,
        val fastFirst: Boolean = true,
        val localSpeechCues: Boolean = true,
    )

    @Serializable
    private data class Stored(
        val harness: String? = null,
        val otherConnections: Map<String, StoredConnection> = emptyMap(),
        val serverUrl: String = "",
        /** DPAPI-encrypted, Base64. */
        val apiKey: String = "",
        val userName: String = "",
        val assistantName: String = AppSettings.DEFAULT_ASSISTANT_NAME,
        val reduceTransparency: Boolean = false,
        val accent: String = "Blue",
        val themeMode: String = "dark",
        val sky: String = "Dusk",
        val uploadUrl: String = "",
        val showAllChannels: Boolean = false,
        // Rich replies, on as on the phone. A new key: versions before OpenUI was drawn here stored
        // richReplies = false without the user choosing it, and that stays ignored.
        val openUiReplies: Boolean = true,
        val model: StoredModel = StoredModel(),
        val assistantModel: StoredModel = StoredModel(),
        /** False switched the quick question's shortcut off before shortcuts could be changed; see [shortcuts]. */
        val quickAskShortcut: Boolean = true,
        val textScale: Float = 1f,
        /** Shortcuts the user changed, by ShortcutAction id; an empty combo is none. */
        val shortcuts: Map<String, String> = emptyMap(),
        val threadSort: String = ThreadSort.Activity.id,
        val readAloud: Boolean = false,
        val callApprovals: Set<String> = emptySet(),
        val callVoices: Map<String, String> = emptyMap(),
        val callLanguage: String = "",
        val callMicrophone: String = "",
        val callSpeaker: String = "",
        val englishVoice: String = Kokoro.DEFAULT,
        val otherVoice: String = Supertonic.DEFAULT,
        val live: StoredLive = StoredLive(),
    )

    private val file = File(dir, "settings.json")
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    private val lock = Mutex()
    private var stored: Stored = load()

    /** One question to the user at a time, and its outcome is in before the next one. Taken before [lock], never inside it. */
    private val asking = Mutex()
    private val _secretProblem = MutableStateFlow(if (stored.isSealed()) openSecrets(create = false) else null)

    /**
     * Why the login keychain didn't give the key that opens the stored secrets, or null. Meanwhile they read as "" here,
     * stay as they are in the file, and no secret is saved. After a refusal only [retrySecrets] asks again. A key that is
     * gone or damaged is looked for again by the next [saveSetup]. This ends as soon as there is a key, so nobody is told to
     * delete a good one, but see [hidden]. Windows never asks, so there this is always null.
     */
    val secretProblem: StateFlow<SecretStoreException?> = _secretProblem.asStateFlow()

    /**
     * Whether the stored secrets read as "" here: from a start without their key until [saveSetup] has saved a
     * connection. The one that it replaces never shows up first, not with another save either. Only a [retrySecrets] that
     * [restores] ends it sooner.
     */
    @Volatile private var hidden = _secretProblem.value != null

    /** Whether the key was refused at the start, and at every [retrySecrets] since. */
    @Volatile private var refusedSinceStart = _secretProblem.value?.canRetry == true

    /**
     * Whether [retrySecrets] brings the saved connection back. Only after a refusal at the start: by a later one, someone
     * may have filled in another connection, and that one has to stay.
     */
    val restores: Boolean get() = refusedSinceStart && secrets.needsOpen(stored.apiKey)

    private val _flow = MutableStateFlow(stored.toSettings())
    val flow: StateFlow<AppSettings> = _flow.asStateFlow()

    private val _prefs = MutableStateFlow(stored.toPrefs())
    val prefs: StateFlow<DesktopPrefs> = _prefs.asStateFlow()

    fun current(): AppSettings = _flow.value

    private fun load(): Stored = runCatching { json.decodeFromString<Stored>(file.readText()) }.getOrElse { Stored() }

    // A secret that can't be protected throws before the file is touched, so the saved settings stay as they were.
    private fun protect(secret: String): String = secrets.protectText(secret)

    private fun unprotect(stored: String): String = if (hidden) "" else secrets.unprotectText(stored)

    /** For a save by someone who saw the secrets as "", and would write that over them. */
    private fun refuseWhileHidden() {
        if (hidden) throw _secretProblem.value ?: SecretStoreException(SecretStoreException.Kind.Unavailable, "Connect first, so dudan can read its stored keys again.")
    }

    /** Asks for the key, for as long as macOS shows its dialog, and returns what went wrong. */
    private fun openSecrets(create: Boolean): SecretStoreException? = try {
        secrets.open(SecretProtector.PROFILE_LABEL, create)
        null
    } catch (e: SecretStoreException) {
        System.err.println("dudan: ${e.message}")
        e
    }

    /**
     * [openSecrets] while [asking], off the caller's thread and outside [lock], so nothing else waits for the user. It runs
     * to its end even when whoever asked is gone. A key that [restores] shows everything stored, without a restart. Any
     * other leaves that [hidden].
     */
    private suspend fun ask(create: Boolean) = withContext(NonCancellable) {
        val restores = restores
        val problem = withContext(Dispatchers.IO) { openSecrets(create) }
        lock.withLock {
            // With nothing to read, a key that isn't there is no problem: the first save makes it.
            val left = problem?.takeUnless { it.cause is StoreError.Missing && !stored.isSealed() }
            if (left?.canRetry != true) refusedSinceStart = false
            _secretProblem.value = left
            if (left == null && restores) {
                hidden = false
                publish()
            }
        }
    }

    /**
     * Gets the key ready for a save with a secret, and makes a missing one. A Mac may ask the user first, so a form calls
     * this before it saves and can see whether it changed meanwhile. False without the key, with the reason in
     * [secretProblem]. After a refusal this doesn't ask again.
     */
    suspend fun openForSave(): Boolean = secrets.isOpen(SecretProtector.PROFILE_LABEL) || asking.withLock {
        if (_secretProblem.value?.canRetry != true) ask(create = true)
        secrets.isOpen(SecretProtector.PROFILE_LABEL)
    }

    /** The user's Try again after a [secretProblem]. It [restores] the saved connection, or only gets the key ready for the next [saveSetup]. A second one meanwhile gets the answer to the first. */
    suspend fun retrySecrets() {
        val seen = _secretProblem.value ?: return
        asking.withLock { if (_secretProblem.value === seen) ask(create = false) }
    }

    /** Shows what is stored to the rest of dudan. Only under [lock]. */
    private fun publish() {
        _flow.value = stored.toSettings()
        _prefs.value = stored.toPrefs()
    }

    private suspend fun edit(reveal: Boolean = false, change: (Stored) -> Stored) = lock.withLock {
        val next = change(stored)
        if (next == stored) return@withLock
        withContext(Dispatchers.IO) {
            dir.mkdirs()
            // Write beside the file and move it over, so a crash mid-write never leaves half a settings file.
            val temp = File(dir, "settings.json.tmp")
            temp.writeText(json.encodeToString(Stored.serializer(), next))
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        stored = next
        if (reveal) hidden = false
        publish()
    }

    /** An [edit] that saves [secret] too, and then shows what was [hidden]. Without a key or a secret it fails without a change while something is. */
    private suspend fun editWith(secret: String, change: (Stored) -> Stored) {
        if (secret.isBlank() || !openForSave()) refuseWhileHidden()
        edit(reveal = true, change)
    }

    /** Saves the setup form in one go. Models and explicit upload URLs picked on another server never carry over. */
    suspend fun saveSetup(serverUrl: String, apiKey: String, userName: String, assistantName: String, harness: Harness = Harness.Default) = editWith(apiKey) {
        val url = HermesApi.normalizeBaseUrl(serverUrl)
        val previous = it.activeHarness()
        val sameServer = previous == harness && url == it.serverUrl
        val others = it.otherConnections.toMutableMap()
        if (previous != harness && it.serverUrl.isNotBlank()) {
            others[previous.name] = StoredConnection(it.serverUrl, it.apiKey, it.assistantName, it.uploadUrl)
        }
        val restored = others.remove(harness.name)
        val nextUploadUrl = when {
            sameServer -> it.uploadUrl
            restored != null && restored.url == url -> restored.uploadUrl
            else -> ""
        }
        it.copy(
            serverUrl = url,
            harness = harness.name,
            otherConnections = others,
            apiKey = protect(apiKey.trim()),
            userName = userName.trim(),
            assistantName = assistantName.trim().ifBlank { harness.defaultAssistantName },
            uploadUrl = nextUploadUrl,
            model = if (sameServer) it.model else StoredModel(),
            assistantModel = if (sameServer) it.assistantModel else StoredModel(),
        )
    }

    suspend fun setModel(profile: ModelProfile, choice: ModelChoice) = edit {
        val stored = StoredModel(choice.provider, choice.model, choice.label, choice.effort?.wire ?: HERMES_EFFORT, serviceTier = choice.serviceTier)
        when (profile) {
            ModelProfile.Chats -> it.copy(model = stored)
            ModelProfile.Assistant -> it.copy(assistantModel = stored)
        }
    }

    suspend fun setAccent(name: String) = edit { it.copy(accent = name) }
    suspend fun setThemeMode(mode: String) = edit { it.copy(themeMode = mode) }
    suspend fun setSky(name: String) = edit { it.copy(sky = name) }
    suspend fun setUploadUrl(url: String) = edit { it.copy(uploadUrl = url.trim()) }
    suspend fun setReduceTransparency(value: Boolean) = edit { it.copy(reduceTransparency = value) }
    suspend fun setShowAllChannels(value: Boolean) = edit { it.copy(showAllChannels = value) }
    /**
     * Sets [action]'s combo; null is none. The default isn't saved, so a later version can change it, unless
     * another action took those keys: then only a saved choice brings them back.
     */
    suspend fun setShortcut(action: ShortcutAction, combo: KeyCombo?) = edit {
        val rest = it.shortcuts - action.id
        // No keys is saved unless that is the default anyway, as for a call: they may be no keys only because another action has them.
        val unchanged = if (combo == null) action.defaultFor(HostOs.current) == null else combo == Shortcuts.resolve(rest)[action]
        it.copy(
            shortcuts = if (unchanged) rest else rest + (action.id to (combo?.toString() ?: "")),
            // Any choice for the quick question replaces the old on/off switch.
            quickAskShortcut = it.quickAskShortcut || action == ShortcutAction.QuickAsk,
        )
    }

    suspend fun resetShortcuts() = edit { it.copy(shortcuts = emptyMap(), quickAskShortcut = true) }

    /** Snaps to the nearest of [TEXT_SCALES]. */
    suspend fun setTextScale(value: Float) = edit { it.copy(textScale = TEXT_SCALES.minBy { step -> kotlin.math.abs(step - value) }) }

    suspend fun setThreadSort(value: ThreadSort) = edit { it.copy(threadSort = value.id) }
    suspend fun setCallApproval(account: String, approved: Boolean) = edit {
        it.copy(callApprovals = if (approved) it.callApprovals + account else it.callApprovals - account)
    }
    suspend fun setCallVoice(account: String, voice: String?) = edit {
        it.copy(callVoices = if (voice == null) it.callVoices - account else it.callVoices + (account to voice))
    }
    suspend fun setCallLanguage(value: String) = edit { it.copy(callLanguage = value) }
    suspend fun setCallMicrophone(name: String) = edit { it.copy(callMicrophone = name) }
    suspend fun setCallSpeaker(name: String) = edit { it.copy(callSpeaker = name) }

    suspend fun setReadAloud(value: Boolean) = edit { it.copy(readAloud = value) }
    suspend fun setEnglishVoice(id: String) = edit { it.copy(englishVoice = Kokoro.voice(id).id) }
    suspend fun setOtherVoice(id: String) = edit { it.copy(otherVoice = Supertonic.voice(id).id) }
    suspend fun setRichReplies(value: Boolean) = edit { it.copy(openUiReplies = value) }

    /**
     * Changing a secret is refused while the stored ones are [hidden]: [change] may come from fields that show them as
     * empty. This never asks for the key. Live comes after a connection, whose save got it.
     */
    suspend fun setLivePrefs(change: (LivePrefs) -> LivePrefs) = edit { current ->
        val before = current.live.toLivePrefs()
        val next = change(before)
        if (next.chatGpt != before.chatGpt || next.secrets() != before.secrets()) refuseWhileHidden()
        if (next == before) current else current.copy(live = next.toStored(before, current.live))
    }

    private fun LivePrefs.secrets() = listOf(chatGpt.accessToken, chatGpt.refreshToken, openAiApiKey, geminiApiKey, decisionApiKey, jevApiKey, sttApiKey)

    /** Whether there is a secret here that only [SecretProtector.open]'s key can read. */
    private fun Stored.isSealed() = (
        listOf(apiKey, live.chatGpt.accessToken, live.chatGpt.refreshToken, live.openAiApiKey, live.geminiApiKey, live.decisionApiKey) +
            listOf(live.jevApiKey, live.sttApiKey) +
            otherConnections.values.map { it.encryptedKey }
        ).any { secrets.needsOpen(it) }

    private fun Stored.activeHarness() = harness?.let { Harness.fromName(it) } ?: Harness.fromLegacyUrl(serverUrl)

    private fun Stored.toSettings() = AppSettings(
        serverUrl = serverUrl,
        harness = activeHarness(),
        otherConnections = Harness.entries.mapNotNull { preset ->
            otherConnections[preset.name]?.let { preset to HarnessConnection(it.url, unprotect(it.encryptedKey), it.assistant) }
        }.toMap(),
        apiKey = unprotect(apiKey),
        userName = userName,
        assistantName = assistantName.ifBlank { AppSettings.DEFAULT_ASSISTANT_NAME },
        reduceTransparency = reduceTransparency,
        accent = accent,
        themeMode = themeMode,
        sky = sky,
        uploadUrl = uploadUrl,
        showAllChannels = showAllChannels,
        richReplies = openUiReplies,
        model = model.toChoice(null),
        assistantModel = assistantModel.toChoice(ReasoningEffort.Low),
        // Nothing on the PC acts for Hermes, and nothing reads aloud yet.
        phoneControl = false,
        speakReplies = false,
    )

    private fun Stored.toPrefs(): DesktopPrefs {
        // Switched off in the version before shortcuts could change: no quick question shortcut, until one is set.
        val saved = if (!quickAskShortcut && ShortcutAction.QuickAsk.id !in shortcuts) shortcuts + (ShortcutAction.QuickAsk.id to "") else shortcuts
        return DesktopPrefs(
            textScale = textScale.takeIf { it in TEXT_SCALES } ?: 1f,
            shortcuts = Shortcuts.resolve(saved),
            shortcutsLost = Shortcuts.lost(saved),
            threadSort = ThreadSort.fromId(threadSort),
            readAloud = readAloud,
            callApprovals = callApprovals,
            callVoices = callVoices,
            callLanguage = callLanguage,
            callAudio = CallAudio(callMicrophone, callSpeaker),
            englishVoice = Kokoro.voice(englishVoice).id,
            otherVoice = Supertonic.voice(otherVoice).id,
            live = live.toLivePrefs(),
        )
    }

    private fun StoredLive.toLivePrefs() = LivePrefs(
        enabled = enabled,
        activationMode = LiveActivationMode.fromId(activationMode),
        hotkey = hotkey.ifBlank { LivePrefs.DEFAULT_HOTKEY },
        chatGpt = ChatGptAuth(
            clientId = chatGpt.clientId,
            subject = chatGpt.subject,
            email = chatGpt.email,
            name = chatGpt.name,
            accessToken = unprotect(chatGpt.accessToken),
            refreshToken = unprotect(chatGpt.refreshToken),
            expiresAtMs = chatGpt.expiresAtMs,
            scopes = chatGpt.scopes,
        ),
        openAiApiKey = unprotect(openAiApiKey),
        geminiApiKey = unprotect(geminiApiKey),
        decisionProvider = DecisionProvider.fromId(decisionProvider),
        decisionEndpoint = decisionEndpoint,
        decisionApiKey = unprotect(decisionApiKey),
        jevApiKey = unprotect(jevApiKey),
        sttProvider = SttProvider.fromId(sttProvider),
        sttApiKey = unprotect(sttApiKey),
        plannerModel = plannerModel.ifBlank { LivePrefs.DEFAULT_PLANNER_MODEL },
        plannerServiceTier = plannerServiceTier.ifBlank { LivePrefs.DEFAULT_PLANNER_TIER },
        plannerReasoningEffort = plannerReasoningEffort.ifBlank { LivePrefs.DEFAULT_PLANNER_REASONING_EFFORT },
        plannerBaseUrl = plannerBaseUrl.ifBlank { LivePrefs.DEFAULT_OPENAI_BASE_URL },
        decisionModel = decisionModel.ifBlank { LivePrefs.DEFAULT_DECISION_MODEL },
        cursorSpeed = CursorSpeed.fromId(cursorSpeed),
        confirmIrreversible = confirmIrreversible,
        overlayAccentHex = overlayAccentHex.ifBlank { "#0285FF" },
        overlayBgHex = overlayBgHex.ifBlank { "#12151C" },
        overlayInkHex = overlayInkHex.ifBlank { "#F3F5F8" },
        rollingContextDir = rollingContextDir,
        microphoneDevice = microphoneDevice.trim(),
        shareScreenOnStart = shareScreenOnStart,
        fastFirst = fastFirst,
        localSpeechCues = localSpeechCues,
    )

    /** A secret that is the same as [before] keeps its text from [saved], so a save that isn't about it never writes over one that can't be read now. */
    private fun LivePrefs.toStored(before: LivePrefs, saved: StoredLive) = StoredLive(
        enabled = enabled,
        activationMode = activationMode.id,
        hotkey = hotkey.trim().ifBlank { LivePrefs.DEFAULT_HOTKEY },
        chatGpt = if (chatGpt == before.chatGpt) saved.chatGpt else StoredChatGpt(
            clientId = chatGpt.clientId.trim(),
            subject = chatGpt.subject.trim(),
            email = chatGpt.email.trim(),
            name = chatGpt.name.trim(),
            accessToken = protect(chatGpt.accessToken.trim()),
            refreshToken = protect(chatGpt.refreshToken.trim()),
            expiresAtMs = chatGpt.expiresAtMs,
            scopes = chatGpt.scopes,
        ),
        openAiApiKey = if (openAiApiKey == before.openAiApiKey) saved.openAiApiKey else protect(openAiApiKey.trim()),
        geminiApiKey = if (geminiApiKey == before.geminiApiKey) saved.geminiApiKey else protect(geminiApiKey.trim()),
        decisionProvider = decisionProvider.id,
        decisionEndpoint = decisionEndpoint.trim(),
        decisionApiKey = if (decisionApiKey == before.decisionApiKey) saved.decisionApiKey else protect(decisionApiKey.trim()),
        jevApiKey = if (jevApiKey == before.jevApiKey) saved.jevApiKey else protect(jevApiKey.trim()),
        sttProvider = sttProvider.id,
        sttApiKey = if (sttApiKey == before.sttApiKey) saved.sttApiKey else protect(sttApiKey.trim()),
        plannerModel = plannerModel.trim().ifBlank { LivePrefs.DEFAULT_PLANNER_MODEL },
        plannerServiceTier = plannerServiceTier.trim().ifBlank { LivePrefs.DEFAULT_PLANNER_TIER },
        plannerReasoningEffort = plannerReasoningEffort.trim().ifBlank { LivePrefs.DEFAULT_PLANNER_REASONING_EFFORT },
        plannerBaseUrl = plannerBaseUrl.trim().ifBlank { LivePrefs.DEFAULT_OPENAI_BASE_URL },
        decisionModel = decisionModel.trim().ifBlank { LivePrefs.DEFAULT_DECISION_MODEL },
        cursorSpeed = cursorSpeed.id,
        confirmIrreversible = confirmIrreversible,
        overlayAccentHex = overlayAccentHex.trim().ifBlank { "#0285FF" },
        overlayBgHex = overlayBgHex.trim().ifBlank { "#12151C" },
        overlayInkHex = overlayInkHex.trim().ifBlank { "#F3F5F8" },
        rollingContextDir = rollingContextDir.trim(),
        microphoneDevice = microphoneDevice.trim(),
        shareScreenOnStart = shareScreenOnStart,
        fastFirst = fastFirst,
        localSpeechCues = localSpeechCues,
    )

    private fun StoredModel.toChoice(defaultEffort: ReasoningEffort?) = ModelChoice(
        provider = provider,
        model = model,
        label = label,
        effort = when (effort) {
            HERMES_EFFORT -> null
            null -> defaultEffort
            else -> ReasoningEffort.fromWire(effort) ?: defaultEffort
        },
        serviceTier = serviceTier ?: "priority".takeIf { fast },
    )

    companion object {
        /** The text sizes Settings and the shortcuts step through, smallest first. */
        val TEXT_SCALES = listOf(0.85f, 0.9f, 1f, 1.1f, 1.2f, 1.35f, 1.5f)

        /** Saved in place of an effort when the user leaves it to Hermes, as on the phone. */
        private const val HERMES_EFFORT = "default"

        fun defaultDir(): File = AppDirs.current().profile

        /** Where the voice models go. A DUDAN_HOME profile keeps its own. */
        fun voicesDir(): File = AppDirs.current().voices
    }
}
