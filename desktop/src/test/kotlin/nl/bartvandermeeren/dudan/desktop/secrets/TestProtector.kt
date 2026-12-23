package nl.bartvandermeeren.dudan.desktop.secrets

import java.io.File
import java.security.MessageDigest
import nl.bartvandermeeren.dudan.desktop.platform.HostOs

/** Off Windows, tests get [TestProtector] and never the user's own store. On Windows they keep using DPAPI. */
class TestProtectorProvider : SecretProtectorProvider {
    override fun protector(dataDir: File): SecretProtector? = TestProtector.takeIf { HostOs.current != HostOs.Windows }
}

/**
 * Rukoo Voice's `TestProtector`: the blob is `TPRT`, the bytes XORed with a stream from the label, and 8 bytes of a
 * SHA-256 over the label and the plain bytes. A changed blob is refused, as DPAPI does, and so is the wrong label,
 * which [Dpapi] ignores. It hides nothing from anyone who reads this file.
 */
internal object TestProtector : SecretProtector {
    private val marker = "TPRT".toByteArray()
    private const val TAG = 8

    override fun protect(plain: ByteArray, label: String): ByteArray = marker + xor(plain, label) + tag(plain, label)

    override fun unprotect(blob: ByteArray, label: String): ByteArray {
        val plain = blob.takeIf { it.size >= marker.size + TAG && it.copyOf(marker.size).contentEquals(marker) }
            ?.let { xor(it.copyOfRange(marker.size, it.size - TAG), label) }
        if (plain == null || !tag(plain, label).contentEquals(blob.copyOfRange(blob.size - TAG, blob.size))) {
            throw SecretStoreException(SecretStoreException.Kind.Unreadable, "The test protector can't open this blob.")
        }
        return plain
    }

    private fun xor(data: ByteArray, label: String): ByteArray {
        val stream = (0..data.size / 32).map { sha256("stream\n$label\n$it".toByteArray()) }
        return ByteArray(data.size) { (data[it].toInt() xor stream[it / 32][it % 32].toInt()).toByte() }
    }

    private fun tag(plain: ByteArray, label: String) = sha256("tag\n$label\n".toByteArray() + plain).copyOf(TAG)

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
}
