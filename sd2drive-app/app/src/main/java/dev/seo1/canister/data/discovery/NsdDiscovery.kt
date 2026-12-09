package dev.seo1.canister.data.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.util.concurrent.Executors

data class FoundPi(val serviceName: String, val name: String, val host: String, val port: Int, val version: String?)

/** `_sd2drive._tcp` 검색. 찾은 목록 전체를 계속 내보낸다. */
class NsdDiscovery(private val context: Context) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager

    fun discover(): Flow<List<FoundPi>> = callbackFlow {
        val found = linkedMapOf<String, FoundPi>()
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("sd2drive-nsd").apply { setReferenceCounted(false); acquire() }
        val executor = Executors.newSingleThreadExecutor()
        trySend(emptyList())

        fun publish(info: NsdServiceInfo) {
            val host = hostOf(info) ?: return
            val txt = info.attributes.mapValues { (_, v) -> v?.toString(Charsets.UTF_8) }
            found[info.serviceName] = FoundPi(
                serviceName = info.serviceName,
                name = txt["name"] ?: info.serviceName,
                host = host,
                port = info.port,
                version = txt["version"],
            )
            trySend(found.values.toList())
        }

        fun resolve(info: NsdServiceInfo) {
            if (Build.VERSION.SDK_INT >= 34) {
                nsd.registerServiceInfoCallback(info, executor, object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
                    override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                        publish(serviceInfo)
                        runCatching { nsd.unregisterServiceInfoCallback(this) }
                    }

                    override fun onServiceLost() {}
                    override fun onServiceInfoCallbackUnregistered() {}
                })
            } else {
                @Suppress("DEPRECATION")
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) = publish(serviceInfo)
                })
            }
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                close()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) = resolve(serviceInfo)
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                found.remove(serviceInfo.serviceName)
                trySend(found.values.toList())
            }
        }
        nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        awaitClose {
            runCatching { nsd.stopServiceDiscovery(listener) }
            runCatching { lock.release() }
            executor.shutdown()
        }
    }

    private fun hostOf(info: NsdServiceInfo): String? {
        val addrs = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else {
            @Suppress("DEPRECATION")
            listOfNotNull(info.host)
        }
        // IPv4 를 우선 (IPv6 링크 로컬은 인터페이스 지정이 필요해서 다루기 번거롭다)
        val a = addrs.firstOrNull { it is java.net.Inet4Address } ?: addrs.firstOrNull() ?: return null
        return a.hostAddress?.substringBefore('%')
    }

    companion object {
        const val SERVICE_TYPE = "_sd2drive._tcp."
    }
}
