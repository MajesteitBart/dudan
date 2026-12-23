package nl.bartvandermeeren.dudan.desktop.secrets

import java.util.concurrent.CopyOnWriteArrayList

/** A keychain in memory that notes every call and can be told to fail or to wait. */
internal class FakeStore : ItemStore {
    override val service = "nl.bvdm.dudan.fake"
    val items = mutableMapOf<String, ByteArray>()
    val calls = CopyOnWriteArrayList<String>()
    @Volatile var onGet: (String) -> Unit = {}
    @Volatile var onSet: (String) -> Unit = {}

    override fun get(account: String): ByteArray {
        calls += "get"
        onGet(account)
        return items[account]?.copyOf() ?: throw StoreError.Missing()
    }

    override fun set(account: String, secret: ByteArray) {
        calls += "set"
        onSet(account)
        if (account in items) throw StoreError.Exists()
        items[account] = secret.copyOf()
    }

    override fun delete(account: String) {
        calls += "delete"
        items.remove(account) ?: throw StoreError.Missing()
    }
}
