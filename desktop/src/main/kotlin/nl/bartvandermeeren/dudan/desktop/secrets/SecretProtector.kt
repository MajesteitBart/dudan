package nl.bartvandermeeren.dudan.desktop.secrets

import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.util.Base64
import java.util.ServiceLoader
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.desktop.secrets.SecretStoreException.Kind

/**
 * Keeps bytes readable only by this user, as Rukoo Voice's `Protector` does. The label says what a blob holds; a
 * protector may refuse to open one under another label.
 */
interface SecretProtector {
    /** @throws SecretStoreException */
    fun protect(plain: ByteArray, label: String): ByteArray

    /** @throws SecretStoreException */
    fun unprotect(blob: ByteArray, label: String): ByteArray

    /**
     * Gets the key for [label] ready. Where the system may ask the user first, as the login keychain does, only this
     * asks, and it waits for as long as the dialog is open: call it off the UI thread and never while holding a lock.
     * [protect] and [unprotect] use what it found. They never wait, and fail at once after a refusal or without this
     * call. After a failure, calling this again asks again.
     *
     * [create] makes a missing key, for a save. Without it a missing key is [SecretStoreException.Kind.Unreadable].
     * DPAPI never asks and needs none of this.
     *
     * @throws SecretStoreException
     */
    fun open(label: String, create: Boolean) {}

    /** Whether [protect] and [unprotect] can work for [label] now. Always, unless they need [open] first. */
    fun isOpen(label: String): Boolean = true

    /** Whether [blob] is one of this protector's own that takes [open] to read, so nobody is asked for anything else. */
    fun needsOpen(blob: ByteArray): Boolean = false

    companion object {
        /** The label of everything secret in a profile: the keys in settings.json, the drafts and queues in followups.json. */
        const val PROFILE_LABEL = "dudan/profile/v1"

        /** The system's protector for the profile in [dataDir], unless the tests on the classpath bring their own. */
        fun system(dataDir: File): SecretProtector =
            ServiceLoader.load(SecretProtectorProvider::class.java, SecretProtectorProvider::class.java.classLoader)
                .firstNotNullOfOrNull { it.protector(dataDir) }
                ?: of(HostOs.current, dataDir)

        internal fun of(os: HostOs, dataDir: File): SecretProtector = when (os) {
            HostOs.Windows -> Dpapi
            HostOs.MacOS -> Keychain(dataDir, LoginKeychain(LoginKeychain.serviceName()))
            HostOs.Other -> Unsupported
        }
    }
}

/** Never an [Error]: a missing native library is wrapped too, so whoever saves a secret can catch it and show it. */
class SecretStoreException(val kind: Kind, message: String, cause: Throwable? = null, noKey: Boolean = false) : Exception(message, cause) {
    /** Asking again can help, but only the user's own Try again does that. A key that is gone or damaged takes a new connection. */
    val canRetry: Boolean get() = kind != Kind.Unreadable

    /** Whether that can bring back what is stored. Not when there was no key, and making one is what was refused. */
    val canRestore: Boolean = canRetry && !noKey

    enum class Kind {
        /** The blob can't be opened: another user's, damaged, or from another protector. Or its key is gone or damaged. */
        Unreadable,

        /** The user refused access, or nobody could be asked now. Trying again can help. */
        Denied,

        /** This system has no store, or it failed in another way. */
        Unavailable,
    }
}

/** Lets the tests bring a protector through [ServiceLoader], so they never reach a real store by accident. The app has none. */
fun interface SecretProtectorProvider {
    /** Null leaves it to the system's own. */
    fun protector(dataDir: File): SecretProtector?
}

/**
 * What the files hold: Base64 of the protected text, and "" for "". UTF-8 both ways, since Java 17 on Windows
 * decodes with windows-1252 by default.
 */
internal fun SecretProtector.protectText(text: String): String =
    if (text.isEmpty()) "" else Base64.getEncoder().encodeToString(protect(text.toByteArray(Charsets.UTF_8), SecretProtector.PROFILE_LABEL))

/** Empty when the text can't be read back, for instance after copying the profile to another account. */
internal fun SecretProtector.unprotectText(stored: String): String =
    if (stored.isEmpty()) "" else runCatching { String(unprotect(Base64.getDecoder().decode(stored), SecretProtector.PROFILE_LABEL), Charsets.UTF_8) }.getOrDefault("")

/** [SecretProtector.needsOpen] for a text from a file. One that isn't Base64 is nobody's. */
internal fun SecretProtector.needsOpen(stored: String): Boolean =
    stored.isNotEmpty() && runCatching { needsOpen(Base64.getDecoder().decode(stored)) }.getOrDefault(false)

/**
 * Windows: DPAPI for the signed-in account. It ignores the label on purpose. Passing it as DPAPI's entropy would
 * lock every existing profile out of its own keys, and an older dudan out of what this one saves.
 */
internal object Dpapi : SecretProtector {
    override fun protect(plain: ByteArray, label: String): ByteArray =
        call(Kind.Unavailable, "Windows couldn't protect the data") { Crypt32Util.cryptProtectData(plain) }

    override fun unprotect(blob: ByteArray, label: String): ByteArray =
        call(Kind.Unreadable, "Windows can't open the protected data for this account") { Crypt32Util.cryptUnprotectData(blob) }

    private inline fun call(kind: Kind, problem: String, block: () -> ByteArray): ByteArray = try {
        block()
    } catch (e: Exception) {
        throw SecretStoreException(kind, "$problem: ${e.message}", e)
    } catch (e: LinkageError) {
        throw SecretStoreException(Kind.Unavailable, "$problem: DPAPI is missing", e)
    }
}

/** Where dudan has no store yet. It refuses, and never keeps a secret unprotected instead. */
internal object Unsupported : SecretProtector {
    override fun protect(plain: ByteArray, label: String): ByteArray = refuse()
    override fun unprotect(blob: ByteArray, label: String): ByteArray = refuse()

    private fun refuse(): Nothing = throw SecretStoreException(Kind.Unavailable, "dudan can't store keys on this system yet.")
}
