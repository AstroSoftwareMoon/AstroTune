package com.opentune.playback

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import com.opentune.cast.Cast
import com.opentune.cast.CastMedia
import com.opentune.cast.Receiver
import com.opentune.cast.RemoteState
import com.opentune.cast.RemoteStatus
import com.opentune.data.DebugLog as Log
import com.opentune.i18n.Tr
import com.opentune.playback.dsp.DspAudioProcessor
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Plays the phone's queue on a cast device. The phone's player goes on running
 * the queue, silenced, so autoplay, the notification and every button work as
 * they do without casting. Two rules keep the two of them on the same song:
 *
 *  - which song plays is the phone's to say. A skip goes to the device at once,
 *    and a device that isn't on the phone's song after a while is told again
 *    ([tick]), rather than the phone showing one song while another sounds;
 *  - how far along it is, and when it's over, is the device's. The phone waits
 *    for it ([holding]), never moves on before it, and never cuts it short
 *    because its own copy of the song is shorter or failed.
 *
 * The device also holds the next songs in a queue of its own, for its buttons
 * and "Hey Google, next song"; when it moves along it, the phone follows.
 */
class CastMirror(
    private val context: Context,
    private val player: Player,
    private val scope: CoroutineScope,
    /** Told as casting starts and ends, for what the phone's player does differently meanwhile. */
    private val casting: (Boolean) -> Unit = {},
    /** The sleep timer is set to the end of this song. */
    private val stopAtEnd: () -> Boolean = { false },
    private val awake: (Boolean) -> Unit = { Cast.keepAwake(context, it) },
    private val gone: (Receiver) -> Unit = { Cast.lost(it) },
    private val forget: (String) -> Unit = { Cast.forget(it) },
    private val lookup: suspend (MediaItem, Receiver) -> CastMedia? = { item, r -> Cast.mediaFor(context, item, r) },
) : Player.Listener {

    /** How far the phone's song has got on its way to the device. */
    private enum class Stage {
        /** Nothing on the device. */
        NONE,
        /** Its stream is being looked up; whatever the device says is about the song before. */
        LOOKUP,
        /** The device has been told to play it. */
        SENT,
        /** The device has said it's on it. */
        ON,
    }

    private var receiver: Receiver? = null
    private var statusJob: Job? = null
    private var tickJob: Job? = null
    private var loadJob: Job? = null
    private var aroundJob: Job? = null
    private var phoneJob: Job? = null

    private var stage = Stage.NONE
    /** The song meant to be on the device, by queue id. */
    private var loadedId: String? = null
    /** Where the song being loaded starts. */
    private var startAt = 0L
    /** When a song was last started towards the device. */
    private var loadedAt = 0L
    /** A seek made while the device was still taking the song in. */
    private var seekLater: Long? = null
    /** When the song went to the device; reports from before are about something else. */
    private var sentAt = 0L
    /** When a command last went to the device; its reports lag behind for a moment after. */
    private var commandAt = 0L

    private val _playing = MutableStateFlow(false)
    /** Whether the music is meant to be playing, whatever the phone's silent player is doing. */
    val playing: StateFlow<Boolean> = _playing
    private var want: Boolean
        get() = _playing.value
        set(value) {
            if (_playing.value == value) return
            _playing.value = value
            awake(value)
        }

    /** The phone's player is standing still for the device, not because anyone paused it. */
    private var holding = false
        set(value) {
            field = value
            Cast.holding.value = value
        }
    /** Set while the phone is changed to match the device, so the change isn't sent back. */
    private var following = false
    /** The phone's own copy got to its end; the device's hasn't said so yet. */
    private var phoneAtEnd = false
    private var nudgedAt = 0L

    /** The furthest the device has said it is in this song. */
    private var lastPosition = 0L
    private var positionSeen = false
    private var tickPosition = -1L
    /** Since when the device hasn't been playing what it should, 0 when it is. */
    private var badSince = 0L
    /** When the device said the song was over, 0 when it hasn't. */
    private var endedAt = 0L
    /** The queue ran out while playing; more songs added to it carry on. */
    private var ranOut = false

    private var retriesFor: String? = null
    private var retries = 0
    private var retryPosition = 0L
    private var failuresInRow = 0
    private var phoneFailures = 0

    /** What the device's own queue holds either side of the song. */
    private var deviceNext: List<String> = emptyList()
    private var devicePrevious: String? = null
    /** Set when the device dropped the session on its own, so the phone pauses instead of playing aloud. */
    private var lost = false

    val active: Boolean get() = receiver != null

    /** The device's own volume, 0 to 1, when it has said. */
    val remoteVolume: Float? get() = receiver?.status?.value?.volume

    /** Sets the device's volume (the phone's volume keys follow it while casting). */
    fun setVolume(level: Float) {
        val r = receiver ?: return
        scope.launch { runCatching { r.setVolume(level.coerceIn(0f, 1f)) } }
    }

    // ---- Starting and ending ---------------------------------------------------

    fun attach(r: Receiver) {
        if (receiver === r) return
        val carryOn = want || player.playWhenReady
        detach(resume = false)
        receiver = r
        changePending = false
        DspAudioProcessor.silenced = true
        casting(true)
        Cast.pauseHeld = ::stopPlaying
        player.addListener(this)
        want = carryOn
        failuresInRow = 0
        player.currentMediaItem?.let { load(it, player.currentPosition) }
        statusJob = scope.launch { r.status.collect(::onRemote) }
        tickJob = scope.launch {
            while (isActive) {
                delay(TICK_MS)
                tick()
            }
        }
    }

    /** Stops mirroring; with [resume], the phone picks up where the device was. */
    fun detach(resume: Boolean = true) {
        val r = receiver ?: return
        val last = r.status.value
        listOf(statusJob, tickJob, loadJob, aroundJob, phoneJob).forEach { it?.cancel() }
        player.removeListener(this)
        receiver = null
        Cast.pauseHeld = null
        val carryOn = want
        want = false
        holding = false
        stage = Stage.NONE
        loadedId = null
        deviceNext = emptyList()
        devicePrevious = null
        phoneAtEnd = false
        ranOut = false
        casting(false)
        if (resume && last.mediaId != null && last.mediaId == player.currentMediaItem?.mediaId && last.positionKnown &&
            last.state in listOf(RemoteState.PLAYING, RemoteState.PAUSED, RemoteState.BUFFERING, RemoteState.GONE)
        ) player.seekTo(last.positionNow())
        if (lost) {
            // The speaker went away by itself (stopped from it, or out of reach): the phone takes
            // the place it had but stays paused, rather than suddenly playing aloud, or playing
            // along with a speaker that may still be finishing the song.
            lost = false
            player.pause()
            DspAudioProcessor.silenced = false
            return
        }
        DspAudioProcessor.silenced = false
        if (carryOn && resume) run()
    }

    // ---- What the phone does ---------------------------------------------------

    /**
     * Does [block] once the player is done telling its listeners: pausing or seeking it from
     * inside one of its own callbacks is only reported after the callback returns, when it can
     * no longer be told from something the listener did.
     */
    private fun later(block: () -> Unit) {
        val r = receiver ?: return
        scope.launch(Dispatchers.Main) { if (receiver === r) block() }
    }

    private inline fun follow(block: () -> Unit) {
        val was = following
        following = true
        try { block() } finally { following = was }
    }

    private var changePending = false

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (following || mediaItem == null) return
        val replaced = reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED
        // Several skips in a row are one change: only where they ended up counts.
        if (changePending) return
        changePending = true
        later {
            changePending = false
            songChanged(replaced)
        }
        if (receiver == null) changePending = false
    }

    private fun songChanged(replaced: Boolean) {
        val item = player.currentMediaItem ?: return
        if (replaced && item.mediaId == loadedId && stage != Stage.NONE) {
            // The queue changed around the song, or its entry did; it's still the one playing,
            // unless it was started over.
            val s = receiver?.status?.value ?: return
            if (stage == Stage.ON && s.positionKnown && s.positionNow() - player.currentPosition > RESTART_MS) userSeeks(player.currentPosition)
            arrangeQueue()
            return
        }
        load(item, player.currentPosition)
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (following) return
        if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
            // Known at once: played on from here, the phone would go to the next song.
            phoneAtEnd = true
            later { if (want) holding = true }
        } else later { userWants(playWhenReady) }
    }

    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (following || reason != Player.DISCONTINUITY_REASON_SEEK) return
        if (newPosition.mediaItemIndex != oldPosition.mediaItemIndex) return // a new song, loaded by onMediaItemTransition
        val to = newPosition.positionMs
        later { userSeeks(to) }
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) later(::queueChanged)
    }

    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) = later(::queueChanged)

    override fun onRepeatModeChanged(repeatMode: Int) = later(::queueChanged)

    /** The songs to come changed (an edit, shuffle, repeat, the sleep timer): the device's own queue follows. */
    fun queueChanged() {
        if (receiver == null) return
        if (ranOut && player.hasNextMediaItem()) {
            ranOut = false
            want = true
            player.seekToNextMediaItem()
            return
        }
        arrangeQueue()
    }

    private fun userWants(play: Boolean) {
        val r = receiver ?: return
        want = play
        holding = false
        badSince = 0
        ranOut = false
        if (!play) {
            endedAt = 0
            if (stage == Stage.ON || stage == Stage.SENT) send { pause() }
            return
        }
        val item = player.currentMediaItem ?: return
        when {
            stage == Stage.LOOKUP -> hold()
            stage == Stage.SENT -> { hold(); send { play() } }
            stage == Stage.NONE || loadedId != item.mediaId || r.status.value.state in OVER -> {
                val length = songLength()
                val at = player.currentPosition
                load(item, if (length > 0 && at > length - END_SLACK_MS) 0L else at)
            }
            else -> send { play() }
        }
    }

    private fun userSeeks(to: Long) {
        val r = receiver ?: return
        phoneAtEnd = false
        endedAt = 0
        when (stage) {
            Stage.NONE -> Unit
            Stage.LOOKUP -> startAt = to
            Stage.SENT -> seekLater = to
            Stage.ON -> if (r.status.value.state in OVER) player.currentMediaItem?.let { load(it, to) } else {
                lastPosition = to
                send { seek(to) }
            }
        }
    }

    /** Pauses for good, also while the phone's player is only standing still and has no pause of its own to give. */
    fun stopPlaying() {
        if (receiver == null) return
        follow { if (player.playWhenReady) player.pause() }
        userWants(false)
    }

    /**
     * The phone's own copy of the song failed. Nobody hears it, so it costs nothing: it's opened
     * again where the device is, less and less often, and the song is never skipped for it.
     * True while casting, when that was all there was to do.
     */
    fun phoneFailed(): Boolean {
        val r = receiver ?: return false
        if (phoneJob?.isActive == true) return true
        val id = player.currentMediaItem?.mediaId
        phoneJob = scope.launch {
            delay((1_000L shl phoneFailures.coerceAtMost(5)))
            phoneFailures++
            if (receiver !== r || player.currentMediaItem?.mediaId != id || player.playbackState != Player.STATE_IDLE) return@launch
            follow {
                r.status.value.takeIf { it.mediaId == id && it.positionKnown }?.let { player.seekTo(it.positionNow()) }
                player.prepare()
            }
        }
        return true
    }

    // ---- What goes to the device -------------------------------------------------

    private fun load(item: MediaItem, positionMs: Long, waitMs: Long = 0L) {
        val r = receiver ?: return
        loadJob?.cancel()
        aroundJob?.cancel()
        phoneJob?.cancel()
        if (loadedId != item.mediaId) phoneFailures = 0
        loadedId = item.mediaId
        stage = Stage.LOOKUP
        startAt = positionMs.coerceAtLeast(0L)
        seekLater = null
        lastPosition = startAt
        positionSeen = false
        tickPosition = -1
        endedAt = 0
        badSince = 0
        phoneAtEnd = false
        ranOut = false
        deviceNext = emptyList()
        devicePrevious = null
        hold()
        loadJob = scope.launch {
            // The song before doesn't play on while this one's stream is looked up.
            val hush = launch { delay(HUSH_MS); runCatching { r.pause() } }
            // Skipping through several songs, only the one stopped at goes to the device.
            val quick = SystemClock.elapsedRealtime() - loadedAt < QUICK_MS
            loadedAt = SystemClock.elapsedRealtime()
            val media = try {
                delay(if (quick) maxOf(waitMs, QUICK_WAIT_MS) else waitMs)
                withTimeoutOrNull(LOOKUP_MS) { lookup(item, r) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            } finally {
                hush.cancel()
            }
            if (media == null) {
                Log.w(TAG, "nothing to send for ${item.mediaId}")
                later { if (loadedId == item.mediaId && stage == Stage.LOOKUP) failed() }
                return@launch
            }
            sentAt = SystemClock.elapsedRealtime()
            commandAt = sentAt
            stage = Stage.SENT
            try {
                r.load(media, startAt, want)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "${r.name} wouldn't load ${item.mediaId}", e)
                later { if (loadedId == item.mediaId && stage == Stage.SENT) failed() }
            }
        }
    }

    private fun send(block: suspend Receiver.() -> Unit) {
        val r = receiver ?: return
        commandAt = SystemClock.elapsedRealtime()
        scope.launch { runCatching { r.block() } }
    }

    /**
     * Gives the device the songs either side of the one playing, once it is playing: a skip
     * used to wait for all of their streams to be looked up first, with the old song sounding
     * on meanwhile. Changes in quick succession are made once.
     */
    private fun arrangeQueue() {
        val r = receiver ?: return
        if (stage != Stage.ON) return
        aroundJob?.cancel()
        aroundJob = scope.launch {
            delay(ARRANGE_MS)
            val here = loadedId
            val before = previousItem()
            // Repeating one song, or stopping after it, the device mustn't go on by itself.
            val after = if (player.repeatMode == Player.REPEAT_MODE_ONE || stopAtEnd()) emptyList() else upcoming(AHEAD)
            if (after.map { it.mediaId } == deviceNext && before?.mediaId == devicePrevious) return@launch
            val next = ArrayList<CastMedia>(after.size)
            for (item in after) next += runCatching { lookup(item, r) }.getOrNull() ?: break
            val previous = before?.let { runCatching { lookup(it, r) }.getOrNull() }
            if (stage != Stage.ON || loadedId != here || !isActive) return@launch
            deviceNext = emptyList()
            devicePrevious = null
            val taken = runCatching { r.setNeighbours(previous, next) }.getOrDefault(false)
            if (taken && loadedId == here && isActive) {
                deviceNext = next.map { it.id }
                devicePrevious = previous?.id
            }
        }
    }

    private fun previousItem(): MediaItem? {
        val i = player.previousMediaItemIndex
        return if (i == C.INDEX_UNSET) null else player.getMediaItemAt(i)
    }

    /** The next [n] songs the phone will play, in order. */
    private fun upcoming(n: Int): List<MediaItem> {
        val timeline = player.currentTimeline
        if (timeline.isEmpty) return emptyList()
        val out = ArrayList<MediaItem>(n)
        var i = player.currentMediaItemIndex
        repeat(n) {
            i = timeline.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
            if (i == C.INDEX_UNSET) return out
            out += player.getMediaItemAt(i)
        }
        return out
    }

    /** Where [id] is in the phone's queue, nearest first. */
    private fun indexOf(id: String): Int? {
        val next = player.nextMediaItemIndex
        if (next != C.INDEX_UNSET && player.getMediaItemAt(next).mediaId == id) return next
        val previous = player.previousMediaItemIndex
        if (previous != C.INDEX_UNSET && player.getMediaItemAt(previous).mediaId == id) return previous
        return (0 until player.mediaItemCount).firstOrNull { player.getMediaItemAt(it).mediaId == id }
    }

    // ---- What the device says ----------------------------------------------------

    private fun settling() = SystemClock.elapsedRealtime() - commandAt < SETTLE_MS

    private fun onRemote(s: RemoteStatus) {
        val r = receiver ?: return
        if (s.state == RemoteState.GONE) {
            lost = true
            gone(r)
            return
        }
        if (stage == Stage.NONE || stage == Stage.LOOKUP) return
        if (stage == Stage.SENT && s.at < sentAt) return
        if (s.mediaId != null && s.mediaId != loadedId) {
            if (stage == Stage.ON) deviceMoved(s)
            return
        }
        when (s.state) {
            RemoteState.PLAYING -> {
                endedAt = 0
                if (s.positionKnown) { lastPosition = s.positionMs; positionSeen = true }
                val first = stage == Stage.SENT
                if (first) arrived()
                if (!want) {
                    // Paused on the phone while the device was still taking the song in, or
                    // started again from the device itself.
                    if (first) { send { pause() }; return }
                    if (settling()) return
                    want = true
                }
                release(s)
                keepInStep(s)
            }
            RemoteState.PAUSED -> {
                if (stage == Stage.SENT) {
                    arrived()
                    if (want) send { play() }
                    return
                }
                // Paused on the device itself, by its button or by voice.
                if (want && !settling()) paused()
            }
            RemoteState.LOADING, RemoteState.BUFFERING -> hold()
            RemoteState.FINISHED ->
                if (stage == Stage.SENT) failed() else if (endedAt == 0L) {
                    endedAt = SystemClock.elapsedRealtime()
                    // Cut off part way, it's taken up again before the device goes on to the next.
                    if (cutShort()) ended() else tick()
                }
            RemoteState.ERROR -> failed()
            // Stopped on the device.
            RemoteState.IDLE -> if (stage == Stage.ON && !settling()) paused()
            RemoteState.GONE -> Unit
        }
    }

    /** The device is on the song it was sent. */
    private fun arrived() {
        stage = Stage.ON
        badSince = 0
        failuresInRow = 0
        seekLater?.let { to -> seekLater = null; lastPosition = to; send { seek(to) } }
        arrangeQueue()
    }

    private fun paused() {
        want = false
        holding = false
        badSince = 0
        follow { if (player.playWhenReady) player.pause() }
    }

    /**
     * The device went to another song by itself: the next one at a song's end, or either way
     * from its buttons, its screen or by voice. The phone goes there too.
     */
    private fun deviceMoved(s: RemoteStatus) {
        if (s.state !in listOf(RemoteState.PLAYING, RemoteState.BUFFERING, RemoteState.LOADING, RemoteState.PAUSED)) return
        val id = s.mediaId ?: return
        val index = indexOf(id) ?: return
        val from = loadedId
        loadedId = id
        lastPosition = s.positionMs
        positionSeen = false
        tickPosition = -1
        endedAt = 0
        badSince = 0
        phoneAtEnd = false
        phoneJob?.cancel()
        phoneFailures = 0
        devicePrevious = from
        deviceNext = deviceNext.dropWhile { it != id }.drop(1)
        follow {
            player.seekTo(index, if (s.positionKnown) s.positionNow() else 0L)
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
        }
        if (stopAtEnd()) {
            // The sleep timer was for the end of the song it just left.
            paused()
            send { pause() }
            return
        }
        onRemote(s)
        arrangeQueue()
    }

    /** The phone stands still for the device. */
    private fun hold() {
        if (!want) return
        holding = true
        if (player.playWhenReady) follow { player.pause() }
    }

    /** The device is sounding: so is the phone, in silence. */
    private fun release(s: RemoteStatus) {
        if (phoneAtEnd) {
            // The phone's copy ended first. Playing on would take it to the next song.
            val own = player.duration.takeIf { it > 0 } ?: return
            if (!s.positionKnown || s.positionNow() > own - END_SLACK_MS) return
            phoneAtEnd = false
            follow { player.seekTo(s.positionNow()) }
        }
        if (holding || !player.playWhenReady) {
            holding = false
            follow { run() }
        }
    }

    private fun run() {
        if (player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0) player.prepare()
        player.play()
    }

    private fun keepInStep(s: RemoteStatus) {
        // A station has no place to keep in step with. And only a position the device has shown it
        // keeps: one that says 0:00 throughout would pull the phone back to the start over and over.
        if (phoneAtEnd || settling() || !s.positionKnown || loadedId?.let(com.opentune.data.radio.Radio::isRadio) == true) return
        val now = SystemClock.elapsedRealtime()
        if (abs(player.currentPosition - s.positionNow()) <= DRIFT_MS || now - nudgedAt < NUDGE_GAP_MS) return
        nudgedAt = now
        follow { player.seekTo(s.positionNow()) }
    }

    /** The song's length: as the device has it, else as the catalogue says, else as the phone's copy is. */
    private fun songLength(): Long =
        receiver?.status?.value?.takeIf { it.mediaId == loadedId }?.durationMs?.takeIf { it > 0 }
            ?: player.currentMediaItem?.mediaMetadata?.durationMs?.takeIf { it > 0 }
            ?: player.duration.takeIf { it > 0 } ?: 0L

    // ---- When things don't go to plan ----------------------------------------------

    /**
     * Once a second, what the device is doing against what it should be. Reports can be missed,
     * refused or never come, and each of those used to leave the phone on one song and the
     * speaker on another, or on none.
     */
    private fun tick() {
        val r = receiver ?: return
        if (stage == Stage.NONE || stage == Stage.LOOKUP) return
        // Being picked back up: the device plays on meanwhile, and says where it is after.
        if (!r.connected) { badSince = 0; return }
        val s = r.status.value
        val now = SystemClock.elapsedRealtime()
        if (endedAt != 0L) {
            // With the next song in its queue the device goes on to it by itself.
            if (now - endedAt >= if (deviceNext.isEmpty()) 0L else MOVE_ON_MS) ended()
            return
        }
        val mine = s.mediaId == loadedId
        // Said during the moments after a command, when it wasn't listened to, and not said again.
        if (mine && s.state in listOf(RemoteState.IDLE, RemoteState.ERROR) && stage == Stage.ON && !settling()) {
            onRemote(s)
            return
        }
        if (!want || (mine && s.state == RemoteState.PAUSED)) { badSince = 0; return }
        val live = loadedId?.let(com.opentune.data.radio.Radio::isRadio) == true
        if (mine && s.state == RemoteState.PLAYING && (live || !s.positionKnown || s.positionMs != tickPosition)) {
            tickPosition = s.positionMs
            badSince = 0
            return
        }
        if (badSince == 0L) { badSince = now; return }
        if (now - badSince < if (stage == Stage.SENT) START_MS else STUCK_MS) return
        badSince = 0
        Log.w(TAG, "${r.name} is ${s.state} on ${s.mediaId}, not playing $loadedId")
        if (phoneAtEnd) ended() else failed()
    }

    /** The device's song is over: on to the next, unless it stopped well short of its end. */
    private fun ended() {
        endedAt = 0
        if (cutShort()) {
            Log.w(TAG, "$loadedId stopped at $lastPosition of ${songLength()} ms; carrying on from there")
            if (reload()) return
        }
        val item = player.currentMediaItem ?: return
        when {
            stopAtEnd() -> over()
            player.repeatMode == Player.REPEAT_MODE_ONE -> {
                follow { player.seekTo(0) }
                load(item, 0)
            }
            player.hasNextMediaItem() -> next()
            else -> { over(); ranOut = true }
        }
    }

    /** Whether the song stopped well short of its length, and not twice at the same place, which is where it really ends. */
    private fun cutShort(): Boolean {
        val length = songLength()
        return positionSeen && length > 0 && lastPosition < length - EARLY_MS &&
            !(retriesFor == loadedId && abs(retryPosition - lastPosition) < EARLY_MS)
    }

    private fun next() {
        // Nothing the device says until the next song is on its way is about it.
        stage = Stage.NONE
        player.seekToNextMediaItem()
    }

    private fun over() {
        paused()
        stage = Stage.NONE
    }

    /** Loads the song again where it was, from a fresh link; false once that has been tried enough. */
    private fun reload(): Boolean {
        val item = player.currentMediaItem ?: return false
        if (retriesFor != item.mediaId || lastPosition > retryPosition + PROGRESS_MS) retries = 0
        if (retries >= MAX_RETRIES) return false
        retriesFor = item.mediaId
        retryPosition = lastPosition
        retries++
        forget(item.mediaId)
        load(item, lastPosition, waitMs = 700L * (retries - 1))
        return true
    }

    /** The device couldn't play the song: tried again, then passed over, but not on through the whole queue. */
    private fun failed() {
        val r = receiver ?: return
        if (reload()) return
        Cast.say(Tr.f("{0} couldn't play {1}", r.name, player.mediaMetadata.title ?: Tr.t("this song")))
        if (++failuresInRow >= MAX_FAILED_IN_ROW || stopAtEnd() || !player.hasNextMediaItem()) {
            failuresInRow = 0
            over()
        } else next()
    }

    private companion object {
        const val TAG = "CastMirror"
        val OVER = listOf(RemoteState.IDLE, RemoteState.FINISHED, RemoteState.ERROR)
        const val TICK_MS = 1_000L
        /** How long after a command the device's reports are taken as out of date. */
        const val SETTLE_MS = 2_500L
        /** How far apart the phone and the device may get before the phone moves, and how often it may. */
        const val DRIFT_MS = 1_500L
        const val NUDGE_GAP_MS = 4_000L
        /** How long the old song sounds on while the new one is looked up. */
        const val HUSH_MS = 250L
        /** Songs changed faster than this are being skipped through, and wait this long for the next skip. */
        const val QUICK_MS = 900L
        const val QUICK_WAIT_MS = 350L
        /** How long looking a song's stream up may take. */
        const val LOOKUP_MS = 20_000L
        /** How long a song may take to start on the device, and to come back from a stall. */
        const val START_MS = 14_000L
        const val STUCK_MS = 12_000L
        /** How long the device has to go on to the next song in its queue by itself. */
        const val MOVE_ON_MS = 4_000L
        /** A song that ends this far short of its length was cut off. */
        const val EARLY_MS = 12_000L
        /** This close to its end, a song is over. */
        const val END_SLACK_MS = 2_000L
        /** Playing this much further than the last failure makes the next one a new one. */
        const val PROGRESS_MS = 20_000L
        /** The song's entry replaced at a place this far back is the song started over. */
        const val RESTART_MS = 5_000L
        /** Quiet needed after a change before the device's queue is arranged. */
        const val ARRANGE_MS = 1_200L
        const val MAX_RETRIES = 3
        const val MAX_FAILED_IN_ROW = 3
        /** How many songs ahead the device keeps queued. */
        const val AHEAD = 2
    }
}
