package com.anishtayin.netmerge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import netcore.Netcore
import java.util.Locale

class MergeVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.anishtayin.netmerge.START"
        const val ACTION_STOP = "com.anishtayin.netmerge.STOP"
        private const val CHANNEL_ID = "netmerge_running"
        private const val NOTIF_ID = 42
    }

    private var tun: ParcelFileDescriptor? = null
    private var scope: CoroutineScope? = null
    private var samplerJob: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return when (intent?.action) {
            ACTION_STOP -> {
                stopMerge()
                stopSelf()
                START_NOT_STICKY
            }
            else -> {
                startMerge()
                START_STICKY
            }
        }
    }

    override fun onRevoke() {
        stopMerge()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopMerge()
        super.onDestroy()
    }

    private fun startMerge() {
        if (MergeEngine.running.value) return
        MergeEngine.init(applicationContext)
        MergeEngine.lastError.value = null
        MergeEngine.balancer.strategy = MergeEngine.strategy.value

        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("در حال اتصال…"))

        val engine = MergeEngine
        engine.links.protectSocket = { s -> protect(s) }
        engine.links.protectDatagram = { s -> protect(s) }
        engine.links.start()
        try {
            engine.socks.start()
        } catch (e: Exception) {
            failStart("خطا در شروع سرور داخلی: ${e.message}")
            return
        }

        val builder = Builder()
            .setSession("نت‌مرج")
            .setMtu(1500)
            .addAddress("10.10.0.2", 32)
            .addAddress("fd00::2", 128)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            .addDnsServer("1.1.1.1")
            .addDnsServer("8.8.8.8")
        try {
            builder.addDisallowedApplication(packageName)
        } catch (e: Exception) {
            // if this fails the protected sockets still keep us loop-free
        }
        val pfd = try {
            builder.establish()
        } catch (e: Exception) {
            null
        }
        if (pfd == null) {
            failStart("ساخت رابط VPN ممکن نشد")
            return
        }
        val fd = pfd.detachFd()
        tun = null // fd is owned by the Go core from here on
        val err = Netcore.start(fd.toLong(), MergeEngine.SOCKS_PORT.toLong())
        if (err.isNotEmpty()) {
            runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
            failStart("خطای موتور: $err")
            return
        }
        MergeEngine.running.value = true
        startSampler()
    }

    private fun failStart(message: String) {
        MergeEngine.lastError.value = message
        runCatching { MergeEngine.socks.stop() }
        runCatching { MergeEngine.links.stop() }
        MergeEngine.links.protectSocket = null
        MergeEngine.links.protectDatagram = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopMerge() {
        samplerJob?.cancel()
        samplerJob = null
        scope?.cancel()
        scope = null
        if (MergeEngine.running.value) {
            runCatching { Netcore.stop() }
        }
        MergeEngine.running.value = false
        if (MergeEngine.initializedForStop()) {
            runCatching { MergeEngine.socks.stop() }
            runCatching { MergeEngine.links.stop() }
            MergeEngine.links.protectSocket = null
            MergeEngine.links.protectDatagram = null
        }
        runCatching { tun?.close() }
        tun = null
        MergeEngine.speeds.value = emptyMap()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun MergeEngine.initializedForStop(): Boolean =
        runCatching { links }.isSuccess

    // ---------------- sampling / notification ----------------

    private fun startSampler() {
        val sc = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope = sc
        samplerJob = sc.launch {
            var prevUp = snapshotBytes()
            var tick = 0
            while (true) {
                delay(1000)
                tick++
                val now = snapshotBytes()
                val speedMap = mutableMapOf<LinkType, Pair<Long, Long>>()
                var total = 0L
                for (type in LinkType.values()) {
                    val (pDown, pUp) = prevUp[type] ?: (0L to 0L)
                    val (nDown, nUp) = now[type] ?: (0L to 0L)
                    val dDown = (nDown - pDown).coerceAtLeast(0)
                    val dUp = (nUp - pUp).coerceAtLeast(0)
                    speedMap[type] = dDown to dUp
                    total += dDown + dUp
                }
                prevUp = now
                MergeEngine.speeds.value = speedMap
                val hist = (MergeEngine.totalHistory.value + total).takeLast(60)
                MergeEngine.totalHistory.value = hist
                if (tick % 2 == 0) {
                    val totDown = speedMap.values.sumOf { it.first }
                    val totUp = speedMap.values.sumOf { it.second }
                    val nm = getSystemService(NotificationManager::class.java)
                    nm?.notify(
                        NOTIF_ID,
                        buildNotification(
                            "↓ ${formatSpeed(totDown)}   ↑ ${formatSpeed(totUp)}"
                        )
                    )
                }
                if (tick % 5 == 0) {
                    for (type in LinkType.values()) {
                        if (MergeEngine.links.network(type) != null) {
                            MergeEngine.links.measureLatency(type)
                        }
                    }
                }
            }
        }
    }

    private fun snapshotBytes(): Map<LinkType, Pair<Long, Long>> =
        LinkType.values().associateWith { type ->
            val st = MergeEngine.balancer.stat(type)
            st.downBytes.get() to st.upBytes.get()
        }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID, "نت‌مرج در حال اجرا", NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, MergeVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("نت‌مرج — ادغام اینترنت فعال است")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel, "توقف", stopIntent
                ).build()
            )
            .setOngoing(true)
            .build()
    }

    private fun formatSpeed(bytesPerSec: Long): String {
        val bits = bytesPerSec * 8
        return when {
            bits >= 1_000_000 -> String.format(Locale.US, "%.1f Mbps", bits / 1_000_000.0)
            bits >= 1_000 -> String.format(Locale.US, "%.0f Kbps", bits / 1_000.0)
            else -> "$bits bps"
        }
    }
}
