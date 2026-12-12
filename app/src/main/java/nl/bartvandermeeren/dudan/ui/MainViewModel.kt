package nl.bartvandermeeren.dudan.ui

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.appContainer
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.Conversation
import nl.bartvandermeeren.dudan.chat.PreparedImage
import nl.bartvandermeeren.dudan.chat.SkillTags
import nl.bartvandermeeren.dudan.chat.userMessage
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.AppVisibility
import nl.bartvandermeeren.dudan.data.FileRef
import nl.bartvandermeeren.dudan.data.MAX_ATTACHMENT_BYTES
import nl.bartvandermeeren.dudan.data.ModelCatalog
import nl.bartvandermeeren.dudan.data.ModelChoice
import nl.bartvandermeeren.dudan.data.ModelProfile
import nl.bartvandermeeren.dudan.data.SkillInfo
import nl.bartvandermeeren.dudan.data.UploadClient
import nl.bartvandermeeren.dudan.ui.components.Attachment
import nl.bartvandermeeren.dudan.ui.components.ImageCodec
import nl.bartvandermeeren.dudan.ui.components.PickedFile
import nl.bartvandermeeren.dudan.ui.components.UploadState

enum class Screen { Chat, Settings, Search, Live, Skills, Jobs }

/** A short message for a toast: a string resource and its format arguments. */
data class Notice(@param:StringRes val text: Int, val args: List<Any> = emptyList())

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val container = app.appContainer
    val engine = container.engine
    val speaker = container.speaker
    val api = container.api
    val skillCatalog = container.skillCatalog

    val settings: StateFlow<AppSettings?> = container.chatSettings

    val sessions = engine.sessions

    private val _currentId = MutableStateFlow(engine.startNew())
    val currentId: StateFlow<String> = _currentId

    @OptIn(ExperimentalCoroutinesApi::class)
    val conversation: StateFlow<Conversation> = _currentId
        .flatMapLatest { engine.conversation(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, Conversation(_currentId.value, isNew = true))

    var screen by mutableStateOf(Screen.Chat)
    private var draftText by mutableStateOf("")
    private var draftSave: Job? = null
    private var draftSaveKey: String? = null
    var composerText: String
        get() = draftText
        set(value) {
            draftText = value
            draftSave?.cancel()
            val id = _currentId.value
            if (engine.conversation(id).value.isNew) return
            val key = container.followUps.draftKey(id) ?: return
            draftSaveKey = key
            // Clear on send immediately. Encrypt after a short typing pause instead of every keystroke.
            draftSave = viewModelScope.launch {
                if (value.isNotBlank()) kotlinx.coroutines.delay(250)
                container.followUps.writeDraft(key, value)
            }
        }

    /** A notification can open this chat or another while a follow-up is still being typed. */
    private fun switchDraft(id: String) {
        if (_currentId.value == id) return
        if (draftSave?.isActive == true) {
            draftSave?.cancel()
            draftSaveKey?.let { container.followUps.writeDraft(it, draftText) }
        }
        _currentId.value = id
        draftText = container.followUps.draftKey(id)?.let(container.followUps::readDraft).orEmpty()
        clearAttachments()
    }
    val attachments = mutableStateListOf<Attachment>()
    private var attachmentIds = 0L
    private var draftGeneration = 0L
    private var pendingPickerCount = 0
    private var pendingPickerUris = 0
    private val uploadSlots = Semaphore(2)

    /** One-shot requests from intents (assist gesture, "open this chat") that the UI must act on. */
    private val _voiceRequests = Channel<Boolean>(Channel.CONFLATED)
    val voiceRequests = _voiceRequests.receiveAsFlow()

    val modelCatalog = MutableStateFlow<ModelCatalog?>(null)
    val modelCatalogError = MutableStateFlow<String?>(null)

    init {
        viewModelScope.launch {
            settings.collect { s ->
                if (s?.isConfigured != true) return@collect
                if (!engine.sessions.value.loadedOnce) engine.refreshSessions()
                skillCatalog.ensureLoaded()
            }
        }
        viewModelScope.launch {
            _currentId.collect { AppVisibility.openSessionId = it }
        }
        viewModelScope.launch {
            // Back on the chat from another screen, what it shows now counts as seen.
            snapshotFlow { screen == Screen.Chat }.collect {
                AppVisibility.chatOnScreen = it
                markScheduledSeen()
            }
        }
        viewModelScope.launch {
            // A task chat on screen counts as seen up to its newest result, which the catch-up check then doesn't report.
            conversation.map { it.sessionId to newestScheduledMs(it) }.distinctUntilChanged().collect { markScheduledSeen() }
        }
        viewModelScope.launch {
            // Chats, runs and models belong to one server; switching servers starts clean.
            var previousServer: nl.bartvandermeeren.dudan.data.HermesApi.ServerConfig? = null
            settings.collect { s ->
                val server = s?.server ?: return@collect
                if (previousServer != null && previousServer != server) {
                    modelCatalog.value = null
                    draftSave?.cancel()
                    _currentId.value = engine.startNew()
                    draftText = ""
                    clearAttachments()
                    engine.refreshSessions()
                    loadModels()
                    skillCatalog.refresh()
                }
                previousServer = server
            }
        }
    }

    /** Starts a chat; [profile] Assistant marks chats started by the assistant gesture so they use the fast model. */
    fun newChat(profile: ModelProfile = ModelProfile.Chats) {
        val current = conversation.value
        val reusable = current.isNew && current.messages.isEmpty() && ChatEngine.profileOf(current.sessionId) == profile
        if (!reusable) switchDraft(engine.startNew(profile))
        else {
            composerText = ""
            clearAttachments()
        }
        screen = Screen.Chat
    }

    fun openNotification(id: String, account: String) {
        viewModelScope.launch {
            if (nl.bartvandermeeren.dudan.data.PushWakes.accountOf(container.settings.current().server) == account) openSession(id)
        }
    }

    fun openSession(id: String) {
        switchDraft(id)
        engine.load(id)
        screen = Screen.Chat
    }

    fun reloadCurrent() = engine.load(_currentId.value, force = true)

    /** The app is back in front: show what arrived while it was away, such as background results. */
    fun onAppResumed() {
        container.syncPush()
        engine.load(_currentId.value)
        if (engine.sessions.value.loadedOnce) engine.refreshSessions()
        markScheduledSeen()
    }

    private fun newestScheduledMs(c: Conversation): Long? = c.messages.mapNotNull { if (it.scheduled != null) it.finishedAtMs else null }.maxOrNull()

    private fun markScheduledSeen() {
        if (!AppVisibility.activityResumed || screen != Screen.Chat) return
        val c = conversation.value
        val newest = newestScheduledMs(c) ?: return
        val server = settings.value?.server?.let(nl.bartvandermeeren.dudan.data.PushWakes::accountOf) ?: return
        // The milliseconds drop the server's fraction of one; one more covers the row itself.
        viewModelScope.launch { container.scheduledResults.markSeen(server, c.sessionId, (newest + 1) / 1000.0) }
    }

    /** The user asks the agent to act on background results that came in after its turn. */
    fun reviewBackground() {
        speaker.stop()
        engine.reviewBackground(_currentId.value, getApplication<Application>().getString(R.string.background_review_prompt))
    }

    /** True while picked images are being encoded; the composer counts as busy so nothing overtakes that turn. */
    var preparingSend by mutableStateOf(false)
        private set

    /** Short messages for the UI to show as a toast. */
    private val _notices = Channel<Notice>(Channel.BUFFERED)
    val notices = _notices.receiveAsFlow()

    /** The send that is waiting for uploads or encoding photos; Stop cancels it. */
    private var pendingSend: Job? = null

    fun send(textOverride: String? = null) {
        if (pendingPickerCount > 0) {
            _notices.trySend(Notice(R.string.file_metadata_pending))
            return
        }
        val text = (textOverride ?: composerText).trim()
        val picked = attachments.toList()
        if (text.isEmpty() && picked.isEmpty()) return
        if (preparingSend) return
        val sessionId = _currentId.value
        if (conversation.value.isBusy || !conversation.value.followUps.isEmpty) {
            // Text waits in the chat's queue; the draft clears only once it is in line. Photos and files keep
            // the draft as it is, since a steer carries text only.
            if (picked.isNotEmpty()) _notices.trySend(Notice(R.string.followup_files_wait))
            else if (engine.queueFollowUp(sessionId, text)) composerText = ""
            return
        }
        speaker.stop()
        if (picked.isEmpty()) {
            if (engine.send(sessionId, text)) composerText = ""
            return
        }
        if (picked.any { it.file?.upload is UploadState.Failed }) {
            _notices.trySend(Notice(R.string.upload_fix_first))
            return
        }
        preparingSend = true
        pendingSend = viewModelScope.launch {
            try {
                // Files upload as soon as they're picked; wait for the ones still on their way.
                val files = awaitUploads(picked.filter { it.file != null }.map { it.id }) ?: return@launch
                val images = mutableListOf<PreparedImage>()
                var imageBytes = 0L
                for (attachment in picked.filter { it.file == null }) {
                    val prepared = try {
                        when {
                            attachment.bitmap != null -> ImageCodec.prepare(attachment.bitmap)
                            attachment.uri != null -> ImageCodec.prepare(getApplication(), attachment.uri)
                            else -> null
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (prepared == null) {
                        // Keep the draft and attachments so the user can fix it instead of losing the photo.
                        _notices.trySend(Notice(R.string.image_prepare_failed))
                        return@launch
                    }
                    imageBytes += prepared.bytes.size
                    if (imageBytes > MAX_IMAGE_BYTES_PER_TURN) {
                        _notices.trySend(Notice(R.string.images_too_large))
                        return@launch
                    }
                    images += prepared
                }
                // Stop may have come in while a photo was being encoded.
                ensureActive()
                if (engine.send(sessionId, text, images, files)) {
                    val sent = picked.map { it.id }.toSet()
                    sent.forEach { uploadIds.remove(it) }
                    if (_currentId.value == sessionId) {
                        composerText = ""
                        attachments.removeAll { it.id in sent }
                    }
                }
            } finally {
                preparingSend = false
                pendingSend = null
            }
        }
    }

    /** The uploaded files once all of [ids] are in, or null when one failed or was removed. */
    private suspend fun awaitUploads(ids: List<Long>): List<FileRef>? {
        if (ids.isEmpty()) return emptyList()
        val states = snapshotFlow { ids.map { id -> attachments.firstOrNull { it.id == id }?.file?.upload } }
            .first { list -> list.all { it is UploadState.Done } || list.any { it == null || it is UploadState.Failed } }
        return states.takeIf { list -> list.all { it is UploadState.Done } }?.map { (it as UploadState.Done).ref }
    }

    /** Sends a queued follow-up into the running turn now. */
    fun steerFollowUp(id: String) = engine.steerFollowUp(_currentId.value, id)

    fun cancelFollowUp(id: String) = engine.cancelFollowUp(_currentId.value, id)

    /** Sends what waits as one turn, after the turn it waited on stopped or failed. */
    fun dismissFailedBatch() = engine.dismissFailedBatch(_currentId.value)

    fun sendFollowUps() {
        engine.sendFollowUps(_currentId.value)
    }

    /** Sends what an OpenUI button or follow-up in a reply asks for. The draft in the composer stays. */
    fun sendFromReply(text: String): Boolean {
        if (preparingSend) return false
        speaker.stop()
        return engine.send(_currentId.value, text)
    }

    fun stop() {
        val waiting = pendingSend
        if (waiting != null && waiting.isActive) {
            waiting.cancel()
            return
        }
        engine.stop(_currentId.value)
    }
    fun retry() = engine.retry(_currentId.value)
    fun resolveApproval(choice: String) = engine.resolveApproval(_currentId.value, choice)

    fun addImage(uri: Uri) {
        if (attachments.size >= MAX_DRAFT_ATTACHMENTS) {
            _notices.trySend(Notice(R.string.too_many_attachments, listOf(MAX_DRAFT_ATTACHMENTS)))
            return
        }
        attachments += Attachment(++attachmentIds, uri = uri)
    }

    fun addImage(bitmap: Bitmap) {
        if (attachments.size >= MAX_DRAFT_ATTACHMENTS) {
            _notices.trySend(Notice(R.string.too_many_attachments, listOf(MAX_DRAFT_ATTACHMENTS)))
            return
        }
        attachments += Attachment(++attachmentIds, bitmap = bitmap)
    }

    /**
     * Adds what the user picked or shared. Photos the phone can decode go to the model as pictures,
     * as before; anything else (video, PDF, documents, archives) is uploaded to the Hermes host.
     */
    fun addPicked(uris: List<Uri>, mimeHint: String? = null) {
        if (uris.isEmpty()) return
        val available = (MAX_DRAFT_ATTACHMENTS - attachments.size - pendingPickerUris).coerceAtLeast(0)
        val accepted = uris.take(available)
        if (accepted.size < uris.size) _notices.trySend(Notice(R.string.too_many_attachments, listOf(MAX_DRAFT_ATTACHMENTS)))
        if (accepted.isEmpty()) return
        val generation = draftGeneration
        pendingPickerCount++
        pendingPickerUris += accepted.size
        viewModelScope.launch {
            try {
                // Asking a document provider about a file is IPC, and a cloud provider can take seconds.
                val picked = withContext(Dispatchers.IO) {
                    accepted.map { uri -> uri to runCatching { FileInfo.of(getApplication(), uri) } }
                }
                if (generation != draftGeneration) return@launch
                if (picked.any { it.second.isFailure }) _notices.trySend(Notice(R.string.file_read_failed))
                picked.forEach { (uri, result) ->
                    val info = result.getOrNull() ?: return@forEach
                    if (isModelPhoto(info.mime, mimeHint)) {
                        addImage(uri)
                    } else {
                        addFile(uri, info)
                    }
                }
            } finally {
                if (generation == draftGeneration) {
                    pendingPickerCount--
                    pendingPickerUris -= accepted.size
                }
            }
        }
    }

    private fun addFile(uri: Uri, info: FileInfo) {
        if (attachments.size >= MAX_DRAFT_ATTACHMENTS) {
            _notices.trySend(Notice(R.string.too_many_attachments, listOf(MAX_DRAFT_ATTACHMENTS)))
            return
        }
        if (info.size > MAX_ATTACHMENT_BYTES) {
            _notices.trySend(Notice(R.string.file_too_large, listOf(info.name, MAX_ATTACHMENT_BYTES / (1024 * 1024))))
            return
        }
        val attachment = Attachment(++attachmentIds, uri = uri, file = PickedFile(info.name, info.mime, info.size))
        attachments += attachment
        startUpload(attachment.id)
    }

    private val uploadJobs = mutableMapOf<Long, Job>()

    /**
     * The upload service's id per attachment, so a removed file can be deleted from the Hermes host.
     * The upload client sets it from its own thread.
     */
    private val uploadIds = ConcurrentHashMap<Long, UploadClient.UploadHandle>()

    private fun updateFile(id: Long, transform: (PickedFile) -> PickedFile) {
        val index = attachments.indexOfFirst { it.id == id }
        if (index < 0) return
        val attachment = attachments[index]
        val file = attachment.file ?: return
        attachments[index] = attachment.copy(file = transform(file))
    }

    private fun startUpload(id: Long) {
        val attachment = attachments.firstOrNull { it.id == id } ?: return
        val uri = attachment.uri ?: return
        val picked = attachment.file ?: return
        updateFile(id) { it.copy(upload = UploadState.Uploading(0)) }
        uploadJobs.remove(id)?.cancel()
        // A retry starts a new upload; the failed one's partial file isn't needed any more.
        uploadIds.remove(id)?.let(::deleteFromHost)
        uploadJobs[id] = viewModelScope.launch {
            try {
                // Some providers don't report a size; count the bytes once instead.
                val size = if (picked.size > 0) picked.size else withContext(Dispatchers.IO) { FileInfo.countBytes(getApplication(), uri) }
                if (size != picked.size) updateFile(id) { it.copy(size = size) }
                if (size > MAX_ATTACHMENT_BYTES) {
                    throw UploadClient.UploadException(
                        getApplication<Application>().getString(R.string.file_too_large, picked.name, MAX_ATTACHMENT_BYTES / (1024 * 1024)),
                    )
                }
                val source = UriSource(getApplication(), uri, picked.name, picked.mime, size)
                val ref = uploadSlots.withPermit {
                    container.uploads.upload(
                        source,
                        onCreated = { handle -> uploadIds[id] = handle },
                        onProgress = { sent ->
                            viewModelScope.launch {
                                updateFile(id) { file -> if (file.upload is UploadState.Uploading) file.copy(upload = UploadState.Uploading(sent)) else file }
                            }
                        },
                    )
                }
                updateFile(id) { it.copy(upload = UploadState.Done(ref)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = uploadFailure(e)
                updateFile(id) { it.copy(upload = UploadState.Failed(reason)) }
                _notices.trySend(Notice(R.string.upload_failed, listOf(picked.name, reason)))
            } finally {
                if (uploadJobs[id] == coroutineContext[Job]) uploadJobs.remove(id)
                // Removed while the upload was being created: forgetUpload had no id to delete then.
                if (attachments.none { it.id == id }) uploadIds.remove(id)?.let(::deleteFromHost)
            }
        }
    }

    private fun uploadFailure(e: Exception): String {
        val app = getApplication<Application>()
        return when {
            e is UploadClient.UploadException && e.status in setOf(401, 403) -> app.getString(R.string.upload_rejected_key)
            e is UploadClient.UploadException && e.code == UploadClient.NOT_UPLOAD_SERVICE -> app.getString(R.string.upload_not_service)
            e is java.net.ConnectException || e is java.net.UnknownHostException || e is java.net.SocketTimeoutException ->
                app.getString(R.string.upload_unreachable, container.settingsSnapshot.value.harness.name)
            else -> e.message ?: e.toString()
        }
    }

    fun retryUpload(attachment: Attachment) = startUpload(attachment.id)

    fun removeAttachment(attachment: Attachment) {
        pendingSend?.cancel()
        attachments.removeAll { it.id == attachment.id }
        forgetUpload(attachment.id)
    }

    /** Stops an upload and deletes what already reached the Hermes host; the file was never sent. */
    private fun forgetUpload(id: Long) {
        uploadJobs.remove(id)?.cancel()
        uploadIds.remove(id)?.let(::deleteFromHost)
    }

    private fun deleteFromHost(handle: UploadClient.UploadHandle) {
        container.appScope.launch { container.uploads.deleteEventually(handle) }
    }

    private fun clearAttachments() {
        draftGeneration++
        pendingPickerCount = 0
        pendingPickerUris = 0
        pendingSend?.cancel()
        attachments.forEach { forgetUpload(it.id) }
        attachments.clear()
    }

    /** Set when the prompt bar should take the focus and show the keyboard; the chat screen clears it. */
    var focusComposer by mutableStateOf(false)

    /** Starts a chat with [skill]'s tag in the prompt bar, ready for the rest of the message. */
    fun useSkill(skill: SkillInfo) {
        newChat()
        composerText = "\$" + SkillTags.slug(skill.name) + " "
        focusComposer = true
    }

    fun acceptSharedText(text: String) {
        newChat()
        composerText = text
    }

    /** Something shared to dudan from another app: files, and the text that came with them. */
    fun acceptShared(uris: List<Uri>, text: String?, mimeHint: String? = null) {
        newChat()
        if (!text.isNullOrBlank()) composerText = text
        addPicked(uris, mimeHint)
    }

    /** Start dictation, or Live mode when [live] is true. */
    fun requestVoice(live: Boolean = false) {
        _voiceRequests.trySend(live)
    }

    fun toggleSpeak(messageId: String, text: String) {
        if (speaker.speakingId.value == messageId) speaker.stop()
        else speaker.speak(messageId, text, settings.value?.speechLanguage)
    }

    fun loadModels() {
        viewModelScope.launch {
            modelCatalogError.value = null
            try {
                val catalog = api.modelOptions()
                modelCatalog.value = catalog
                // Drop a thinking level or fast mode the model doesn't take, for instance after Hermes'
                // default model changed, so what the app shows is what it sends.
                val current = settings.value ?: return@launch
                ModelProfile.entries.forEach { profile ->
                    val choice = current.modelFor(profile)
                    val supported = catalog.supported(choice)
                    if (supported != choice) container.settings.setModel(profile, supported)
                }
            } catch (e: Exception) {
                modelCatalogError.value = e.userMessage(container.settingsSnapshot.value.harness)
            }
        }
    }

    fun setModel(profile: ModelProfile, choice: ModelChoice) {
        viewModelScope.launch { container.settings.setModel(profile, choice) }
    }

    val kokoroModel get() = container.kokoroModel
    val orukeetModel get() = container.orukeetModel
    val supertonicModel get() = container.supertonicModel

    fun deleteSession(id: String) {
        val key = container.followUps.draftKey(id)
        engine.deleteSession(id) {
            if (_currentId.value == id) newChat()
            if (key != null) container.followUps.writeDraft(key, "")
        }
    }

    fun renameSession(id: String, title: String) = engine.renameSession(id, title)
    fun setPinned(id: String, pinned: Boolean) = engine.setPinned(id, pinned)
    fun refreshSessions() = engine.refreshSessions()

    val settingsRepository get() = container.settings

    /** Checks that the upload service answers with this API key; null when it does, else what went wrong. */
    suspend fun checkUploads(): String? = try {
        container.uploads.health()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        uploadFailure(e)
    }
}

/** Photo formats Android decodes; these go to the model as pictures instead of being uploaded as files. */
private val PHOTO_TYPES = setOf("image/jpeg", "image/png", "image/webp", "image/heic", "image/heif", "image/gif", "image/bmp", "image/avif")
private const val MAX_DRAFT_ATTACHMENTS = 8
private const val MAX_IMAGE_BYTES_PER_TURN = 5L * 1024 * 1024

internal fun isModelPhoto(mime: String, shareMimeHint: String?): Boolean =
    mime in PHOTO_TYPES || (mime == "application/octet-stream" && shareMimeHint?.startsWith("image/") == true)

/** What a content URI says about itself. [size] is -1 when the provider doesn't know. */
private class FileInfo(val name: String, val mime: String, val size: Long) {
    companion object {
        fun of(context: Context, uri: Uri): FileInfo {
            var name: String? = null
            var size = -1L
            runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameColumn >= 0) name = cursor.getString(nameColumn)
                        if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn)
                    }
                }
            }
            val fileName = name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "file"
            val extension = fileName.substringAfterLast('.', "").lowercase()
            val mime = context.contentResolver.getType(uri)?.takeIf { it != "application/octet-stream" }
                ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                ?: "application/octet-stream"
            return FileInfo(fileName, mime, size)
        }

        fun countBytes(context: Context, uri: Uri): Long {
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Can't open the file.")
            return input.use { stream ->
                val buffer = ByteArray(256 * 1024)
                var total = 0L
                while (total <= MAX_ATTACHMENT_BYTES) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    total += read
                }
                total
            }
        }
    }
}

/** Reads a picked file for the upload client, from any offset so an upload can resume. */
private class UriSource(
    private val context: Context,
    private val uri: Uri,
    override val name: String,
    override val mime: String,
    override val size: Long,
) : UploadClient.Source {
    override fun open(offset: Long): InputStream {
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Can't open $name.")
        var skipped = 0L
        while (skipped < offset) {
            val n = input.skip(offset - skipped)
            if (n > 0) {
                skipped += n
            } else if (input.read() >= 0) {
                skipped++
            } else {
                input.close()
                throw IOException("$name got shorter while it was uploading.")
            }
        }
        return input
    }
}
