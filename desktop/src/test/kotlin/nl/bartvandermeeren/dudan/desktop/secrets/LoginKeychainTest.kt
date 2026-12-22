package nl.bartvandermeeren.dudan.desktop.secrets

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.ptr.ByteByReference
import java.nio.file.Files
import java.security.SecureRandom
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.desktop.secrets.SecretProtector.Companion.PROFILE_LABEL
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Test

class LoginKeychainTest {
    @Test
    fun aRefusalIsToldApartFromAMissingItem() {
        assertEquals(StoreError.Missing::class, StoreError.of(-25300)::class)
        assertEquals(StoreError.Exists::class, StoreError.of(-25299)::class)
        listOf(-25293, -128, -25308, -25315, -25320).forEach { assertEquals("$it", StoreError.Denied::class, StoreError.of(it)::class) }
        listOf(-25291, -34018, -50, 1).forEach { assertEquals("$it", StoreError.Other::class, StoreError.of(it)::class) }
    }

    @Test
    fun aDevelopmentRunCanUseItsOwnService() {
        assertEquals("nl.bvdm.dudan", LoginKeychain.serviceName(emptyMap()))
        assertEquals("nl.bvdm.dudan", LoginKeychain.serviceName(mapOf("DUDAN_KEYCHAIN_SERVICE" to " ")))
        assertEquals("nl.bvdm.dudan.test", LoginKeychain.serviceName(mapOf("DUDAN_KEYCHAIN_SERVICE" to "nl.bvdm.dudan.test")))
    }

    @Test
    fun aFrameworkOrJnaThatDoesNotLoadIsAStoreError() {
        // JNA throws a bare Error when its native part is another version than its classes.
        listOf(UnsatisfiedLinkError("no Security"), NoClassDefFoundError("com/sun/jna/Native"), Error("incompatible JNA native library")).forEach { error ->
            val store = LoginKeychain("nl.bvdm.dudan.test") { throw error }
            listOf({ store.get("a") }, { store.set("a", ByteArray(32)) }, { store.delete("a") }).forEach { call ->
                assertSame(error, assertThrows(StoreError.Other::class.java) { call() }.cause)
            }
        }
        // What dudan can't survive isn't about the keychain.
        assertThrows(OutOfMemoryError::class.java) { LoginKeychain("nl.bvdm.dudan.test") { throw OutOfMemoryError() }.get("a") }
    }

    /** SecKeychain.h: with interaction off, a call that would open a dialog fails. It counts for the whole process. */
    private interface Dialogs : Library {
        fun SecKeychainGetUserInteractionAllowed(state: ByteByReference): Int
        fun SecKeychainSetUserInteractionAllowed(state: Byte): Int
    }

    /**
     * The one test that uses the real login keychain, on a Mac and only when asked:
     *   ./gradlew :desktop:test --tests '*LoginKeychainTest' -Pdudan.keychain=nl.bvdm.dudan.test
     * It opens no dialog, and deletes only the item it added itself.
     */
    @Test(timeout = 30_000)
    fun aSealedValueOpensThroughTheRealLoginKeychain() {
        val service = "nl.bvdm.dudan.test"
        val asked = System.getProperty("dudan.keychain")
        assumeTrue("Pass -Pdudan.keychain=$service on a Mac", asked != null && HostOs.current == HostOs.MacOS)
        require(asked == service) { "$asked could be a real one" }
        val dialogs = Native.load("Security", Dialogs::class.java)
        val before = ByteByReference().also { assertEquals(0, dialogs.SecKeychainGetUserInteractionAllowed(it)) }.value
        val dir = Files.createTempDirectory("dudan-keychain").toFile()
        try {
            assertEquals(0, dialogs.SecKeychainSetUserInteractionAllowed(0))
            val store = LoginKeychain(service)
            val account = Keychain(dir, store).account(PROFILE_LABEL)
            assertThrows(StoreError.Missing::class.java) { store.get(account) }
            val key = ByteArray(32).also(SecureRandom()::nextBytes)
            store.set(account, key)
            try {
                val (first, again) = List(2) { Keychain(dir, store).apply { open(PROFILE_LABEL, create = true) } }
                assertEquals("s€cret", String(again.unprotect(first.protect("s€cret".toByteArray(), PROFILE_LABEL), PROFILE_LABEL)))
                assertThrows(StoreError.Exists::class.java) { store.set(account, ByteArray(32)) }
                assertArrayEquals(key, store.get(account))
            } finally {
                store.delete(account)
                assertThrows(StoreError.Missing::class.java) { store.get(account) }
            }
        } finally {
            dir.deleteRecursively()
            assertEquals(0, dialogs.SecKeychainSetUserInteractionAllowed(before))
        }
    }
}
