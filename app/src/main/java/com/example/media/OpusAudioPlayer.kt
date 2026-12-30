package com.example.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import com.example.security.LogSanitizer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Lazy live Opus audio decoder (16 kHz mono, MISS codec 1032).
 * Only allocates MediaCodec + AudioTrack when the user taps Unmute in Fullscreen.
 * Releases immediately on Mute, exit Fullscreen, PiP, or onStop().
 */
class OpusAudioPlayer {
    @Volatile
    private var codec: MediaCodec? = null

    @Volatile
    private var audioTrack: AudioTrack? = null

    @Volatile
    private var running = false

    private val lock = Any()

    val isActive: Boolean
        get() = running

    fun start() {
        synchronized(lock) {
            if (running) return
            try {
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, CHANNELS).apply {
                    setByteBuffer("csd-0", ByteBuffer.wrap(buildOpusHead(SAMPLE_RATE, CHANNELS)))
                    setByteBuffer("csd-1", ByteBuffer.wrap(buildLeLong(0L)))
                    setByteBuffer("csd-2", ByteBuffer.wrap(buildLeLong(SEEK_PREROLL_NS)))
                }
                val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
                decoder.configure(format, null, null, 0)
                decoder.start()

                val minBuf = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(3200)
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build(),
                    )
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                track.play()

                codec = decoder
                audioTrack = track
                running = true
            } catch (e: Exception) {
                Log.w(TAG, LogSanitizer.sanitize("Opus start failed: ${e.message}"))
                stopInternal()
            }
        }
    }

    fun submitOpusPacket(packet: ByteArray, presentationTimeUs: Long) {
        if (!running || packet.isEmpty()) return
        synchronized(lock) {
            val dec = codec ?: return
            val track = audioTrack ?: return
            if (!running) return
            try {
                val inIdx = dec.dequeueInputBuffer(2_000L)
                if (inIdx >= 0) {
                    val inBuf = dec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val toCopy = minOf(packet.size, inBuf.remaining())
                        inBuf.put(packet, 0, toCopy)
                        dec.queueInputBuffer(inIdx, 0, toCopy, presentationTimeUs, 0)
                    }
                }
                val info = MediaCodec.BufferInfo()
                while (running) {
                    val outIdx = dec.dequeueOutputBuffer(info, 0L)
                    if (outIdx >= 0) {
                        val outBuf = dec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            val pcm = ByteArray(info.size)
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            outBuf.get(pcm)
                            track.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
                        }
                        dec.releaseOutputBuffer(outIdx, false)
                    } else {
                        break
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, LogSanitizer.sanitize("Opus decode error: ${e.javaClass.simpleName}"))
            }
        }
    }

    fun stopAndRelease() {
        synchronized(lock) {
            stopInternal()
        }
    }

    private fun stopInternal() {
        running = false
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
        }
        audioTrack = null
        runCatching {
            codec?.stop()
            codec?.release()
        }
        codec = null
    }

    companion object {
        private const val TAG = "OpusAudioPlayer"
        const val SAMPLE_RATE = 16_000
        const val CHANNELS = 1
        const val SEEK_PREROLL_NS = 80_000_000L

        /**
         * Builds the exact 19-byte RFC 7845 OpusHead header required by Android MediaCodec csd-0.
         */
        fun buildOpusHead(sampleRate: Int = SAMPLE_RATE, channels: Int = CHANNELS): ByteArray {
            val buf = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("OpusHead".toByteArray(Charsets.US_ASCII)) // 8 bytes
            buf.put(1.toByte()) // Version = 1
            buf.put(channels.toByte()) // Channel count
            buf.putShort(0.toShort()) // Pre-skip
            buf.putInt(sampleRate) // Input sample rate (Hz)
            buf.putShort(0.toShort()) // Output gain (Q7.8 dB)
            buf.put(0.toByte()) // Channel mapping family = 0
            return buf.array()
        }

        fun buildLeLong(value: Long): ByteArray =
            ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()
    }
}
