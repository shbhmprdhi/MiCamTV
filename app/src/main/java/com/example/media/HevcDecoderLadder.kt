package com.example.media

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.example.protocol.miss.VideoQuality
import com.example.security.LogSanitizer
import com.example.security.MicamTrace
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-Kotlin HW-stall retry policy (retries HW once before switching to SW fallback).
 */
internal class DecoderStallPolicy {
    enum class Action {
        RETRY_HW,
        SWITCH_SW,
        QUALITY_STALLED,
    }

    var usingSoftwareFallback: Boolean = false
        private set

    var hwStallRetried: Boolean = false
        private set

    fun reset() {
        usingSoftwareFallback = false
        hwStallRetried = false
    }

    fun resetRetryOnly() {
        hwStallRetried = false
    }

    fun forceSoftware() {
        usingSoftwareFallback = true
    }

    fun onFrameRendered() {
        hwStallRetried = false
    }

    fun onFailure(): Action = when {
        !usingSoftwareFallback && !hwStallRetried -> {
            hwStallRetried = true
            Action.RETRY_HW
        }
        !usingSoftwareFallback -> {
            usingSoftwareFallback = true
            Action.SWITCH_SW
        }
        else -> Action.QUALITY_STALLED
    }
}

/**
 * Pure-Kotlin surface-attach decision policy so swapping surfaces never needlessly resets
 * an active decoder's IDR gate or triggers a multi-second GOP wait.
 */
internal object SurfaceAttachPolicy {
    enum class Action {
        IGNORE,
        DETACH_RELEASE,
        SET_OUTPUT_SURFACE,
        WAIT_IDR_RESET,
        STORE_ONLY,
    }

    fun decide(
        isSameSurface: Boolean,
        isNull: Boolean,
        isValid: Boolean,
        hasActiveCodec: Boolean,
        awaitingIdr: Boolean,
    ): Action = when {
        isSameSurface -> Action.IGNORE
        isNull -> Action.DETACH_RELEASE
        !isValid -> Action.IGNORE
        hasActiveCodec -> Action.SET_OUTPUT_SURFACE
        !awaitingIdr -> Action.WAIT_IDR_RESET
        else -> Action.STORE_ONLY
    }
}

/**
 * Single-threaded HandlerThread HEVC decoder actor per camera.
 * Implements HW-first selection, SW fallback (c2.android.hevc.decoder),
 * canonical 4-byte Annex-B normalization, strict IDR_QUEUE gate,
 * per-frame SPS resolution gating, aggressive frame shedding on backlog,
 * and ADB-gated 5s Perfetto/logcat telemetry (never updates Compose per frame).
 */
class HevcDecoderLadder(
    private val camLabel: String,
    private val onFirstFrameRendered: (VideoQuality) -> Unit,
    private val onQualityStalled: (VideoQuality) -> Unit,
    private val onFirstIdrSeen: ((bytes: Int) -> Unit)? = null,
) {
    private val thread = HandlerThread("hevc-$camLabel").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile
    private var outputSurface: Surface? = null

    @Volatile
    private var activeCodec: MediaCodec? = null

    @Volatile
    private var activeCodecName: String = "none"

    @Volatile
    private var activeCodecIsHw: Boolean = true

    private val stallPolicy = DecoderStallPolicy()

    @Volatile
    private var currentQuality: VideoQuality = VideoQuality.Q_360P

    @Volatile
    private var configuredDims: VideoDimensions? = null

    @Volatile
    private var lastRenderedAtMs: Long = 0L

    @Volatile
    private var released = false

    private val queuedFrames = AtomicInteger(0)
    private val pendingResync = AtomicBoolean(false)

    // Perf counters (read/logged at most once per 5s when MiCamTrace is VERBOSE)
    private val droppedBacklogFrames = AtomicLong(0L)
    private val idrWaitDrops = AtomicLong(0L)
    private var perfWindowStartMs: Long = 0L
    private var decodedInWindow: Long = 0L
    private var decodeSamplesInWindow: Long = 0L
    private var decodeTimeSumUs: Long = 0L
    private var decodeTimeMaxUs: Long = 0L

    private val idrGate = IdrGateStateMachine(
        VideoDimensions(VideoQuality.Q_360P.targetWidth, VideoQuality.Q_360P.targetHeight),
    )
    private var firstFrameReported = false

    fun attachSurface(surface: Surface?) {
        handler.post {
            if (released) return@post
            val codec = activeCodec
            val action = SurfaceAttachPolicy.decide(
                isSameSurface = outputSurface === surface,
                isNull = surface == null,
                isValid = surface?.isValid == true,
                hasActiveCodec = codec != null,
                awaitingIdr = idrGate.awaitingIdr,
            )
            when (action) {
                SurfaceAttachPolicy.Action.IGNORE -> Unit
                SurfaceAttachPolicy.Action.DETACH_RELEASE -> {
                    outputSurface = null
                    firstFrameReported = false
                    lastRenderedAtMs = 0L
                    releaseCodecInternal()
                }
                SurfaceAttachPolicy.Action.SET_OUTPUT_SURFACE -> {
                    val targetSurface = surface ?: return@post
                    val active = codec ?: return@post
                    outputSurface = targetSurface
                    val d = configuredDims
                    val swapped = try {
                        active.setOutputSurface(targetSurface)
                        true
                    } catch (e: Exception) {
                        Log.w(TAG, LogSanitizer.sanitize("setOutputSurface failed: ${e.javaClass.simpleName}"))
                        MicamTrace.logHevc(
                            camLabel = camLabel,
                            step = "surface_swap",
                            codec = activeCodecName,
                            hw = activeCodecIsHw,
                            w = d?.width ?: 0,
                            h = d?.height ?: 0,
                            err = e.javaClass.simpleName,
                        )
                        false
                    }
                    if (swapped) {
                        MicamTrace.logHevc(
                            camLabel = camLabel,
                            step = "surface_swap",
                            codec = activeCodecName,
                            hw = activeCodecIsHw,
                            w = d?.width ?: 0,
                            h = d?.height ?: 0,
                        )
                    } else {
                        firstFrameReported = false
                        lastRenderedAtMs = 0L
                        releaseCodecInternal()
                        idrGate.reset(VideoDimensions(currentQuality.targetWidth, currentQuality.targetHeight))
                    }
                }
                SurfaceAttachPolicy.Action.WAIT_IDR_RESET -> {
                    outputSurface = surface
                    idrGate.reset(VideoDimensions(currentQuality.targetWidth, currentQuality.targetHeight))
                }
                SurfaceAttachPolicy.Action.STORE_ONLY -> {
                    outputSurface = surface
                }
            }
        }
    }

    fun setTargetQuality(quality: VideoQuality) {
        handler.post {
            if (released) return@post
            MicamTrace.section("hevc.reconfig") {
                currentQuality = quality
                firstFrameReported = false
                stallPolicy.reset()
                lastRenderedAtMs = 0L
                idrGate.reset(VideoDimensions(quality.targetWidth, quality.targetHeight))
                releaseCodecInternal()
                resetPerfWindow(System.currentTimeMillis())
            }
        }
    }

    fun stopCodec() {
        handler.post {
            if (released) return@post
            firstFrameReported = false
            stallPolicy.resetRetryOnly()
            lastRenderedAtMs = 0L
            idrGate.reset(VideoDimensions(currentQuality.targetWidth, currentQuality.targetHeight))
            releaseCodecInternal()
            resetPerfWindow(System.currentTimeMillis())
        }
    }

    fun submitFrame(rawAnnexB: ByteArray, ptsUs: Long) {
        if (released || rawAnnexB.isEmpty()) return
        if (queuedFrames.get() >= MAX_QUEUED_FRAMES) {
            droppedBacklogFrames.incrementAndGet()
            // Schedule IDR resync ONCE instead of flooding the actor queue with reset runnables.
            if (pendingResync.compareAndSet(false, true)) {
                handler.post {
                    try {
                        if (!released) {
                            idrGate.reset(VideoDimensions(currentQuality.targetWidth, currentQuality.targetHeight))
                        }
                    } finally {
                        pendingResync.set(false)
                    }
                }
            }
            return
        }
        val normalized = HevcParser.normalizeTo4ByteAnnexB(rawAnnexB)
        queuedFrames.incrementAndGet()
        handler.post {
            try {
                if (!released) {
                    processFrameOnActor(normalized, ptsUs)
                }
            } finally {
                queuedFrames.decrementAndGet()
            }
        }
    }

    private fun processFrameOnActor(annexB: ByteArray, ptsUs: Long) {
        val surface = outputSurface ?: return
        if (!surface.isValid) return

        val decision = idrGate.evaluate(annexB)
        if (decision == IdrGateStateMachine.Decision.DROP_AWAITING_IDR ||
            decision == IdrGateStateMachine.Decision.DROP_WRONG_RESOLUTION
        ) {
            idrWaitDrops.incrementAndGet()
            maybeEmitPerfHeartbeat(System.currentTimeMillis())
            return
        }

        val nals = HevcParser.parseNalUnits(annexB)
        val csd0 = if (decision == IdrGateStateMachine.Decision.QUEUE_OK_KEYFRAME) {
            HevcParser.buildCsd0(annexB, nals)
        } else {
            null
        }

        val spsDims = nals.firstOrNull { it.isSps }?.let { sps ->
            HevcParser.parseSpsDimensions(annexB.copyOfRange(sps.offset, sps.offset + sps.length))
        } ?: VideoDimensions(currentQuality.targetWidth, currentQuality.targetHeight)

        if (activeCodec == null || (csd0 != null && configuredDims != spsDims)) {
            if (csd0 == null) {
                idrWaitDrops.incrementAndGet()
                return
            }
            val ok = configureCodec(surface, spsDims, csd0, preferHardware = !stallPolicy.usingSoftwareFallback)
            if (!ok) {
                if (!stallPolicy.usingSoftwareFallback) {
                    stallPolicy.forceSoftware()
                    if (!configureCodec(surface, spsDims, csd0, preferHardware = false)) {
                        onQualityStalled(currentQuality)
                        return
                    }
                } else {
                    onQualityStalled(currentQuality)
                    return
                }
            }
        }

        val codec = activeCodec ?: return
        val opStartNs = System.nanoTime()
        try {
            MicamTrace.section("hevc.queue") {
                val inIdx = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
                if (inIdx >= 0) {
                    val buf = codec.getInputBuffer(inIdx) ?: return@section
                    buf.clear()
                    if (annexB.size <= buf.remaining()) {
                        buf.put(annexB)
                        val flags = if (decision == IdrGateStateMachine.Decision.QUEUE_OK_KEYFRAME) {
                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                        } else {
                            0
                        }
                        codec.queueInputBuffer(inIdx, 0, annexB.size, ptsUs, flags)
                        if (decision == IdrGateStateMachine.Decision.QUEUE_OK_KEYFRAME) {
                            idrGate.markKeyframeQueuedOk()
                            if (lastRenderedAtMs == 0L) {
                                lastRenderedAtMs = System.currentTimeMillis()
                            }
                            onFirstIdrSeen?.invoke(annexB.size)
                        }
                    }
                }
            }
            drainOutputs(codec)
            recordDecodeTiming((System.nanoTime() - opStartNs) / 1000L)
        } catch (e: MediaCodec.CodecException) {
            Log.w(TAG, LogSanitizer.sanitize("HEVC CodecException (${e.errorCode})"))
            val d = configuredDims
            MicamTrace.logHevc(
                camLabel = camLabel,
                step = "err",
                codec = activeCodecName,
                hw = activeCodecIsHw,
                w = d?.width ?: 0,
                h = d?.height ?: 0,
                err = "CodecException_${e.errorCode}",
            )
            handleDecodeFailure()
        } catch (e: Exception) {
            Log.w(TAG, LogSanitizer.sanitize("HEVC decode error: ${e.javaClass.simpleName}"))
            val d = configuredDims
            MicamTrace.logHevc(
                camLabel = camLabel,
                step = "err",
                codec = activeCodecName,
                hw = activeCodecIsHw,
                w = d?.width ?: 0,
                h = d?.height ?: 0,
                err = e.javaClass.simpleName,
            )
            handleDecodeFailure()
        }
        maybeEmitPerfHeartbeat(System.currentTimeMillis())
    }

    private fun drainOutputs(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var renderedAny = false
        var outCount = 0L
        MicamTrace.section("hevc.output") {
            @Suppress("DEPRECATION")
            while (!released) {
                val outIdx = codec.dequeueOutputBuffer(info, 0L)
                when {
                    outIdx >= 0 -> {
                        codec.releaseOutputBuffer(outIdx, true)
                        renderedAny = true
                        outCount++
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                    outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> continue
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                    else -> break
                }
            }
        }
        val now = System.currentTimeMillis()
        if (renderedAny) {
            stallPolicy.onFrameRendered()
            lastRenderedAtMs = now
            if (!firstFrameReported) {
                firstFrameReported = true
                resetPerfWindow(now)
                droppedBacklogFrames.set(0L)
                idrWaitDrops.set(0L)
                val d = configuredDims
                MicamTrace.logHevc(
                    camLabel = camLabel,
                    step = "first_frame",
                    codec = activeCodecName,
                    hw = activeCodecIsHw,
                    w = d?.width ?: 0,
                    h = d?.height ?: 0,
                )
                onFirstFrameRendered(currentQuality)
            } else {
                decodedInWindow += outCount
            }
        } else if (lastRenderedAtMs > 0L && now - lastRenderedAtMs >= STALL_TIMEOUT_MS) {
            handleDecodeFailure()
        }
    }

    private fun handleDecodeFailure() {
        releaseCodecInternal()
        lastRenderedAtMs = 0L
        when (stallPolicy.onFailure()) {
            DecoderStallPolicy.Action.RETRY_HW,
            DecoderStallPolicy.Action.SWITCH_SW,
            -> {
                idrGate.reset(VideoDimensions(currentQuality.targetWidth, currentQuality.targetHeight))
            }
            DecoderStallPolicy.Action.QUALITY_STALLED -> {
                onQualityStalled(currentQuality)
            }
        }
    }

    private fun configureCodec(
        surface: Surface,
        dims: VideoDimensions,
        csd0: ByteArray,
        preferHardware: Boolean,
    ): Boolean = MicamTrace.section("hevc.config") {
        releaseCodecInternal()
        try {
            val codecName = findHevcDecoderName(preferHardware)
            val codec = if (codecName != null) {
                MediaCodec.createByCodecName(codecName)
            } else {
                MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
            }
            val maxInputSize = maxOf(dims.width * dims.height, MIN_MAX_INPUT_SIZE_BYTES)
            val lowLatencyFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, dims.width, dims.height).apply {
                setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(csd0))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputSize)
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            try {
                codec.configure(lowLatencyFormat, surface, null, 0)
            } catch (_: Exception) {
                val standardFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, dims.width, dims.height).apply {
                    setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(csd0))
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputSize)
                }
                codec.configure(standardFormat, surface, null, 0)
            }
            codec.start()
            val resolvedName = runCatching { codec.name }.getOrDefault(codecName ?: "unknown")
            val isHw = isHardwareCodecName(resolvedName)
            activeCodec = codec
            activeCodecName = resolvedName
            activeCodecIsHw = isHw
            configuredDims = dims
            // Initialize stall timer when the first IDR is queued (not during configureCodec).
            lastRenderedAtMs = 0L
            if (perfWindowStartMs == 0L) resetPerfWindow(System.currentTimeMillis())
            MicamTrace.logHevc(
                camLabel = camLabel,
                step = "config",
                codec = resolvedName,
                hw = isHw,
                w = dims.width,
                h = dims.height,
            )
            MicamTrace.logQuality(
                camLabel = camLabel,
                requested = currentQuality.label,
                actual = "${dims.width}x${dims.height}",
                txCmd = "codec",
                reason = if (isHw) "hw_configured" else "sw_fallback",
                site = "decoder",
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, LogSanitizer.sanitize("HEVC configure failed (hw=$preferHardware): ${e.javaClass.simpleName}"))
            MicamTrace.logHevc(
                camLabel = camLabel,
                step = "err",
                codec = findHevcDecoderName(preferHardware) ?: "none",
                hw = preferHardware,
                w = dims.width,
                h = dims.height,
                err = e.javaClass.simpleName,
            )
            releaseCodecInternal()
            false
        }
    }

    private fun findHevcDecoderName(preferHardware: Boolean): String? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val candidates = list.codecInfos.filter { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }
        }
        if (!preferHardware) {
            val sw = candidates.firstOrNull { info ->
                info.name.equals("c2.android.hevc.decoder", ignoreCase = true)
            } ?: candidates.firstOrNull { info ->
                !isHardwareCodecName(info.name)
            }
            return sw?.name
        }
        val hw = candidates.firstOrNull { info -> isHardwareCodecName(info.name) }
        return hw?.name ?: candidates.firstOrNull()?.name
    }

    private fun isHardwareCodecName(name: String): Boolean {
        val lower = name.lowercase()
        return !lower.startsWith("c2.android.") && !lower.startsWith("omx.google.")
    }

    private fun releaseCodecInternal() {
        val codec = activeCodec ?: return
        MicamTrace.section("hevc.release") {
            activeCodec = null
            activeCodecName = "none"
            configuredDims = null
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    private fun recordDecodeTiming(elapsedUs: Long) {
        decodeSamplesInWindow++
        decodeTimeSumUs += elapsedUs
        if (elapsedUs > decodeTimeMaxUs) decodeTimeMaxUs = elapsedUs
    }

    private fun resetPerfWindow(nowMs: Long) {
        perfWindowStartMs = nowMs
        decodedInWindow = 0L
        decodeSamplesInWindow = 0L
        decodeTimeSumUs = 0L
        decodeTimeMaxUs = 0L
    }

    private fun maybeEmitPerfHeartbeat(nowMs: Long) {
        if (!MicamTrace.isVerbose()) return
        if (perfWindowStartMs == 0L) {
            resetPerfWindow(nowMs)
            return
        }
        val elapsedMs = nowMs - perfWindowStartMs
        if (elapsedMs < PERF_HEARTBEAT_MS) return

        val fps = if (elapsedMs > 0L) (decodedInWindow * 1000f) / elapsedMs.toFloat() else 0f
        val avgMs = if (decodeSamplesInWindow > 0L) {
            (decodeTimeSumUs.toFloat() / decodeSamplesInWindow.toFloat()) / 1000f
        } else {
            0f
        }
        val maxMs = decodeTimeMaxUs.toFloat() / 1000f
        MicamTrace.logPerf(
            camLabel = camLabel,
            resolution = currentQuality.label,
            codecName = activeCodecName,
            isHw = activeCodecIsHw,
            fps = fps,
            droppedFrames = droppedBacklogFrames.getAndSet(0L),
            idrDrops = idrWaitDrops.getAndSet(0L),
            avgMs = avgMs,
            maxMs = maxMs,
            queueDepth = queuedFrames.get(),
        )
        resetPerfWindow(nowMs)
    }

    fun release() {
        released = true
        handler.post {
            releaseCodecInternal()
            outputSurface = null
            thread.quitSafely()
        }
    }

    companion object {
        private const val TAG = "HevcDecoderLadder"
        private const val INPUT_TIMEOUT_US = 8_000L
        internal const val STALL_TIMEOUT_MS = 5_000L
        internal const val MAX_QUEUED_FRAMES = 24
        private const val MIN_MAX_INPUT_SIZE_BYTES = 1024 * 1024
        private const val PERF_HEARTBEAT_MS = 5_000L
    }
}
