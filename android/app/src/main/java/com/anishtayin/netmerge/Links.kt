package com.anishtayin.netmerge

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

enum class LinkType { WIFI, CELLULAR }

enum class Strategy { BALANCED, FASTEST, WIFI_ONLY, MOBILE_ONLY, FAILOVER }

data class LinkInfo(
    val type: LinkType,
    val network: Network? = null,
    val ip: String? = null,
    val latencyMs: Long = -1L
)

/** Tracks the physical networks. Mobile data is actively requested so it
 *  stays up alongside Wi-Fi — that is what makes merging possible at all. */
class LinkManager(context: Context) {

    private val cm =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _links = MutableStateFlow<Map<LinkType, LinkInfo>>(emptyMap())
    val links: StateFlow<Map<LinkType, LinkInfo>> = _links

    /** Set by the VPN service while running: sockets that must bypass the VPN. */
    @Volatile
    var protectSocket: ((Socket) -> Boolean)? = null

    @Volatile
    var protectDatagram: ((DatagramSocket) -> Boolean)? = null

    private val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
    @Volatile
    private var started = false

    fun start() {
        if (started) return
        started = true
        // Wi-Fi / ethernet: just observe.
        val wifiRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val wifiCb = callbackFor(LinkType.WIFI)
        runCatching { cm.registerNetworkCallback(wifiRequest, wifiCb) }
            .onSuccess { callbacks.add(wifiCb) }
        // Cellular: actively request it so the modem link stays connected
        // even while Wi-Fi is the system default.
        val cellRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cellCb = callbackFor(LinkType.CELLULAR)
        runCatching { cm.requestNetwork(cellRequest, cellCb) }
            .onSuccess { callbacks.add(cellCb) }
    }

    fun stop() {
        if (!started) return
        started = false
        callbacks.forEach { runCatching { cm.unregisterNetworkCallback(it) } }
        callbacks.clear()
        _links.value = emptyMap()
    }

    private fun callbackFor(type: LinkType) =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                update(type, network, null)
            }

            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                val ip = lp.linkAddresses
                    .firstOrNull { !it.address.isLoopbackAddress }
                    ?.address?.hostAddress
                update(type, network, ip)
            }

            override fun onLost(network: Network) {
                val current = _links.value.toMutableMap()
                if (current[type]?.network == network) {
                    current[type] = LinkInfo(type = type)
                    _links.value = current
                }
            }
        }

    private fun update(type: LinkType, network: Network, ip: String?) {
        val current = _links.value.toMutableMap()
        val old = current[type]
        current[type] = LinkInfo(
            type = type,
            network = network,
            ip = ip ?: old?.ip,
            latencyMs = old?.latencyMs ?: -1L
        )
        _links.value = current
    }

    fun network(type: LinkType): Network? = _links.value[type]?.network

    fun latency(type: LinkType): Long = _links.value[type]?.latencyMs ?: -1L

    fun available(): List<LinkType> =
        LinkType.values().filter { _links.value[it]?.network != null }

    /** One latency probe against 1.1.1.1:443 over the given link. */
    fun measureLatency(type: LinkType) {
        val net = network(type) ?: return
        val ms = try {
            Socket().use { s ->
                protectSocket?.invoke(s)
                net.bindSocket(s)
                val t0 = System.nanoTime()
                s.connect(InetSocketAddress("1.1.1.1", 443), 2500)
                (System.nanoTime() - t0) / 1_000_000
            }
        } catch (e: Exception) {
            -1L
        }
        val current = _links.value.toMutableMap()
        val old = current[type] ?: return
        if (old.network == net) {
            current[type] = old.copy(latencyMs = ms)
            _links.value = current
        }
    }
}

class LinkStats {
    val upBytes = AtomicLong(0)     // device -> internet
    val downBytes = AtomicLong(0)   // internet -> device
    val active = AtomicInteger(0)
    val totalSessions = AtomicLong(0)
}

/** Chooses which physical link each new connection travels over. */
class Balancer(private val links: LinkManager) {

    @Volatile
    var strategy: Strategy = Strategy.BALANCED

    val stats: Map<LinkType, LinkStats> =
        LinkType.values().associateWith { LinkStats() }

    private val roundRobin = AtomicInteger(0)

    fun pick(): LinkType? {
        val avail = links.available()
        if (avail.isEmpty()) return null
        return when (strategy) {
            Strategy.WIFI_ONLY ->
                if (LinkType.WIFI in avail) LinkType.WIFI else avail.first()
            Strategy.MOBILE_ONLY ->
                if (LinkType.CELLULAR in avail) LinkType.CELLULAR else avail.first()
            Strategy.FAILOVER ->
                if (LinkType.WIFI in avail) LinkType.WIFI else avail.first()
            Strategy.FASTEST -> avail.minByOrNull { type ->
                val l = links.latency(type)
                if (l < 0) Long.MAX_VALUE / 2 else l
            } ?: avail.first()
            Strategy.BALANCED ->
                avail[abs(roundRobin.getAndIncrement()) % avail.size]
        }
    }

    fun stat(type: LinkType): LinkStats = stats.getValue(type)
}
