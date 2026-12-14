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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
                delay(REJOIN_DELAY_MS * attempt)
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

    override suspend fun load(media: CastMedia, positionMs: Long, play: Boolean) {
        transportId ?: return
        startLoading(media, positionMs)
        val payload = JSONObject()
            .put("type", "LOAD")
            .put("sessionId", sessionId)
            .put("autoplay", play)
            .put("currentTime", positionMs / 1000.0)
            .put("media", mediaJson(media))
        sendLoad(payload)
    }

    /**
     * The song with its neighbours as the device's own queue: its buttons, its screen and
     * "Hey Google, next song" move along it, and the next song is fetched ahead, so songs
     * follow one another without a gap. The phone follows wherever the device goes.
     */
    override suspend fun loadQueue(previous: CastMedia?, media: CastMedia, next: List<CastMedia>, positionMs: Long, play: Boolean) {
        if (media.live) return load(media, positionMs, play)
        transportId ?: return
        startLoading(media, positionMs)
        val before = previous?.takeIf { !it.live }
        val items = JSONArray()
        (listOfNotNull(before) + media + next.filterNot { it.live }).forEach { items.put(queueItem(it)) }
        val payload = JSONObject()
            .put("type", "QUEUE_LOAD")
            .put("sessionId", sessionId)
            .put("items", items)
            .put("startIndex", if (before != null) 1 else 0)
            .put("currentTime", positionMs / 1000.0)
            .put("repeatMode", "REPEAT_OFF")
        sendLoad(payload)
        if (!play) this.media("PAUSE")
    }

    override suspend fun append(more: List<CastMedia>) {
        val t = transportId ?: return
        val session = mediaSessionId ?: return
        val items = JSONArray()
        more.filterNot { it.live }.forEach { items.put(queueItem(it)) }
        if (items.length() == 0) return
        runCatching {
            withContext(Dispatchers.IO) {
                send(t, NS_MEDIA, JSONObject().put("type", "QUEUE_INSERT").put("requestId", requestIds.getAndIncrement())
                    .put("mediaSessionId", session).put("items", items))
            }
        }
    }

    private fun queueItem(media: CastMedia) = JSONObject()
        .put("media", mediaJson(media))
        .put("autoplay", true)
        .put("preloadTime", PRELOAD_S)

    private fun startLoading(media: CastMedia, positionMs: Long) {
        loadedId = media.id
        mediaSessionId = null
        idsByItem.clear()
        _status.value = RemoteStatus(RemoteState.LOADING, positionMs, SystemClock.elapsedRealtime(), _status.value.volume, media.id)
    }

    private suspend fun sendLoad(payload: JSONObject) {
        val t = transportId ?: return
        val id = requestIds.getAndIncrement()
        loadRequest = id
        try {
            val reply = request(t, NS_MEDIA, payload, LOAD_WAIT_MS, id)
            if (reply.optString("type") == "LOAD_FAILED" || reply.optString("type") == "INVALID_REQUEST") {
                _status.value = _status.value.copy(state = RemoteState.ERROR, at = SystemClock.elapsedRealtime())
            }
        } finally {
            if (loadRequest == id) loadRequest = 0
        }
    }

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
                val frame = CastFrames.decode(bytes)
                val payload = frame.payload?.let { runCatching { JSONObject(it) }.getOrNull() } ?: continue
                handle(frame, payload)
            }
        } catch (e: Exception) {
            // A socket replaced while picking the connection back up, or closed on purpose.
            if (closing || !scope.isActive || socket !== from) return
            Log.w(TAG, "$name went away", e)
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
            type == "MEDIA_STATUS" && (loadRequest == 0 || payload.optInt("requestId") == loadRequest) ->
                payload.optJSONArray("status")?.optJSONObject(0)?.let(::mediaStatus)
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
        _status.value = RemoteStatus(state, position, SystemClock.elapsedRealtime(), volume, loadedId)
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
        const val LOAD_WAIT_MS = 20_000L
        const val LAUNCH_WAIT_MS = 12_000L
        /** Tries at picking a dropped connection back up, the n-th after n times this. */
        const val REJOIN_TRIES = 4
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
