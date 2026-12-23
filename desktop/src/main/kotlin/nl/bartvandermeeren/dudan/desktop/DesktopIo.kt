package nl.bartvandermeeren.dudan.desktop

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.awt.FileDialog
import java.awt.KeyboardFocusManager
import java.awt.RenderingHints
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Rectangle
import java.awt.Robot
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import javax.imageio.ImageIO
import kotlin.concurrent.thread
import nl.bartvandermeeren.dudan.chat.PreparedImage
import nl.bartvandermeeren.dudan.desktop.platform.AppDirs
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.desktop.platform.realName
import nl.bartvandermeeren.dudan.ui.components.ImageCodec

/** The screen under the mouse pointer, at its full resolution. */
object ScreenCapture {
    /** Grabs the pixels right away, before a dudan window covers them; [prepare] encodes them later. */
    fun grab(): BufferedImage? = runCatching {
        val device = MouseInfo.getPointerInfo()?.device ?: GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice
        val bounds: Rectangle = device.defaultConfiguration.bounds
        // With display scaling, the plain capture is at the scaled-down size; the last variant is the real pixels.
        val shot = Robot(device).createMultiResolutionScreenCapture(bounds).resolutionVariants.last()
        BufferedImage(shot.getWidth(null), shot.getHeight(null), BufferedImage.TYPE_INT_RGB).also { image ->
            image.createGraphics().apply { drawImage(shot, 0, 0, null); dispose() }
        }
    }.getOrNull()

    /** The grabbed screen as a photo to send; slow on a large screen, so call it off the UI thread. */
    fun prepare(image: BufferedImage): PreparedImage? = runCatching { ImageCodec.prepare(png(image)) }.getOrNull()

    /** A small picture of the grabbed screen for the prompt bar, made here so no shared image cache keeps it. */
    fun preview(image: BufferedImage, maxDimension: Int = 256): ImageBitmap {
        val scale = minOf(1.0, maxDimension.toDouble() / maxOf(image.width, image.height))
        val width = maxOf(1, (image.width * scale).toInt())
        val height = maxOf(1, (image.height * scale).toInt())
        val small = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        small.createGraphics().apply {
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            drawImage(image, 0, 0, width, height, null)
            dispose()
        }
        return small.toComposeImageBitmap()
    }

    internal fun png(image: BufferedImage): ByteArray = ByteArrayOutputStream().use { out ->
        if (!ImageIO.write(image, "png", out)) throw IOException("No PNG writer")
        out.toByteArray()
    }
}

object DesktopFiles {
    private val imageExtensions = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")

    fun isImage(file: File) = file.isFile && file.extension.lowercase() in imageExtensions

    /** Windows' own file dialog for pictures; empty when cancelled. */
    fun pickImages(owner: Frame?, title: String): List<File> {
        val dialog = FileDialog(owner, title, FileDialog.LOAD).apply {
            isMultipleMode = true
            // The Windows dialog filters by this pattern; the filter below covers typed names.
            file = imageExtensions.joinToString(";") { "*.$it" }
            setFilenameFilter { _, name -> name.substringAfterLast('.', "").lowercase() in imageExtensions }
        }
        dialog.isVisible = true
        return dialog.files.orEmpty().filter(::isImage)
    }

    /** Windows' own file dialog for any attachment (PDF, video, archive, image, etc.); empty when cancelled. */
    fun pickFiles(owner: Frame?, title: String): List<File> {
        val dialog = FileDialog(owner, title, FileDialog.LOAD).apply {
            isMultipleMode = true
        }
        dialog.isVisible = true
        return dialog.files.orEmpty().filter(File::isFile)
    }

    /** Best-effort MIME type for an uploaded file. */
    fun mimeTypeOf(file: File): String {
        val ext = file.extension.lowercase()
        val mapped = when (ext) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "svg" -> "image/svg+xml"
            "pdf" -> "application/pdf"
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "avi" -> "video/x-msvideo"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "ogg" -> "audio/ogg"
            "m4a" -> "audio/mp4"
            "flac" -> "audio/flac"
            "txt", "log" -> "text/plain"
            "md", "markdown" -> "text/markdown"
            "csv" -> "text/csv"
            "json" -> "application/json"
            "xml" -> "application/xml"
            "zip" -> "application/zip"
            "gz", "tgz" -> "application/gzip"
            "tar" -> "application/x-tar"
            "7z" -> "application/x-7z-compressed"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "ppt" -> "application/vnd.ms-powerpoint"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            else -> runCatching { java.nio.file.Files.probeContentType(file.toPath()) }.getOrNull()
        }
        return mapped?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
    }

    /** Video MIME types that Windows media players may safely open. Executables and scripts are never allowed. */
    private val SAFE_VIDEO_MIME_EXT = mapOf(
        "video/mp4" to "mp4",
        "video/x-m4v" to "m4v",
        "video/webm" to "webm",
        "video/quicktime" to "mov",
        "video/x-matroska" to "mkv",
        "video/x-msvideo" to "avi",
    )

    private val SAFE_IMAGE_MIME_EXT = mapOf(
        "image/png" to "png",
        "image/jpeg" to "jpg",
        "image/webp" to "webp",
        "image/gif" to "gif",
        "image/bmp" to "bmp",
    )

    private val SAFE_VIDEO_EXTENSIONS = SAFE_VIDEO_MIME_EXT.values.toSet()

    /** Returns a safe extension when [mime] is an allowed video MIME type, or null otherwise. */
    fun safeVideoExtension(mime: String): String? =
        SAFE_VIDEO_MIME_EXT[mime.substringBefore(';').trim().lowercase()]

    /** Derives a safe temp suffix purely from [mime], never from untrusted server file names. */
    fun safeTempExtension(mime: String): String {
        val clean = mime.substringBefore(';').trim().lowercase()
        return SAFE_VIDEO_MIME_EXT[clean] ?: SAFE_IMAGE_MIME_EXT[clean] ?: "bin"
    }

    /** Writes Windows Mark-of-the-Web (ZoneId=3) onto a downloaded temporary file on NTFS. Elsewhere it would be a file of its own beside it. */
    fun markFromWeb(file: File) {
        if (HostOs.current != HostOs.Windows) return
        runCatching {
            File(file.absolutePath + ":Zone.Identifier").writeText("[ZoneTransfer]\r\nZoneId=3\r\n")
        }
    }

    /** Opens a video file with Windows' default player only when its extension is in [SAFE_VIDEO_EXTENSIONS]. */
    fun openMedia(file: File): Boolean = runCatching {
        if (!file.isFile) return false
        val ext = file.extension.lowercase()
        if (ext !in SAFE_VIDEO_EXTENSIONS) return false
        java.awt.Desktop.getDesktop().open(file)
        true
    }.getOrDefault(false)

    /**
     * Windows' own save dialog, over the dudan window that has the focus, starting at [name]; null when
     * cancelled. The dialog asks before replacing a file.
     */
    fun saveAs(title: String, name: String): File? {
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow as? Frame
        val dialog = FileDialog(owner, title, FileDialog.SAVE).apply { file = name }
        dialog.isVisible = true
        return dialog.files.orEmpty().firstOrNull()
    }

    /** Explorer with [file] selected. It doesn't open the file: what the agent made isn't run. */
    fun showInFolder(file: File) {
        runCatching { ProcessBuilder("explorer.exe", "/select,", file.absolutePath).start() }
    }

    /** A picture on the clipboard (a screenshot taken with Win+Shift+S, say), as PNG bytes; null when there is none. */
    fun clipboardImage(): ByteArray? = runCatching {
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        if (!clipboard.isDataFlavorAvailable(DataFlavor.imageFlavor)) return null
        val image = clipboard.getData(DataFlavor.imageFlavor) as? java.awt.Image ?: return null
        val buffered = BufferedImage(image.getWidth(null), image.getHeight(null), BufferedImage.TYPE_INT_ARGB)
        buffered.createGraphics().apply { drawImage(image, 0, 0, null); dispose() }
        ScreenCapture.png(buffered)
    }.getOrNull()

    /** Image files copied in Explorer, for Ctrl+V. */
    fun clipboardFiles(): List<File> = clipboardAllFiles().filter(::isImage)

    /** Any files copied in Explorer, for Ctrl+V (images go to the model, other files upload). */
    fun clipboardAllFiles(): List<File> = runCatching {
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        if (!clipboard.isDataFlavorAvailable(DataFlavor.javaFileListFlavor)) return emptyList()
        (clipboard.getData(DataFlavor.javaFileListFlavor) as? List<*>).orEmpty().filterIsInstance<File>().filter(File::isFile)
    }.getOrDefault(emptyList())
}

/**
 * One dudan per Windows account and profile. The first one listens on a loopback port; a second start
 * tells it to show its window and exits, as a click on the Start menu entry should while dudan sits in
 * the tray. A DUDAN_HOME profile is a dudan of its own, so it runs beside the installed one. Loopback
 * ports are shared by every account signed in on the PC, so the port and the handshake carry [identity]:
 * another account's dudan on the port isn't this one.
 */
class SingleInstance(
    private val identity: String = defaultIdentity(),
    private val port: Int = defaultPort(identity),
    private val onShow: () -> Unit,
) {
    private var server: ServerSocket? = null

    /**
     * True when this dudan should run: it's the only one, or the port belongs to some other program.
     * False when a running dudan answered and will show itself.
     */
    fun claim(showExisting: Boolean = true): Boolean {
        val socket = try {
            ServerSocket(port, 4, InetAddress.getLoopbackAddress())
        } catch (_: IOException) {
            return showExisting && !otherDudanShowed()
        }
        server = socket
        thread(isDaemon = true, name = "dudan-instance") {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                runCatching {
                    client.use {
                        it.soTimeout = 1_000
                        if (it.getInputStream().bufferedReader().readLine() == "$SHOW $identity") {
                            it.getOutputStream().write("$SHOWN\n".toByteArray())
                            onShow()
                        }
                    }
                }
            }
        }
        return true
    }

    private fun otherDudanShowed(): Boolean = runCatching {
        Socket(InetAddress.getLoopbackAddress(), port).use {
            it.soTimeout = 1_000
            it.getOutputStream().write("$SHOW $identity\n".toByteArray())
            it.getInputStream().bufferedReader().readLine() == SHOWN
        }
    }.getOrDefault(false)

    fun release() {
        runCatching { server?.close() }
    }

    companion object {
        /** A fixed loopback port. Another program on it means dudan runs without the guard. */
        private const val PORT = 48652
        private const val SHOW = "dudan:show"
        private const val SHOWN = "dudan:shown"

        internal fun defaultIdentity(): String {
            val user = System.getProperty("user.name")
            return if (HostOs.current == HostOs.Windows) identityOf(user, LiveTestLauncher.home?.path ?: System.getenv("DUDAN_HOME"))
            else identityOf(user, AppDirs.current().profile)
        }

        // A separate range also prevents contacting a stable instance on a hash collision.
        internal fun defaultPort(identity: String): Int = portFor(identity) + if (LiveTestLauncher.home != null) 1000 else 0

        /** The Windows account and the DUDAN_HOME profile, if any; the same folder written another way is the same profile. */
        fun identityOf(user: String?, home: String?): String =
            user.orEmpty().lowercase() + "|" + home?.takeIf { it.isNotBlank() }?.let { java.io.File(it).absolutePath.lowercase() }.orEmpty()

        /**
         * Off Windows: the account and the folder itself, the default one too. A link to it or its path in DUDAN_HOME is
         * the same profile, as it is for the login keychain. One that can't be followed keeps its path.
         */
        internal fun identityOf(user: String?, profile: java.io.File): String =
            user.orEmpty().lowercase() + "|" + runCatching { realName(profile) }.getOrElse { profile.absolutePath }

        /** One of a thousand ports from the fixed one up, picked by [identity]. */
        fun portFor(identity: String): Int = PORT + Math.floorMod(identity.hashCode(), 1000)
    }
}
