package com.example.protocol.cs2

import android.util.Log
import com.example.security.LogSanitizer
import com.example.security.MicamTrace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class LanInterfaceInfo(
    val name: String,
    val address: Inet4Address,
    val broadcast: Inet4Address?,
)

/**
 * Local-LAN CS2 transport for Android TV (wlan0 / eth0, never bindProcessToNetwork).
 * Probes cached localIp unicast + subnet broadcast on UDP 32108, upgrades to CS2+TCP
 * with TCP_NODELAY and 750ms per-trial deadline, falling back to UDP only if TCP fails.
 */
class Cs2LanTransport(
    private val expectedUid: String,
    private val cachedLocalIp: String?,
    private val fallbackPort: Int,
    private val onTraceStep: ((step: String, detail: String) -> Unit)? = null,
) : Closeable {

    interface FrameListener {
        fun onFrame(generation: Long, frame: Cs2Framing.DecodedDrwFrame)
        fun onDisconnected(generation: Long, reason: String)
    }

    private val sessionGenCounter = AtomicLong(0L)
    private val txCmdSeq = AtomicInteger(0)

    @Volatile
    var currentGeneration: Long = 0L
        private set

    @Volatile
    private var tcpSocket: Socket? = null

    @Volatile
    private var tcpOut: BufferedOutputStream? = null

    @Volatile
    private var udpSocket: DatagramSocket? = null

    @Volatile
    private var udpPeer: InetSocketAddress? = null

    @Volatile
    private var closed = false

    val isConnected: Boolean
        get() = !closed && ((tcpSocket?.isConnected == true && tcpSocket?.isClosed == false) || udpPeer != null)

    suspend fun connect(listener: FrameListener): Boolean = withContext(Dispatchers.IO) {
        MicamTrace.beginSectionSafe("cs2.connect")
        try {
            closeInternal()
            closed = false
            val gen = sessionGenCounter.incrementAndGet()
            currentGeneration = gen

            val interfaces = enumerateLanInterfaces()
            Log.d(TAG, "LAN interfaces detected: ${interfaces.size}")
            if (interfaces.isEmpty()) {
                onTraceStep?.invoke("connect_err", "no_lan_iface")
            }

            val probeResult = probeLanCamera(interfaces, gen)
            val probeIp = probeResult?.ipBytes?.let {
                runCatching { InetAddress.getByAddress(it) as? Inet4Address }.getOrNull()
            }?.takeIf { isPrivateLanIpv4(it) }
            val cachedIp = cachedLocalIp?.takeIf { it.isNotBlank() }?.let {
                runCatching { InetAddress.getByName(it) as? Inet4Address }.getOrNull()
            }?.takeIf { isPrivateLanIpv4(it) }
            val peerIp = probeIp ?: cachedIp

            if (peerIp == null) {
                Log.w(TAG, "LAN probe could not resolve local camera address")
                val err = if (cachedLocalIp.isNullOrBlank()) "probe_miss_no_cached" else "probe_miss_bad_cached"
                onTraceStep?.invoke("connect_err", err)
                return@withContext false
            }

            val tcpPort = probeResult?.tcpPort ?: fallbackPort.takeIf { it in 1..65535 } ?: Cs2Framing.LAN_SEARCH_PORT
            // Prefer CS2+TCP with 750ms deadline and TCP_NODELAY
            val tcpOk = tryConnectTcp(peerIp, tcpPort, gen)
            if (tcpOk) {
                onTraceStep?.invoke("connect_ok", if (probeIp != null) "tcp_probe" else "tcp_cached")
                startTcpReader(gen, listener)
                return@withContext true
            }

            // Fallback to UDP only if TCP fails
            val udpOk = tryConnectUdp(peerIp, fallbackPort.takeIf { it in 1..65535 } ?: Cs2Framing.LAN_SEARCH_PORT, gen)
            if (udpOk) {
                onTraceStep?.invoke("connect_ok", if (probeIp != null) "udp_probe" else "udp_cached")
                startUdpReader(gen, listener)
                return@withContext true
            }
            onTraceStep?.invoke("connect_err", "tcp_and_udp_failed")
            false
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            onTraceStep?.invoke("connect_err", e.javaClass.simpleName)
            false
        } finally {
            MicamTrace.endSectionSafe()
        }
    }

    fun sendMissCommand(cmd: Int, sealedPayload: ByteArray): Boolean {
        val gen = currentGeneration
        if (closed || gen == 0L) return false
        val seq = txCmdSeq.getAndIncrement() and 0xFFFF
        val frame = Cs2Framing.encodeDrwFrame(Cs2Framing.CH_CMD, seq, cmd, sealedPayload)
        return sendRawFrame(frame, gen)
    }

    fun sendAck(channel: Int, seq: Int) {
        val gen = currentGeneration
        if (closed || gen == 0L) return
        sendRawFrame(Cs2Framing.buildDrwAck(channel, seq), gen)
    }

    fun sendAlive() {
        val gen = currentGeneration
        if (closed || gen == 0L) return
        sendRawFrame(Cs2Framing.buildAlivePacket(), gen)
    }

    private fun sendRawFrame(cs2Frame: ByteArray, gen: Long): Boolean {
        if (closed || gen != currentGeneration) return false
        return try {
            val out = tcpOut
            if (out != null && tcpSocket?.isClosed == false) {
                val wrapped = Cs2Framing.wrapTcp(cs2Frame)
                synchronized(out) {
                    out.write(wrapped)
                    out.flush()
                }
                true
            } else {
                val sock = udpSocket
                val peer = udpPeer
                if (sock != null && peer != null && !sock.isClosed) {
                    sock.send(DatagramPacket(cs2Frame, cs2Frame.size, peer))
                    true
                } else {
                    false
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, LogSanitizer.sanitize("TX failed: ${e.message}"))
            false
        }
    }

    private fun probeLanCamera(interfaces: List<LanInterfaceInfo>, gen: Long): Cs2Framing.PunchResponse? {
        val searchPkt = Cs2Framing.buildLanSearchPacket()
        val targets = buildList {
            cachedLocalIp?.takeIf { it.isNotBlank() }?.let { ip ->
                val addr = runCatching { InetAddress.getByName(ip) as? Inet4Address }.getOrNull()
                if (addr != null && isPrivateLanIpv4(addr)) add(addr)
            }
            interfaces.forEach { iface ->
                iface.broadcast?.let { add(it) }
            }
        }.distinct()

        if (targets.isEmpty()) return null

        val sock = DatagramSocket().apply {
            broadcast = true
            soTimeout = TRIAL_DEADLINE_MS
        }
        return try {
            for (target in targets) {
                if (gen != currentGeneration || closed) return null
                runCatching {
                    sock.send(DatagramPacket(searchPkt, searchPkt.size, target, Cs2Framing.LAN_SEARCH_PORT))
                }
            }
            val buf = ByteArray(1500)
            val deadline = System.currentTimeMillis() + TRIAL_DEADLINE_MS
            while (System.currentTimeMillis() < deadline && gen == currentGeneration && !closed) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val slice = pkt.data.copyOfRange(pkt.offset, pkt.offset + pkt.length)
                    val parsed = Cs2Framing.parsePunchOrReady(slice, expectedUid)
                    if (parsed != null) {
                        val effectiveIp = parsed.ipBytes ?: pkt.address.address
                        return parsed.copy(ipBytes = effectiveIp)
                    }
                } catch (_: SocketTimeoutException) {
                    break
                }
            }
            null
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, LogSanitizer.sanitize("LAN probe error: ${e.message}"))
            onTraceStep?.invoke("connect_err", "probe_${e.javaClass.simpleName}")
            null
        } finally {
            runCatching { sock.close() }
        }
    }

    private fun tryConnectTcp(peerIp: Inet4Address, port: Int, gen: Long): Boolean {
        if (gen != currentGeneration || closed) return false
        val sock = Socket()
        return try {
            sock.tcpNoDelay = true
            sock.receiveBufferSize = 256 * 1024
            sock.soTimeout = READ_TIMEOUT_MS
            sock.connect(InetSocketAddress(peerIp, port), TRIAL_DEADLINE_MS)
            if (gen != currentGeneration || closed) {
                sock.close()
                return false
            }
            tcpSocket = sock
            tcpOut = BufferedOutputStream(sock.getOutputStream(), 16 * 1024)
            true
        } catch (ce: CancellationException) {
            runCatching { sock.close() }
            throw ce
        } catch (e: Exception) {
            runCatching { sock.close() }
            Log.d(TAG, LogSanitizer.sanitize("TCP trial declined: ${e.javaClass.simpleName}"))
            false
        }
    }

    private fun tryConnectUdp(peerIp: Inet4Address, port: Int, gen: Long): Boolean {
        if (gen != currentGeneration || closed) return false
        return try {
            val sock = DatagramSocket().apply {
                soTimeout = READ_TIMEOUT_MS
                receiveBufferSize = 256 * 1024
            }
            udpSocket = sock
            udpPeer = InetSocketAddress(peerIp, port)
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, LogSanitizer.sanitize("UDP fallback init failed: ${e.message}"))
            false
        }
    }

    private fun startTcpReader(gen: Long, listener: FrameListener) {
        val sock = tcpSocket ?: return
        Thread({
            val cmdChannel = Cs2DataChannel<Cs2Framing.DecodedDrwFrame>(maxBufferedPackets = 32, dropOldestOnFull = false)
            val videoChannel = Cs2DataChannel<Cs2Framing.DecodedDrwFrame>(maxBufferedPackets = 48, dropOldestOnFull = true)
            val audioChannel = Cs2DataChannel<Cs2Framing.DecodedDrwFrame>(maxBufferedPackets = 32, dropOldestOnFull = true)
            try {
                val input = BufferedInputStream(sock.getInputStream(), 64 * 1024)
                val hdr = ByteArray(8)
                while (!closed && gen == currentGeneration && !sock.isClosed) {
                    if (!readFully(input, hdr, 8)) break
                    val frameLen = Cs2Framing.readBe16(hdr, 0)
                    if (frameLen <= 0 || frameLen > MAX_CS2_FRAME_BYTES) break
                    val body = ByteArray(frameLen)
                    if (!readFully(input, body, frameLen)) break
                    if (gen != currentGeneration || closed) break
                    dispatchRawCs2(body, gen, cmdChannel, videoChannel, audioChannel, listener)
                }
            } catch (_: CancellationException) {
                // Clean exit
            } catch (e: Exception) {
                if (!closed && gen == currentGeneration) {
                    Log.w(TAG, LogSanitizer.sanitize("TCP reader ended: ${e.message}"))
                    onTraceStep?.invoke("connect_err", "tcp_rx_${e.javaClass.simpleName}")
                }
            } finally {
                if (gen == currentGeneration && !closed) {
                    listener.onDisconnected(gen, "tcp_closed")
                }
            }
        }, "cs2-tcp-rx-$gen").apply {
            isDaemon = true
            start()
        }
    }

    private fun startUdpReader(gen: Long, listener: FrameListener) {
        val sock = udpSocket ?: return
        Thread({
            val cmdChannel = Cs2DataChannel<Cs2Framing.DecodedDrwFrame>(maxBufferedPackets = 32, dropOldestOnFull = false)
            val videoChannel = Cs2DataChannel<Cs2Framing.DecodedDrwFrame>(maxBufferedPackets = 48, dropOldestOnFull = true)
            val audioChannel = Cs2DataChannel<Cs2Framing.DecodedDrwFrame>(maxBufferedPackets = 32, dropOldestOnFull = true)
            val buf = ByteArray(2048)
            try {
                while (!closed && gen == currentGeneration && !sock.isClosed) {
                    try {
                        val pkt = DatagramPacket(buf, buf.size)
                        sock.receive(pkt)
                        if (gen != currentGeneration || closed) break
                        val body = pkt.data.copyOfRange(pkt.offset, pkt.offset + pkt.length)
                        dispatchRawCs2(body, gen, cmdChannel, videoChannel, audioChannel, listener)
                    } catch (_: SocketTimeoutException) {
                        sendAlive()
                    }
                }
            } catch (_: CancellationException) {
                // Clean exit
            } catch (e: Exception) {
                if (!closed && gen == currentGeneration) {
                    Log.w(TAG, LogSanitizer.sanitize("UDP reader ended: ${e.message}"))
                    onTraceStep?.invoke("connect_err", "udp_rx_${e.javaClass.simpleName}")
                }
            } finally {
                if (gen == currentGeneration && !closed) {
                    listener.onDisconnected(gen, "udp_closed")
                }
            }
        }, "cs2-udp-rx-$gen").apply {
            isDaemon = true
            start()
        }
    }

    private fun dispatchRawCs2(
        raw: ByteArray,
        gen: Long,
        cmdChannel: Cs2DataChannel<Cs2Framing.DecodedDrwFrame>,
        videoChannel: Cs2DataChannel<Cs2Framing.DecodedDrwFrame>,
        audioChannel: Cs2DataChannel<Cs2Framing.DecodedDrwFrame>,
        listener: FrameListener,
    ) {
        if (raw.size < 2 || raw[0] != Cs2Framing.MAGIC_F1) return
        when (raw[1]) {
            Cs2Framing.MSG_ALIVE -> sendRawFrame(Cs2Framing.buildAliveAckPacket(), gen)
            Cs2Framing.MSG_CLOSE -> listener.onDisconnected(gen, "peer_close")
            Cs2Framing.MSG_DRW -> {
                val frame = Cs2Framing.decodeDrwFrame(raw) ?: return
                sendAck(frame.channel, frame.seq)
                val ordered = when (frame.channel) {
                    Cs2Framing.CH_CMD -> cmdChannel.push(frame.seq, frame)
                    Cs2Framing.CH_VIDEO -> videoChannel.push(frame.seq, frame)
                    Cs2Framing.CH_AUDIO -> audioChannel.push(frame.seq, frame)
                    else -> listOf(frame)
                }
                for (item in ordered) {
                    if (gen != currentGeneration || closed) return
                    listener.onFrame(gen, item)
                }
            }
        }
    }

    private fun readFully(input: BufferedInputStream, target: ByteArray, length: Int): Boolean {
        var off = 0
        while (off < length) {
            val read = input.read(target, off, length - off)
            if (read <= 0) return false
            off += read
        }
        return true
    }

    override fun close() {
        closeInternal()
    }

    private fun closeInternal() {
        closed = true
        currentGeneration = sessionGenCounter.incrementAndGet()
        val sock = tcpSocket
        val out = tcpOut
        val udp = udpSocket
        tcpOut = null
        tcpSocket = null
        udpSocket = null
        udpPeer = null
        // Close raw socket FIRST (no flush stall) so any blocked I/O aborts immediately.
        runCatching { sock?.soTimeout = CLOSE_TIMEOUT_MS }
        runCatching { sock?.close() }
        runCatching { out?.close() }
        runCatching { udp?.close() }
    }

    companion object {
        private const val TAG = "Cs2LanTransport"
        private const val TRIAL_DEADLINE_MS = 750
        private const val READ_TIMEOUT_MS = 4000
        private const val CLOSE_TIMEOUT_MS = 300
        private const val MAX_CS2_FRAME_BYTES = 256 * 1024

        fun isPrivateLanIpv4(addr: Inet4Address): Boolean =
            addr.isSiteLocalAddress || addr.isLinkLocalAddress

        /**
         * Enumerates active non-loopback IPv4 interfaces (wlan0, eth0, etc.) without
         * restricting to phone SoftAP interfaces or calling bindProcessToNetwork().
         */
        fun enumerateLanInterfaces(): List<LanInterfaceInfo> {
            val result = mutableListOf<LanInterfaceInfo>()
            runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
                while (interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                    for (ia in nif.interfaceAddresses) {
                        val addr = ia.address as? Inet4Address ?: continue
                        if (addr.isLoopbackAddress) continue
                        val bcast = ia.broadcast as? Inet4Address
                        result.add(LanInterfaceInfo(nif.name, addr, bcast))
                    }
                }
            }
            return result
        }
    }
}
