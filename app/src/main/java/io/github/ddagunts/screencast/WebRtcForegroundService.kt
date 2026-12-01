package io.github.ddagunts.screencast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import io.github.ddagunts.screencast.cast.CastDevice
import io.github.ddagunts.screencast.util.logE
import io.github.ddagunts.screencast.util.logI
import io.github.ddagunts.screencast.util.logW
import io.github.ddagunts.screencast.webrtc.WebRtcCastSession
import io.github.ddagunts.screencast.webrtc.WebRtcState
import io.github.ddagunts.screencast.cast.CastVolume
import io.github.ddagunts.screencast.webrtc.WebRtcConfigStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// Separate FGS from the HLS-mode CastForegroundService. Only ever runs one
// device at a time — unlike HLS mode, WebRTC is a single-peer connection and
// there's no cheap "fan out one encoder to N receivers" story, so we don't
// bother.
// Second-device casting would require a second PeerConnection + a second
// MediaProjection, which re-prompts the user and doubles CPU. Out of scope.
//
// Threading: `session`, `sessionJob` and `wakeLock` are only touched on the
// main thread (onStartCommand, onDestroy, and coroutines explicitly posted
// to Dispatchers.Main). Session state collectors run on Dispatchers.Default
// and only write the thread-safe `_session` flow, via update {}.
class WebRtcForegroundService : Service() {

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var session: WebRtcCastSession? = null
    private var sessionJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: return START_NOT_STICKY
        when (action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> stopCast()
            ACTION_SET_VOLUME -> {
                val level = intent.getDoubleExtra(EXTRA_VOLUME_LEVEL, Double.NaN)
                val s = session
                if (s != null && !level.isNaN()) {
                    scope.launch { runCatching { s.setVolume(level) } }
                }
            }
            ACTION_SET_MUTE -> {
                val muted = intent.getBooleanExtra(EXTRA_MUTED, false)
                val s = session
                if (s != null) {
                    scope.launch { runCatching { s.setMute(muted) } }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent) {
        if (session != null) {
            logW("webrtc: already casting; ignoring duplicate start")
            return
        }
        val name = intent.getStringExtra(EXTRA_DEVICE_NAME) ?: "?"
        val host = intent.getStringExtra(EXTRA_DEVICE_HOST) ?: return
        val port = intent.getIntExtra(EXTRA_DEVICE_PORT, 8009)
        val appId = intent.getStringExtra(EXTRA_APP_ID) ?: ""
        val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_RESULT_DATA)
        if (data == null) {
            logE("webrtc: ACTION_START missing projection result data (code=$code)")
            stopSelfIfIdle()
            return
        }
        val device = CastDevice(name, host, port)
        // This start came through startForegroundService(), so we must call
        // startForeground() even when we're about to report an error: a
        // service that stops (or idles) without doing so crashes the app with
        // ForegroundServiceDidNotStartInTimeException.
        if (appId.isBlank()) {
            logE("webrtc: ACTION_START with empty appId")
            _session.value = SessionSnapshot(
                device = device,
                status = "ERROR",
                errorMessage = "custom App ID is empty",
            )
            startForegroundNow(name)
            return
        }

        _session.value = SessionSnapshot(device = device, status = "CONNECTING")
        startForegroundNow(name)
        acquireWakeLock()

        // Snapshot the user's tunable prefs here — the session holds the
        // values for its lifetime. Changing prefs mid-cast has no effect
        // (UI disables the controls while casting); the next startCast
        // picks up any changes.
        val cfg = WebRtcConfigStore(this).snapshot()
        val s = WebRtcCastSession(this, device, cfg)
        session = s
        sessionJob = scope.launch {
            // Observe state and mirror it to the global flow so the UI can
            // see it. Every write goes through update {} and leaves a null
            // snapshot alone: once stopCast() has cleared the flow, a late
            // emission from this (already cancelled) collector must not
            // resurrect the card.
            launch {
                var started = false
                s.state.collect { st ->
                    val status = when (st) {
                        // Idle is both the initial value and the terminal
                        // state after the receiver ends the session (CLOSE,
                        // BYE, peer CLOSED). Only the latter means "done".
                        is WebRtcState.Idle -> {
                            if (started) onSessionEnded(s, error = null)
                            return@collect
                        }
                        is WebRtcState.Error -> {
                            onSessionEnded(s, error = st.message)
                            return@collect
                        }
                        is WebRtcState.Connecting -> "CONNECTING"
                        is WebRtcState.Launching -> "LAUNCHING"
                        is WebRtcState.Signaling -> "SIGNALING"
                        is WebRtcState.Casting -> "CASTING"
                    }
                    started = true
                    _session.update { it?.copy(status = status, errorMessage = null) }
                    refreshNotification()
                }
            }
            // Mirror receiver volume onto the snapshot so the UI slider tracks
            // device-side changes (mute button on the TV, Google Home app, etc).
            launch {
                s.volume.collect { v -> _session.update { it?.copy(volume = v) } }
            }
            try {
                s.startCast(appId, data) {
                    // MediaProjection revoked from the notification — treat
                    // as an explicit stop. Arrives on libwebrtc's capture
                    // thread, so hop to main before touching service state.
                    logW("webrtc: projection onStop → stopping service")
                    scope.launch(Dispatchers.Main.immediate) {
                        if (session === s) stopCast()
                    }
                }
            } catch (e: CancellationException) {
                // stopCast() cancelled us mid-start. Not an error.
                throw e
            } catch (e: Throwable) {
                logE("webrtc: startCast threw", e)
                onSessionEnded(s, e.message ?: "start failed")
            }
        }
    }

    // Called from session observers (any thread) when `s` has finished.
    // A clean end (receiver closed the app) stops the service outright. A
    // failure releases the capture, wake lock and network binding right
    // away but keeps the ERROR snapshot so the UI can show why; the user
    // dismisses it with Stop, which runs stopCast().
    private fun onSessionEnded(s: WebRtcCastSession, error: String?) {
        scope.launch(Dispatchers.Main.immediate) {
            if (session !== s) return@launch // already stopped or replaced
            if (error == null) {
                logI("webrtc: receiver ended the session")
                stopCast()
                return@launch
            }
            logW("webrtc: session failed: $error")
            sessionJob?.cancel()
            sessionJob = null
            runCatching { s.stop() }.onFailure { logW("onSessionEnded: stop: $it") }
            session = null
            releaseWakeLock()
            _session.update { it?.copy(status = "ERROR", errorMessage = error) }
            refreshNotification()
        }
    }

    private fun stopCast() {
        sessionJob?.cancel()
        sessionJob = null
        runCatching { session?.stop() }.onFailure { logW("stopCast: $it") }
        session = null
        _session.value = null
        releaseWakeLock()
        stopSelfIfIdle()
    }

    private fun stopSelfIfIdle() {
        if (session == null && _session.value == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun startForegroundNow(deviceName: String) {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(deviceName), type)
    }

    private fun refreshNotification() {
        // Nothing to show once stopCast() has cleared the snapshot; posting
        // now would leave an orphaned "ongoing" notification behind after
        // the service has left the foreground.
        val snap = _session.value ?: return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val name = snap.device.name
        nm.notify(NOTIFICATION_ID, buildNotification(name))
    }

    private fun buildNotification(deviceName: String): Notification {
        val snap = _session.value
        val title = when (snap?.status) {
            "CASTING" -> "WebRTC → $deviceName"
            "SIGNALING" -> "Connecting WebRTC to $deviceName"
            "LAUNCHING" -> "Launching receiver on $deviceName"
            "ERROR" -> "WebRTC error"
            else -> "WebRTC → $deviceName"
        }
        val body = snap?.errorMessage ?: "Tap Stop to end"
        val stopIntent = Intent(this, WebRtcForegroundService::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(body)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .addAction(0, "Stop", stopPi)
            .build()
    }

    @Suppress("DEPRECATION")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
            "screencast:webrtc-session",
        ).apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
            .onFailure { logW("release webrtc wakeLock: $it") }
        wakeLock = null
    }

    override fun onDestroy() {
        stopCast()
        scope.cancel()
        super.onDestroy()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "WebRTC cast", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    // UI-visible snapshot. Error and terminal states persist until the user
    // explicitly stops — same pattern as HLS mode's DeviceCast.
    data class SessionSnapshot(
        val device: CastDevice,
        // "CONNECTING" | "LAUNCHING" | "SIGNALING" | "CASTING" | "ERROR"
        val status: String,
        val errorMessage: String? = null,
        val volume: CastVolume = CastVolume(),
    )

    companion object {
        const val ACTION_START = "io.github.ddagunts.screencast.webrtc.START"
        const val ACTION_STOP = "io.github.ddagunts.screencast.webrtc.STOP"
        const val ACTION_SET_VOLUME = "io.github.ddagunts.screencast.webrtc.SET_VOLUME"
        const val ACTION_SET_MUTE = "io.github.ddagunts.screencast.webrtc.SET_MUTE"
        const val EXTRA_DEVICE_NAME = "device_name"
        const val EXTRA_DEVICE_HOST = "device_host"
        const val EXTRA_DEVICE_PORT = "device_port"
        const val EXTRA_APP_ID = "app_id"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_VOLUME_LEVEL = "volume_level"
        const val EXTRA_MUTED = "muted"
        const val CHANNEL_ID = "webrtc_cast"
        const val NOTIFICATION_ID = 2

        private val _session = MutableStateFlow<SessionSnapshot?>(null)
        val sessionFlow: StateFlow<SessionSnapshot?> = _session
    }
}
