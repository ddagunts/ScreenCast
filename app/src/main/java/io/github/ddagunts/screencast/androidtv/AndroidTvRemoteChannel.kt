package io.github.ddagunts.screencast.androidtv

import io.github.ddagunts.screencast.util.logD
import io.github.ddagunts.screencast.util.logE
import io.github.ddagunts.screencast.util.logI
import io.github.ddagunts.screencast.util.logW
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.net.ssl.SSLSocket

// mTLS connection to port 6466 (the Android TV remote control channel),
// post-pairing. Mirror of cast/CastChannel: a single TLS socket, a write
// mutex, a SharedFlow of incoming RemoteMessage envelopes, and a read
// loop that surfaces decode failures by closing the channel.
//
// Handshake (TV-driven, as in the canonical androidtvremote2 client):
//
//   TV → RemoteConfigure      we reply with our own RemoteConfigure(622, …)
//   TV → RemoteSetActive      we reply with RemoteSetActive(622)
//
// The read loop answers both itself, then completes `ready`. We must NOT
// send either message unprompted: a Sony BRAVIA (Android TV 12) rejects an
// early SetActive with RemoteError and drops the connection, which used to
// leave the session reconnecting forever.
//
// Also auto-responds to RemotePingRequest with RemotePingResponse from
// inside the read loop — those would otherwise need to be plumbed through
// every observer and we'd race against the TV's no-pong-disconnect timer.
// Other incoming messages (volume, error, app-start, IME) flow out via
// `incoming` for higher-level state to consume.
class AndroidTvRemoteChannel(
    private val host: String,
    private val port: Int = 6466,
    private val clientMaterial: AndroidTvCertFactory.Material,
    private val expectedServerCertSha256: String,
    // Our reply to the TV's RemoteConfigure.
    private val configureReply: RemoteMessage.Configure,
) {
    @Volatile private var socket: SSLSocket? = null
    private var scope: CoroutineScope? = null
    private val writeLock = Mutex()

    private val _incoming = MutableSharedFlow<RemoteMessage>(extraBufferCapacity = 64)
    val incoming = _incoming.asSharedFlow()

    // Completed once the TV-driven handshake is done; completed
    // exceptionally if the connection dies first.
    private val ready = CompletableDeferred<Unit>()
    @Volatile var isReady = false
        private set

    suspend fun awaitReady() = ready.await()

    private fun markReady() {
        isReady = true
        if (ready.complete(Unit)) logI("ATV remote handshake complete with $host")
    }

    private var pingSeen = false

    // Blocking (TCP connect + TLS handshake, both time-limited): call from
    // Dispatchers.IO.
    fun connect(onClose: (Throwable?) -> Unit): Job {
        val factory = AndroidTvSocketFactory(clientMaterial, expectedServerCertSha256)
        val s = factory.connect(host, port)
        socket = s
        val sc = CoroutineScope(Dispatchers.IO)
        scope = sc
        logI("ATV remote channel up to $host:$port")
        return sc.launch {
            runCatching {
                while (true) {
                    val frame = AndroidTvFraming.readFrame(s.inputStream)
                    // Schema-less ground-truth dump — if our RemoteMessage
                    // decoder is wrong, this still shows exactly what the TV
                    // sent. Debug level: the TV pings every few seconds.
                    val msg = try {
                        RemoteMessage.decode(frame)
                    } catch (e: Throwable) {
                        // Undecodable: we can't tell whether it holds text.
                        logD("<< undecodable remote frame:\n${AndroidTvProtoDump.dump(frame, redactStrings = true)}")
                        throw e
                    }
                    logD("<< remote frame structure:\n${AndroidTvProtoDump.dump(frame, redactStrings = msg.carriesUserText())}")
                    when (msg) {
                        is RemoteMessage.Configure -> {
                            val info = msg.deviceInfo
                            logI("<< ATV RemoteConfigure from ${info.vendor} ${info.model} (code1=${msg.code1}, remote service ${info.appVersion})")
                            send(configureReply)
                        }
                        is RemoteMessage.SetActive -> {
                            logI("<< ATV RemoteSetActive (active=${msg.active}); replying")
                            send(RemoteMessage.SetActive(active = ACTIVE_FEATURES))
                            markReady()
                            _incoming.emit(msg)
                        }
                        is RemoteMessage.PingRequest -> {
                            // Canonical schema: ping_request at field 8,
                            // ping_response at field 9. Reply directly
                            // from the read loop — the TV closes the
                            // socket after ~10 s without a response, so
                            // we can't risk the message getting stuck
                            // behind a slow downstream observer.
                            logD("<< ATV PingRequest val1=${msg.val1}")
                            if (!pingSeen) {
                                // This TV pings, so silence now means the
                                // link is dead (Wi-Fi drop, TV unplugged).
                                // Without a read timeout we'd sit "Active"
                                // on a dead socket until the next key press.
                                pingSeen = true
                                runCatching { s.soTimeout = PING_SILENCE_TIMEOUT_MS }
                            }
                            runCatching { send(RemoteMessage.PingResponse(msg.val1)) }
                                .onFailure { logW("ping reply failed: ${it.message}") }
                        }
                        is RemoteMessage.Error -> {
                            // RemoteError at field 3 — the TV rejected one
                            // of our messages and echoes it back.
                            logE("<< ATV RemoteError: ${msg.description}")
                            _incoming.emit(msg)
                        }
                        is RemoteMessage.Unknown -> {
                            logD("<< ATV unknown field=${msg.fieldNumber}")
                        }
                        else -> {
                            logD("<< ATV ${msg::class.simpleName}")
                            // Volume / app-start pushes only follow a
                            // completed handshake; accept them as proof in
                            // case some firmware skips RemoteSetActive.
                            if (msg is RemoteMessage.SetVolumeLevel || msg is RemoteMessage.StartedNotification) {
                                markReady()
                            }
                            _incoming.emit(msg)
                        }
                    }
                }
            }.onFailure { e ->
                logE("ATV remote read loop ended", e)
                ready.completeExceptionally(e)
                onClose(e)
            }
        }
    }

    // Every TLS write must run on Dispatchers.IO — Conscrypt's
    // SSLOutputStream calls blockGuardOnNetwork() which throws under
    // StrictMode if invoked from the Main thread. Without the
    // withContext switch this would crash on the user's first key tap.
    suspend fun send(msg: RemoteMessage) = withContext(Dispatchers.IO) {
        val data = msg.encode()
        logD(">> remote frame structure:\n${AndroidTvProtoDump.dump(data, redactStrings = msg.carriesUserText())}")
        writeLock.withLock {
            val s = socket ?: error("ATV channel not connected")
            AndroidTvFraming.writeFrame(s.outputStream, data)
        }
    }

    // IME messages carry whatever the user types into a TV text field —
    // including passwords on login screens. Never dump their payload into
    // logcat or the in-app log panel (whose contents users copy and share).
    private fun RemoteMessage.carriesUserText(): Boolean =
        this is RemoteMessage.ImeBatchEdit ||
            this is RemoteMessage.ImeKeyInject ||
            this is RemoteMessage.ImeShowRequest

    fun close() {
        ready.completeExceptionally(java.io.IOException("channel closed"))
        scope?.cancel()
        runCatching { socket?.close() }
        socket = null
    }

    companion object {
        // Feature bitmask for SetActive / Configure, as sent by every
        // open-source client (androidtvremote2, Google's own app).
        const val ACTIVE_FEATURES = 622

        // TVs ping every few seconds; three missed pings is a dead link.
        private const val PING_SILENCE_TIMEOUT_MS = 20_000
    }
}
