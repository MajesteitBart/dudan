package nl.bartvandermeeren.dudan

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import nl.bartvandermeeren.dudan.data.UploadClient
import nl.bartvandermeeren.dudan.ui.chat.VideoCache
import nl.bartvandermeeren.dudan.ui.chat.cropFrame
import nl.bartvandermeeren.dudan.ui.chat.imagePan
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MediaViewerTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun cropStaysInsideSourceEvenWhenDraggedBeyondCorners() {
        for (size in listOf(Size(1200f, 900f), Size(1802f, 2000f))) {
            for (ratio in listOf(16f/9, 4f/3, 1f, 3f/4, 9f/16)) {
                for (zoom in listOf(0.1f, 1f, 2f, 10f)) {
                    val r = cropFrame(size, ratio, zoom, Offset(-5000f, 9000f))
                    assertEquals(0f, r.left, .001f)
                    assertEquals(size.height, r.bottom, .001f)
                    assertTrue(r.right <= size.width && r.top >= 0)
                    assertEquals(ratio, r.width / r.height, .001f)
                }
            }
        }
    }

    @Test fun panningLeavesLetterboxedAxisCentered() {
        assertEquals(Offset(0f, -300f), imagePan(Size(800f, 600f), Size(400f, 1200f), Offset(500f, -900f)))
        assertEquals(Offset.Zero, imagePan(Size(300f, 400f), Size(300f, 100f), Offset(30f, 12f)))
    }

    private val source = object : UploadClient.Source {
        override val size = 6L
        override val mime = "video/mp4"
        override val name = "clip.mp4"
        override fun open(offset: Long) = "abcdef".byteInputStream().apply { skip(offset) }
    }

    @Test fun resumedVideoPlaybackIsPrivateAndBounded() {
        val cache = VideoCache(folder.root, 10)
        val a = cache.Capture(source)
        a.open(0).use { it.read(ByteArray(4)) }
        a.open(2).use { it.readBytes() }
        val path = "../../clip.mp4"
        a.commit("one", "chat", path)
        assertEquals("abcdef", cache.find("one", "chat", path)?.readText())
        val digest = nl.bartvandermeeren.dudan.data.PushWakes.sha256(path)
        assertEquals(cache.find("one", "chat", path), cache.findDigest("one", "chat", digest))
        assertNull(cache.findDigest("one", "chat", path))
        assertNull(cache.findDigest("two", "chat", digest))
        assertNull(cache.findDigest("one", "other", digest))
        assertNull(cache.find("two", "chat", path))
        assertNull(cache.find("one", "other", path))
        val b = cache.Capture(source)
        b.open(0).use { it.readBytes() }
        b.commit("one", "chat", "new")
        assertNull(cache.find("one", "chat", path))
        assertEquals(1, folder.root.listFiles()!!.size)
        cache.forget("two", "chat")
        assertNotNull(cache.find("one", "chat", "new"))
        cache.forget("one", "chat")
        assertNull(cache.find("one", "chat", "new"))
    }

    @Test fun partialAndDiscardedUploadsNeverBecomePlayable() {
        val cache = VideoCache(folder.root)
        val a = cache.Capture(source)
        a.open(0).use { it.read(ByteArray(3)) }
        a.commit("one", "chat", "partial")
        val b = cache.Capture(source)
        b.open(0).use { it.readBytes() }
        b.discard()
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test fun cacheWriteFailureDoesNotBlockSending() {
        val a = VideoCache(folder.newFile()).Capture(source)
        assertEquals("abcdef", a.open(0).bufferedReader().use { it.readText() })
    }
}
