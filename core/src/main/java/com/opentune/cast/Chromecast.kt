package com.opentune.cast

import android.annotation.SuppressLint
import android.os.SystemClock
import com.opentune.data.DebugLog as Log
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * A Chromecast (or a TV or speaker with Chromecast built in), spoken to
 * directly over the Cast protocol: a TLS socket on port 8009 carrying small
 * framed messages, each a namespace and a JSON payload. It runs Google's
 * Default Media Receiver, which plays any URL it's given; here, the phone's
 * own [CastServer].
 */
class Chromecast(
    override val name: String,
    private val host: String,
    private val port: Int = 8009,
    /** Plain TCP instead of TLS, for tests against a pretend device. */
    private val plain: Boolean = false,
) : Receiver {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.opentune.data.Safe)
    private var socket: java.net.Socket? = null
    private var output: DataOutputStream? = null
    private val requestIds = AtomicInteger(1)
    private val waiting = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>()
    @Volatile private var transportId: String? = null
    @Volatile private var sessionId: String? = null
    @Volatile private var mediaSessionId: Int? = null
    @Volatile private var loadedId: String? = null
    @Volatile private var loadRequest = 0
    /** The device's queue item playing, by its own id. */
    @Volatile private var currentItem = 0
    /** The media session the last load replaced: its late reports are about a song already left. */
    @Volatile private var retiredSession = 0
    /** When anything last came from the device. */
    @Volatile private var heardAt = 0L
    private val online = MutableStateFlow(false)
    override val connected: Boolean get() = online.value
    private val _status = MutableStateFlow(RemoteStatus())
    override val status: StateFlow<RemoteStatus> = _status

    /** The phone's address on the network the Chromecast is on, for it to fetch from. */
    var localAddress: InetAddress? = null
        private set

    /** Opens the connection and starts the media receiver app on it. */
    suspend fun connect() = withContext(Dispatchers.IO) {
        open()
        scope.launch {
            while (isActive) {
                delay(HEARTBEAT_MS)
                runCatching { send(RECEIVER, NS_HEARTBEAT, JSONObject().put("type", "PING")) }
                // The device answers every ping. One that has gone quiet is a connection that died
                // without a word (the Wi-Fi napping, the phone moving to another access point):
                // skips went nowhere and the speaker played on. It's dropped and made again.
                if (online.value && SystemClock.elapsedRealtime() - heardAt > SILENT_MS) {
                    Log.w(TAG, "$name hasn't answered for a while; connecting again")
                    runCatching { socket?.close() }
                }
            }
        }
        join(launch = true)
        // Ask how it's getting on every second, so the phone can keep time with it.
        scope.launch {
            while (isActive) {
                delay(POLL_MS)
                val t = transportId ?: continue
                if (mediaSessionId != null) runCatching { send(t, NS_MEDIA, JSONObject().put("type", "GET_STATUS").put("requestId", requestIds.getAndIncrement())) }
            }
        }
    }

    /** A socket to the device, its reader, and the platform connection. */
    private fun open() {
        // Straight to the device, never through a proxy: it's on the local network.
        val address = InetSocketAddress(host, port)
        val tcp = java.net.Socket(java.net.Proxy.NO_PROXY)
        tcp.connect(address, CONNECT_TIMEOUT_MS)
        tcp.keepAlive = true
        val s = if (plain) {
            tcp
        } else {
            val context = SSLContext.getInstance("TLS")
            context.init(null, arrayOf(AcceptDeviceCertificate), SecureRandom())
            (context.socketFactory.createSocket(tcp, host, port, true) as SSLSocket).apply { startHandshake() }
        }
        socket = s
        heardAt = SystemClock.elapsedRealtime()
        localAddress = s.localAddress
        output = DataOutputStream(s.outputStream)
        scope.launch { readLoop(DataInputStream(s.inputStream), s) }
        send(RECEIVER, NS_CONNECTION, JSONObject().put("type", "CONNECT"))
    }

    /**
     * Finds the media receiver app on the device and connects to it: launched first when
     * [launch], or, picking a dropped connection back up, only the one already running
     * (when it isn't, someone stopped it, and there's nothing to go back to).
     */
    private suspend fun join(launch: Boolean) {
        var app = if (launch) {
            runCatching { request(RECEIVER, NS_RECEIVER, JSONObject().put("type", "LAUNCH").put("appId", MEDIA_APP)) }
                .getOrNull()?.let(::runningApp)
        } else null
        val deadline = SystemClock.elapsedRealtime() + if (launch) LAUNCH_WAIT_MS else REQUEST_WAIT_MS
        while (app == null && SystemClock.elapsedRealtime() < deadline) {
            if (launch) delay(500)
            app = runCatching { request(RECEIVER, NS_RECEIVER, JSONObject().put("type", "GET_STATUS")) }.getOrNull()?.let(::runningApp)
            if (!launch) break
        }
        checkNotNull(app) { com.opentune.i18n.Tr.f("{0} didn't start its player", name) }
        transportId = app.getString("transportId")
        sessionId = app.getString("sessionId")
        send(transportId!!, NS_CONNECTION, JSONObject().put("type", "CONNECT"))
        online.value = true
    }

    private val rejoining = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * The connection dropped (Wi-Fi napping, a router hiccup): the device goes on playing on
     * its own, so it's picked back up, a few times over a few seconds, before it's given up on.
     * Giving up too soon left the speaker playing while the phone started playing aloud too.
     */
    private suspend fun rejoin(): Boolean {
        if (!rejoining.compareAndSet(false, true)) return true
        try {
            for (attempt in 1..REJOIN_TRIES) {
                delay(if (attempt == 1) REJOIN_FIRST_MS else REJOIN_DELAY_MS * attempt)
                if (!scope.isActive) return false
                runCatching { socket?.close() }
                val ok = runCatching { open(); join(launch = false); true }
                    .onFailure { Log.w(TAG, "$name: picking the connection back up failed ($attempt)", it) }
                    .getOrDefault(false)
                if (ok) {
                    transportId?.let { t -> runCatching { send(t, NS_MEDIA, JSONObject().put("type", "GET_STATUS").put("requestId", requestIds.getAndIncrement())) } }
                    return true
                }
            }
            return false
        } finally {
            rejoining.set(false)
        }
    }

    /** Our song ids by the address the device was given, and by the device's own queue item ids. */
    private val idsByUrl = ConcurrentHashMap<String, String>()
    private val idsByItem = ConcurrentHashMap<Int, String>()

    private fun mediaJson(media: CastMedia): JSONObject {
        idsByUrl[media.url] = media.id
        val metadata = JSONObject()
            .put("metadataType", 3)
            .put("title", media.title)
            .put("artist", media.artist)
            .apply { media.album?.let { put("albumName", it) } }
            .apply { media.imageUrl?.let { put("images", JSONArray().put(JSONObject().put("url", it))) } }
        return JSONObject()
            .put("contentId", media.url)
            .put("contentUrl", media.url)
            .put("contentType", media.contentType)
            .put("streamType", if (media.live) "LIVE" else "BUFFERED")
            .put("metadata", metadata)
            .put("customData", JSONObject().put("id", media.id))
            .apply { if (media.durationMs > 0) put("duration", media.durationMs / 1000.0) }
    }

    /**
     * The song on its own, at once: whatever was playing stops as this goes out. Its neighbours
     * follow once it's sounding (see [setNeighbours]), so a skip never waits for them.
     */
    override suspend fun load(media: CastMedia, positionMs: Long, play: Boolean) {
        if (online.value && mediaSessionId != null && SystemClock.elapsedRealtime() - heardAt > SUSPECT_MS) {
            Log.w(TAG, "$name has gone quiet; connecting again before the next song")
            online.value = false
            withContext(Dispatchers.IO) { runCatching { socket?.close() } }
        }
        startLoading(media, positionMs)
        // A connection being picked back up gets the song as soon as it's there.
        if (withTimeoutOrNull(RECONNECT_WAIT_MS) { online.first { it } } == null) return loadFailed("not connected")
        val id = requestIds.getAndIncrement()
        loadRequest = id
        val payload = JSONObject()
            .put("type", "LOAD")
            .put("sessionId", sessionId)
            .put("autoplay", play)
            .put("currentTime", positionMs / 1000.0)
            .put("media", mediaJson(media))
        try {
            val reply = request(transportId ?: return loadFailed("no player"), NS_MEDIA, payload, LOAD_WAIT_MS, id)
            // Anything but a report on the song is a refusal: LOAD_FAILED, INVALID_REQUEST, ERROR…
            if (reply.optString("type") != "MEDIA_STATUS" && loadRequest == id) loadFailed(reply.optString("type"))
        } catch (e: TimeoutCancellationException) {
            if (loadRequest == id) loadFailed("no answer")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (loadRequest == id) loadFailed(e.message ?: "$e")
        } finally {
            if (loadRequest == id) loadRequest = 0
        }
    }

    private fun startLoading(media: CastMedia, positionMs: Long) {
        loadedId = media.id
        mediaSessionId?.let { retiredSession = it }
        mediaSessionId = null
        currentItem = 0
        idsByItem.clear()
        _status.value = RemoteStatus(RemoteState.LOADING, positionMs, SystemClock.elapsedRealtime(), _status.value.volume, media.id)
    }

    private fun loadFailed(why: String) {
        Log.w(TAG, "$name didn't take the song: $why")
        _status.value = _status.value.copy(state = RemoteState.ERROR, at = SystemClock.elapsedRealtime())
    }

    private val queueLock = Mutex()

    override suspend fun setNeighbours(previous: CastMedia?, next: List<CastMedia>): Boolean =
        queueLock.withLock { arrange(previous, next) }

    private suspend fun arrange(previous: CastMedia?, next: List<CastMedia>): Boolean {
        val t = transportId ?: return false
        val session = mediaSessionId ?: return false
        val wanted = next.takeWhile { !it.live }
        val before = previous?.takeIf { !it.live }
        suspend fun ask(type: String, extra: JSONObject.() -> Unit = {}): JSONObject? = try {
            request(t, NS_MEDIA, JSONObject().put("type", type).put("mediaSessionId", session).apply(extra))
                .takeIf { it.optString("type") in setOf("MEDIA_STATUS", "QUEUE_ITEM_IDS") }
        } catch (e: TimeoutCancellationException) {
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        val list = ask("QUEUE_GET_ITEM_IDS")?.optJSONArray("itemIds") ?: return false
        val ids = (0 until list.length()).map { list.optInt(it) }
        val at = ids.indexOf(currentItem)
        if (at < 0 || mediaSessionId != session) return false
        // Only what differs is changed: usually one more song goes on the end.
        val ahead = ids.drop(at + 1)
        val keep = ahead.indices.takeWhile { i -> i < wanted.size && idsByItem[ahead[i]] == wanted[i].id }.size
        val behind = ids.take(at)
        val keepBehind = before != null && behind.lastOrNull()?.let { idsByItem[it] } == before.id
        val drop = ahead.drop(keep) + if (keepBehind) behind.dropLast(1) else behind
        if (drop.isNotEmpty() && ask("QUEUE_REMOVE") { put("itemIds", JSONArray(drop)) } == null) return false
        if (wanted.size > keep && ask("QUEUE_INSERT") { put("items", JSONArray(wanted.drop(keep).map(::queueItem))) } == null) return false
        if (before != null && !keepBehind) ask("QUEUE_INSERT") { put("items", JSONArray(listOf(queueItem(before)))).put("insertBefore", currentItem) }
        return true
    }

    private fun queueItem(media: CastMedia) = JSONObject()
        .put("media", mediaJson(media))
        .put("autoplay", true)
        .put("preloadTime", PRELOAD_S)

    override suspend fun play() = media("PLAY")
    override suspend fun pause() = media("PAUSE")
    override suspend fun seek(positionMs: Long) = media("SEEK") { put("currentTime", positionMs / 1000.0) }

    override suspend fun setVolume(level: Float) {
        if (!level.isFinite()) return
        // request dispatches socket writes on IO and waits for the receiver's
        // status, so a UI caller neither blocks the main thread nor guesses volume.
        request(RECEIVER, NS_RECEIVER, JSONObject().put("type", "SET_VOLUME")
            .put("volume", JSONObject().put("level", level.coerceIn(0f, 1f).toDouble())))
    }

    private suspend fun media(type: String, extra: JSONObject.() -> Unit = {}) {
        val t = transportId ?: return
        val id = mediaSessionId ?: return
        runCatching {
            withContext(Dispatchers.IO) {
                send(t, NS_MEDIA, JSONObject().put("type", type).put("requestId", requestIds.getAndIncrement()).put("mediaSessionId", id).apply(extra))
            }
        }
    }

    @Volatile private var closing = false

    override fun close() {
        closing = true
        val s = sessionId
        scope.launch {
            runCatching { if (s != null) send(RECEIVER, NS_RECEIVER, JSONObject().put("type", "STOP").put("sessionId", s).put("requestId", requestIds.getAndIncrement())) }
            runCatching { send(RECEIVER, NS_CONNECTION, JSONObject().put("type", "CLOSE")) }
            runCatching { socket?.close() }
            scope.cancel()
        }
    }

    private suspend fun request(
        destination: String,
        namespace: String,
        payload: JSONObject,
        timeoutMs: Long = REQUEST_WAIT_MS,
        id: Int = requestIds.getAndIncrement(),
    ): JSONObject {
        val reply = CompletableDeferred<JSONObject>()
        waiting[id] = reply
        try {
            withContext(Dispatchers.IO) { send(destination, namespace, payload.put("requestId", id)) }
            return withTimeout(timeoutMs) { reply.await() }
        } finally {
            waiting.remove(id)
        }
    }

    private fun send(destination: String, namespace: String, payload: JSONObject) {
        val frame = CastFrames.encode(SENDER, destination, namespace, payload.toString())
        val out = output ?: error("not connected")
        synchronized(out) {
            out.writeInt(frame.size)
            out.write(frame)
            out.flush()
        }
    }

    private fun readLoop(input: DataInputStream, from: java.net.Socket) {
        try {
            while (scope.isActive) {
                val size = input.readInt()
                if (size !in 0..MAX_FRAME) error("bad frame size $size")
                val bytes = ByteArray(size)
                input.readFully(bytes)
                heardAt = SystemClock.elapsedRealtime()
                val frame = CastFrames.decode(bytes)
                val payload = frame.payload?.let { runCatching { JSONObject(it) }.getOrNull() } ?: continue
                handle(frame, payload)
            }
        } catch (e: Exception) {
            // A socket replaced while picking the connection back up, or closed on purpose.
            if (closing || !scope.isActive || socket !== from) return
            Log.w(TAG, "$name went away", e)
            online.value = false
            // Whatever was asked won't be answered now: said at once rather than waited out.
            waiting.values.forEach { it.completeExceptionally(java.io.IOException("connection lost")) }
            scope.launch {
                if (!rejoin()) _status.value = _status.value.copy(state = RemoteState.GONE, at = SystemClock.elapsedRealtime())
            }
        }
    }

    private fun handle(frame: CastFrames.Frame, payload: JSONObject) {
        val type = payload.optString("type")
        when {
            frame.namespace == NS_HEARTBEAT && type == "PING" -> runCatching { send(frame.source, NS_HEARTBEAT, JSONObject().put("type", "PONG")) }
            frame.namespace == NS_CONNECTION && type == "CLOSE" && frame.source == transportId -> {
                _status.value = _status.value.copy(state = RemoteState.GONE, at = SystemClock.elapsedRealtime())
            }
            type == "RECEIVER_STATUS" -> {
                val status = payload.optJSONObject("status")
                status?.optJSONObject("volume")?.optDouble("level")?.takeIf { it.isFinite() }?.let { level ->
                    _status.value = _status.value.copy(volume = level.toFloat().coerceIn(0f, 1f))
                }
                // Someone else took the Chromecast over, or it was stopped on the TV.
                if (transportId != null && status?.has("applications") == true && runningApp(payload) == null) {
                    _status.value = _status.value.copy(state = RemoteState.GONE, at = SystemClock.elapsedRealtime())
                }
            }
            // While a song is loading, reports about the one before it are stale.
            type == "MEDIA_STATUS" -> payload.optJSONArray("status")?.optJSONObject(0)?.let { s ->
                val answer = loadRequest != 0 && payload.optInt("requestId") == loadRequest
                val session = s.optInt("mediaSessionId", 0)
                // A receiver that numbers every song the same: then the number says nothing.
                if (answer && session == retiredSession) retiredSession = 0
                val stale = session != 0 && session == retiredSession
                if (answer || (!stale && (loadRequest == 0 || idOf(s.optJSONObject("media")) == loadedId))) mediaStatus(s)
            }
        }
        val id = payload.optInt("requestId", 0)
        if (id != 0) waiting[id]?.complete(payload)
    }

    private fun idOf(media: JSONObject?): String? =
        media?.optJSONObject("customData")?.optString("id")?.takeIf { it.isNotEmpty() } ?: media?.optString("contentId")?.let { idsByUrl[it] }

    private fun mediaStatus(s: JSONObject) {
        s.optInt("mediaSessionId", 0).takeIf { it != 0 }?.let { mediaSessionId = it }
        // Which of our songs it's on: the device moves along its queue by itself (at a song's
        // end, from its buttons or by voice), and says so only by its queue item's id.
        s.optJSONArray("items")?.let { list ->
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                val itemId = item.optInt("itemId", 0)
                val id = idOf(item.optJSONObject("media"))
                if (itemId != 0 && id != null) idsByItem[itemId] = id
            }
        }
        val currentItem = s.optInt("currentItemId", 0)
        if (currentItem != 0) this.currentItem = currentItem
        val shown = idOf(s.optJSONObject("media"))
        if (currentItem != 0 && shown != null) idsByItem[currentItem] = shown
        (shown ?: idsByItem[currentItem])?.let { loadedId = it }
        val state = when (s.optString("playerState")) {
            "PLAYING" -> RemoteState.PLAYING
            "PAUSED" -> RemoteState.PAUSED
            "BUFFERING" -> RemoteState.BUFFERING
            "LOADING" -> RemoteState.LOADING
            "IDLE" -> when (s.optString("idleReason")) {
                "FINISHED" -> RemoteState.FINISHED
                "ERROR" -> RemoteState.ERROR
                else -> RemoteState.IDLE
            }
            else -> _status.value.state
        }
        val position = s.optDouble("currentTime", Double.NaN).takeIf { !it.isNaN() }?.let { (it * 1000).toLong() } ?: _status.value.positionMs
        // MEDIA_STATUS volume is the media session's gain, not device volume.
        // SET_VOLUME above controls the receiver; only RECEIVER_STATUS owns it.
        val volume = _status.value.volume
        val length = s.optJSONObject("media")?.optDouble("duration", Double.NaN)?.takeIf { it.isFinite() && it > 0 }?.let { (it * 1000).toLong() }
            ?: _status.value.durationMs.takeIf { _status.value.mediaId == loadedId } ?: 0L
        _status.value = RemoteStatus(state, position, SystemClock.elapsedRealtime(), volume, loadedId, durationMs = length)
    }

    private fun runningApp(payload: JSONObject): JSONObject? {
        val apps = payload.optJSONObject("status")?.optJSONArray("applications") ?: return null
        for (i in 0 until apps.length()) {
            val app = apps.optJSONObject(i) ?: continue
            if (app.optString("appId") == MEDIA_APP && app.has("transportId")) return app
        }
        return null
    }

    /**
     * Chromecasts identify themselves with certificates from Google's own
     * device authority, which isn't one the phone holds, so the connection
     * accepts the device's certificate as it is. It only ever goes to an
     * address found on the local network.
     */
    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private object AcceptDeviceCertificate : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private companion object {
        const val TAG = "Chromecast"
        const val SENDER = "sender-0"
        const val RECEIVER = "receiver-0"
        const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
        const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
        const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
        const val NS_MEDIA = "urn:x-cast:com.google.cast.media"
        /** Google's Default Media Receiver. */
        const val MEDIA_APP = "CC1AD845"
        const val CONNECT_TIMEOUT_MS = 5_000
        const val HEARTBEAT_MS = 5_000L
        const val POLL_MS = 1_000L
        const val REQUEST_WAIT_MS = 6_000L
        const val LOAD_WAIT_MS = 12_000L
        const val LAUNCH_WAIT_MS = 12_000L
        /** No word from the device for this long, pings included, means the connection is dead. */
        const val SILENT_MS = 11_000L
        /** Reports come every second while a song is on: this long without one, and a skip is about to go nowhere. */
        const val SUSPECT_MS = 4_000L
        /** How long a song waits for a dropped connection to come back. */
        const val RECONNECT_WAIT_MS = 15_000L
        /** Tries at picking a dropped connection back up, the n-th after n times this. */
        const val REJOIN_TRIES = 5
        const val REJOIN_FIRST_MS = 400L
        const val REJOIN_DELAY_MS = 1_500L
        /** How long before a song's end the device starts fetching the next one, in seconds. */
        const val PRELOAD_S = 20
        const val MAX_FRAME = 64 * 1024
    }
}

/**
 * The Cast protocol's message, by hand: a protobuf with the protocol
 * version, who it's from and to, the namespace, and a UTF-8 payload.
 * Only the string payload is used, so that's all this reads and writes.
 */
internal object CastFrames {
    data class Frame(val source: String, val destination: String, val namespace: String, val payload: String?)

    fun encode(source: String, destination: String, namespace: String, payload: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x08); out.write(0x00) // protocol_version = CASTV2_1_0
        string(out, 2, source)
        string(out, 3, destination)
        string(out, 4, namespace)
        out.write(0x28); out.write(0x00) // payload_type = STRING
        string(out, 6, payload)
        return out.toByteArray()
    }

    fun decode(bytes: ByteArray): Frame {
        var i = 0
        fun varint(): Long {
            var shift = 0
            var result = 0L
            while (true) {
                val b = bytes[i++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
        }
        val strings = HashMap<Int, String>()
        while (i < bytes.size) {
            val key = varint().toInt()
            val field = key ushr 3
            when (key and 7) {
                0 -> varint()
                1 -> i += 8
                2 -> {
                    val length = varint().toInt()
                    strings[field] = String(bytes, i, length, Charsets.UTF_8)
                    i += length
                }
                5 -> i += 4
                else -> error("unknown wire type")
            }
        }
        return Frame(strings[2].orEmpty(), strings[3].orEmpty(), strings[4].orEmpty(), strings[6])
    }

    private fun string(out: ByteArrayOutputStream, field: Int, value: String) {
        val b = value.toByteArray(Charsets.UTF_8)
        out.write((field shl 3) or 2)
        var v = b.size
        while (v and 0x7F.inv() != 0) {
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        out.write(v)
        out.write(b)
    }
}
