package dev.supermux.auth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** #200: the store that replaces EncryptedSharedPreferences loses one secret at most, never all of them. */
class RecoveringSecretStoreTest {
    /** A stand-in Keystore: one key per generation, which a test can take away, break for N calls, or refuse to make. */
    private class FakeKeystore : SecretCipher {
        val keys = HashMap<Int, Byte>()
        val gone = HashSet<Int>()
        var failNext = 0
        var cannotCreate = false
        var created = 0

        private fun key(gen: Int, create: Boolean): Byte {
            if (failNext > 0) { failNext--; error("keystore busy") }
            if (gen in gone) error("key $gen invalidated")
            return keys[gen] ?: if (create && !cannotCreate) {
                created++
                (gen * 37 + 11).toByte().also { keys[gen] = it }
            } else error("no key $gen")
        }

        override fun seal(gen: Int, plain: ByteArray, mayCreateKey: Boolean): Pair<ByteArray, ByteArray> {
            val k = key(gen, mayCreateKey)
            return byteArrayOf(gen.toByte()) to ByteArray(plain.size) { (plain[it].toInt() xor k.toInt()).toByte() }
        }

        override fun open(gen: Int, iv: ByteArray, ciphertext: ByteArray): ByteArray {
            val k = key(gen, create = false)
            return ByteArray(ciphertext.size) { (ciphertext[it].toInt() xor k.toInt()).toByte() }
        }
    }

    private class MemFile(var text: String? = null) : SecretFile {
        var corrupt: String? = null
        var readFails = false
        var writes = 0
        override fun read(): String? = if (readFails) error("io") else text
        override fun write(text: String) { writes++; this.text = text }
        override fun preserveCorrupt() { corrupt = text; text = null }
    }

    private val ks = FakeKeystore()
    private val file = MemFile()
    private fun open() = RecoveringSecretStore(file, ks)

    @Test fun secretsSurviveAReopen() {
        open().apply { put("token", "abc"); put("host_token:r1", "t1") }
        val again = open()
        assertEquals("abc", again.get("token"))
        assertEquals("t1", again.get("host_token:r1"))
        assertFalse(file.text!!.contains("abc"), "nothing is stored in the clear")
    }

    @Test fun aLostKeyCostsItsSecretsButKeepsThemAndNeverWipesTheFile() {
        open().put("host_token:r1", "t1")
        ks.gone += 1
        val s = open()
        assertNull(s.get("host_token:r1"))
        assertEquals(setOf("host_token:r1"), s.unreadable())
        assertTrue(file.text!!.contains("host_token:r1"), "the ciphertext is kept")
        ks.gone -= 1
        assertEquals("t1", open().get("host_token:r1"), "and comes back with the key")
    }

    @Test fun aKeystoreHiccupIsRetriedNotTreatedAsLoss() {
        open().put("token", "abc")
        ks.failNext = 1
        assertEquals("abc", open().get("token"))
    }

    @Test fun whenTheKeyIsGoneANewGenerationIsStartedAndOldSecretsAreKept() {
        open().apply { put("host_token:r1", "t1") }
        ks.gone += 1
        val s = open()
        assertTrue(s.put("host_token:r2", "t2"))
        assertEquals("t2", open().get("host_token:r2"))
        assertNull(open().get("host_token:r1"))
        assertTrue(file.text!!.contains("host_token:r1"))
        assertEquals(2, ks.created, "generation 2 got its own key")
    }

    @Test fun aKeyThatSeemsMissingIsNeverMadeAgainUnderTheSameName() {
        open().put("token", "abc")
        ks.keys.remove(1)
        open().put("other", "x")
        assertNull(ks.keys[1], "remaking generation 1 would turn its ciphertexts into garbage for good")
    }

    @Test fun anotherHostsSecretIsUntouchedByOneLoss() {
        open().put("host_token:r1", "t1")
        ks.gone += 1
        open().put("host_token:r2", "t2")
        ks.gone -= 1
        val s = open()
        assertEquals("t1", s.get("host_token:r1"))
        assertEquals("t2", s.get("host_token:r2"))
    }

    @Test fun whenNothingCanBeSealedThePairingStillWorksThisRun() {
        ks.cannotCreate = true
        val s = open()
        assertFalse(s.put("token", "abc"))
        assertEquals("abc", s.get("token"))
        assertNull(open().get("token"), "but it was not written")
    }

    @Test fun anUnparseableFileIsMovedAsideNotOverwritten() {
        file.text = "{garbage"
        val s = open()
        assertEquals("{garbage", file.corrupt)
        s.put("token", "abc")
        assertEquals("{garbage", file.corrupt)
        assertEquals("abc", open().get("token"))
    }

    @Test fun aFileThatCannotBeReadIsNotWrittenOver() {
        open().put("token", "abc")
        val before = file.text
        file.readFails = true
        val s = open()
        s.put("other", "x")
        assertEquals("x", s.get("other"), "works for this run")
        assertEquals(before, file.text, "the unread file is untouched")
        file.readFails = false
        assertEquals("abc", open().get("token"))
    }

    @Test fun removeDeletesOneSecret() {
        open().apply { put("a", "1"); put("b", "2"); remove("a") }
        assertNull(open().get("a"))
        assertEquals("2", open().get("b"))
    }

    @Test fun migrationCopiesOnceAndNeverOverwritesANewerValue() {
        val s = open()
        s.put("token", "new")
        assertFalse(s.migrateFrom(null), "the old store was unreadable: try again next launch")
        assertFalse(s.migrated)
        assertTrue(s.migrateFrom(mapOf("token" to "old", "base_url" to "https://h-a.relay.supermux.dev")))
        val again = open()
        assertTrue(again.migrated)
        assertEquals("new", again.get("token"))
        assertNotNull(again.get("base_url"))
        assertTrue(again.migrateFrom(mapOf("token" to "older")))
        assertEquals("new", open().get("token"))
    }
}
