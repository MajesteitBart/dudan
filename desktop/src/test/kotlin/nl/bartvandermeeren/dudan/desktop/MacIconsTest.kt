package nl.bartvandermeeren.dudan.desktop

import java.awt.Image
import java.awt.image.BufferedImage
import java.awt.image.MultiResolutionImage
import java.io.File
import java.nio.ByteBuffer
import javax.imageio.ImageIO
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Mac's menu bar icon and the .icns, both written by desktop/packaging/generate-icons.mjs. */
class MacIconsTest {
    @Test
    fun menuBarIconIsBlackAndTransparentInTwoSizes() {
        val variants = (DesktopIcons.trayImage(HostOs.MacOS) as MultiResolutionImage).resolutionVariants.map { it as BufferedImage }
        // The first one sets the size in points.
        assertEquals(listOf(18 to 18, 36 to 36), variants.map { it.width to it.height })
        for (image in variants) {
            val pixels = image.pixels()
            assertTrue("Only alpha may vary at ${image.width}px", pixels.all { it and 0xFFFFFF == 0 })
            assertEquals("Transparent around the mark at ${image.width}px", 0, pixels.first() ushr 24)
            assertTrue("Solid strokes at ${image.width}px", pixels.count { it ushr 24 == 255 } > pixels.size / 8)
        }
    }

    @Test
    fun otherSystemsKeepTheColoredTrayIcon() {
        for (os in listOf(HostOs.Windows, HostOs.Other)) {
            val image: Image = DesktopIcons.trayImage(os)
            assertTrue("$os gets a single bitmap", image is BufferedImage)
            val pixels = (image as BufferedImage).pixels()
            assertEquals(DesktopIcons.trayImage().pixels(), pixels)
            assertTrue("$os keeps its colors", pixels.count { it ushr 24 == 255 && it and 0xFFFFFF != 0 } > pixels.size / 2)
        }
    }

    @Test
    fun icnsHoldsEverySizeWithRoomAroundTheTile() {
        val file = ByteBuffer.wrap(File("packaging/dudan.icns").readBytes())
        assertEquals("icns", file.type())
        assertEquals(file.capacity(), file.getInt())
        val members = buildList {
            while (file.hasRemaining()) {
                val type = file.type()
                add(type to ByteArray(file.getInt() - 8).also(file::get))
            }
        }
        val sizes = members.associate { (type, data) ->
            type to if (data.decodeToString(0, 4) == "ARGB") argbSide(data) else ImageIO.read(data.inputStream()).let { if (it.width == it.height) it.width else -1 }
        }
        // 16, 32, 128, 256 and 512 pt, each at single and double size.
        val expected = mapOf("ic04" to 16, "ic11" to 32, "ic05" to 32, "ic12" to 64, "ic07" to 128, "ic13" to 256, "ic08" to 256, "ic14" to 512, "ic09" to 512, "ic10" to 1024)
        assertEquals(expected, sizes)
        assertEquals(expected.size, members.size)

        val largest = ImageIO.read(members.first { it.first == "ic10" }.second.inputStream())
        val across = (0 until 1024).filter { largest.getRGB(it, 512) ushr 24 > 200 }
        val down = (0 until 1024).filter { largest.getRGB(512, it) ushr 24 > 200 }
        assertEquals(listOf(100, 923, 100, 923), listOf(across.first(), across.last(), down.first(), down.last()))
    }

    private fun BufferedImage.pixels(): List<Int> = getRGB(0, 0, width, height, null, 0, width).toList()

    private fun ByteBuffer.type(): String = ByteArray(4).also(::get).decodeToString()

    /** The side of a run-length encoded ARGB member: a byte below 128 announces that many plus one bytes, any other repeats the next one. */
    private fun argbSide(data: ByteArray): Int {
        var at = 4
        var bytes = 0
        while (at < data.size) {
            val code = data[at].toInt() and 0xFF
            bytes += if (code < 128) code + 1 else code - 125
            at += if (code < 128) code + 2 else 2
        }
        assertEquals(data.size, at)
        return listOf(16, 32).firstOrNull { it * it * 4 == bytes } ?: -1
    }
}
