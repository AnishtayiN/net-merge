package com.anishtayin.netmerge

import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Local SOCKS5 server — the merging point of NetMerge for Android.
 *
 * The Go TUN core forwards every app flow here. For each new connection
 * this server picks a physical link (Balancer strategy), opens a socket
 * bound to that link's Network (and protected from the VPN), and relays.
 * Different connections therefore travel over Wi-Fi and mobile data in
 * parallel — per-connection merging, like the desktop original.
 */
class SocksServer(
    private val port: Int,
    private val balancer: Balancer,
    private val links: LinkManager
) {
    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r).apply { isDaemon = true }
    }
    private var sweeper: ScheduledExecutorService? = null
    private val associationCleanups = ConcurrentHashMap.newKeySet<() -> Unit>()

    fun start() {
        if (running) return
        running = true
        val ss = ServerSocket(port, 128, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        pool.execute {
            while (running) {
                try {
                    val client = ss.accept()
                    pool.execute { handleClient(client) }
                } catch (e: Exception) {
                    if (!running) break
                }
            }
        }
        sweeper = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r).apply { isDaemon = true }
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        associationCleanups.forEach { runCatching { it() } }
        associationCleanups.clear()
        sweeper?.shutdownNow()
        sweeper = null
    }

    // ---------------- TCP ----------------

    private fun handleClient(client: Socket) {
        try {
            client.tcpNoDelay = true
            val input = DataInputStream(client.getInputStream())
            val output = client.getOutputStream()
            // greeting
            val ver = input.readUnsignedByte()
            if (ver != 5) {
                client.close()
                return
            }
            val nMethods = input.readUnsignedByte()
            val methods = ByteArray(nMethods)
            input.readFully(methods)
            output.write(byteArrayOf(5, 0))
            output.flush()
            // request
            val reqVer = input.readUnsignedByte()
            if (reqVer != 5) {
                client.close()
                return
            }
            val cmd = input.readUnsignedByte()
            input.readUnsignedByte() // RSV
            val target = readTarget(input)
            when (cmd) {
                1 -> handleConnect(client, input, output, target)
                3 -> handleUdpAssociate(client, input, output)
                else -> {
                    writeReply(output, 7)
                    client.close()
                }
            }
        } catch (e: Exception) {
            runCatching { client.close() }
        }
    }

    private data class Target(val host: String, val isDomain: Boolean, val port: Int)

    private fun readTarget(input: DataInputStream): Target {
        return when (val atyp = input.readUnsignedByte()) {
            1 -> {
                val b = ByteArray(4)
                input.readFully(b)
                val port = input.readUnsignedShort()
                Target(InetAddress.getByAddress(b).hostAddress ?: "", false, port)
            }
            3 -> {
                val len = input.readUnsignedByte()
                val b = ByteArray(len)
                input.readFully(b)
                val port = input.readUnsignedShort()
                Target(String(b, Charsets.UTF_8), true, port)
            }
            4 -> {
                val b = ByteArray(16)
                input.readFully(b)
                val port = input.readUnsignedShort()
                Target(InetAddress.getByAddress(b).hostAddress ?: "", false, port)
            }
            else -> throw EOFException("bad atyp $atyp")
        }
    }

    private fun writeReply(output: OutputStream, rep: Int) {
        output.write(byteArrayOf(5, rep.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
        output.flush()
    }

    /** Link candidates in preference order: the balancer's pick first,
     *  then any other available link as a fallback. */
    private fun linkCandidates(): List<LinkType> {
        val first = balancer.pick() ?: return emptyList()
        val rest = links.available().filter { it != first }
        return listOf(first) + rest
    }

    private fun handleConnect(
        client: Socket,
        input: DataInputStream,
        output: OutputStream,
        target: Target
    ) {
        var lastError: Exception? = null
        for (type in linkCandidates()) {
            val network = links.network(type) ?: continue
            try {
                val address: InetAddress = if (target.isDomain) {
                    network.getAllByName(target.host).firstOrNull()
                        ?: throw Exception("dns empty")
                } else {
                    InetAddress.getByName(target.host)
                }
                val upstream = Socket()
                links.protectSocket?.invoke(upstream)
                network.bindSocket(upstream)
                upstream.tcpNoDelay = true
                upstream.connect(InetSocketAddress(address, target.port), 15000)
                writeReply(output, 0)
                val stat = balancer.stat(type)
                stat.active.incrementAndGet()
                stat.totalSessions.incrementAndGet()
                try {
                    relayTcp(client, upstream, stat)
                } finally {
                    stat.active.decrementAndGet()
                    runCatching { upstream.close() }
                    runCatching { client.close() }
                }
                return
            } catch (e: Exception) {
                lastError = e
            }
        }
        runCatching { writeReply(output, 4) } // host unreachable
        runCatching { client.close() }
        if (lastError != null) {
            // all links failed for this connection; nothing else to do
        }
    }

    private fun relayTcp(client: Socket, upstream: Socket, stat: LinkStats) {
        val done = java.util.concurrent.CountDownLatch(1)
        pool.execute {
            try {
                pump(client.getInputStream(), upstream.getOutputStream(), stat.upBytes)
            } catch (e: Exception) {
                // closed by the other side
            } finally {
                runCatching { upstream.close() }
                runCatching { client.close() }
                done.countDown()
            }
        }
        try {
            pump(upstream.getInputStream(), client.getOutputStream(), stat.downBytes)
        } catch (e: Exception) {
            // closed
        } finally {
            runCatching { client.close() }
            runCatching { upstream.close() }
        }
        done.await(2, TimeUnit.SECONDS)
    }

    private fun pump(input: InputStream, output: OutputStream, counter: AtomicLong) {
        val buf = ByteArray(16384)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            output.write(buf, 0, n)
            output.flush()
            counter.addAndGet(n.toLong())
        }
    }

    // ---------------- UDP ----------------

    private inner class UdpSession(
        val target: Target,
        val targetAddress: InetSocketAddress,
        val upstream: DatagramSocket,
        val stat: LinkStats,
        @Volatile var lastUse: Long = System.currentTimeMillis()
    )

    private fun handleUdpAssociate(
        client: Socket,
        input: DataInputStream,
        output: OutputStream
    ) {
        val relay = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val sessions = ConcurrentHashMap<String, UdpSession>()
        val clientAddrRef =
            java.util.concurrent.atomic.AtomicReference<InetSocketAddress?>(null)

        val cleanup: () -> Unit = {
            runCatching { relay.close() }
            sessions.values.forEach { runCatching { it.upstream.close() } }
            sessions.clear()
        }
        associationCleanups.add(cleanup)

        val sweepTask = sweeper?.scheduleAtFixedRate({
            val now = System.currentTimeMillis()
            sessions.entries.removeIf { (_, s) ->
                if (now - s.lastUse > 90_000) {
                    runCatching { s.upstream.close() }
                    true
                } else {
                    false
                }
            }
        }, 20, 20, TimeUnit.SECONDS)

        pool.execute {
            val buf = ByteArray(65535)
            while (running && !relay.isClosed) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    relay.receive(packet)
                    clientAddrRef.set(InetSocketAddress(packet.address, packet.port))
                    val parsed = parseUdpPacket(packet.data, packet.length) ?: continue
                    val (target, payloadOff, payloadLen) = parsed
                    val key = target.host + ":" + target.port
                    var session = sessions[key]
                    if (session == null) {
                        session = openUdpSession(target, relay) {
                            clientAddrRef.get()
                        } ?: continue
                        sessions[key] = session
                    }
                    session.lastUse = System.currentTimeMillis()
                    val out = DatagramPacket(
                        packet.data, payloadOff, payloadLen, session.targetAddress
                    )
                    // DatagramPacket with offset: rebuild payload copy for safety
                    val payload = packet.data.copyOfRange(payloadOff, payloadOff + payloadLen)
                    out.data = payload
                    out.length = payload.size
                    session.upstream.send(out)
                    session.stat.upBytes.addAndGet(payloadLen.toLong())
                } catch (e: Exception) {
                    if (relay.isClosed) break
                }
            }
        }

        // reply: BND = 127.0.0.1:<relay port>
        val portBytes = byteArrayOf(
            ((relay.localPort shr 8) and 0xFF).toByte(),
            (relay.localPort and 0xFF).toByte()
        )
        output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1) + portBytes)
        output.flush()

        // The association lives while the control connection is open.
        try {
            val sink = ByteArray(1024)
            while (input.read(sink) >= 0) {
                // discard keep-alives
            }
        } catch (e: Exception) {
            // control connection closed
        } finally {
            sweepTask?.cancel(false)
            associationCleanups.remove(cleanup)
            cleanup()
            runCatching { client.close() }
        }
    }

    private fun openUdpSession(
        target: Target,
        relay: DatagramSocket,
        clientAddr: () -> InetSocketAddress?
    ): UdpSession? {
        for (type in linkCandidates()) {
            val network = links.network(type) ?: continue
            try {
                val address: InetAddress = if (target.isDomain) {
                    network.getAllByName(target.host).firstOrNull() ?: continue
                } else {
                    InetAddress.getByName(target.host)
                }
                val upstream = DatagramSocket()
                links.protectDatagram?.invoke(upstream)
                network.bindSocket(upstream)
                val stat = balancer.stat(type)
                val session = UdpSession(
                    target = target,
                    targetAddress = InetSocketAddress(address, target.port),
                    upstream = upstream,
                    stat = stat
                )
                stat.totalSessions.incrementAndGet()
                // receiver: wrap replies with the SOCKS UDP header and
                // send them back to the client through the relay socket.
                pool.execute {
                    val buf = ByteArray(65535)
                    while (!upstream.isClosed) {
                        try {
                            val packet = DatagramPacket(buf, buf.size)
                            upstream.receive(packet)
                            session.lastUse = System.currentTimeMillis()
                            val dest = clientAddr() ?: continue
                            val header = udpHeaderBytes(target)
                            val payload = packet.data.copyOf(packet.length)
                            val wrapped = header + payload
                            relay.send(DatagramPacket(wrapped, wrapped.size, dest))
                            stat.downBytes.addAndGet(packet.length.toLong())
                        } catch (e: Exception) {
                            if (upstream.isClosed) break
                        }
                    }
                }
                return session
            } catch (e: Exception) {
                // try next link
            }
        }
        return null
    }

    private fun udpHeaderBytes(target: Target): ByteArray {
        val addrBytes: ByteArray = if (target.isDomain) {
            val name = target.host.toByteArray(Charsets.UTF_8)
            byteArrayOf(3, name.size.toByte()) + name
        } else {
            val ip = InetAddress.getByName(target.host).address
            if (ip.size == 4) byteArrayOf(1) + ip else byteArrayOf(4) + ip
        }
        return byteArrayOf(0, 0, 0) + addrBytes + byteArrayOf(
            ((target.port shr 8) and 0xFF).toByte(),
            (target.port and 0xFF).toByte()
        )
    }

    /** Returns (target, payloadOffset, payloadLength) or null to drop. */
    private fun parseUdpPacket(
        data: ByteArray,
        length: Int
    ): Triple<Target, Int, Int>? {
        if (length < 4) return null
        if (data[2] != 0.toByte()) return null // fragmentation unsupported
        var off = 3
        val target: Target = when (data[3].toInt()) {
            1 -> {
                if (length < off + 1 + 4 + 2) return null
                val ip = InetAddress.getByAddress(data.copyOfRange(off + 1, off + 5))
                val port = ((data[off + 5].toInt() and 0xFF) shl 8) or
                    (data[off + 6].toInt() and 0xFF)
                off += 1 + 4 + 2
                Target(ip.hostAddress ?: "", false, port)
            }
            3 -> {
                if (length < off + 2) return null
                val len = data[off + 1].toInt() and 0xFF
                if (length < off + 1 + 1 + len + 2) return null
                val host = String(data, off + 2, len, Charsets.UTF_8)
                val pOff = off + 2 + len
                val port = ((data[pOff].toInt() and 0xFF) shl 8) or
                    (data[pOff + 1].toInt() and 0xFF)
                off = pOff + 2
                Target(host, true, port)
            }
            4 -> {
                if (length < off + 1 + 16 + 2) return null
                val ip = InetAddress.getByAddress(data.copyOfRange(off + 1, off + 17))
                val port = ((data[off + 17].toInt() and 0xFF) shl 8) or
                    (data[off + 18].toInt() and 0xFF)
                off += 1 + 16 + 2
                Target(ip.hostAddress ?: "", false, port)
            }
            else -> return null
        }
        return Triple(target, off, length - off)
    }
}
