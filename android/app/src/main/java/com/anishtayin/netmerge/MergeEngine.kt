package com.anishtayin.netmerge

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Shared state between the VPN service and the UI. */
object MergeEngine {

    const val SOCKS_PORT = 10808

    lateinit var links: LinkManager
        private set
    lateinit var balancer: Balancer
        private set
    lateinit var socks: SocksServer
        private set

    private var initialized = false

    val running = MutableStateFlow(false)
    val strategy = MutableStateFlow(Strategy.BALANCED)

    /** Per-link live speed: (downBytesPerSec, upBytesPerSec). */
    val speeds = MutableStateFlow<Map<LinkType, Pair<Long, Long>>>(emptyMap())

    /** Total throughput (down+up bytes/sec), last 60 samples, for the chart. */
    val totalHistory = MutableStateFlow<List<Long>>(emptyList())

    val lastError = MutableStateFlow<String?>(null)

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        links = LinkManager(context.applicationContext)
        balancer = Balancer(links)
        socks = SocksServer(SOCKS_PORT, balancer, links)
    }
}
