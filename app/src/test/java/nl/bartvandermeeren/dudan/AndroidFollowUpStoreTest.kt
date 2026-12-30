package nl.bartvandermeeren.dudan

import android.content.SharedPreferences
import java.io.File
import nl.bartvandermeeren.dudan.chat.FollowUpQueue
import nl.bartvandermeeren.dudan.data.AndroidFollowUpStore
import nl.bartvandermeeren.dudan.openui.CardChoices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AndroidFollowUpStoreTest {
    @get:Rule val folder = TemporaryFolder()

    /** Mirrors Android's SharedPreferencesImpl: commits mutate in-memory state even when disk flush fails. */
    private class FlakyPrefs : SharedPreferences {
        val memory = mutableMapOf<String, String>()
        val disk = mutableMapOf<String, String>()
        var failNextCommit = false

        override fun getAll(): MutableMap<String, *> = memory.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = memory[key] ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = defValue
        override fun getLong(key: String?, defValue: Long): Long = defValue
        override fun getFloat(key: String?, defValue: Float): Float = defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue
        override fun contains(key: String?): Boolean = key in memory
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = mutableMapOf<String, String?>()
            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { if (key != null) updates[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = this
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = this
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = this
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = this
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = this
            override fun remove(key: String?): SharedPreferences.Editor = apply { if (key != null) updates[key] = null }
            override fun clear(): SharedPreferences.Editor = apply { memory.keys.forEach { updates[it] = null } }
            private fun applyToMemory() {
                for ((k, v) in updates) if (v == null) memory.remove(k) else memory[k] = v
            }
            override fun commit(): Boolean {
                applyToMemory()
                if (failNextCommit) {
                    failNextCommit = false
                    return false
                }
                disk.clear()
                disk.putAll(memory)
                return true
            }
            override fun apply() {
                applyToMemory()
                disk.clear()
                disk.putAll(memory)
            }
        }
    }

    @Test
    fun failedCommitRollsBackMemorySoLaterDraftWriteDoesNotPersistRejectedQueue() {
        val prefs = FlakyPrefs()
        val store = AndroidFollowUpStore(
            prefs = prefs,
            photos = File(folder.root, "photos"),
            encryptText = { it },
            decryptText = { it },
            sealBytes = { it },
            openBytes = { it },
        ).apply { account = "acc-1" }

        val first = FollowUpQueue().enqueue("1", "keep me")
        assertTrue(store.write("chat-a", first))

        val rejected = first.enqueue("2", "photo dropped")
        prefs.failNextCommit = true
        assertFalse(store.write("chat-a", rejected))
        // A later draft save calls apply() and flushes all of SharedPreferences memory to disk.
        store.writeDraft(store.draftKey("chat-a")!!, "new draft")

        assertEquals(listOf("keep me"), store.read("chat-a")?.waiting?.map { it.text })
        assertEquals(prefs.memory, prefs.disk)
        assertEquals("new draft", store.readDraft(store.draftKey("chat-a")!!))
    }

    @Test
    fun cardChoicesAreSeparatePerAccountAndChatAndRollBackWhenTheDiskFails() {
        val prefs = FlakyPrefs()
        val store = AndroidFollowUpStore(prefs, File(folder.root, "photos"), { "sealed:$it" }, { it.removePrefix("sealed:") }, { it }, { it })
        val ticked = mapOf("groceries" to CardChoices("v1#1", mapOf("list" to mapOf("eggs" to true))))
        store.account = "acc-1"
        assertTrue(store.writeCards("chat-a", ticked))
        assertEquals(ticked, store.readCards("chat-a"))
        assertTrue(prefs.disk.values.single().startsWith("sealed:"))
        assertTrue(store.readCards("chat-b").isEmpty())
        assertEquals(null, store.read("chat-a"))
        prefs.failNextCommit = true
        assertFalse(store.writeCards("chat-a", emptyMap()))
        assertEquals(ticked, store.readCards("chat-a"))
        store.account = "acc-2"
        assertTrue(store.readCards("chat-a").isEmpty())
    }
}
