package nl.bartvandermeeren.dudan.desktop

import nl.bartvandermeeren.dudan.openui.CardChoices
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import nl.bartvandermeeren.dudan.data.OutboundAttachment
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityAndDraftsTest {
    private val dir: File = Files.createTempDirectory("dudan-security-drafts").toFile()

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun agentReturnedVideoNeverUsesUntrustedExtensionOrRunsExecutables() {
        // Server claims video/mp4 but supplies an executable filename.
        val disguised = OutboundAttachment(
            sessionId = "s1",
            inputId = "in1",
            index = 0,
            name = "invoice.exe",
            mime = "video/mp4",
            size = 128,
            sha256 = "0".repeat(64),
        )
        assertEquals("mp4", DesktopFiles.safeVideoExtension(disguised.mime))
        assertEquals("mp4", DesktopFiles.safeTempExtension(disguised.mime))

        // Arbitrary video/* MIME types are not allowed to open.
        assertNull(DesktopFiles.safeVideoExtension("video/x-msdownload"))
        assertEquals("bin", DesktopFiles.safeTempExtension("video/x-msdownload"))
        assertNull(DesktopFiles.safeVideoExtension("application/x-msdownload"))

        // openMedia refuses executable and script extensions even if a file exists on disk.
        listOf("payload.exe", "run.bat", "script.ps1", "shell.lnk", "dropper.hta", "installer.msi", "archive.bin").forEach { name ->
            val file = File(dir, name).apply { writeText("not a video") }
            assertFalse("openMedia must refuse $name", DesktopFiles.openMedia(file))
        }
    }

    @Test
    fun markFromWebWritesZoneIdentifierOnWindowsNtfs() {
        val sample = File(dir, "clip.mp4").apply { writeBytes(ByteArray(16)) }
        DesktopFiles.markFromWeb(sample)
        val ads = File(sample.absolutePath + ":Zone.Identifier")
        if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            assertTrue("NTFS Zone.Identifier should carry ZoneId=3", ads.exists() && "ZoneId=3" in ads.readText())
        }
    }

    @Test
    fun rapidDraftSwitchSeesLatestInMemoryEditAndSurvivesFlush() {
        val store = DesktopFollowUpStore(dir).apply { account = "acc-1" }
        val keyA = store.draftKey("chat-a")!!
        val keyB = store.draftKey("chat-b")!!

        // Stage draft A without waiting on disk, switch to B, immediately read back A.
        store.stageDraft(keyA, "Draft for A")
        store.stageDraft(keyB, "Draft for B")
        assertEquals("Draft for A", store.readDraft(keyA))
        assertEquals("Draft for B", store.readDraft(keyB))

        // Flush to disk and verify a fresh instance decrypts both via DPAPI.
        store.flush()
        val reopened = DesktopFollowUpStore(dir).apply { account = "acc-1" }
        assertEquals("Draft for A", reopened.readDraft(keyA))
        assertEquals("Draft for B", reopened.readDraft(keyB))

        // Deleting chat A prunes its draft from disk too.
        reopened.forget("chat-a")
        val afterDelete = DesktopFollowUpStore(dir).apply { account = "acc-1" }
        assertEquals("", afterDelete.readDraft(keyA))
        assertEquals("Draft for B", afterDelete.readDraft(keyB))
    }

    @Test
    fun cardChoicesAreEncryptedPerAccountAndChatAndGoWithTheChat() {
        val ticked = mapOf("groceries" to CardChoices("v1#1", mapOf("list" to mapOf("synthetic-eggs" to true))))
        assertTrue(DesktopFollowUpStore(dir).apply { account = "acc-1" }.writeCards("chat-a", ticked))
        assertFalse(dir.walk().filter { it.isFile }.any { "synthetic-eggs" in it.readText(Charsets.ISO_8859_1) })
        val reopened = DesktopFollowUpStore(dir).apply { account = "acc-1" }
        assertEquals(ticked, reopened.readCards("chat-a"))
        assertTrue(reopened.readCards("chat-b").isEmpty())
        reopened.account = "acc-2"
        assertTrue(reopened.readCards("chat-a").isEmpty())
        reopened.account = "acc-1"
        reopened.forget("chat-a")
        assertTrue(DesktopFollowUpStore(dir).apply { account = "acc-1" }.readCards("chat-a").isEmpty())
    }

    @Test
    fun queuedPhotosAreEncryptedPerAccountAndSurviveARestart() {
        val bytes = "synthetic photo".toByteArray()
        DesktopFollowUpStore(dir).apply { account = "acc-1" }.images("chat-a").write("img-1", bytes)
        val reopened = DesktopFollowUpStore(dir).apply { account = "acc-1" }
        assertEquals("synthetic photo", reopened.images("chat-a").read("img-1")?.decodeToString())
        assertEquals(null, reopened.images("chat-b").read("img-1"))
        val photos = reopened.images("chat-a")
        reopened.account = "acc-2"
        assertEquals(null, reopened.images("chat-a").read("img-1"))
        assertTrue(dir.walk().filter { it.isFile }.none { "synthetic" in it.readText(Charsets.ISO_8859_1) })
        // A write that began before the account changed still ends up with its own account.
        photos.write("img-2", bytes)
        assertEquals(null, reopened.images("chat-a").read("img-2"))
        photos.clear()
        assertEquals(null, photos.read("img-1"))
    }

    @Test
    fun followUpStoreReportsWriteFailureWithoutMutatingState() {
        val blocker = File(dir, "not-a-dir").apply { writeText("locked") }
        val store = DesktopFollowUpStore(blocker).apply { account = "acc-1" }
        val queue = nl.bartvandermeeren.dudan.chat.FollowUpQueue().enqueue("1", "keep me")
        assertFalse(store.write("chat-a", queue))
        assertEquals(null, store.read("chat-a"))
    }

    @Test
    fun mutedMarkPersistsAndIncludesTitle() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val marks = ChatMarks(dir, scope).apply { use("http://srv:8652") }
            marks.toggleMuted("chat-1", "Weekly sync")
            assertTrue(marks.current.value.of("chat-1").muted)
            assertEquals("Weekly sync", marks.current.value.of("chat-1").title)
            marks.markUnread("chat-2", "Release checklist")
            assertTrue(marks.current.value.of("chat-2").unread)
            assertEquals("Release checklist", marks.current.value.of("chat-2").title)
        } finally {
            scope.cancel()
        }
    }
}
