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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class LanInterfaceInfo(
    val name: String,
    val address: Inet4Address,
    val broadcast: Inet4Address?,
)

/**
 * Pure-Kotlin per-generation single-fire disconnect guard backed by AtomicBoolean.
 */
internal class GenerationDisconnectGuard {
    private val fired = AtomicBoolean(false)

    @Volatile
    private var activeGen: Long = 0L

    fun begin(gen: Long) {
        activeGen = gen
        fired.set(false)
    }

    fun tryAcquireFire(gen: Long): Boolean =
        gen == activeGen && fired.compareAndSet(false, true)
}

/**
 * Local-LAN CS2 transport for Android TV (wlan0 / eth0, never SoftAP-only or bindProcessToNetwork).
 *
 * Implements the verified 2-stage CS2 dial:
 *  - Stage 1: send `[0xF1, 0x30, 0x00, 0x00]` to cached local IP + subnet broadcasts on UDP 32108
 *    (up to 4 trials × 750ms) and accept 24-byte `0xF1 0x41 0x00 0x14 <20B UID>`.
 *  - Stage 2: echo the exact 24-byte punch reply back to `(peerAddr, peerPort)` (up to 4 trials × 750ms):
 *    - `CS2+TCP` (preferred, 1 retry): expects `0xF1 0x43`, closes UDP socket, connects TCP with `TCP_NODELAY`.
 *    - `CS2+UDP` (fallback): expects `0xF1 0x42`, keeps that exact `DatagramSocket`.
 *
 * Reassembles byte-stream `[BE32 frameSize][frameBytes]` frames on `ch=0` (commands) and `ch=2` (media).
 */
class Cs2LanTransport(
    private val expectedUid: String,
    private val cachedLocalIp: String?,
    private val fallbackPort: Int,
    private val onTraceStep: ((step: String, detail: String) -> Unit)? = null,
) : Closeable {

    private class PendingAck(val channel: Int, val seq: Int) {
        val lock = Object()
        @Volatile
        var acked = false
    }

    private data class Stage1Hit(
        val sock: DatagramSocket,
        val peerAddr: InetAddress,
        val peerPort: Int,
        val reply24: ByteArray,
        val sourceLabel: String,
        val alreadyReadyTcp: Boolean,
        val alreadyReadyUdp: Boolean,
    )

    private val sessionGenCounter = AtomicLong(0L)
    private val disconnectGuard = GenerationDisconnectGuard()
    private val lastAliveSentMs = AtomicLong(0L)
    private val pingsSent = AtomicLong(0L)
    private val txCmdSeq = AtomicInteger(0)
    private val cmdChannel = Cs2StreamChannel(maxQueuedFrames = 64, dropOldestOnFull = false)
    private val mediaChannel = Cs2StreamChannel(maxQueuedFrames = 96, dropOldestOnFull = true)
    private val pendingAcks = CopyOnWriteArrayList<PendingAck>()
    private val isTcpMode = AtomicBoolean(false)

    @Volatile
    var currentGeneration: Long = 0L
        private set

    @Volatile
    private var keepaliveThread: Thread? = null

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
        get() = !closed && (
            (isTcpMode.get() && tcpSocket?.isConnected == true && tcpSocket?.isClosed == false) ||
                (!isTcpMode.get() && udpSocket?.isClosed == false && udpPeer != null)
            )

    val droppedMediaFrames: Long
        get() = mediaChannel.droppedFrames

    suspend fun connect(onDisconnected: (generation: Long, reason: String) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            MicamTrace.beginSectionSafe("cs2.connect")
            try {
                closeInternal()
                closed = false
                cmdChannel.reset()
                mediaChannel.reset()
                txCmdSeq.set(0)
                lastAliveSentMs.set(0L)
                pingsSent.set(0L)
                val gen = sessionGenCounter.incrementAndGet()
                currentGeneration = gen
                disconnectGuard.begin(gen)

                val interfaces = enumerateLanInterfaces()
                Log.d(TAG, "LAN interfaces detected: ${interfaces.size}")
                if (interfaces.isEmpty()) {
                    onTraceStep?.invoke("connect_err", "no_lan_iface")
                }

                val targets = buildProbeTargets(interfaces)
                if (targets.isEmpty()) {
                    onTraceStep?.invoke("connect_err", "probe_miss_no_targets")
                    return@withContext false
                }

                // Prefer CS2+TCP with 1 retry (total 2 attempts), falling back to CS2+UDP on 0x42 or failure.
                var fallbackUdpHit: Stage1Hit? = null
                for (tcpAttempt in 0 until TCP_ATTEMPTS) {
                    if (closed || gen != currentGeneration) return@withContext false
                    val hit = runStage1Punch(targets, gen) ?: continue
                    if (hit.alreadyReadyTcp) {
                        val sock = hit.sock
                        runCatching { sock.close() }
                        if (openTcpSocket(hit.peerAddr, hit.peerPort, gen)) {
                            onTraceStep?.invoke("connect_ok", "tcp_${hit.sourceLabel}")
                            sendKeepalivePing(gen)
                            startKeepaliveTicker(gen)
                            startTcpReader(gen, onDisconnected)
                            return@withContext true
                        }
                        continue
                    }
                    if (hit.alreadyReadyUdp) {
                        fallbackUdpHit = hit
                        break
                    }

                    val stage2 = runStage2Echo(hit, expectTcp = true, gen = gen)
                    when (stage2) {
                        Stage2Result.READY_TCP -> {
                            runCatching { hit.sock.close() }
                            if (openTcpSocket(hit.peerAddr, hit.peerPort, gen)) {
                                onTraceStep?.invoke("connect_ok", "tcp_${hit.sourceLabel}")
                                sendKeepalivePing(gen)
                                startKeepaliveTicker(gen)
                                startTcpReader(gen, onDisconnected)
                                return@withContext true
                            }
                        }
                        Stage2Result.READY_UDP -> {
                            fallbackUdpHit = hit
                            break
                        }
                        Stage2Result.FAILED -> {
                            runCatching { hit.sock.close() }
                        }
                    }
                }

                if (fallbackUdpHit != null && !closed && gen == currentGeneration) {
                    if (attachUdpSocket(fallbackUdpHit, gen)) {
                        onTraceStep?.invoke("connect_ok", "udp_${fallbackUdpHit.sourceLabel}")
                        startUdpReader(gen, onDisconnected)
                        return@withContext true
                    } else {
                        runCatching { fallbackUdpHit.sock.close() }
                    }
                }

                // Dedicated CS2+UDP fallback pass if TCP attempts didn't yield 0x42/0x43
                if (!closed && gen == currentGeneration) {
                    val udpHit = runStage1Punch(targets, gen)
                    if (udpHit != null) {
                        val ok = udpHit.alreadyReadyUdp ||
                            runStage2Echo(udpHit, expectTcp = false, gen = gen) == Stage2Result.READY_UDP
                        if (ok && attachUdpSocket(udpHit, gen)) {
                            onTraceStep?.invoke("connect_ok", "udp_${udpHit.sourceLabel}")
                            startUdpReader(gen, onDisconnected)
                            return@withContext true
                        }
                        runCatching { udpHit.sock.close() }
                    }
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

    fun writeCommand(cmd: Int, payload: ByteArray): Boolean {
        val gen = currentGeneration
        if (closed || gen == 0L) return false
        val seq = txCmdSeq.getAndIncrement() and 0xFFFF
        val frame = Cs2Framing.marshalCmd(Cs2Framing.CH_CMD, seq, cmd, payload)
        if (isTcpMode.get()) {
            return sendRawFrame(frame, gen)
        }
        val waiter = PendingAck(Cs2Framing.CH_CMD, seq)
        pendingAcks.add(waiter)
        return try {
            for (attempt in 0 until UDP_ACK_MAX_TRIES) {
                if (closed || gen != currentGeneration) return false
                if (!sendRawFrame(frame, gen)) return false
                val deadline = System.currentTimeMillis() + UDP_ACK_TIMEOUT_MS
                synchronized(waiter.lock) {
                    while (!waiter.acked && !closed && gen == currentGeneration) {
                        val remaining = deadline - System.currentTimeMillis()
                        if (remaining <= 0L) break
                        runCatching { waiter.lock.wait(remaining) }
                    }
                    if (waiter.acked) return true
                }
            }
            false
        } finally {
            pendingAcks.remove(waiter)
        }
    }

    fun readCommand(timeoutMs: Long): ByteArray? = cmdChannel.pollFrame(timeoutMs)

    fun readMediaFrame(timeoutMs: Long): ByteArray? = mediaChannel.pollFrame(timeoutMs)

    fun sendAck(channel: Int, seq: Int) {
        val gen = currentGeneration
        if (closed || gen == 0L) return
        sendRawFrame(Cs2Framing.buildDrwAck(channel, seq), gen)
    }

    fun sendAlive() {
        val gen = currentGeneration
        if (closed || gen == 0L) return
        sendKeepalivePing(gen)
    }

    private fun sendKeepalivePing(gen: Long) {
        if (closed || gen != currentGeneration) return
        lastAliveSentMs.set(System.currentTimeMillis())
        if (sendRawFrame(Cs2Framing.buildAlivePacket(), gen)) {
            pingsSent.incrementAndGet()
        }
    }

    private fun maybeSendKeepalive(gen: Long) {
        if (closed || gen != currentGeneration) return
        val now = System.currentTimeMillis()
        val prev = lastAliveSentMs.get()
        if (now - prev >= KEEPALIVE_INTERVAL_MS && lastAliveSentMs.compareAndSet(prev, now)) {
            if (sendRawFrame(Cs2Framing.buildAlivePacket(), gen)) {
                pingsSent.incrementAndGet()
            }
        }
    }

    private fun startKeepaliveTicker(gen: Long) {
        keepaliveThread?.interrupt()
        val ticker = Thread({
            try {
                while (!closed && gen == currentGeneration) {
                    Thread.sleep(KEEPALIVE_INTERVAL_MS)
                    if (closed || gen != currentGeneration) break
                    maybeSendKeepalive(gen)
                }
            } catch (_: InterruptedException) {
                // Clean stop from closeInternal()
            }
        }, "cs2-ping-$gen").apply {
            isDaemon = true
            start()
        }
        keepaliveThread = ticker
    }

    private fun sendRawFrame(cs2Frame: ByteArray, gen: Long): Boolean {
        if (closed || gen != currentGeneration) return false
        return try {
            if (isTcpMode.get()) {
                val out = tcpOut ?: return false
                val sock = tcpSocket ?: return false
                if (sock.isClosed) return false
                val wrapped = Cs2Framing.wrapTcp(cs2Frame)
                synchronized(out) {
                    out.write(wrapped)
                    out.flush()
                }
                true
            } else {
                val sock = udpSocket ?: return false
                val peer = udpPeer ?: return false
                if (sock.isClosed) return false
                synchronized(sock) {
                    sock.send(DatagramPacket(cs2Frame, cs2Frame.size, peer))
                }
                true
            }
        } catch (e: Exception) {
            Log.w(TAG, LogSanitizer.sanitize("TX failed: ${e.javaClass.simpleName}"))
            false
        }
    }

    private enum class Stage2Result {
        READY_TCP,
        READY_UDP,
        FAILED,
    }

    private fun buildProbeTargets(interfaces: List<LanInterfaceInfo>): List<Pair<Inet4Address, String>> {
        val out = LinkedHashMap<String, Pair<Inet4Address, String>>()
        cachedLocalIp?.takeIf { it.isNotBlank() }?.let { ip ->
            val addr = runCatching { InetAddress.getByName(ip) as? Inet4Address }.getOrNull()
            if (addr != null && isPrivateLanIpv4(addr)) {
                out[addr.hostAddress ?: "cached"] = addr to "cached"
            }
        }
        interfaces.forEach { iface ->
            iface.broadcast?.let { bcast ->
                val key = bcast.hostAddress ?: return@let
                out.putIfAbsent(key, bcast to "probe")
            }
        }
        return out.values.toList()
    }

    private fun runStage1Punch(
        targets: List<Pair<Inet4Address, String>>,
        gen: Long,
    ): Stage1Hit? {
        val port = fallbackPort.takeIf { it in 1..65535 } ?: Cs2Framing.LAN_SEARCH_PORT
        val searchPkt = Cs2Framing.buildLanSearchPacket()
        val sock = try {
            DatagramSocket().apply {
                broadcast = true
                receiveBufferSize = SOCKET_RX_BUFFER_BYTES
                soTimeout = TRIAL_DEADLINE_MS
            }
        } catch (e: Exception) {
            Log.w(TAG, LogSanitizer.sanitize("UDP socket init failed: ${e.javaClass.simpleName}"))
            return null
        }

        val buf = ByteArray(2048)
        try {
            for (trial in 0 until DIAL_TRIALS) {
                if (closed || gen != currentGeneration) {
                    runCatching { sock.close() }
                    return null
                }
                for ((target, _) in targets) {
                    runCatching {
                        sock.send(DatagramPacket(searchPkt, searchPkt.size, target, port))
                    }
                }
                val deadline = System.currentTimeMillis() + TRIAL_DEADLINE_MS
                while (System.currentTimeMillis() < deadline && !closed && gen == currentGeneration) {
                    try {
                        val remaining = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1)
                        sock.soTimeout = remaining
                        val pkt = DatagramPacket(buf, buf.size)
                        sock.receive(pkt)
                        val slice = pkt.data.copyOfRange(pkt.offset, pkt.offset + pkt.length)
                        val parsed = Cs2Framing.parsePunchOrReady(slice, expectedUid) ?: continue
                        val msgType = slice[1]
                        val sourceLabel = if (isSameAsCached(pkt.address)) "cached" else "probe"
                        return Stage1Hit(
                            sock = sock,
                            peerAddr = pkt.address,
                            peerPort = pkt.port,
                            reply24 = parsed.rawReply24,
                            sourceLabel = sourceLabel,
                            alreadyReadyTcp = msgType == Cs2Framing.MSG_P2P_RDY_TCP,
                            alreadyReadyUdp = msgType == Cs2Framing.MSG_P2P_RDY,
                        )
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                }
            }
        } catch (ce: CancellationException) {
            runCatching { sock.close() }
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, LogSanitizer.sanitize("Stage1 punch error: ${e.javaClass.simpleName}"))
        }
        runCatching { sock.close() }
        return null
    }

    private fun runStage2Echo(
        hit: Stage1Hit,
        expectTcp: Boolean,
        gen: Long,
    ): Stage2Result {
        val sock = hit.sock
        val buf = ByteArray(2048)
        return try {
            for (trial in 0 until DIAL_TRIALS) {
                if (closed || gen != currentGeneration) return Stage2Result.FAILED
                runCatching {
                    sock.send(DatagramPacket(hit.reply24, hit.reply24.size, hit.peerAddr, hit.peerPort))
                }
                val deadline = System.currentTimeMillis() + TRIAL_DEADLINE_MS
                while (System.currentTimeMillis() < deadline && !closed && gen == currentGeneration) {
                    try {
                        val remaining = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1)
                        sock.soTimeout = remaining
                        val pkt = DatagramPacket(buf, buf.size)
                        sock.receive(pkt)
                        if (pkt.length < 4 || pkt.data[pkt.offset] != Cs2Framing.MAGIC_F1) continue
                        val msgType = pkt.data[pkt.offset + 1]
                        if (msgType == Cs2Framing.MSG_P2P_RDY_TCP) {
                            return Stage2Result.READY_TCP
                        }
                        if (msgType == Cs2Framing.MSG_P2P_RDY) {
                            if (!expectTcp) return Stage2Result.READY_UDP
                            return Stage2Result.READY_UDP
                        }
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                }
            }
            Stage2Result.FAILED
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, LogSanitizer.sanitize("Stage2 echo error: ${e.javaClass.simpleName}"))
            Stage2Result.FAILED
        }
    }

    private fun isSameAsCached(addr: InetAddress): Boolean {
        val cached = cachedLocalIp?.takeIf { it.isNotBlank() } ?: return false
        return runCatching { InetAddress.getByName(cached) == addr }.getOrDefault(false)
    }

    private fun openTcpSocket(peerAddr: InetAddress, peerPort: Int, gen: Long): Boolean {
        if (closed || gen != currentGeneration) return false
        val sock = Socket()
        return try {
            sock.tcpNoDelay = true
            sock.receiveBufferSize = SOCKET_RX_BUFFER_BYTES
            sock.soTimeout = READ_TIMEOUT_MS
            sock.connect(InetSocketAddress(peerAddr, peerPort), TCP_CONNECT_TIMEOUT_MS)
            if (closed || gen != currentGeneration) {
                runCatching { sock.close() }
                return false
            }
            tcpSocket = sock
            tcpOut = BufferedOutputStream(sock.getOutputStream(), 16 * 1024)
            isTcpMode.set(true)
            true
        } catch (ce: CancellationException) {
            runCatching { sock.close() }
            throw ce
        } catch (e: Exception) {
            runCatching { sock.close() }
            Log.d(TAG, LogSanitizer.sanitize("TCP connect declined: ${e.javaClass.simpleName}"))
            false
        }
    }

    private fun attachUdpSocket(hit: Stage1Hit, gen: Long): Boolean {
        if (closed || gen != currentGeneration) return false
        return try {
            hit.sock.soTimeout = READ_TIMEOUT_MS
            hit.sock.receiveBufferSize = SOCKET_RX_BUFFER_BYTES
            udpSocket = hit.sock
            udpPeer = InetSocketAddress(hit.peerAddr, hit.peerPort)
            isTcpMode.set(false)
            true
        } catch (e: Exception) {
            Log.w(TAG, LogSanitizer.sanitize("UDP attach failed: ${e.javaClass.simpleName}"))
            false
        }
    }

    private fun startTcpReader(gen: Long, onDisconnected: (generation: Long, reason: String) -> Unit) {
        val sock = tcpSocket ?: return
        Thread({
            try {
                val input = BufferedInputStream(sock.getInputStream(), 64 * 1024)
                val hdr = ByteArray(8)
                while (!closed && gen == currentGeneration && !sock.isClosed) {
                    if (!readFullyWithKeepalive(input, hdr, 8, gen)) break
                    val frameLen = Cs2Framing.readBe16(hdr, 0)
                    if (frameLen <= 0 || frameLen > MAX_CS2_FRAME_BYTES) break
                    val body = ByteArray(frameLen)
                    if (!readFullyWithKeepalive(input, body, frameLen, gen)) break
                    if (closed || gen != currentGeneration) break
                    dispatchRawCs2(body, gen, isUdp = false, onDisconnected = onDisconnected)
                    maybeSendKeepalive(gen)
                }
            } catch (_: CancellationException) {
                // Clean exit
            } catch (e: Exception) {
                if (!closed && gen == currentGeneration) {
                    Log.w(TAG, LogSanitizer.sanitize("TCP reader ended: ${e.javaClass.simpleName}"))
                    onTraceStep?.invoke("connect_err", "tcp_rx_${e.javaClass.simpleName}")
                }
            } finally {
                if (gen == currentGeneration) {
                    cmdChannel.close()
                    mediaChannel.close()
                    wakeAllAckWaiters()
                    if (!closed) {
                        notifyDisconnectedOnce(gen, "tcp_closed", onDisconnected)
                    }
                }
            }
        }, "cs2-tcp-rx-$gen").apply {
            isDaemon = true
            start()
        }
    }

    private fun startUdpReader(gen: Long, onDisconnected: (generation: Long, reason: String) -> Unit) {
        val sock = udpSocket ?: return
        Thread({
            val buf = ByteArray(4096)
            try {
                while (!closed && gen == currentGeneration && !sock.isClosed) {
                    try {
                        val pkt = DatagramPacket(buf, buf.size)
                        sock.receive(pkt)
                        if (closed || gen != currentGeneration) break
                        val body = pkt.data.copyOfRange(pkt.offset, pkt.offset + pkt.length)
                        dispatchRawCs2(body, gen, isUdp = true, onDisconnected = onDisconnected)
                        maybeSendKeepalive(gen)
                    } catch (_: SocketTimeoutException) {
                        sendKeepalivePing(gen)
                    }
                }
            } catch (_: CancellationException) {
                // Clean exit
            } catch (e: Exception) {
                if (!closed && gen == currentGeneration) {
                    Log.w(TAG, LogSanitizer.sanitize("UDP reader ended: ${e.javaClass.simpleName}"))
                    onTraceStep?.invoke("connect_err", "udp_rx_${e.javaClass.simpleName}")
                }
            } finally {
                if (gen == currentGeneration) {
                    cmdChannel.close()
                    mediaChannel.close()
                    wakeAllAckWaiters()
                    if (!closed) {
                        notifyDisconnectedOnce(gen, "udp_closed", onDisconnected)
                    }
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
        isUdp: Boolean,
        onDisconnected: (generation: Long, reason: String) -> Unit,
    ) {
        if (raw.size < 2 || raw[0] != Cs2Framing.MAGIC_F1) return
        val msgType = raw[1]
        if (msgType == Cs2Framing.MSG_CLOSE || msgType == Cs2Framing.MSG_CLOSE_ALT) {
            if (gen == currentGeneration) {
                val closeHex = (msgType.toInt() and 0xFF).toString(16)
                val sent = pingsSent.get()
                onTraceStep?.invoke("peer_close", "0x$closeHex:$sent")
                closed = true
                keepaliveThread?.interrupt()
                cmdChannel.close()
                mediaChannel.close()
                wakeAllAckWaiters()
                notifyDisconnectedOnce(gen, "peer_close_0x$closeHex", onDisconnected)
            }
            return
        }
        if (raw.size < 4 || Cs2Framing.readBe16(raw, 2) != raw.size - 4) return

        when (msgType) {
            Cs2Framing.MSG_ALIVE -> sendRawFrame(Cs2Framing.buildAliveAckPacket(), gen)
            Cs2Framing.MSG_ALIVE_ACK -> Unit // Keepalive ACK; never treat as close.
            Cs2Framing.MSG_DRW_ACK -> notifyAckWaiters(raw)
            Cs2Framing.MSG_DRW -> {
                if (raw.size < 8 || raw[4] != Cs2Framing.MSG_DRW_ACK) return
                val ch = raw[5].toInt() and 0xFF
                val seq = Cs2Framing.readBe16(raw, 6)
                val chunk = raw.copyOfRange(8, raw.size)
                if (isUdp) {
                    sendAck(ch, seq)
                } else {
                    maybeSendKeepalive(gen)
                }
                when (ch) {
                    Cs2Framing.CH_CMD -> {
                        if (isUdp) cmdChannel.pushSeq(seq, chunk) else cmdChannel.push(chunk)
                    }
                    Cs2Framing.CH_MEDIA_RX -> {
                        if (isUdp) mediaChannel.pushSeq(seq, chunk) else mediaChannel.push(chunk)
                    }
                }
            }
        }
    }

    private fun notifyDisconnectedOnce(
        gen: Long,
        reason: String,
        onDisconnected: (generation: Long, reason: String) -> Unit,
    ) {
        if (disconnectGuard.tryAcquireFire(gen)) {
            onDisconnected(gen, reason)
        }
    }

    private fun notifyAckWaiters(raw: ByteArray) {
        for (waiter in pendingAcks) {
            if (Cs2Framing.isDrwAckMatching(raw, waiter.channel, waiter.seq)) {
                synchronized(waiter.lock) {
                    waiter.acked = true
                    waiter.lock.notifyAll()
                }
            }
        }
    }

    private fun wakeAllAckWaiters() {
        for (waiter in pendingAcks) {
            synchronized(waiter.lock) {
                waiter.lock.notifyAll()
            }
        }
    }

    private fun readFullyWithKeepalive(
        input: BufferedInputStream,
        target: ByteArray,
        length: Int,
        gen: Long,
    ): Boolean {
        var off = 0
        var idleTimeouts = 0
        while (off < length && !closed && gen == currentGeneration) {
            try {
                val read = input.read(target, off, length - off)
                if (read <= 0) return false
                off += read
                idleTimeouts = 0
            } catch (_: SocketTimeoutException) {
                sendAlive()
                idleTimeouts++
                if (off > 0 && idleTimeouts >= MAX_MID_FRAME_TIMEOUTS) return false
                if (idleTimeouts >= MAX_IDLE_TIMEOUTS) return false
            }
        }
        return off == length
    }

    override fun close() {
        closeInternal()
    }

    private fun closeInternal() {
        closed = true
        currentGeneration = sessionGenCounter.incrementAndGet()
        val ticker = keepaliveThread
        keepaliveThread = null
        ticker?.interrupt()
        cmdChannel.close()
        mediaChannel.close()
        wakeAllAckWaiters()
        val sock = tcpSocket
        val out = tcpOut
        val udp = udpSocket
        tcpOut = null
        tcpSocket = null
        udpSocket = null
        udpPeer = null
        isTcpMode.set(false)
        // Close raw socket FIRST (no flush stall) so blocked reads abort immediately.
        runCatching { sock?.soTimeout = CLOSE_TIMEOUT_MS }
        runCatching { sock?.close() }
        runCatching { out?.close() }
        runCatching { udp?.close() }
    }

    companion object {
        private const val TAG = "Cs2LanTransport"
        private const val DIAL_TRIALS = 4
        private const val TCP_ATTEMPTS = 2
        private const val TRIAL_DEADLINE_MS = 750
        private const val TCP_CONNECT_TIMEOUT_MS = 3_000
        private const val READ_TIMEOUT_MS = 4_000
        private const val KEEPALIVE_INTERVAL_MS = 1_000L
        private const val CLOSE_TIMEOUT_MS = 300
        private const val UDP_ACK_TIMEOUT_MS = 550L
        private const val UDP_ACK_MAX_TRIES = 4
        private const val MAX_MID_FRAME_TIMEOUTS = 3
        private const val MAX_IDLE_TIMEOUTS = 10
        private const val SOCKET_RX_BUFFER_BYTES = 2 * 1024 * 1024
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
