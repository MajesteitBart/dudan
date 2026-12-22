package nl.bartvandermeeren.dudan.desktop.secrets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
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
}
