package com.opentune.playback

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.opentune.cast.Cast
import com.opentune.cast.Receiver
import com.opentune.cast.RemoteState
import com.opentune.cast.RemoteStatus
import com.opentune.playback.dsp.DspAudioProcessor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Keeps a cast device in step with the phone's player. The phone's player
 * goes on running the queue, silenced, so the queue, autoplay, the
 * notification and every button work as they do without casting; what it
 * plays, and when it plays, pauses or seeks, is passed on to the device.
 * The device is the one making the sound, so its clock wins: the phone
 * waits while the device buffers and is nudged to the device's place when
 * they drift apart.
 */
class CastMirror(private val context: Context, private val player: Player, private val scope: CoroutineScope) : Player.Listener {
    private var receiver: Receiver? = null
    private var statusJob: Job? = null
    private var loadJob: Job? = null
    /** The song on the device, by queue id. */
    private var loadedId: String? = null
    /** True while the phone is paused only because the device is buffering. */
    private var waiting = false
    /** Set while the phone is changed to match the device, so the change isn't sent back. */
    private var following = false
    /** When a command last went to the device; its reports lag behind for a moment after. */
    private var commandAt = 0L
    private var stuckJob: Job? = null
    /** How many times the playing song has been reloaded on the device after it stalled or failed. */
    private var retries = 0
    private var retriesFor: String? = null
    /** The songs given to the device as its own queue, in order, by id. */
    private val deviceQueue = mutableListOf<String>()
    /** The song the device last said it was on. */
    private var deviceAt: String? = null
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

    fun attach(r: Receiver) {
        if (receiver === r) return
        detach(resume = false)
        receiver = r
        DspAudioProcessor.silenced = true
        player.addListener(this)
        player.currentMediaItem?.let { load(it, player.currentPosition, player.playWhenReady) }
        statusJob = scope.launch { r.status.collect(::onRemote) }
    }

    /** Stops mirroring; with [resume], the phone picks up where the device was. */
    fun detach(resume: Boolean = true) {
        val r = receiver ?: return
        val last = r.status.value
        statusJob?.cancel()
        loadJob?.cancel()
        player.removeListener(this)
        receiver = null
        loadedId = null
        deviceAt = null
        deviceQueue.clear()
        if (lost) {
            // The speaker went away by itself (stopped from it, or out of reach): the phone takes
            // the place it had but stays paused, rather than suddenly playing aloud, or playing
            // along with a speaker that may still be finishing the song.
            lost = false
            waiting = false
            player.pause()
            if (resume && last.mediaId == player.currentMediaItem?.mediaId && last.positionKnown) player.seekTo(last.positionNow())
            DspAudioProcessor.silenced = false
            return
        }
        DspAudioProcessor.silenced = false
        if (resume && last.mediaId == player.currentMediaItem?.mediaId && last.state in listOf(RemoteState.PLAYING, RemoteState.PAUSED)) {
            player.seekTo(last.positionNow())
        }
        if (waiting) player.play()
        waiting = false
    }

    /**
     * A song the device stalled on or dropped is loaded again where it was, from a fresh link,
     * a couple of times before it's given up on; true when that was done.
     */
    private fun reloadHere(): Boolean {
        val item = player.currentMediaItem ?: return false
        if (retriesFor != item.mediaId) { retriesFor = item.mediaId; retries = 0 }
        if (retries >= MAX_RETRIES) return false
        retries++
        Cast.forget(item.mediaId)
        val at = receiver?.status?.value?.takeIf { it.mediaId == item.mediaId && it.positionKnown }?.positionNow() ?: player.currentPosition
        load(item, at.coerceAtLeast(0L), true)
        return true
    }

    private fun load(item: MediaItem, positionMs: Long, play: Boolean) {
        val r = receiver ?: return
        loadedId = item.mediaId
        commandAt = SystemClock.elapsedRealtime()
        loadJob?.cancel()
        loadJob = scope.launch {
            val media = Cast.mediaFor(context, item, r)
            if (media == null) {
                Cast.say(com.opentune.i18n.Tr.f("Can't cast {0}", item.mediaMetadata.title ?: com.opentune.i18n.Tr.t("this song")))
                return@launch
            }
            // The songs either side go with it, so the device's own buttons, its screen and
            // "Hey Google, next song" can move along the queue (the phone follows).
            val previous = previousItem()?.let { Cast.mediaFor(context, it, r) }
            val next = upcoming(AHEAD).mapNotNull { Cast.mediaFor(context, it, r) }
            deviceQueue.clear()
            deviceQueue += listOfNotNull(previous?.id) + media.id + next.map { it.id }
            deviceAt = media.id
            runCatching { r.loadQueue(previous, media, next, positionMs, play) }
            // The next song's stream is looked up now, so skipping to it doesn't wait for that.
            nextItem()?.let { Cast.warm(it) }
        }
    }

    private fun previousItem(): MediaItem? {
        val i = player.previousMediaItemIndex
        return if (i == androidx.media3.common.C.INDEX_UNSET) null else player.getMediaItemAt(i)
    }

    /** The next [n] songs the phone will play, in order. */
    private fun upcoming(n: Int): List<MediaItem> {
        val timeline = player.currentTimeline
        if (timeline.isEmpty) return emptyList()
        val out = ArrayList<MediaItem>(n)
        var i = player.currentMediaItemIndex
        repeat(n) {
            i = timeline.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
            if (i == androidx.media3.common.C.INDEX_UNSET) return out
            out += player.getMediaItemAt(i)
        }
        return out
    }

    /** The song after [id] in the device's own queue. */
    private fun deviceNextAfter(id: String?): String? {
        val at = deviceQueue.indexOf(id ?: return null)
        return if (at < 0) null else deviceQueue.getOrNull(at + 1)
    }

    /** Keeps a couple of songs queued on the device ahead of the one playing. */
    private fun topUp() {
        val r = receiver ?: return
        val have = deviceQueue.toSet()
        val missing = upcoming(AHEAD).filter { it.mediaId !in have }
        upcoming(1).firstOrNull()?.let { next -> scope.launch { runCatching { Cast.warm(next) } } }
        if (missing.isEmpty()) return
        deviceQueue += missing.map { it.mediaId }
        scope.launch {
            val media = missing.mapNotNull { Cast.mediaFor(context, it, r) }
            runCatching { r.append(media) }
        }
    }

    /** Where [id] is in the phone's queue, nearest first. */
    private fun indexOf(id: String): Int? {
        val next = player.nextMediaItemIndex
        if (next != androidx.media3.common.C.INDEX_UNSET && player.getMediaItemAt(next).mediaId == id) return next
        val previous = player.previousMediaItemIndex
        if (previous != androidx.media3.common.C.INDEX_UNSET && player.getMediaItemAt(previous).mediaId == id) return previous
        return (0 until player.mediaItemCount).firstOrNull { player.getMediaItemAt(it).mediaId == id }
    }

    private fun nextItem(): MediaItem? {
        val i = player.nextMediaItemIndex
        return if (i == androidx.media3.common.C.INDEX_UNSET) null else player.getMediaItemAt(i)
    }

    private fun send(block: suspend Receiver.() -> Unit) {
        val r = receiver ?: return
        commandAt = SystemClock.elapsedRealtime()
        scope.launch { r.block() }
    }

    private inline fun follow(block: () -> Unit) {
        following = true
        try { block() } finally { following = false }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (mediaItem == null) return
        if (mediaItem.mediaId == loadedId) {
            // Already on the device: the phone followed it there, or the song repeats.
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) send { seek(0) }
            topUp()
            return
        }
        // The song ended on the phone's clock and the device has the next one queued: it moves on
        // by itself, without a gap, rather than being told to load what it already has.
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && deviceNextAfter(deviceAt ?: loadedId) == mediaItem.mediaId) {
            loadedId = mediaItem.mediaId
            topUp()
            return
        }
        load(mediaItem, 0, player.playWhenReady || waiting)
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (following) return
        waiting = false
        send { if (playWhenReady) play() else pause() }
    }

    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (following || reason != Player.DISCONTINUITY_REASON_SEEK) return
        if (newPosition.mediaItemIndex != oldPosition.mediaItemIndex) return // a new song, loaded by onMediaItemTransition
        val to = newPosition.positionMs
        send { seek(to) }
    }

    private fun onRemote(s: RemoteStatus) {
        val r = receiver ?: return
        if (s.state == RemoteState.GONE) {
            lost = true
            Cast.lost(r)
            return
        }
        var current = player.currentMediaItem?.mediaId
        val settling = SystemClock.elapsedRealtime() - commandAt < SETTLE_MS
        val moved = s.mediaId != null && s.mediaId != deviceAt
        if (s.mediaId != null) deviceAt = s.mediaId
        // The device moved along its own queue (a song's end, its buttons, its screen, "Hey Google,
        // next song"): the phone follows it there instead of pulling it back.
        if (moved && s.mediaId != current && !settling && s.mediaId in deviceQueue &&
            s.state in listOf(RemoteState.PLAYING, RemoteState.BUFFERING, RemoteState.LOADING, RemoteState.PAUSED)
        ) {
            val target = indexOf(s.mediaId!!)
            if (target != null) {
                loadedId = s.mediaId
                follow { player.seekTo(target, 0) }
                topUp()
                current = player.currentMediaItem?.mediaId
            }
        }
        if (s.mediaId != null && s.mediaId != current) return
        when (s.state) {
            RemoteState.LOADING, RemoteState.BUFFERING -> {
                if (player.playWhenReady) {
                    waiting = true
                    follow { player.pause() }
                }
                // A song the device never starts (a format it can't play, a stream it won't fetch)
                // left the phone waiting for good; after a while it's taken as failed and skipped.
                if (waiting && stuckJob?.isActive != true) {
                    val song = current
                    stuckJob = scope.launch {
                        kotlinx.coroutines.delay(STUCK_MS)
                        val now = receiver?.status?.value ?: return@launch
                        if (waiting && player.currentMediaItem?.mediaId == song && now.state in listOf(RemoteState.LOADING, RemoteState.BUFFERING)) {
                            if (reloadHere()) return@launch
                            Cast.say(com.opentune.i18n.Tr.f("{0} couldn't play {1}", r.name, player.mediaMetadata.title ?: com.opentune.i18n.Tr.t("this song")))
                            waiting = false
                            if (player.hasNextMediaItem()) { player.seekToNextMediaItem(); player.play() } else follow { player.pause() }
                        }
                    }
                }
            }
            RemoteState.PLAYING -> {
                stuckJob?.cancel()
                if (waiting || (!player.playWhenReady && !settling)) {
                    waiting = false
                    follow { player.play() }
                }
                val drift = player.currentPosition - s.positionNow()
                // A station has no place to keep in step with.
                val live = current?.let(com.opentune.data.radio.Radio::isRadio) == true
                // Only a position the device has shown it keeps: one that says 0:00 throughout would
                // pull the phone, and its seek bar and lyrics, back to the start over and over.
                if (!settling && !live && s.positionKnown && kotlin.math.abs(drift) > DRIFT_MS) follow { player.seekTo(s.positionNow()) }
            }
            // Paused on the device itself, by its remote.
            RemoteState.PAUSED -> if (player.playWhenReady && !settling && !waiting) follow { player.pause() }
            RemoteState.FINISHED -> if (!settling) {
                val next = nextItem()
                when {
                    next == null -> follow { player.pause() }
                    // The device goes on to it by itself, already queued.
                    deviceNextAfter(current) == next.mediaId -> { loadedId = next.mediaId; follow { player.seekToNextMediaItem() } }
                    else -> player.seekToNextMediaItem()
                }
            }
            RemoteState.ERROR -> if (!settling) {
                if (reloadHere()) return
                Cast.say(com.opentune.i18n.Tr.f("{0} couldn't play {1}", r.name, player.mediaMetadata.title ?: com.opentune.i18n.Tr.t("this song")))
                if (player.hasNextMediaItem()) player.seekToNextMediaItem()
            }
            else -> Unit
        }
    }

    private companion object {
        /** How long after a command the device's reports are taken as out of date. */
        const val SETTLE_MS = 2_500L
        /** How far apart the phone and the device may get before the phone moves. */
        const val DRIFT_MS = 1_500L
        /** How long a song may sit loading on the device before it's taken as one it can't play. */
        const val STUCK_MS = 15_000L
        /** How many times a song is reloaded on the device before it's skipped. */
        const val MAX_RETRIES = 3
        /** How many songs ahead the device keeps queued. */
        const val AHEAD = 2
    }
}
