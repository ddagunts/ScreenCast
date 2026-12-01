package io.github.ddagunts.screencast.ui

import android.app.Application
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.ddagunts.screencast.WebRtcForegroundService
import io.github.ddagunts.screencast.WebRtcProjectionRequestActivity
import io.github.ddagunts.screencast.cast.CastDevice
import io.github.ddagunts.screencast.cast.CastDiscovery
import io.github.ddagunts.screencast.cast.CHROMECAST_DEFAULT_PORT
import io.github.ddagunts.screencast.util.ManualHostsStore
import io.github.ddagunts.screencast.webrtc.VideoPreset
import io.github.ddagunts.screencast.webrtc.WebRtcConfigStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

// Separate ViewModel from CastViewModel. Both observe the same process-wide
// CastDiscovery (one mDNS scan for the two modes). The active-session flow is
// a single nullable snapshot, matching the FGS's single-peer design.
class WebRtcViewModel(app: Application) : AndroidViewModel(app) {

    private val discovery = CastDiscovery.get(app)

    // mDNS browsing runs only while the UI is visible (MainActivity drives
    // this from onStart/onStop); scanning in the background just costs
    // battery and multicast traffic.
    private var discovering = false

    fun setDiscoveryActive(active: Boolean) {
        if (active == discovering) return
        discovering = active
        if (active) discovery.start() else discovery.stop()
    }

    // Shared "cast" manual-hosts store with CastViewModel — same underlying
    // Chromecast targets, so a manual add in one mode is visible in the other.
    private val manualStore = ManualHostsStore(app, "cast")
    private val _manualHosts = MutableStateFlow(manualStore.list())
    val manualHosts: StateFlow<Set<String>> = _manualHosts

    val discovered: StateFlow<List<CastDevice>> = combine(
        discovery.flow, _manualHosts,
    ) { mdns, manual ->
        val mdnsHosts = mdns.map { it.host }.toSet()
        val manualOnly = manual.filterNot { it in mdnsHosts }
            .map { CastDevice(name = it, host = it, port = CHROMECAST_DEFAULT_PORT) }
        (mdns + manualOnly).sortedBy { it.name }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun addManualHost(host: String) {
        _manualHosts.value = manualStore.add(host)
    }

    fun removeManualHost(host: String) {
        _manualHosts.value = manualStore.remove(host)
    }

    val session: StateFlow<WebRtcForegroundService.SessionSnapshot?> =
        WebRtcForegroundService.sessionFlow.stateIn(
            viewModelScope, SharingStarted.Eagerly, null
        )

    private val configStore = WebRtcConfigStore(app)
    private val _appId = MutableStateFlow(configStore.appId)
    val appId: StateFlow<String> = _appId

    private val _videoPreset = MutableStateFlow(configStore.videoPreset)
    val videoPreset: StateFlow<VideoPreset> = _videoPreset

    private val _maxBitrateMbps = MutableStateFlow(configStore.maxBitrateMbps)
    val maxBitrateMbps: StateFlow<Int> = _maxBitrateMbps

    private val _audioEnabled = MutableStateFlow(configStore.audioEnabled)
    val audioEnabled: StateFlow<Boolean> = _audioEnabled

    fun setAppId(value: String) {
        val trimmed = value.trim()
        _appId.value = trimmed
        configStore.appId = trimmed
    }

    fun setVideoPreset(preset: VideoPreset) {
        _videoPreset.value = preset
        configStore.videoPreset = preset
    }

    fun setMaxBitrateMbps(mbps: Int) {
        _maxBitrateMbps.value = mbps
        configStore.maxBitrateMbps = mbps
    }

    fun setAudioEnabled(enabled: Boolean) {
        _audioEnabled.value = enabled
        configStore.audioEnabled = enabled
    }

    fun startCast(device: CastDevice) {
        val ctx = getApplication<Application>()
        val id = _appId.value
        if (id.isBlank()) return
        if (session.value != null) return
        val intent = Intent(ctx, WebRtcProjectionRequestActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(WebRtcForegroundService.EXTRA_DEVICE_NAME, device.name)
            putExtra(WebRtcForegroundService.EXTRA_DEVICE_HOST, device.host)
            putExtra(WebRtcForegroundService.EXTRA_DEVICE_PORT, device.port)
            putExtra(WebRtcForegroundService.EXTRA_APP_ID, id)
        }
        ctx.startActivity(intent)
    }

    fun stop() {
        val ctx = getApplication<Application>()
        ctx.startService(
            Intent(ctx, WebRtcForegroundService::class.java)
                .setAction(WebRtcForegroundService.ACTION_STOP)
        )
    }

    fun setVolume(level: Double) {
        val ctx = getApplication<Application>()
        ctx.startService(
            Intent(ctx, WebRtcForegroundService::class.java)
                .setAction(WebRtcForegroundService.ACTION_SET_VOLUME)
                .putExtra(WebRtcForegroundService.EXTRA_VOLUME_LEVEL, level)
        )
    }

    fun setMuted(muted: Boolean) {
        val ctx = getApplication<Application>()
        ctx.startService(
            Intent(ctx, WebRtcForegroundService::class.java)
                .setAction(WebRtcForegroundService.ACTION_SET_MUTE)
                .putExtra(WebRtcForegroundService.EXTRA_MUTED, muted)
        )
    }

    override fun onCleared() {
        setDiscoveryActive(false)
        super.onCleared()
    }
}
