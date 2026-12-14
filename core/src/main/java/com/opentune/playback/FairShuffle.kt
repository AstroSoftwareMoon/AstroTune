package com.opentune.playback

import com.opentune.data.history.PlayRecord
import kotlin.math.pow
import kotlin.random.Random

/**
 * Shuffle that remembers. A plain shuffle is fair to each play but not across them: every time,
 * any song is as likely to come first, so the same favourites keep turning up early while much
 * of a long playlist never gets reached. Here each song still lands at random, but the longer
 * since it was last heard (or if it never was) the likelier it is to come early, and what played
 * today tends to wait for the end.
 */
object FairShuffle {
    private const val DAY_MS = 24L * 60 * 60 * 1000

    /** When each song was last heard, by id, from the history (newest first). */
    fun lastPlayed(records: List<PlayRecord>): Map<String, Long> {
        val out = HashMap<String, Long>(records.size)
        for (r in records) out.putIfAbsent(r.videoId, r.playedAt)
        return out
    }

    /**
     * How strongly [id] is pulled to the front: from 0.2 for a song heard within the hour to 4
     * for one not heard in four weeks or never, rising with the days in between.
     */
    fun weight(id: String, lastPlayed: Map<String, Long>, nowMs: Long): Double {
        val at = lastPlayed[id] ?: return MAX_WEIGHT
        val days = (nowMs - at).coerceAtLeast(0L).toDouble() / DAY_MS
        return (MIN_WEIGHT + days / 7.0).coerceIn(MIN_WEIGHT, MAX_WEIGHT)
    }

    /** [items] in a weighted random order (Efraimidis–Spirakis: each gets u^(1/w), highest first). */
    fun <T> order(items: List<T>, id: (T) -> String, lastPlayed: Map<String, Long>, nowMs: Long, random: Random = Random.Default): List<T> =
        items.map { item ->
            val w = weight(id(item), lastPlayed, nowMs)
            val u = random.nextDouble().coerceAtLeast(1e-12)
            item to u.pow(1.0 / w)
        }.sortedByDescending { it.second }.map { it.first }

    private const val MIN_WEIGHT = 0.2
    private const val MAX_WEIGHT = 4.0
}
