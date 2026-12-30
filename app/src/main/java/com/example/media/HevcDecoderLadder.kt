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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Single-threaded HandlerThread HEVC decoder actor per camera.
 * Implements HW-first selection, SW fallback (c2.android.hevc.decoder),
 * canonical 4-byte Annex-B normalization, strict IDR_QUEUE gate,
 * and per-frame SPS resolution gating.
 */
class HevcDecoderLadder(
    private val cameraId: String,
    private val onFirstFrameRendered: (VideoQuality) -> Unit,
    private val onQualityStalled: (VideoQuality) -> Unit,
) {
    private val thread = HandlerThread("hevc-$cameraId").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile
    private var outputSurface: Surface? = null

    @Volatile
    private var activeCodec: MediaCodec? = null

    @Volatile
    private var usingSoftwareFallback = false

    @Volatile
    private var currentQuality: VideoQuality = VideoQuality.Q_2K

    @Volatile
    private var configuredDims: VideoDimensions? = null

    @Volatile
    private var lastRenderedAtMs: Long = 0L

    @Volatile
    private var released = false

    private val queuedFrames = AtomicInteger(0)

    private val idrGate = IdrGateStateMachine(
        VideoDimensions(VideoQuality.Q_2K.targetWidth, VideoQuality.Q_2K.targetHeight),
    )
    private var firstFrameReported = false

    fun attachSurface(surface: Surface?) {
        handler.post {
            if (released) return@post
            if (outputSurface === surface) return@post
            outputSurface = surface
            if (surface == null) {
                releaseCodecInternal()
            } else {
                // Next IRAP+VPS+SPS+PPS will cleanly reconfigure onto the new Surface
                idrGate.reset(VideoDimensions(currentQuality.targetWidth, currentQuality.targetHeight))
            }
        }
    }

    fun setTargetQuality(quality: VideoQuality) {
        handler.post {
            if (released) return@post
            currentQuality = quality
            firstFrameReported = false
            lastRenderedAtMs = 0L
            usingSoftwareFallback = false
            idrGate.reset(VideoDimensions(quality.targetWidth, quality.targetHeight))
            releaseCodecInternal()
        }
    }

    fun stopCodec() {
        handler.post {
            if (released) return@post
            firstFrameReported = false
            lastRenderedAtMs = 0L
            idrGate.reset(VideoDimensions(currentQuality.targetWidth, currentQuality.targetHeight))
            releaseCodecInternal()
        }
    }

    fun submitFrame(rawAnnexB: ByteArray, ptsUs: Long) {
        if (released || rawAnnexB.isEmpty()) return
        if (queuedFrames.get() >= MAX_QUEUED_FRAMES) {
            // Backpressure guard for weak 32-bit TVs: drop excess frames and re-sync on next IDR.
            handler.post {
                if (!released) {
                    idrGate.reset(VideoDimensions(currentQuality.targetWidth, currentQuality.targetHeight))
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
            if (csd0 == null) return
            val ok = configureCodec(surface, spsDims, csd0, preferHardware = !usingSoftwareFallback)
            if (!ok) {
                if (!usingSoftwareFallback) {
                    usingSoftwareFallback = true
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
        try {
            val inIdx = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
            if (inIdx >= 0) {
                val buf = codec.getInputBuffer(inIdx) ?: return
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
                    }
                }
            }
            drainOutputs(codec)
        } catch (e: MediaCodec.CodecException) {
            Log.w(TAG, LogSanitizer.sanitize("HEVC CodecException (${e.errorCode})"))
            handleDecodeFailure()
        } catch (e: Exception) {
            Log.w(TAG, LogSanitizer.sanitize("HEVC decode error: ${e.javaClass.simpleName}"))
            handleDecodeFailure()
        }
    }

    private fun drainOutputs(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var renderedAny = false
        while (!released) {
            val outIdx = codec.dequeueOutputBuffer(info, 0L)
            if (outIdx >= 0) {
                codec.releaseOutputBuffer(outIdx, true)
                renderedAny = true
            } else {
                break
            }
        }
        val now = System.currentTimeMillis()
        if (renderedAny) {
            lastRenderedAtMs = now
            if (!firstFrameReported) {
                firstFrameReported = true
                onFirstFrameRendered(currentQuality)
            }
        } else if (lastRenderedAtMs > 0L && now - lastRenderedAtMs >= STALL_TIMEOUT_MS) {
            handleDecodeFailure()
        }
    }

    private fun handleDecodeFailure() {
        releaseCodecInternal()
        if (!usingSoftwareFallback) {
            usingSoftwareFallback = true
            idrGate.reset(VideoDimensions(currentQuality.targetWidth, currentQuality.targetHeight))
        } else {
            onQualityStalled(currentQuality)
        }
    }

    private fun configureCodec(
        surface: Surface,
        dims: VideoDimensions,
        csd0: ByteArray,
        preferHardware: Boolean,
    ): Boolean {
        releaseCodecInternal()
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, dims.width, dims.height).apply {
                setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(csd0))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(dims.width * dims.height / 2, 256 * 1024))
            }
            val codecName = findHevcDecoderName(preferHardware)
            val codec = if (codecName != null) {
                MediaCodec.createByCodecName(codecName)
            } else {
                MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
            }
            codec.configure(format, surface, null, 0)
            codec.start()
            activeCodec = codec
            configuredDims = dims
            lastRenderedAtMs = System.currentTimeMillis()
            true
        } catch (e: Exception) {
            Log.w(TAG, LogSanitizer.sanitize("HEVC configure failed (hw=$preferHardware): ${e.javaClass.simpleName}"))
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
                val lower = info.name.lowercase()
                lower == "c2.android.hevc.decoder"
            } ?: candidates.firstOrNull { info ->
                val lower = info.name.lowercase()
                lower.startsWith("c2.android.") || lower.startsWith("omx.google.")
            }
            return sw?.name
        }
        val hw = candidates.firstOrNull { info ->
            val lower = info.name.lowercase()
            !lower.startsWith("c2.android.") && !lower.startsWith("omx.google.")
        }
        return hw?.name ?: candidates.firstOrNull()?.name
    }

    private fun releaseCodecInternal() {
        runCatching {
            activeCodec?.stop()
            activeCodec?.release()
        }
        activeCodec = null
        configuredDims = null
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
        private const val STALL_TIMEOUT_MS = 2_500L
        private const val MAX_QUEUED_FRAMES = 16
    }
}
