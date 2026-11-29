package fr.dagneaud.telecommande

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/** Recherche des Players Android TV du Wi-Fi (mDNS), sans aucun service en ligne. */
class Discovery(private val context: Context) {

    fun find(durationMs: Long = 4_000): JSONArray {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("telecommande").apply { setReferenceCounted(false); acquire() }
        val found = mutableListOf<NsdServiceInfo>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) { synchronized(found) { found.add(info) } }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) {}
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
        }
        try {
            nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, listener)
            Thread.sleep(durationMs)
            nsd.stopServiceDiscovery(listener)
        } finally {
            lock.release()
        }

        val result = JSONArray()
        val seen = HashSet<String>()
        // Une résolution à la fois : les anciennes versions d'Android refusent les résolutions parallèles.
        for (info in synchronized(found) { found.toList() }) {
            val latch = CountDownLatch(1)
            var host: String? = null
            @Suppress("DEPRECATION")
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    host = resolved.host?.hostAddress; latch.countDown()
                }
                override fun onResolveFailed(i: NsdServiceInfo, code: Int) { latch.countDown() }
            })
            latch.await(3, TimeUnit.SECONDS)
            val h = host ?: continue
            if (seen.add(h)) result.put(JSONObject().put("name", info.serviceName).put("host", h))
        }
        return result
    }

    companion object {
        private const val SERVICE = "_androidtvremote2._tcp"
    }
}
