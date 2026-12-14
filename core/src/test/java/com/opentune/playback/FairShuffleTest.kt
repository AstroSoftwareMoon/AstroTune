package com.opentune.playback

import com.opentune.data.history.PlayRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class FairShuffleTest {
    private val now = 1_800_000_000_000L
    private val day = 24L * 60 * 60 * 1000

    @Test fun lastPlayedKeepsTheNewestListen() {
        val records = listOf(PlayRecord("a", "A", "x", playedAt = now), PlayRecord("a", "A", "x", playedAt = now - 5 * day), PlayRecord("b", "B", "x", playedAt = now - day))
        assertEquals(mapOf("a" to now, "b" to now - day), FairShuffle.lastPlayed(records))
    }

    @Test fun everySongIsKeptOnce() {
        val ids = (1..200).map { "s$it" }
        val out = FairShuffle.order(ids, { it }, mapOf("s1" to now), now, Random(7))
        assertEquals(ids.toSet(), out.toSet())
        assertEquals(ids.size, out.size)
    }

    /** Over many shuffles, songs not heard lately come early far more often than ones heard today. */
    @Test fun unheardSongsComeFirstMoreOften() {
        val heard = (1..50).map { "h$it" }
        val fresh = (1..50).map { "f$it" }
        val last = heard.associateWith { now - 60_000L }
        val random = Random(42)
        var freshInFirstTen = 0
        repeat(200) {
            freshInFirstTen += FairShuffle.order(heard + fresh, { it }, last, now, random).take(10).count { it.startsWith("f") }
        }
        // A plain shuffle would give about half (1000 of 2000).
        assertTrue("fresh in first ten: $freshInFirstTen", freshInFirstTen > 1700)
    }

    @Test fun itIsStillRandom() {
        val ids = (1..30).map { "s$it" }
        val a = FairShuffle.order(ids, { it }, emptyMap(), now, Random(1))
        val b = FairShuffle.order(ids, { it }, emptyMap(), now, Random(2))
        assertTrue(a != b)
    }
}
