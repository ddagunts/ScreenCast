package io.github.ddagunts.screencast.cast

import android.content.Context
import android.os.Build
import io.github.ddagunts.screencast.util.NsdBrowser
import io.github.ddagunts.screencast.util.logI
import io.github.ddagunts.screencast.util.logW
import kotlinx.coroutines.flow.StateFlow

data class CastDevice(val name: String, val host: String, val port: Int)

// Cast V2 always listens on 8009; mDNS advertises it but a manually entered
// device skips mDNS, so we use this default.
const val CHROMECAST_DEFAULT_PORT = 8009

// Process-wide Chromecast browser, shared by the HLS and WebRTC screens so
// they don't run two identical mDNS scans. start()/stop() are
// reference-counted; see NsdBrowser.
class CastDiscovery private constructor(context: Context) {
    private val browser = NsdBrowser(context, "_googlecast._tcp", sortKey = { it.name }) { info ->
        val address = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses.firstOrNull()
        else @Suppress("DEPRECATION") info.host
        val host = address?.hostAddress
        if (host == null) {
            logW("resolved ${info.serviceName} but no host address — skipping")
            return@NsdBrowser null
        }
        val friendly = info.attributes["fn"]?.let { String(it, Charsets.UTF_8) } ?: info.serviceName
        logI("resolved: $friendly @ $host:${info.port}")
        CastDevice(friendly, host, info.port)
    }

    val flow: StateFlow<List<CastDevice>> = browser.flow

    fun start() = browser.start()
    fun stop() = browser.stop()

    companion object {
        @Volatile private var instance: CastDiscovery? = null

        fun get(context: Context): CastDiscovery =
            instance ?: synchronized(this) {
                instance ?: CastDiscovery(context.applicationContext).also { instance = it }
            }
    }
}
