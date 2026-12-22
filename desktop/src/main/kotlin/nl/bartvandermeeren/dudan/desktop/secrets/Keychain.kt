package nl.bartvandermeeren.dudan.desktop.secrets

import java.io.File
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import nl.bartvandermeeren.dudan.desktop.platform.realName
import nl.bartvandermeeren.dudan.desktop.secrets.SecretStoreException.Kind

/**
 * The macOS protector, after Rukoo Voice's `keychain.rs`: a wrapping key per label and data folder in the login
 * keychain, and every value sealed with AES-256-GCM under it.
 *
 * The item holds 32 random bytes. Its account is `<label>:<hash>`, `<hash>` the first 16 hex characters of
 * `SHA-256("dudan/keychain/account/v1\0" || real path of the data folder, as NFC)`, so a development profile never shares
 * a key with the real one. A sealed value is `DKC1`, a random 12-byte nonce, then the ciphertext and its 16-byte tag, with
 * the label as associated data. Without the item nothing sealed under it can be read, and the user connects again.
 *
 * Values are sealed on every draft edit, some on the UI thread and inside locks, while a keychain call waits as long as
 * macOS shows its dialog. So only [open] talks to the store. Its answer is kept, a refusal too, and [protect] and
 * [unprotect] use that or fail at once; they never wait, not even while another thread is in [open]. A refused or
 * damaged key is never replaced, and nothing is ever stored without one.
 */
internal class Keychain(private val dataDir: File, private val store: ItemStore) : SecretProtector {
    private val random = SecureRandom()
    private val answers = ConcurrentHashMap<String, Answer>()
    private val opening = Any()

    /** The second half of every account. Kept once it is known, so nothing that happens to the folder later changes it. */
    private val folder by lazy {
        val name = try {
            realName(dataDir)
        } catch (e: Exception) {
            throw SecretStoreException(Kind.Unavailable, "dudan can't reach its data folder to open its stored keys: $dataDir ($e)", e)
        }
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((HASH_DOMAIN + name).toByteArray()), 0, HASH_CHARS / 2)
    }

    fun account(label: String): String = "$label:$folder"

    override fun open(label: String, create: Boolean) {
        val seen = answers[label]
        // One dialog at a time.
        synchronized(opening) {
            val account = account(label)
            // An answer that came while this thread waited counts for it too, and a key that is missing only has to be made.
            var answer = answers[label]?.takeIf { it.found || it !== seen || it.missing && create } ?: read(account)
            if (answer.missing && create) answer = add(account)
            answers[label] = answer
            answer.key()
        }
    }

    override fun isOpen(label: String): Boolean = answers[label]?.found == true

    override fun needsOpen(blob: ByteArray): Boolean =
        blob.size >= MARKER.size + NONCE_LEN + TAG_LEN && blob.copyOf(MARKER.size).contentEquals(MARKER)

    override fun protect(plain: ByteArray, label: String): ByteArray {
        val key = wrappingKey(label)
        val nonce = ByteArray(NONCE_LEN).also(random::nextBytes)
        return MARKER + nonce + crypt(Cipher.ENCRYPT_MODE, key, nonce, label, plain)
    }

    override fun unprotect(blob: ByteArray, label: String): ByteArray {
        if (!needsOpen(blob)) throw SecretStoreException(Kind.Unreadable, "This isn't a value dudan stored on a Mac, or it is damaged.")
        val body = MARKER.size + NONCE_LEN
        val key = wrappingKey(label)
        return crypt(Cipher.DECRYPT_MODE, key, blob.copyOfRange(MARKER.size, body), label, blob.copyOfRange(body, blob.size))
    }

    private fun crypt(mode: Int, key: SecretKey, nonce: ByteArray, label: String, data: ByteArray): ByteArray = try {
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, key, GCMParameterSpec(TAG_LEN * 8, nonce))
            updateAAD(label.toByteArray())
            doFinal(data)
        }
    } catch (e: GeneralSecurityException) {
        throw SecretStoreException(Kind.Unreadable, "The key in the login keychain doesn't fit this value. One of them was changed.", e)
    }

    private fun wrappingKey(label: String): SecretKey =
        (answers[label] ?: throw SecretStoreException(Kind.Unavailable, "dudan hasn't opened its key in the login keychain yet.")).key()

    private fun read(account: String): Answer = try {
        val bytes = store.get(account)
        val answer = if (bytes.size == KEY_LEN) Answer(key = SecretKeySpec(bytes, "AES")) else Answer(error = StoreError.Damaged("${store.service}, $account"))
        answer.also { bytes.fill(0) }
    } catch (e: StoreError) {
        Answer(error = e)
    }

    private fun add(account: String): Answer {
        val bytes = ByteArray(KEY_LEN).also(random::nextBytes)
        return try {
            store.set(account, bytes)
            Answer(key = SecretKeySpec(bytes, "AES"))
        } catch (e: StoreError.Exists) {
            // Another start made it a moment ago. If it can't be found now either, stop there instead of trying forever.
            read(account).let { if (it.missing) Answer(error = e) else it }
        } catch (e: StoreError) {
            Answer(error = e, adding = true)
        } finally {
            bytes.fill(0)
        }
    }

    /** What the store said about a label: a key or an error. */
    private class Answer(private val key: SecretKey? = null, private val error: StoreError? = null, private val adding: Boolean = false) {
        val found get() = key != null
        val missing get() = error is StoreError.Missing

        fun key(): SecretKey = key ?: throw when (error!!) {
            is StoreError.Damaged -> SecretStoreException(Kind.Unreadable, "dudan's item in the login keychain is damaged. Delete it in Keychain Access, then connect again: ${error.message}", error)
            is StoreError.Missing -> SecretStoreException(Kind.Unreadable, "dudan can't find the login keychain item that opens its stored keys. Connect again.", error)
            is StoreError.Denied -> SecretStoreException(
                Kind.Denied,
                "macOS didn't let dudan use its key in the login keychain (${error.message}). Choose Try again, then allow dudan when macOS asks. A development run asks as java.",
                error,
                noKey = adding,
            )
            is StoreError.Exists, is StoreError.Other -> SecretStoreException(Kind.Unavailable, "dudan can't use the login keychain (${error.message}).", error, noKey = adding)
        }
    }

    private companion object {
        val MARKER = "DKC1".toByteArray()
        const val HASH_DOMAIN = "dudan/keychain/account/v1\u0000"
        /** 64 bits, enough to keep folders apart. */
        const val HASH_CHARS = 16
        const val KEY_LEN = 32
        const val NONCE_LEN = 12
        const val TAG_LEN = 16
    }
}
