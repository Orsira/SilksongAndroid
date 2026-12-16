// SteamAchievementSync — sends achievements earned on this device to Steam.
//
// Off by default (Settings → "Sync achievements to Steam"), Steam accounts
// only. The game records each unlock in shared.dat (see SharedDataFile), and
// nothing here touches the game: after a session, the launcher compares that
// file with the account's Steam stats and sets whatever Steam is missing. So
// it also catches up achievements earned before it was switched on.
//
// How Steam stores them: achievements are bits in "bit field" stats. The
// schema in ClientGetUserStatsResponse names each one and gives its block
// (a stat id) and bit (see Schema). Setting one means
// sending ClientStoreUserStats2 with the block's whole new value, against the
// crc_stats of the stats we read -- Steam answers stats_out_of_date if they
// changed in between, and we read again and retry once.
//
// Stock JavaSteam has no call to store stats, and its getUserStats() asks
// without the schema, so both messages are sent raw through its
// ClientMsgProtobuf/ClientMsgHandler API (see StatsHandler).
// (The SilksongAndroid-Achievements fork by OmegaUwUr solves the same problem
// by swapping in a patched JavaSteam; the bit layout and the retry follow its
// AchievementService, MIT-licensed.)
//
// What it will not do:
//   * clear or re-lock anything: it only ever ORs bits in;
//   * send a name Steam's schema does not have (shared.dat has other flags);
//   * set unlock times: shared.dat has none, and ClientStoreUserStats2 has no
//     field for one. Steam stamps each with the moment it accepts the store;
//   * announce the game as playing, which could sign out another device that
//     is playing on the same account.

package dev.silksong.launcher

import android.content.Context
import `in`.dragonbra.javasteam.base.ClientMsgProtobuf
import `in`.dragonbra.javasteam.base.IPacketMsg
import `in`.dragonbra.javasteam.enums.EMsg
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserverUserstats.CMsgClientStoreUserStats2
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserverUserstats.CMsgClientStoreUserStatsResponse
import `in`.dragonbra.javasteam.steam.handlers.ClientMsgHandler
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserverUserstats.CMsgClientGetUserStats
import `in`.dragonbra.javasteam.steam.handlers.steamuserstats.callback.UserStatsCallback
import `in`.dragonbra.javasteam.types.SteamID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

object SteamAchievementSync {

    private const val APP_ID = CloudSync.APP_ID
    private const val TIMEOUT_SECONDS = 30L
    private const val PREFS = "steam_achievement_sync"

    sealed class Outcome {
        /** Steam already has every achievement earned here. */
        data class UpToDate(val earnedHere: Int, val onSteam: Int) : Outcome()
        /** Steam accepted these, and reading back confirmed them. */
        data class Sent(val names: List<String>) : Outcome()
    }

    /** Achievements recorded on this device, by API name. */
    fun earnedHere(context: Context): Set<String> = SharedDataFile.setKeys(SaveDir.of(context))

    /**
     * Whether there is anything to do: something earned here that was not
     * yet confirmed on Steam for [accountName]. Reads one small file, no
     * network, so it can run on every return to the launcher.
     */
    fun needsSync(context: Context, accountName: String): Boolean {
        val confirmed = confirmed(context, accountName)
        return earnedHere(context).any { it !in confirmed }
    }

    /** Signs in and syncs. Blocking network work: not on the main thread. */
    fun run(context: Context, credentials: TokenStore.Credentials): Outcome {
        val earned = earnedHere(context)
        LauncherLog.log("Achievements: ${earned.size} earned on this device")
        if (earned.isEmpty()) return Outcome.UpToDate(0, 0)

        SteamSession().use { session ->
            val steam = StatsHandler()
            session.steamClient.addHandler(steam)
            session.logOn(credentials)
            val steamId = session.steamClient.steamID ?: throw IllegalStateException("no SteamID after logon")

            for (attempt in 1..2) {
                val stats = steam.fetch(steamId)
                val schema = Schema(stats)
                if (schema.location.isEmpty()) {
                    val top = stats.schemaKeyValues.let { kv ->
                        "${kv.name}: " + kv.children.take(6).joinToString { c -> "${c.name}(${c.children.size})" }
                    }
                    throw IllegalStateException(
                        "no achievements found in Steam's list (${stats.schema.size()} bytes; $top)"
                    )
                }
                if (attempt == 1) {
                    LauncherLog.log("Achievements: Steam lists ${schema.location.size}, ${schema.unlocked.size} unlocked on this account")
                }
                val known = earned.filter { it in schema.location }
                val missing = known.filter { it !in schema.unlocked }.sorted()
                val unknown = earned - schema.location.keys
                if (unknown.isNotEmpty() && attempt == 1) {
                    LauncherLog.log("Achievements: not in Steam's list, ignored: ${unknown.sorted().joinToString()}")
                }
                if (missing.isEmpty()) {
                    remember(context, credentials.accountName, known)
                    LauncherLog.log("Achievements: Steam already has all ${known.size} (${schema.unlocked.size} unlocked on Steam)")
                    return Outcome.UpToDate(known.size, schema.unlocked.size)
                }

                val blocks = schema.currentBlocks()
                val changed = sortedSetOf<Int>()
                for (name in missing) {
                    val (block, bit) = schema.location.getValue(name)
                    blocks[block] = (blocks[block] ?: 0) or (1 shl bit)
                    changed.add(block)
                }
                LauncherLog.log("Achievements: sending ${missing.size} to Steam: ${missing.joinToString()}")
                val reply = steam.store(steamId, stats.crcStats, changed.associateWith { blocks.getValue(it) })
                val result = EResult.from(reply.eresult)

                if (result == EResult.OK && !reply.statsOutOfDate && reply.statsFailedValidationCount == 0) {
                    // Trust what Steam reads back, not the reply alone.
                    val after = Schema(steam.fetch(steamId))
                    val landed = missing.filter { it in after.unlocked }
                    remember(context, credentials.accountName, known.filter { it in after.unlocked })
                    if (landed.size != missing.size) {
                        throw IllegalStateException(
                            "Steam accepted the update but does not show: ${(missing - landed.toSet()).joinToString()}"
                        )
                    }
                    LauncherLog.log("Achievements: Steam confirmed ${landed.size}")
                    return Outcome.Sent(landed)
                }
                for (f in reply.statsFailedValidationList) {
                    LauncherLog.log("Achievements: Steam rejected stat ${f.statId} (kept ${f.revertedStatValue})")
                }
                if (!reply.statsOutOfDate || attempt == 2) {
                    throw IllegalStateException("Steam did not accept the update: $result")
                }
                LauncherLog.log("Achievements: Steam stats changed meanwhile; reading again")
            }
        }
        throw IllegalStateException("unreachable")
    }

    /** What the stats reply says: where each achievement lives, and which are set. */
    private class Schema(private val stats: UserStatsCallback) {
        val location = HashMap<String, Pair<Int, Int>>()
        val unlocked = HashSet<String>()

        // Straight from the schema, not getExpandedAchievements(): that walks
        // only the blocks the account already has unlocks in, so for an
        // account with none on Steam it lists nothing at all. The schema is
        //   stats/<statId>/bits/<bit>/name
        // and an achievement is set if its block's unlock time for that bit
        // is non-zero, or its stat value has the bit.
        init {
            val unlockTimes = stats.achievementBlocks.associate { it.achievementId to it.unlockTime }
            val values = stats.stats.associate { it.statId to it.statValue }
            for (stat in stats.schemaKeyValues["stats"].children) {
                val block = stat.name?.toIntOrNull() ?: continue
                if (block <= 0) continue
                for (b in stat["bits"].children) {
                    val name = b["name"].asString()?.takeIf { it.isNotBlank() } ?: continue
                    // Silksong's schema gives the bit only as the entry's
                    // key; a "bit" field, where present, says the same.
                    val bit = b["bit"].asInteger(-1).takeIf { it >= 0 } ?: b.name?.toIntOrNull() ?: continue
                    if (bit !in 0..31) continue
                    location[name] = block to bit
                    val time = unlockTimes[block]?.getOrNull(bit) ?: 0
                    if (time != 0 || ((values[block] ?: 0) shr bit) and 1 == 1) unlocked.add(name)
                }
            }
        }

        /** Each achievement block's current value, from its stat and its unlock times. */
        fun currentBlocks(): MutableMap<Int, Int> {
            val out = HashMap<Int, Int>()
            for (b in stats.achievementBlocks) {
                var mask = 0
                b.unlockTime.take(32).forEachIndexed { i, t -> if (t != 0) mask = mask or (1 shl i) }
                out[b.achievementId] = mask
            }
            for (s in stats.stats) out[s.statId]?.let { out[s.statId] = it or s.statValue }
            return out
        }
    }

    /**
     * Sends the two stats messages and waits for their replies. A handler so
     * that the replies, which arrive on JavaSteam's network thread like any
     * other message, can be picked out of the stream.
     */
    private class StatsHandler : ClientMsgHandler() {
        private val waitingStats = AtomicReference<CompletableFuture<UserStatsCallback>?>(null)
        private val waiting = AtomicReference<CompletableFuture<CMsgClientStoreUserStatsResponse>?>(null)

        override fun handleMsg(packetMsg: IPacketMsg) {
            when (packetMsg.msgType) {
                EMsg.ClientGetUserStatsResponse ->
                    waitingStats.getAndSet(null)?.complete(UserStatsCallback(packetMsg))
                EMsg.ClientStoreUserStatsResponse -> {
                    val msg = ClientMsgProtobuf<CMsgClientStoreUserStatsResponse.Builder>(
                        CMsgClientStoreUserStatsResponse::class.java, packetMsg,
                    )
                    waiting.getAndSet(null)?.complete(msg.body.build())
                }
                else -> Unit
            }
        }

        /**
         * The account's stats, with the schema. Not SteamUserStats.getUserStats:
         * that leaves schema_local_version unset, and Steam then sends no
         * schema -- so no achievement names, and nothing would ever match.
         * -1 asks for it whatever we have (we keep none).
         */
        fun fetch(steamId: SteamID): UserStatsCallback {
            val reply = CompletableFuture<UserStatsCallback>()
            waitingStats.set(reply)
            val msg = ClientMsgProtobuf<CMsgClientGetUserStats.Builder>(
                CMsgClientGetUserStats::class.java, EMsg.ClientGetUserStats,
            )
            msg.sourceJobID = client.getNextJobID()
            msg.body
                .setGameId(APP_ID.toLong())
                .setSteamIdForUser(steamId.convertToUInt64())
                .setSchemaLocalVersion(-1)
                .setCrcStats(0)
            client.send(msg)
            val cb = try {
                reply.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } finally {
                waitingStats.compareAndSet(reply, null)
            }
            if (cb.result != EResult.OK) throw IllegalStateException("reading Steam stats failed: ${cb.result}")
            return cb
        }

        fun store(steamId: SteamID, crcStats: Int, blocks: Map<Int, Int>): CMsgClientStoreUserStatsResponse {
            val reply = CompletableFuture<CMsgClientStoreUserStatsResponse>()
            waiting.set(reply)
            val msg = ClientMsgProtobuf<CMsgClientStoreUserStats2.Builder>(
                CMsgClientStoreUserStats2::class.java, EMsg.ClientStoreUserStats2,
            )
            msg.sourceJobID = client.getNextJobID()
            msg.body
                .setGameId(APP_ID.toLong())
                .setSettorSteamId(steamId.convertToUInt64())
                .setSetteeSteamId(steamId.convertToUInt64())
                .setCrcStats(crcStats)
                .setExplicitReset(false)
            for ((block, value) in blocks) {
                msg.body.addStats(CMsgClientStoreUserStats2.Stats.newBuilder().setStatId(block).setStatValue(value))
            }
            client.send(msg)
            return try {
                reply.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } finally {
                waiting.compareAndSet(reply, null)
            }
        }
    }

    // ── what Steam has confirmed, per account ──────────────────────────

    private fun key(accountName: String) = "confirmed_" + accountName.lowercase()

    private fun confirmed(context: Context, accountName: String): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(key(accountName), null).orEmpty()

    private fun remember(context: Context, accountName: String, names: Collection<String>) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val merged = HashSet(prefs.getStringSet(key(accountName), null).orEmpty()).apply { addAll(names) }
        prefs.edit().putStringSet(key(accountName), merged).apply()
    }
}
