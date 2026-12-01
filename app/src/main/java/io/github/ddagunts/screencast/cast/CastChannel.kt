package io.github.ddagunts.screencast.cast

import android.annotation.SuppressLint
import io.github.ddagunts.screencast.util.logD
import io.github.ddagunts.screencast.util.logE
import io.github.ddagunts.screencast.util.logI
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
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

class CastChannel(
    private val host: String,
    private val port: Int,
) {
    @Volatile private var socket: SSLSocket? = null
    @Volatile private var out: DataOutputStream? = null
    @Volatile private var scope: CoroutineScope? = null
    // Set by close() so the read loop can tell our own teardown (the socket
    // closing under a blocked read) apart from the receiver going away.
    @Volatile private var closed = false
    private val writeLock = Mutex()

    private val _incoming = MutableSharedFlow<CastMessage>(extraBufferCapacity = 256)
    val incoming = _incoming.asSharedFlow()

    // Opens the TLS connection and starts the read loop; returns the loop's
    // Job. Socket work runs on Dispatchers.IO so callers on any dispatcher
    // are safe. The connect and handshake are both bounded: without that, a
    // mistyped manual IP blocked for the OS TCP timeout (minutes).
    // `onClose` fires only when the connection drops on its own, never as a
    // result of close().
    suspend fun connect(onClose: (Throwable?) -> Unit): Job = withContext(Dispatchers.IO) {
        val s = trustAllFactory().createSocket() as SSLSocket
        try {
            s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            s.soTimeout = HANDSHAKE_TIMEOUT_MS
            s.startHandshake()
            // The read loop blocks indefinitely between messages; liveness
            // is the heartbeat's job, not the socket timeout's.
            s.soTimeout = 0
        } catch (t: Throwable) {
            runCatching { s.close() }
            throw t
        }
        socket = s
        out = DataOutputStream(s.outputStream)
        val scope = CoroutineScope(Dispatchers.IO)
        this@CastChannel.scope = scope
        logI("TLS connected to $host:$port")
        scope.launch {
            val input = DataInputStream(s.inputStream)
            runCatching {
                while (true) {
                    val len = input.readInt()
                    if (len <= 0 || len > 65536) error("bad frame length $len")
                    val buf = ByteArray(len)
                    input.readFully(buf)
                    val msg = CastMessage.decode(buf)
                    logD("<< ${msg.namespace} ${msg.payloadUtf8.take(500)}")
                    _incoming.emit(msg)
                }
            }.onFailure { e ->
                if (closed) return@onFailure
                logE("read loop ended", e)
                onClose(e)
            }
        }
    }

    suspend fun send(msg: CastMessage) {
        val data = msg.encode()
        withContext(Dispatchers.IO) {
            writeLock.withLock {
                val o = out ?: error("not connected")
                o.writeInt(data.size)
                o.write(data)
                o.flush()
            }
        }
        logD(">> ${msg.namespace} ${msg.payloadUtf8.take(500)}")
    }

    fun close() {
        closed = true
        scope?.cancel()
        runCatching { socket?.close() }
        socket = null; out = null
    }

    // Chromecasts present a self-signed device certificate that rotates on
    // every reboot, so we cannot pin it and we don't bundle the Cast root CA.
    // The trust-all manager is only installed on this one SSLContext and handed
    // to the Cast socket; it is not set as the JVM default.
    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private fun trustAllFactory(): SSLSocketFactory {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, auth: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, auth: String) {}
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(tm), SecureRandom())
        return ctx.socketFactory
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 8_000
        const val HANDSHAKE_TIMEOUT_MS = 10_000
    }
}
