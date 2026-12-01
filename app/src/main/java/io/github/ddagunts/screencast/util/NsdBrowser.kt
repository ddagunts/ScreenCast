package io.github.ddagunts.screencast.util

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

// mDNS browser for one DNS-SD service type, shared by CastDiscovery and
// AndroidTvDiscovery. Maps each resolved service through `map` and publishes
// the results, sorted by `sortKey`, on `flow`.
//
// * Reference-counted start()/stop(): several owners can share one browser
//   and the NsdManager scan runs while at least one of them wants it.
// * A fresh DiscoveryListener per start. stopServiceDiscovery() is
//   asynchronous, and discoverServices() with a listener that is still
//   registered throws "listener already in use" — easy to hit when the app
//   is backgrounded and foregrounded quickly.
// * API 34+: one ServiceInfoCallback per service, unregistered when the
//   service is lost or the browser stops (they used to leak, each one
//   monitoring its service for the life of the process).
// * API < 34: resolveService() only allows one resolve at a time per process
//   (FAILURE_ALREADY_ACTIVE otherwise), which dropped devices on networks
//   with several of them. Resolves go through a process-wide queue.
//
// NsdManager invokes callbacks on its own thread; all state is guarded by
// `lock`, and callbacks from a previous start (stale `generation`) are
// ignored.
class NsdBrowser<T : Any>(
    context: Context,
    private val serviceType: String,
    private val sortKey: (T) -> String,
    private val map: (NsdServiceInfo) -> T?,
) {
    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)
    private val lock = Any()
    private val devices = HashMap<String, T>()
    private val infoCallbacks = HashMap<String, NsdManager.ServiceInfoCallback>()
    private var users = 0
    private var generation = 0
    private var listener: NsdManager.DiscoveryListener? = null

    private val _flow = MutableStateFlow<List<T>>(emptyList())
    val flow: StateFlow<List<T>> = _flow

    fun start() {
        synchronized(lock) {
            if (users++ > 0) return
            val gen = ++generation
            val l = discoveryListener(gen)
            listener = l
            runCatching { nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, l) }
                .onFailure { logE("$serviceType: discoverServices failed: $it") }
        }
    }

    fun stop() {
        synchronized(lock) {
            if (users == 0 || --users > 0) return
            generation++
            listener?.let { l -> runCatching { nsd.stopServiceDiscovery(l) } }
            listener = null
            if (Build.VERSION.SDK_INT >= 34) {
                infoCallbacks.values.forEach { cb -> runCatching { nsd.unregisterServiceInfoCallback(cb) } }
            }
            infoCallbacks.clear()
            // Nothing will report these as lost while we're not browsing, so
            // drop them rather than show stale entries when browsing resumes.
            devices.clear()
            publish()
        }
    }

    private fun discoveryListener(gen: Int) = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(type: String) = logI("mDNS discovery started ($type)")
        override fun onDiscoveryStopped(type: String) = logI("mDNS discovery stopped ($type)")
        override fun onStartDiscoveryFailed(type: String, e: Int) = logE("$type: discovery start failed $e")
        override fun onStopDiscoveryFailed(type: String, e: Int) = logE("$type: discovery stop failed $e")
        override fun onServiceFound(info: NsdServiceInfo) {
            logD("found: ${info.serviceName}")
            resolve(gen, info)
        }
        override fun onServiceLost(info: NsdServiceInfo) {
            logI("lost: ${info.serviceName}")
            synchronized(lock) {
                if (gen != generation) return
                if (Build.VERSION.SDK_INT >= 34) {
                    infoCallbacks.remove(info.serviceName)
                        ?.let { cb -> runCatching { nsd.unregisterServiceInfoCallback(cb) } }
                }
                if (devices.remove(info.serviceName) != null) publish()
            }
        }
    }

    private fun resolve(gen: Int, info: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT >= 34) {
            registerInfoCallback(gen, info)
        } else {
            LegacyResolveQueue.enqueue(nsd, info) { resolved -> onResolved(gen, info.serviceName, resolved) }
        }
    }

    @RequiresApi(34)
    private fun registerInfoCallback(gen: Int, info: NsdServiceInfo) {
        synchronized(lock) {
            if (gen != generation || info.serviceName in infoCallbacks) return
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(e: Int) =
                    logE("resolve registration failed $e for ${info.serviceName}")
                override fun onServiceUpdated(updated: NsdServiceInfo) = onResolved(gen, info.serviceName, updated)
                override fun onServiceLost() {}
                override fun onServiceInfoCallbackUnregistered() {}
            }
            runCatching { nsd.registerServiceInfoCallback(info, Runnable::run, cb) }
                .onSuccess { infoCallbacks[info.serviceName] = cb }
                .onFailure { logE("registerServiceInfoCallback failed for ${info.serviceName}: $it") }
        }
    }

    private fun onResolved(gen: Int, key: String, info: NsdServiceInfo) {
        val device = map(info) ?: return
        synchronized(lock) {
            if (gen != generation) return
            devices[key] = device
            publish()
        }
    }

    private fun publish() {
        _flow.value = devices.values.sortedBy(sortKey)
    }

    // Serializes legacy resolveService() calls across every browser in the
    // process. Callbacks arrive on NsdManager's thread.
    private object LegacyResolveQueue {
        private class Request(val nsd: NsdManager, val info: NsdServiceInfo, val onResolved: (NsdServiceInfo) -> Unit)

        private val pending = ArrayDeque<Request>()
        private var busy = false

        fun enqueue(nsd: NsdManager, info: NsdServiceInfo, onResolved: (NsdServiceInfo) -> Unit) {
            synchronized(this) {
                if (pending.any { it.info.serviceName == info.serviceName && it.info.serviceType == info.serviceType }) return
                pending.addLast(Request(nsd, info, onResolved))
            }
            next()
        }

        private fun next() {
            val req = synchronized(this) {
                if (busy) return
                pending.removeFirstOrNull()?.also { busy = true } ?: return
            }
            @Suppress("DEPRECATION")
            val listener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, e: Int) {
                    logE("resolve failed $e for ${i.serviceName}")
                    done()
                }
                override fun onServiceResolved(i: NsdServiceInfo) {
                    runCatching { req.onResolved(i) }
                    done()
                }
            }
            @Suppress("DEPRECATION")
            runCatching { req.nsd.resolveService(req.info, listener) }
                .onFailure { logE("resolveService threw for ${req.info.serviceName}: $it"); done() }
        }

        private fun done() {
            synchronized(this) { busy = false }
            next()
        }
    }
}
