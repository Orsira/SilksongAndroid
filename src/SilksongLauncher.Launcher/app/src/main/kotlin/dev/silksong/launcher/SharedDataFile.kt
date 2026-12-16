// SharedDataFile — reads the game's shared.dat, where it records achievements.
//
// Silksong's DesktopPlatform keeps "roaming shared data" in shared.dat beside
// the save slots, and PushAchievementUnlock() sets one key per achievement
// there (the achievement's API name, value "1") whatever else it does. With no
// online subsystem -- this port, or a desktop copy without Steam -- that file
// is the only record of what was earned, and what the in-game Achievements
// menu reads. On a Steam desktop copy the game reads Steam instead and
// ignores the file, which is why achievements earned here do not appear there
// until something tells Steam (SteamAchievementSync).
//
// The format, from the game's JsonSharedData and TeamCherry.SharedUtils
// .Encryption:
//
//   .NET BinaryFormatter stream holding one string
//     = Base64( AES-256-ECB-PKCS7( UTF-8 JSON ) ), key below (the game's own)
//   JSON = {"pairs":[{"Key":"FIRST_TOOL","Value":"1"}, ...]}
//
// No unlock time is stored: an achievement is a key and "1", nothing more.
//
// Read-only. The launcher never writes shared.dat; the game owns it.

package dev.silksong.launcher

import org.json.JSONObject
import java.io.File
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

object SharedDataFile {

    const val FILE_NAME = "shared.dat"

    /** TeamCherry.SharedUtils.Encryption's key: the game's, not a secret of ours. */
    private val KEY = "UKu52ePUBwetZ9wNX88o54dnfKRu0T1l".toByteArray(Charsets.UTF_8)

    /**
     * The keys whose value marks them set, from shared.dat in [saveDir], or
     * from its .bak if the main file is missing or unreadable -- the same
     * fallback the game uses. Empty if neither can be read.
     *
     * These are achievement API names, but not only those: other shared flags
     * live in the same file, so callers match them against a real list.
     */
    fun setKeys(saveDir: File, log: (String) -> Unit = LauncherLog::log): Set<String> {
        for (file in listOf(File(saveDir, FILE_NAME), File(saveDir, "$FILE_NAME.bak"))) {
            if (!file.isFile) continue
            try {
                return decode(file.readBytes())
                    .filterValues { it == "1" || it.equals("true", ignoreCase = true) }
                    .keys
            } catch (t: Throwable) {
                log("Achievements: cannot read ${file.name} (${t.message ?: t.javaClass.simpleName})")
            }
        }
        return emptySet()
    }

    /** All key/value pairs in a shared.dat image. Throws if it is not one. */
    fun decode(bytes: ByteArray): Map<String, String> {
        val json = String(decrypt(Base64.getDecoder().decode(binaryFormatterString(bytes))), Charsets.UTF_8)
        val pairs = JSONObject(json).optJSONArray("pairs") ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (i in 0 until pairs.length()) {
            val p = pairs.getJSONObject(i)
            out[p.getString("Key")] = p.getString("Value")
        }
        return out
    }

    private fun decrypt(data: ByteArray): ByteArray =
        Cipher.getInstance("AES/ECB/PKCS5Padding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(KEY, "AES"))
            doFinal(data)
        }

    /**
     * The string a BinaryFormatter stream of one string holds: a 17-byte
     * header record, then record type 6 (BinaryObjectString), a 4-byte
     * object id, and the string with a 7-bit-encoded length in front.
     */
    private fun binaryFormatterString(b: ByteArray): String {
        require(b.size > 23 && b[0].toInt() == 0 && b[17].toInt() == 6) { "not a BinaryFormatter string" }
        var i = 22
        var length = 0
        var shift = 0
        while (true) {
            val c = b[i++].toInt() and 0xff
            length = length or ((c and 0x7f) shl shift)
            if (c and 0x80 == 0) break
            shift += 7
            require(shift <= 28) { "bad string length" }
        }
        require(length >= 0 && i + length <= b.size) { "truncated string" }
        return String(b, i, length, Charsets.US_ASCII)
    }
}
