package io.github.ddagunts.screencast.androidtv

import android.content.Context
import android.os.Build
import io.github.ddagunts.screencast.util.NsdBrowser
import io.github.ddagunts.screencast.util.logI
import io.github.ddagunts.screencast.util.logW
import kotlinx.coroutines.flow.StateFlow

// Discovers Android TV / Google TV devices that advertise the
// `_androidtvremote2._tcp` mDNS service. Same NsdBrowser as
// cast/CastDiscovery.kt, different service type, plus extracts the
// BLE MAC and model name from TXT records when present.
//
// `bleMac` (`bt`/`bs` TXT) is the only stable identifier across DHCP
// renewals. Where it's missing (some firmwares omit it), the friendly
// name is the fallback key for paired-device persistence — fragile, but
// matches the constraints of the protocol.
class AndroidTvDiscovery(context: Context) {
    private val browser = NsdBrowser(context, SERVICE_TYPE, sortKey = { it.name }) { info ->
        val address = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses.firstOrNull()
        else @Suppress("DEPRECATION") info.host
        val host = address?.hostAddress
        if (host == null) {
            logW("ATV resolved ${info.serviceName} but no host address — skipping")
            return@NsdBrowser null
        }
        // ATV doesn't expose `fn` (friendly name) the way Cast does; the
        // service name itself is the user-facing label that the TV's
        // settings show ("Living Room TV"), with the `_androidtvremote2…`
        // suffix already stripped by NsdManager.
        val name = info.serviceName
        val txt = info.attributes
        val bleMac = (txt["bt"] ?: txt["bs"])
            ?.let { String(it, Charsets.UTF_8) }
            ?.takeIf { it.isNotBlank() }
        val model = txt["md"]?.let { String(it, Charsets.UTF_8) }
        logI("ATV resolved: $name @ $host:${info.port} (mac=${bleMac ?: "?"}, model=${model ?: "?"})")
        AndroidTvDevice(
            name = name, host = host, port = info.port,
            modelName = model, bleMac = bleMac,
        )
    }

    val flow: StateFlow<List<AndroidTvDevice>> = browser.flow

    fun start() = browser.start()
    fun stop() = browser.stop()

    companion object {
        private const val SERVICE_TYPE = "_androidtvremote2._tcp"
    }
}
