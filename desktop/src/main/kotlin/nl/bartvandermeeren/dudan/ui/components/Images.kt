package nl.bartvandermeeren.dudan.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.chat.PreparedImage
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface

/**
 * The cache key for [source] at [maxDimension]. A data: URL is the whole picture, so the key holds its digest
 * instead, and the cache keeps no copy of it.
 */
internal fun thumbnailKey(source: String, maxDimension: Int): String {
    if (!source.startsWith("data:")) return "$maxDimension:$source"
    val digest = MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
    return "$maxDimension:sha256:" + digest.joinToString("") { "%02x".format(it) }
}

/** Decoded thumbnails by [thumbnailKey], so a chat row that scrolls back in doesn't decode again. */
private val thumbnailCache = object : LinkedHashMap<String, ImageBitmap>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?) = size > 64
}

/** Loads a data:image URL or an http(s) URL as a downsampled bitmap, off the main thread; see [ImageCodec.bytesOf]. */
@Composable
fun rememberImageBitmap(source: String, maxDimension: Int = 1024): State<ImageBitmap?> {
    val key = remember(source, maxDimension) { thumbnailKey(source, maxDimension) }
    return produceState(initialValue = synchronized(thumbnailCache) { thumbnailCache[key] }, key) {
        if (value != null) return@produceState
        value = withContext(Dispatchers.IO) { ImageCodec.decodeThumbnailCached(source, maxDimension) }
    }
}

/** The Android app's ImageCodec on Skia: the same limits, so a photo from the PC reaches Hermes as one from the phone. */
object ImageCodec {
    private const val MAX_UPLOAD_DIMENSION = 1600

    /** Images in agent replies come from the web; anything bigger than this isn't worth loading. */
    private const val MAX_REMOTE_BYTES = 12L * 1024 * 1024

    private val remote by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    fun decodeThumbnailCached(source: String, maxDimension: Int): ImageBitmap? {
        val key = thumbnailKey(source, maxDimension)
        synchronized(thumbnailCache) { thumbnailCache[key] }?.let { return it }
        return runCatching { scaled(Image.makeFromEncoded(bytesOf(source)), maxDimension).toComposeImageBitmap() }.getOrNull()
            ?.also { synchronized(thumbnailCache) { thumbnailCache[key] = it } }
    }

    /** Decodes a data:image or http(s) URL as a Skia Image for full-screen viewing/editing. */
    fun decodeSkiaImage(source: String, maxDimension: Int = 2048): Image? =
        runCatching { scaled(Image.makeFromEncoded(bytesOf(source)), maxDimension) }.getOrNull()

    fun decodeSkiaImage(bytes: ByteArray, maxDimension: Int = 2048): Image? =
        runCatching { scaled(Image.makeFromEncoded(bytes), maxDimension) }.getOrNull()

    fun decodeSkiaImage(file: File, maxDimension: Int = 2048): Image? =
        runCatching { scaled(Image.makeFromEncoded(file.readBytes()), maxDimension) }.getOrNull()

    /**
     * Only pictures carried in the source itself or on the web. Sources also come from replies, such as an
     * OpenUI image, so a file path or share never counts as one: reading it would let a reply look at this
     * PC's files or make Windows sign in to a share. Pictures the user picks go through [prepare].
     */
    private fun bytesOf(source: String): ByteArray = when {
        source.startsWith("data:image/") -> Base64.getMimeDecoder().decode(source.substringAfter(","))
        source.startsWith("https://") || source.startsWith("http://") -> download(source)
        else -> throw IOException("Not a picture source dudan loads")
    }

    private fun download(url: String): ByteArray =
        remote.newCall(Request.Builder().url(url).header("Accept", "image/*").build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("Empty response")
            if (body.contentLength() > MAX_REMOTE_BYTES) throw IOException("Image too large")
            val source = body.source()
            // Content-Length can be missing, so cap what is actually read as well.
            if (source.request(MAX_REMOTE_BYTES + 1)) throw IOException("Image too large")
            source.buffer.readByteArray()
        }

    /** The size to draw a [width] × [height] image at so its longest side is [maxDimension]; null when it already fits. */
    internal fun targetSize(width: Int, height: Int, maxDimension: Int): Pair<Int, Int>? {
        val longest = max(width, height)
        if (longest <= maxDimension) return null
        val scale = maxDimension.toFloat() / longest
        return (width * scale).toInt().coerceIn(1, maxDimension) to (height * scale).toInt().coerceIn(1, maxDimension)
    }

    private fun scaled(image: Image, maxDimension: Int): Image {
        val (width, height) = targetSize(image.width, image.height, maxDimension) ?: return image
        val surface = Surface.makeRasterN32Premul(width, height)
        surface.canvas.drawImageRect(
            image,
            Rect.makeWH(image.width.toFloat(), image.height.toFloat()),
            Rect.makeWH(width.toFloat(), height.toFloat()),
            FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR),
            null,
            true,
        )
        return surface.makeImageSnapshot()
    }

    /** A frame of the agent's desktop: at most 8192 px a side from the server, drawn at no more than [maxDimension]. */
    fun decodeFrame(bytes: ByteArray, maxDimension: Int = 1600): ImageBitmap {
        val image = Image.makeFromEncoded(bytes)
        require(image.width in 1..8192 && image.height in 1..8192) { "Frame size ${image.width}x${image.height}" }
        return scaled(image, maxDimension).toComposeImageBitmap()
    }

    /** Reads an image file for sending; null when it isn't one Skia can decode. */
    suspend fun prepare(file: File): PreparedImage? = withContext(Dispatchers.IO) {
        runCatching { prepare(file.readBytes()) }.getOrNull()
    }

    /** JPEG-encodes encoded image [bytes] for upload, capped at 1600 px so a turn stays well under Hermes' 10 MB limit. */
    fun prepare(bytes: ByteArray): PreparedImage = prepare(Image.makeFromEncoded(bytes))

    /**
     * Fast path for already-encoded JPEGs: validates SOI, EOI, and SOF
     * dimensions within [MAX_UPLOAD_DIMENSION] without Skia decode/re-encode, falling back to [prepare] otherwise.
     */
    fun prepareFast(bytes: ByteArray, rawBase64: String? = null): PreparedImage {
        val dims = jpegDimensions(bytes)
        if (dims != null && bytes.size <= 2 * 1024 * 1024) {
            val encoded = rawBase64?.takeIf { it.isNotBlank() && it.all { ch -> ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '+' || ch == '/' || ch == '=' } }
                ?: Base64.getEncoder().encodeToString(bytes)
            return PreparedImage(bytes, "data:image/jpeg;base64,$encoded")
        }
        return prepare(bytes)
    }

    /** Returns `(width, height)` for a plain baseline/progressive JPEG within [MAX_UPLOAD_DIMENSION] and without EXIF rotation. */
    internal fun jpegDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 4 || (bytes[0].toInt() and 0xFF) != 0xFF || (bytes[1].toInt() and 0xFF) != 0xD8) return null
        var end = bytes.size
        while (end >= 2 && bytes[end - 1].toInt() == 0) end--
        if (end < 4 || (bytes[end - 2].toInt() and 0xFF) != 0xFF || (bytes[end - 1].toInt() and 0xFF) != 0xD9) return null
        var i = 2
        while (i + 1 < end) {
            if ((bytes[i].toInt() and 0xFF) != 0xFF) return null
            while (i < end && (bytes[i].toInt() and 0xFF) == 0xFF) i++
            if (i >= end) return null
            val marker = bytes[i++].toInt() and 0xFF
            if (marker == 0xD9 || marker == 0xDA) return null // EOI or SOS before SOF
            if (marker == 0x01 || marker in 0xD0..0xD7) continue // standalone markers
            if (i + 1 >= end) return null
            val len = ((bytes[i].toInt() and 0xFF) shl 8) or (bytes[i + 1].toInt() and 0xFF)
            if (len < 2 || i + len > end) return null
            if (marker == 0xE1) return null // EXIF may carry orientation; let Skia normalize it.
            val isSof = marker in 0xC0..0xCF && marker !in setOf(0xC4, 0xC8, 0xCC)
            if (isSof) {
                if (len < 7) return null
                val height = ((bytes[i + 3].toInt() and 0xFF) shl 8) or (bytes[i + 4].toInt() and 0xFF)
                val width = ((bytes[i + 5].toInt() and 0xFF) shl 8) or (bytes[i + 6].toInt() and 0xFF)
                return if (width in 1..MAX_UPLOAD_DIMENSION && height in 1..MAX_UPLOAD_DIMENSION) width to height else null
            }
            i += len
        }
        return null
    }

    fun prepare(image: Image): PreparedImage {
        val jpeg = scaled(image, MAX_UPLOAD_DIMENSION).encodeToData(EncodedImageFormat.JPEG, 85)?.bytes
            ?: throw IOException("Can't encode the image")
        return PreparedImage(jpeg, "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg))
    }
}
