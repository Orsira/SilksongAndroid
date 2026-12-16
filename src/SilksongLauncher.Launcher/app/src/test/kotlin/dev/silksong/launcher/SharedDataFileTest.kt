package dev.silksong.launcher

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class SharedDataFileTest {

    @get:Rule val tmp = TemporaryFolder()

    /** What JsonSharedData.Save writes: BinaryFormatter(Base64(AES-ECB(JSON))). */
    private fun encode(pairs: Map<String, String>): ByteArray {
        val json = JSONObject().put("pairs", JSONArray().apply {
            pairs.forEach { (k, v) -> put(JSONObject().put("Key", k).put("Value", v)) }
        }).toString()
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec("UKu52ePUBwetZ9wNX88o54dnfKRu0T1l".toByteArray(), "AES"))
        }
        val text = Base64.getEncoder().encodeToString(cipher.doFinal(json.toByteArray()))
        val out = ByteArrayOutputStream()
        fun int32(v: Int) = repeat(4) { out.write((v ushr (8 * it)) and 0xff) }
        out.write(0); int32(1); int32(-1); int32(1); int32(0)      // header record
        out.write(6); int32(1)                                     // BinaryObjectString, id 1
        var n = text.length
        while (n >= 0x80) { out.write((n and 0x7f) or 0x80); n = n ushr 7 }
        out.write(n)
        out.write(text.toByteArray(Charsets.US_ASCII))
        out.write(11)                                              // MessageEnd
        return out.toByteArray()
    }

    @Test fun decodesWhatTheGameWrites() {
        val pairs = linkedMapOf("FIRST_TOOL" to "1", "DEFEATED_BELLBEAST" to "1", "SOMETHING_ELSE" to "0")
        assertEquals(pairs, SharedDataFile.decode(encode(pairs)))
    }

    @Test fun longStringsUseMultiByteLength() {
        // > 127 chars of Base64, so the length takes more than one byte.
        val pairs = (1..40).associate { "ACHIEVEMENT_$it" to "1" }
        assertEquals(pairs, SharedDataFile.decode(encode(pairs)))
    }

    @Test fun setKeysSkipsUnsetAndFallsBackToBackup() {
        val dir = tmp.newFolder()
        File(dir, "shared.dat").writeBytes(byteArrayOf(1, 2, 3))   // unreadable
        File(dir, "shared.dat.bak").writeBytes(encode(mapOf("FIRST_MASK" to "1", "OFF" to "0", "ON" to "true")))
        assertEquals(setOf("FIRST_MASK", "ON"), SharedDataFile.setKeys(dir) {})
    }

    @Test fun missingFileIsEmpty() {
        assertTrue(SharedDataFile.setKeys(tmp.newFolder()) {}.isEmpty())
    }
}
