package nl.bartvandermeeren.dudan.desktop.secrets

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import nl.bartvandermeeren.dudan.desktop.secrets.SecretProtector.Companion.PROFILE_LABEL
import nl.bartvandermeeren.dudan.desktop.secrets.SecretStoreException.Kind
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The macOS protector on a fake keychain: no test here can reach the real one. */
class KeychainTest {
    private val root: File = Files.createTempDirectory("dudan-keychain").toFile()
    private val dir = File(root, "profile")
    private val store = FakeStore()
    private val key = ByteArray(32) { it.toByte() }

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun keychain(dir: File = this.dir) = Keychain(dir, store)

    /** A start of dudan that got its key. */
    private fun opened(dir: File = this.dir) = keychain(dir).apply { open(PROFILE_LABEL, create = true) }

    private fun SecretProtector.seal(text: String) = protect(text.toByteArray(), PROFILE_LABEL)

    private fun SecretProtector.text(blob: ByteArray) = String(unprotect(blob, PROFILE_LABEL))

    private fun fails(kind: Kind, call: () -> Unit): SecretStoreException =
        assertThrows(SecretStoreException::class.java) { call() }.also { assertEquals(it.message, kind, it.kind) }

    @Test
    fun valuesComeBackAfterARestart() {
        val values = listOf("", "sk-123", "€ ü 👍", "long ".repeat(10_000))
        val first = opened()
        val blobs = values.map { first.seal(it) }
        val again = opened()
        assertEquals(values, blobs.map { again.text(it) })
    }

    @Test
    fun theSameTextIsSealedDifferentlyEachTime() {
        val keychain = opened()
        val (one, two) = List(2) { keychain.seal("sk-123") }
        assertFalse(one.contentEquals(two))
        assertFalse("sk-123" in String(one, Charsets.ISO_8859_1))
    }

    @Test
    fun theBytesOnDiskNeverChange() {
        store.items[keychain().account(PROFILE_LABEL)] = key
        // Made with Node's crypto from this key, the nonce 0x20..0x2b and the label as associated data.
        val known = Base64.getDecoder().decode("REtDMSAhIiMkJSYnKCkqK6HYJNwP6n96N7/+stJJ+DDUIb4CdX9NBdBZAQ==")
        assertEquals("s€cret-ü", opened().text(known))

        val blob = opened().seal("s€cret-ü")
        val nonce = blob.copyOfRange(4, 16)
        val sealed = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD("dudan/profile/v1".toByteArray())
            doFinal("s€cret-ü".toByteArray())
        }
        assertArrayEquals("DKC1".toByteArray() + nonce + sealed, blob)
    }

    @Test
    fun aValueOpensOnlyUnderItsOwnLabelAndUnchanged() {
        val keychain = opened()
        val blob = keychain.seal("sk-123")
        // The other label has the same key here, so only the associated data can tell them apart.
        store.items[keychain.account("dudan/other/v1")] = store.items.getValue(keychain.account(PROFILE_LABEL))
        keychain.open("dudan/other/v1", create = false)
        fails(Kind.Unreadable) { keychain.unprotect(blob, "dudan/other/v1") }
        blob.indices.forEach { i ->
            val changed = blob.copyOf().also { it[i] = (it[i] + 1).toByte() }
            fails(Kind.Unreadable) { keychain.text(changed) }
        }
        assertEquals("sk-123", keychain.text(blob))
    }

    @Test
    fun aBlobFromSomewhereElseIsRefused() {
        val dpapi = byteArrayOf(1, 0, 0, 0, 0xD0.toByte(), 0x8C.toByte(), 0x9D.toByte(), 0xDF.toByte()) + ByteArray(200)
        val keychain = opened()
        val shortest = keychain.seal("")
        listOf(
            dpapi, "KCK1".toByteArray() + ByteArray(80), "DKC2".toByteArray() + ByteArray(80), ByteArray(0),
            "DKC1".toByteArray(), shortest.copyOf(shortest.size - 1),
        ).forEach { blob -> fails(Kind.Unreadable) { keychain.text(blob) } }
    }

    @Test
    fun theKeychainIsAskedOnceHoweverManyValues() {
        val first = opened()
        val blobs = List(20) { first.seal("value $it") }
        assertEquals(listOf("get", "set"), store.calls)

        store.calls.clear()
        val again = keychain()
        again.open(PROFILE_LABEL, create = false)
        blobs.forEachIndexed { i, blob -> assertEquals("value $i", again.text(blob)) }
        again.seal("one more")
        again.open(PROFILE_LABEL, create = true)
        assertEquals(listOf("get"), store.calls)
    }

    @Test
    fun onlyOpenReachesTheKeychainAndOnlyForASaveMakesAKey() {
        val lost = Keychain(dir, FakeStore()).apply { open(PROFILE_LABEL, create = true) }.seal("sk-123")
        val keychain = keychain()
        fails(Kind.Unavailable) { keychain.seal("draft") }
        fails(Kind.Unavailable) { keychain.text(lost) }
        assertEquals(emptyList<String>(), store.calls)

        fails(Kind.Unreadable) { keychain.open(PROFILE_LABEL, create = false) }
        repeat(2) {
            fails(Kind.Unreadable) { keychain.text(lost) }
            fails(Kind.Unreadable) { keychain.seal("draft") }
        }
        assertEquals(listOf("get"), store.calls)

        keychain.open(PROFILE_LABEL, create = true)
        assertEquals(listOf("get", "set"), store.calls)
        assertEquals(32, store.items.values.single().size)
        assertEquals("new", keychain.text(keychain.seal("new")))
        fails(Kind.Unreadable) { keychain.text(lost) }
        assertEquals(listOf("get", "set"), store.calls)
    }

    @Test
    fun aRefusalIsKeptUntilTryAgainAndNeverCostsTheKey() {
        val blob = opened().seal("sk-123")
        val items = store.items.mapValues { it.value.copyOf() }
        store.calls.clear()
        store.onGet = { throw StoreError.of(-128) }
        val keychain = keychain()
        repeat(2) { fails(Kind.Denied) { keychain.open(PROFILE_LABEL, create = true) } }
        assertEquals(listOf("get", "get"), store.calls)
        repeat(3) {
            val refused = fails(Kind.Denied) { keychain.text(blob) }
            assertTrue(refused.message, listOf("-128", "Try again", "java").all { it in refused.message.orEmpty() })
            assertFalse("not for a java that runs other programs too", "Always" in refused.message.orEmpty())
            fails(Kind.Denied) { keychain.seal("draft") }
        }
        assertEquals(listOf("get", "get"), store.calls)

        // The user changed their mind, but only Try again asks.
        store.onGet = {}
        fails(Kind.Denied) { keychain.text(blob) }
        keychain.open(PROFILE_LABEL, create = true)
        assertEquals("sk-123", keychain.text(blob))
        assertEquals(listOf("get", "get", "get"), store.calls)
        assertArrayEquals(items.values.single(), store.items.values.single())
    }

    @Test
    fun aNewKeyThatCannotBeSavedIsNotUsed() {
        store.onSet = { throw StoreError.of(-25308) }
        val keychain = keychain()
        fails(Kind.Denied) { keychain.open(PROFILE_LABEL, create = true) }
        fails(Kind.Denied) { keychain.seal("sk-123") }
        assertEquals(listOf("get", "set"), store.calls)

        store.onSet = {}
        keychain.open(PROFILE_LABEL, create = true)
        assertEquals("sk-123", opened().text(keychain.seal("sk-123")))
    }

    @Test
    fun aKeyAnotherStartJustMadeIsUsed() {
        store.onSet = { store.items[it] = key }
        val blob = opened().seal("sk-123")
        assertEquals(listOf("get", "set", "get"), store.calls)
        assertArrayEquals(key, store.items.values.single())
        assertEquals("sk-123", opened().text(blob))

        // An item that exists and can't be found.
        store.items.clear()
        store.calls.clear()
        store.onSet = { throw StoreError.Exists() }
        fails(Kind.Unavailable) { opened() }
        assertEquals(listOf("get", "set", "get"), store.calls)
    }

    @Test
    fun aDamagedItemIsNeverReplaced() {
        val keychain = keychain()
        val account = keychain.account(PROFILE_LABEL)
        listOf(0, 31, 33).forEach { size ->
            store.items[account] = ByteArray(size)
            store.calls.clear()
            // The item to delete, by the names Keychain Access shows. Another profile's looks the same but for the account.
            assertEquals("${store.service}, $account", (fails(Kind.Unreadable) { keychain.open(PROFILE_LABEL, create = true) }.cause as StoreError.Damaged).message)
            fails(Kind.Unreadable) { keychain.seal("sk-123") }
            assertEquals(listOf("get"), store.calls)
            assertEquals(size, store.items.getValue(account).size)
        }
    }

    @Test
    fun aKeychainThatDoesNotWorkIsAnExceptionAndNeverAnError() {
        listOf(StoreError.of(-25291), StoreError.Other(null, UnsatisfiedLinkError("no Security"))).forEach { error ->
            store.calls.clear()
            store.onGet = { throw error }
            val keychain = keychain()
            assertSame(error, fails(Kind.Unavailable) { keychain.open(PROFILE_LABEL, create = true) }.cause)
            assertSame(error, fails(Kind.Unavailable) { keychain.seal("sk-123") }.cause)
            assertEquals(listOf("get"), store.calls)
        }
        assertTrue(store.items.isEmpty())
    }

    @Test
    fun theAccountNamesTheLabelAndTheFolderAndSurvivesItsCreation() {
        val before = keychain().account(PROFILE_LABEL)
        val real = root.toPath().toRealPath().resolve("profile").toString()
        val hash = MessageDigest.getInstance("SHA-256").digest("dudan/keychain/account/v1\u0000$real".toByteArray())
        assertEquals("dudan/profile/v1:" + hash.joinToString("") { "%02x".format(it) }.take(16), before)

        assertEquals(before, keychain(File(root, "profile/.")).account(PROFILE_LABEL))
        // One folder to macOS, whichever way the ü is written.
        val umlauts = listOf(Normalizer.Form.NFC, Normalizer.Form.NFD).map { keychain(File(root, Normalizer.normalize("profü", it))).account(PROFILE_LABEL) }
        assertEquals(umlauts[0], umlauts[1])

        assertTrue(dir.mkdirs() && File(root, "other").mkdir())
        val same = listOf(dir, File(root, "profile/."), File(root, "other/../profile"), File(root, "PROFILE")).filter { it.exists() }
        same.forEach { assertEquals(it.path, before, keychain(it).account(PROFILE_LABEL)) }
        assertNotEquals(before, keychain(File(root, "profile2")).account(PROFILE_LABEL))
        assertNotEquals(before, keychain().account("dudan/other/v1"))
    }

    @Test
    fun aLinkLeadsToTheSameAccount() {
        val link = File(root, "link")
        assumeTrue("This account can't make links", runCatching { Files.createSymbolicLink(link.toPath(), root.toPath()) }.isSuccess)
        val linked = File(link, "new/profile")
        val before = keychain(linked).account(PROFILE_LABEL)
        assertTrue(linked.mkdirs())
        assertEquals(before, keychain(linked).account(PROFILE_LABEL))
        assertEquals(before, keychain(File(root, "new/profile")).account(PROFILE_LABEL))
    }

    @Test
    fun aFolderThatCannotBeFollowedIsAnErrorThatNamesIt() {
        val gone = File(root, "gone")
        assumeTrue("This account can't make links", runCatching { Files.createSymbolicLink(gone.toPath(), Path.of(root.path, "unplugged")) }.isSuccess)
        listOf(gone, File(gone, "profile")).forEach { folder ->
            val error = fails(Kind.Unavailable) { opened(folder) }
            assertTrue(error.message, folder.path in error.message.orEmpty())
        }
        assertEquals(emptyList<String>(), store.calls)
    }

    /** Runs [call] on its own thread; the result is its outcome. */
    private fun <T> later(call: () -> T): Pair<Thread, () -> Result<T>> {
        var outcome: Result<T>? = null
        val thread = thread(isDaemon = true) { outcome = runCatching(call) }
        return thread to { thread.join(5_000); checkNotNull(outcome) { "still waiting" } }
    }

    private fun waitUntilBlocked(thread: Thread) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (thread.state != Thread.State.BLOCKED) check(System.nanoTime() < end) { "never waited: ${thread.state}" }.also { Thread.sleep(1) }
    }

    @Test
    fun twoThreadsShareOneQuestion() {
        opened()
        listOf<(String) -> Unit>({}, { throw StoreError.of(-128) }).forEach { answer ->
            store.calls.clear()
            val asked = CountDownLatch(1)
            val answered = CountDownLatch(1)
            store.onGet = { asked.countDown(); answered.await(5, TimeUnit.SECONDS); answer(it) }
            val keychain = keychain()
            val (_, first) = later { keychain.open(PROFILE_LABEL, create = true) }
            assertTrue(asked.await(5, TimeUnit.SECONDS))
            val (waiting, second) = later { keychain.open(PROFILE_LABEL, create = false) }
            waitUntilBlocked(waiting)
            answered.countDown()
            assertEquals((first().exceptionOrNull() as SecretStoreException?)?.kind, (second().exceptionOrNull() as SecretStoreException?)?.kind)
            assertEquals(listOf("get"), store.calls)
        }
    }

    /** While [open] waits in the keychain, a second one waits for its answer, and a draft and a stored value fail at once with [kind]. */
    private fun nothingElseWaits(keychain: Keychain, kind: Kind, blob: ByteArray, hold: (() -> Unit) -> Unit, open: () -> Unit) {
        store.calls.clear()
        val asked = CountDownLatch(1)
        val answered = CountDownLatch(1)
        hold { asked.countDown(); answered.await(5, TimeUnit.SECONDS) }
        val (_, first) = later(open)
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        val (waiting, second) = later(open)
        waitUntilBlocked(waiting)
        val calls = store.calls.toList()
        listOf({ keychain.seal("draft") }, { keychain.text(blob) }).forEach { use ->
            val (_, outcome) = later { use() }
            assertEquals(kind, (outcome().exceptionOrNull() as SecretStoreException).kind)
        }
        assertEquals("the dialog is still open", 1, answered.count)
        assertEquals(calls, store.calls)
        answered.countDown()
        first().getOrThrow()
        second().getOrThrow()
        assertEquals(calls, store.calls)
        keychain.text(keychain.seal("draft"))
    }

    @Test
    fun aDraftNeverWaitsForADialog() {
        val blob = opened().seal("sk-123")
        // At the first question, then at Try again after a refusal, pressed twice.
        val keychain = keychain()
        nothingElseWaits(keychain, Kind.Unavailable, blob, { store.onGet = { _ -> it() } }) { keychain.open(PROFILE_LABEL, create = false) }
        val refused = keychain()
        store.onGet = { throw StoreError.of(-128) }
        fails(Kind.Denied) { refused.open(PROFILE_LABEL, create = false) }
        nothingElseWaits(refused, Kind.Denied, blob, { store.onGet = { _ -> it() } }) { refused.open(PROFILE_LABEL, create = false) }
        assertEquals("sk-123", refused.text(blob))

        // While a missing key is made, when macOS may ask to unlock the keychain.
        store.items.clear()
        store.onGet = {}
        val missing = keychain()
        fails(Kind.Unreadable) { missing.open(PROFILE_LABEL, create = false) }
        nothingElseWaits(missing, Kind.Unreadable, blob, { store.onSet = { _ -> it() } }) { missing.open(PROFILE_LABEL, create = true) }
    }
}
