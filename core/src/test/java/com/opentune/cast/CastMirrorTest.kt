package com.opentune.cast

import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.test.core.app.ApplicationProvider
import com.opentune.playback.CastMirror
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The phone's queue on a speaker: what's checked is what the speaker sounded,
 * song by song and from where to where.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class CastMirrorTest {
    private val length = 60_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val phone = Phone()
    private val speaker = Speaker()
    private val missing = HashSet<String>()
    private var lookupMs = 150L
    private val looked = HashSet<String>()
    private var gone = false
    private val mirror: CastMirror = CastMirror(
        ApplicationProvider.getApplicationContext(), phone.player, scope,
        casting = { phone.pauseAtEnd = it },
        awake = {},
        gone = { gone = true; detach() },
        forget = {},
        lookup = { item, _ ->
            if (looked.add(item.mediaId)) delay(lookupMs)
            if (item.mediaId in missing) null else CastMedia(item.mediaId, "http://x/${item.mediaId}", "audio/mp4", item.mediaId, "A", null, null, length)
        },
    )

    private fun detach() = mirror.detach()
    private fun now() = SystemClock.elapsedRealtime()

    @After fun end() = scope.cancel()

    /** The phone's player, with ExoPlayer's habits: it stops at a song's end when told to, and tells of what a listener does only after it returns. */
    private inner class Phone {
        val ids = mutableListOf("s1", "s2", "s3", "s4", "s5")
        var copy = length
        var index = 0
        var on = false
        var failed = false
        var pauseAtEnd = false
        private var base = 0L
        private var since = now()
        private val listeners = LinkedHashSet<Player.Listener>()
        private val events = ArrayDeque<(Player.Listener) -> Unit>()
        private var telling = false

        val song get() = ids[index]
        fun position() = minOf(copy, if (on && !failed) base + now() - since else base)
        private fun place(at: Long) { base = at; since = now() }
        private fun tell() {
            if (telling) return
            telling = true
            while (events.isNotEmpty()) events.removeFirst().let { e -> listeners.toList().forEach(e) }
            telling = false
        }

        fun go(to: Int, at: Long) {
            val changed = to != index
            val from = info(index, position())
            index = to
            place(at)
            events += { it.onPositionDiscontinuity(from, info(to, at), Player.DISCONTINUITY_REASON_SEEK) }
            if (changed) events += { it.onMediaItemTransition(item(to), Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) }
            tell()
        }

        fun set(playing: Boolean, reason: Int = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
            if (on == playing) return
            val at = position()
            on = playing
            place(at)
            events += { it.onPlayWhenReadyChanged(playing, reason) }
            // Played on from a song's end, it goes to the next.
            if (playing && at >= copy && index < ids.lastIndex) {
                index++
                place(0)
                events += { it.onMediaItemTransition(item(index), Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) }
            }
            tell()
        }

        fun step() {
            if (!on || failed || position() < copy) return
            check(pauseAtEnd) { "the phone went on by itself" }
            set(false, Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM)
        }

        fun next() = go(index + 1, 0)
        fun item(i: Int): MediaItem = MediaItem.Builder().setMediaId(ids[i]).setMediaMetadata(MediaMetadata.Builder().setTitle(ids[i]).setDurationMs(length).build()).build()
        private fun info(i: Int, at: Long) = Player.PositionInfo(null, i, null, null, i, at, at, C.INDEX_UNSET, C.INDEX_UNSET)

        private val timeline = object : Timeline() {
            override fun getWindowCount() = ids.size
            override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long) = window
            override fun getPeriodCount() = ids.size
            override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean) = period
            override fun getIndexOfPeriod(uid: Any) = C.INDEX_UNSET
            override fun getUidOfPeriod(periodIndex: Int): Any = periodIndex
        }

        val player: Player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { self, method, args ->
            when (method.name) {
                "addListener" -> { listeners += args[0] as Player.Listener; null }
                "removeListener" -> { listeners -= args[0] as Player.Listener; null }
                "getCurrentMediaItem" -> item(index)
                "getCurrentPosition" -> position()
                "getPlayWhenReady" -> on
                "getPlaybackState" -> if (failed) Player.STATE_IDLE else Player.STATE_READY
                "getMediaItemCount" -> ids.size
                "getMediaItemAt" -> item(args[0] as Int)
                "getCurrentMediaItemIndex" -> index
                "getNextMediaItemIndex" -> if (index < ids.lastIndex) index + 1 else C.INDEX_UNSET
                "getPreviousMediaItemIndex" -> if (index > 0) index - 1 else C.INDEX_UNSET
                "hasNextMediaItem" -> index < ids.lastIndex
                "seekTo" -> { if (args.size == 1) go(index, args[0] as Long) else go(args[0] as Int, args[1] as Long); null }
                "seekToNextMediaItem" -> { if (index < ids.lastIndex) next(); null }
                "play" -> { set(true); null }
                "pause" -> { set(false); null }
                "prepare" -> { failed = false; place(base); null }
                "getDuration" -> copy
                "getCurrentTimeline" -> timeline
                "getShuffleModeEnabled" -> false
                "getRepeatMode" -> Player.REPEAT_MODE_OFF
                "getMediaMetadata" -> item(index).mediaMetadata
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args[0]
                "toString" -> "Phone"
                else -> error("not expected: ${method.name}")
            }
        } as Player
    }

    /** What the speaker sounded of a song. */
    private class Heard(val song: String, val from: Long, var to: Long)

    private inner class Speaker : Receiver {
        override val name = "Despacho"
        private val said = MutableStateFlow(RemoteStatus())
        override val status: StateFlow<RemoteStatus> = said
        val heard = ArrayList<Heard>()
        val loads = ArrayList<String>()
        var song: String? = null
        var state = RemoteState.IDLE
        /** Where a song fails or is cut off, once. */
        var errorAt = -1L
        var cutAt = -1L
        /** Loads that come to nothing, without a word. */
        var lost = 0
        private var at = 0L
        private var next = emptyList<String>()
        private var previous: String? = null
        private var starting: Job? = null
        private var steps = 0

        private fun say() { said.value = RemoteStatus(state, at, now(), 0.5f, song, durationMs = length) }

        fun step() {
            if (state == RemoteState.PLAYING) {
                at += STEP
                heard.lastOrNull()?.takeIf { it.song == song && it.to == at - STEP }?.let { it.to = at } ?: run { heard += Heard(song!!, at - STEP, at) }
                if (errorAt in 0..at) { errorAt = -1; state = RemoteState.ERROR; say(); return }
                if (at >= length || cutAt in 0..at) {
                    cutAt = -1
                    state = RemoteState.FINISHED
                    say()
                    next.firstOrNull()?.let { move(it, next.drop(1)) }
                    return
                }
            }
            if (++steps % 10 == 0 && state != RemoteState.IDLE && state != RemoteState.FINISHED) say()
        }

        private suspend fun start(id: String, from: Long, play: Boolean) {
            previous = song
            song = id
            at = from
            state = RemoteState.BUFFERING
            say()
            delay(800)
            state = if (play) RemoteState.PLAYING else RemoteState.PAUSED
            say()
        }

        private fun move(to: String, after: List<String>) {
            next = after
            starting?.cancel()
            starting = scope.launch { delay(200); start(to, 0, true) }
        }

        /** "Hey Google, next song", and the one before. */
        fun skip() = move(next.first(), next.drop(1))
        fun back() = move(previous!!, emptyList())

        fun leave() { said.value = said.value.copy(state = RemoteState.GONE, at = now()) }

        override suspend fun load(media: CastMedia, positionMs: Long, play: Boolean) {
            loads += media.id
            said.value = RemoteStatus(RemoteState.LOADING, positionMs, now(), 0.5f, media.id)
            if (lost > 0) { lost--; return }
            starting?.cancel()
            next = emptyList()
            starting = scope.launch { start(media.id, positionMs, play) }
            starting?.join()
        }

        override suspend fun setNeighbours(previous: CastMedia?, next: List<CastMedia>): Boolean {
            this.previous = previous?.id
            this.next = next.map { it.id }
            return true
        }

        override suspend fun play() { if (state == RemoteState.PAUSED) { state = RemoteState.PLAYING; say() } }
        override suspend fun pause() { if (state == RemoteState.PLAYING || state == RemoteState.BUFFERING) { state = RemoteState.PAUSED; say() } }
        override suspend fun seek(positionMs: Long) { at = positionMs; say() }
        override suspend fun setVolume(level: Float) = Unit
        override fun close() = Unit
    }

    private fun pass(ms: Long) = repeat((ms / STEP).toInt()) {
        shadowOf(Looper.getMainLooper()).idleFor(STEP, TimeUnit.MILLISECONDS)
        phone.step()
        speaker.step()
    }

    private fun start() {
        phone.set(true)
        mirror.attach(speaker)
        pass(2_000)
        assertEquals("s1", speaker.song)
        assertEquals(RemoteState.PLAYING, speaker.state)
    }

    private fun assertTogether(song: String) {
        assertEquals(song, phone.song)
        assertEquals(song, speaker.song)
        assertEquals(RemoteState.PLAYING, speaker.state)
        assertTrue(phone.on)
    }

    private fun assertWhole(vararg songs: String) {
        assertEquals(songs.toList(), speaker.heard.map { it.song })
        speaker.heard.dropLast(1).forEach { assertEquals(it.song, 0L to length, it.from to it.to) }
    }

    @Test fun songsPlayWholeOneAfterAnother() {
        start()
        pass(140_000)
        assertWhole("s1", "s2", "s3")
        assertTogether("s3")
        assertEquals(listOf("s1"), speaker.loads)
    }

    @Test fun aShorterCopyOnThePhoneCutsNothing() {
        phone.copy = 50_000
        start()
        pass(140_000)
        assertWhole("s1", "s2", "s3")
    }

    @Test fun thePhonesOwnStreamFailingCutsNothing() {
        start()
        pass(10_000)
        phone.failed = true
        assertTrue(mirror.phoneFailed())
        pass(60_000)
        assertWhole("s1", "s2")
        assertTogether("s2")
    }

    @Test fun aSkipIsHeardAtOnceHoweverSlowTheNextSongsAre() {
        start()
        pass(10_000)
        looked.clear()
        lookupMs = 5_000
        phone.next()
        pass(1_000)
        // The old song stops straight away…
        assertFalse(speaker.state == RemoteState.PLAYING)
        pass(5_500)
        // …and only the new one's own look-up is waited for, not its neighbours'.
        assertTogether("s2")
    }

    @Test fun aSkipThatGetsLostIsSentAgain() {
        start()
        pass(10_000)
        speaker.lost = 1
        phone.next()
        pass(20_000)
        assertTogether("s2")
        assertEquals(listOf("s1", "s2", "s2"), speaker.loads)
    }

    @Test fun skippingThroughSeveralEndsOnTheLast() {
        start()
        pass(5_000)
        repeat(3) { phone.next(); pass(200) }
        pass(3_000)
        assertTogether("s4")
    }

    @Test fun aSongCutOffOrFailingHalfWayIsTakenUpThere() {
        speaker.cutAt = 25_000
        start()
        pass(35_000)
        speaker.errorAt = 40_000
        pass(50_000)
        assertEquals(listOf("s1", "s1", "s1", "s2"), speaker.heard.map { it.song })
        assertTrue(speaker.heard[1].from in 23_000..25_000)
        assertTrue(speaker.heard[2].from in 38_000..40_000)
        assertEquals(length, speaker.heard[2].to)
        assertTogether("s2")
    }

    @Test fun aSongThatCantBeHadIsPassedOver() {
        missing += "s2"
        start()
        pass(80_000)
        assertWhole("s1", "s3")
        assertTogether("s3")
    }

    @Test fun thePhoneFollowsTheSpeakersOwnControls() {
        start()
        pass(10_000)
        speaker.skip()
        pass(4_000)
        assertTogether("s2")
        speaker.back()
        pass(4_000)
        assertTogether("s1")
        assertEquals(listOf("s1"), speaker.loads)
        scope.launch { speaker.pause() }
        pass(4_000)
        assertFalse(phone.on)
        assertFalse(mirror.playing.value)
    }

    @Test fun pausedWhileASongLoadsItStaysPaused() {
        start()
        pass(10_000)
        looked.clear()
        lookupMs = 3_000
        phone.next()
        pass(1_000)
        assertTrue(Cast.holding.value)
        assertTrue(Cast.pauseWhileHolding())
        pass(8_000)
        assertFalse(speaker.state == RemoteState.PLAYING)
        assertFalse(Cast.holding.value)
        phone.set(true)
        pass(3_000)
        assertTogether("s2")
    }

    @Test fun endingItThePhoneGoesOnFromThereAndLosingItThePhonePauses() {
        start()
        pass(20_000)
        mirror.detach()
        pass(200)
        assertTrue(phone.on)
        assertTrue(phone.position() in 19_000..23_000)
        mirror.attach(speaker)
        pass(5_000)
        speaker.leave()
        pass(200)
        assertTrue(gone)
        assertFalse(phone.on)
    }

    private companion object {
        const val STEP = 100L
    }
}
