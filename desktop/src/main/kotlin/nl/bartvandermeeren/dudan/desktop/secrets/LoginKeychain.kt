package nl.bartvandermeeren.dudan.desktop.secrets

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.platform.mac.CoreFoundation
import com.sun.jna.platform.mac.CoreFoundation.CFBooleanRef
import com.sun.jna.platform.mac.CoreFoundation.CFDataRef
import com.sun.jna.platform.mac.CoreFoundation.CFDictionaryRef
import com.sun.jna.platform.mac.CoreFoundation.CFIndex
import com.sun.jna.platform.mac.CoreFoundation.CFMutableDictionaryRef
import com.sun.jna.platform.mac.CoreFoundation.CFStringRef
import com.sun.jna.platform.mac.CoreFoundation.CFTypeRef
import com.sun.jna.ptr.PointerByReference

/** Where the wrapping keys live: the login keychain, or a fake in tests. A call waits while macOS shows a dialog. */
internal interface ItemStore {
    /** What the items are called in Keychain Access. */
    val service: String

    /** @throws StoreError */
    fun get(account: String): ByteArray

    /** Only ever adds: [StoreError.Exists] when the account already has an item. @throws StoreError */
    fun set(account: String, secret: ByteArray)

    /** @throws StoreError */
    fun delete(account: String)
}

internal sealed class StoreError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class Missing : StoreError("no such item")

    /** Another start made the item first. */
    class Exists : StoreError("the item already exists")

    /** The item doesn't hold a key. [item] is its service and account, so the user deletes this one and not another profile's. */
    class Damaged(item: String) : StoreError(item)

    /** The user denied access, dismissed the dialog, or macOS couldn't ask now. An item that exists is still there. */
    class Denied(status: Int) : StoreError("error $status")

    /** [status] is null when there is none, as on a system without Security.framework. */
    class Other(status: Int?, cause: Throwable? = null) : StoreError(if (status != null) "error $status" else "macOS Security framework unavailable", cause)

    companion object {
        /** The error for an OSStatus other than 0 (SecBase.h). */
        fun of(status: Int): StoreError = when (status) {
            -25300 -> Missing() // errSecItemNotFound
            -25299 -> Exists() // errSecDuplicateItem
            -25293, // errSecAuthFailed: the user said no, or the item doesn't trust this program
            -128, // errSecUserCanceled: the dialog was dismissed
            -25308, // errSecInteractionNotAllowed: nobody could answer, such as in a session without a desktop
            -25315, // errSecInteractionRequired: the same, with dialogs switched off
            -25320, // errSecInDarkWake: Power Nap, where no dialog can show
            -> Denied(status)
            else -> Other(status)
        }
    }
}

/**
 * The generic passwords under one [service] in the login keychain. macOS lets the program that made an item read it
 * without asking and goes by its signature. From Gradle that program is the JDK's `java`, so anything else that `java`
 * runs can read the item too, while another JDK or a packaged dudan has to ask first.
 *
 * Nothing is loaded before the first call, which fails with [StoreError.Other] on a system without these frameworks.
 */
internal class LoginKeychain(override val service: String, load: () -> Frameworks = ::Frameworks) : ItemStore {
    private val native by lazy(load)

    override fun get(account: String): ByteArray = call {
        val query = item(account)
        query.setValue(constant("kSecReturnData"), CFBooleanRef(native.foundationSymbols.getGlobalVariableAddress("kCFBooleanTrue").getPointer(0)))
        query.setValue(constant("kSecMatchLimit"), constant("kSecMatchLimitOne"))
        val found = PointerByReference()
        checkStatus(native.security.SecItemCopyMatching(query, found))
        val data = own(found.value?.let(::CFDataRef))
        if (data.length == 0) ByteArray(0) else data.bytePtr.getByteArray(0, data.length)
    }

    /**
     * No SecItemUpdate for an item that exists: macOS lets even a program that may not read the item replace it, without
     * asking, and then nobody can read it silently any more. That would cost a profile its key.
     */
    override fun set(account: String, secret: ByteArray) = call {
        val attributes = item(account)
        attributes.setValue(constant("kSecValueData"), data(secret))
        checkStatus(native.security.SecItemAdd(attributes, null))
    }

    override fun delete(account: String) = call { checkStatus(native.security.SecItemDelete(item(account))) }

    private fun <T> call(block: Call.() -> T): T = try {
        Call().use(block)
    } catch (e: Error) {
        // JNA throws a LinkageError for a missing library, and a bare Error when its own native part is another version.
        if (e is LinkageError || e.javaClass == Error::class.java) throw StoreError.Other(null, e)
        throw e
    }

    private fun checkStatus(status: Int) {
        if (status != 0) throw StoreError.of(status)
    }

    /** Owns the CoreFoundation objects made for one call and releases them after it, also when it fails. */
    private inner class Call : AutoCloseable {
        private val owned = ArrayList<CFTypeRef>()

        fun <T : CFTypeRef> own(ref: T?): T = (ref ?: throw StoreError.Other(null)).also { owned += it }

        /** The query that names one item: class, service and account. The callbacks make the dictionary retain what it holds. */
        fun item(account: String): CFMutableDictionaryRef {
            val (keys, values) = listOf("kCFTypeDictionaryKeyCallBacks", "kCFTypeDictionaryValueCallBacks").map(native.foundationSymbols::getGlobalVariableAddress)
            return own(CoreFoundation.INSTANCE.CFDictionaryCreateMutable(null, CFIndex(0), keys, values)).apply {
                setValue(constant("kSecClass"), constant("kSecClassGenericPassword"))
                setValue(constant("kSecAttrService"), own(CFStringRef.createCFString(service)))
                setValue(constant("kSecAttrAccount"), own(CFStringRef.createCFString(account)))
            }
        }

        /** CFDataCreate copies the bytes, so the native copy made for it is wiped at once. */
        fun data(secret: ByteArray): CFDataRef = Memory(secret.size.coerceAtLeast(1).toLong()).use { copy ->
            copy.write(0, secret, 0, secret.size)
            try { own(CoreFoundation.INSTANCE.CFDataCreate(null, copy, CFIndex(secret.size.toLong()))) } finally { copy.clear() }
        }

        /** An exported CFStringRef: the symbol is a variable that holds the pointer, and not ours to release. */
        fun constant(name: String) = CFStringRef(native.securitySymbols.getGlobalVariableAddress(name).getPointer(0))

        override fun close() = owned.asReversed().forEach { it.release() }
    }

    /** SecItem.h: a query goes in, an OSStatus comes out. */
    internal interface Security : Library {
        fun SecItemAdd(attributes: CFDictionaryRef, result: PointerByReference?): Int
        fun SecItemCopyMatching(query: CFDictionaryRef, result: PointerByReference): Int
        fun SecItemDelete(query: CFDictionaryRef): Int
    }

    /** What the calls need, loaded for the first of them. */
    internal class Frameworks {
        val security: Security = Native.load("Security", Security::class.java)
        val securitySymbols: NativeLibrary = NativeLibrary.getInstance("Security")
        val foundationSymbols: NativeLibrary = NativeLibrary.getInstance("CoreFoundation")
    }

    companion object {
        /** The service of dudan's items. A development run can set DUDAN_KEYCHAIN_SERVICE, so its items are easy to find and delete. */
        fun serviceName(env: Map<String, String> = System.getenv()): String = env["DUDAN_KEYCHAIN_SERVICE"]?.takeIf { it.isNotBlank() } ?: "nl.bvdm.dudan"
    }
}
