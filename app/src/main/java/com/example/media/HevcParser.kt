package com.example.media

import java.io.ByteArrayOutputStream

data class HevcNalUnit(
    val type: Int,
    val offset: Int,
    val length: Int,
) {
    val isVps: Boolean get() = type == HevcParser.NAL_VPS
    val isSps: Boolean get() = type == HevcParser.NAL_SPS
    val isPps: Boolean get() = type == HevcParser.NAL_PPS
    val isIrap: Boolean get() = type in HevcParser.NAL_BLA_W_LP..HevcParser.NAL_CRA_NUT
}

data class VideoDimensions(
    val width: Int,
    val height: Int,
)

/**
 * Pure-Kotlin HEVC Annex-B normalizer, NAL parser, RBSP emulation-prevention stripper,
 * and SPS cropped width/height parser (validated for 640x360 and 2304x1296).
 */
object HevcParser {
    const val NAL_BLA_W_LP = 16
    const val NAL_IDR_W_RADL = 19
    const val NAL_IDR_N_LP = 20
    const val NAL_CRA_NUT = 21
    const val NAL_VPS = 32
    const val NAL_SPS = 33
    const val NAL_PPS = 34

    private val START_CODE_4 = byteArrayOf(0, 0, 0, 1)

    /**
     * Normalizes all 3-byte (00 00 01) and 4-byte (00 00 00 01) Annex-B start codes
     * to canonical 4-byte (00 00 00 01) start codes.
     */
    fun normalizeTo4ByteAnnexB(input: ByteArray): ByteArray {
        if (input.isEmpty()) return input
        val nals = parseRawSlices(input)
        if (nals.isEmpty()) return input
        val out = ByteArrayOutputStream(input.size + nals.size)
        for ((start, end) in nals) {
            if (end <= start) continue
            out.write(START_CODE_4)
            out.write(input, start, end - start)
        }
        return out.toByteArray()
    }

    /**
     * Parses NAL units from an Annex-B buffer. Offsets point to the first byte AFTER start code.
     */
    fun parseNalUnits(annexB: ByteArray): List<HevcNalUnit> {
        val slices = parseRawSlices(annexB)
        return slices.mapNotNull { (start, end) ->
            if (end <= start) return@mapNotNull null
            val nalType = (annexB[start].toInt() and 0x7E) ushr 1
            HevcNalUnit(type = nalType, offset = start, length = end - start)
        }
    }

    private fun parseRawSlices(data: ByteArray): List<Pair<Int, Int>> {
        val startOffsets = ArrayList<Pair<Int, Int>>() // (startCodeStart, payloadStart)
        var i = 0
        val n = data.size
        while (i <= n - 3) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (i <= n - 4 && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                    startOffsets.add(i to (i + 4))
                    i += 4
                    continue
                } else if (data[i + 2].toInt() == 1) {
                    startOffsets.add(i to (i + 3))
                    i += 3
                    continue
                }
            }
            i++
        }
        if (startOffsets.isEmpty()) return emptyList()
        val slices = ArrayList<Pair<Int, Int>>(startOffsets.size)
        for (idx in startOffsets.indices) {
            val payloadStart = startOffsets[idx].second
            val payloadEnd = if (idx + 1 < startOffsets.size) startOffsets[idx + 1].first else n
            if (payloadEnd > payloadStart) {
                slices.add(payloadStart to payloadEnd)
            }
        }
        return slices
    }

    fun hasInlineParameterSets(nals: List<HevcNalUnit>): Boolean {
        var hasVps = false
        var hasSps = false
        var hasPps = false
        for (nal in nals) {
            when (nal.type) {
                NAL_VPS -> hasVps = true
                NAL_SPS -> hasSps = true
                NAL_PPS -> hasPps = true
            }
        }
        return hasVps && hasSps && hasPps
    }

    fun hasIrapKeyframe(nals: List<HevcNalUnit>): Boolean = nals.any { it.isIrap }

    fun buildCsd0(annexB: ByteArray, nals: List<HevcNalUnit> = parseNalUnits(annexB)): ByteArray? {
        val vps = nals.firstOrNull { it.isVps } ?: return null
        val sps = nals.firstOrNull { it.isSps } ?: return null
        val pps = nals.firstOrNull { it.isPps } ?: return null
        val out = ByteArrayOutputStream(12 + vps.length + sps.length + pps.length)
        out.write(START_CODE_4); out.write(annexB, vps.offset, vps.length)
        out.write(START_CODE_4); out.write(annexB, sps.offset, sps.length)
        out.write(START_CODE_4); out.write(annexB, pps.offset, pps.length)
        return out.toByteArray()
    }

    /**
     * Strips 00 00 03 emulation prevention bytes from an HEVC NAL payload.
     */
    fun removeEmulationPrevention(nalData: ByteArray, offset: Int = 0, length: Int = nalData.size - offset): ByteArray {
        val out = ByteArrayOutputStream(length)
        var zeros = 0
        val end = offset + length
        for (i in offset until end) {
            val b = nalData[i].toInt() and 0xFF
            if (zeros == 2 && b == 3) {
                zeros = 0
                continue
            }
            out.write(b)
            zeros = if (b == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    /**
     * Extracts exact cropped width and height from an HEVC SPS NAL (without start code).
     */
    fun parseSpsDimensions(spsNalWithoutStartCode: ByteArray): VideoDimensions? {
        if (spsNalWithoutStartCode.size < 4) return null
        val nalType = (spsNalWithoutStartCode[0].toInt() and 0x7E) ushr 1
        if (nalType != NAL_SPS) return null
        return try {
            val rbsp = removeEmulationPrevention(
                spsNalWithoutStartCode,
                offset = 2, // skip 2-byte HEVC NAL header
                length = spsNalWithoutStartCode.size - 2,
            )
            val br = BitReader(rbsp)
            br.skipBits(4) // sps_video_parameter_set_id
            val maxSubLayersMinus1 = br.readBits(3)
            br.skipBits(1) // sps_temporal_id_nesting_flag

            skipProfileTierLevel(br, maxSubLayersMinus1)

            br.readUe() // sps_seq_parameter_set_id
            val chromaFormatIdc = br.readUe()
            if (chromaFormatIdc == 3) {
                br.skipBits(1) // separate_colour_plane_flag
            }
            val picWidth = br.readUe()
            val picHeight = br.readUe()

            var cropLeft = 0
            var cropRight = 0
            var cropTop = 0
            var cropBottom = 0
            val conformanceWindowFlag = br.readBit()
            if (conformanceWindowFlag == 1) {
                cropLeft = br.readUe()
                cropRight = br.readUe()
                cropTop = br.readUe()
                cropBottom = br.readUe()
            }

            val subWidthC = if (chromaFormatIdc == 1 || chromaFormatIdc == 2) 2 else 1
            val subHeightC = if (chromaFormatIdc == 1) 2 else 1
            val width = picWidth - subWidthC * (cropLeft + cropRight)
            val height = picHeight - subHeightC * (cropTop + cropBottom)
            if (width <= 0 || height <= 0) null else VideoDimensions(width, height)
        } catch (_: Exception) {
            null
        }
    }

    private fun skipProfileTierLevel(br: BitReader, maxSubLayersMinus1: Int) {
        br.skipBits(2) // general_profile_space
        br.skipBits(1) // general_tier_flag
        br.skipBits(5) // general_profile_idc
        br.skipBits(32) // general_profile_compatibility_flag[32]
        br.skipBits(1) // general_progressive_source_flag
        br.skipBits(1) // general_interlaced_source_flag
        br.skipBits(1) // general_non_packed_constraint_flag
        br.skipBits(1) // general_frame_only_constraint_flag
        br.skipBits(44) // general_reserved_zero_44bits
        br.skipBits(8) // general_level_idc

        val subLayerProfilePresent = BooleanArray(maxSubLayersMinus1)
        val subLayerLevelPresent = BooleanArray(maxSubLayersMinus1)
        for (i in 0 until maxSubLayersMinus1) {
            subLayerProfilePresent[i] = br.readBit() == 1
            subLayerLevelPresent[i] = br.readBit() == 1
        }
        if (maxSubLayersMinus1 > 0) {
            for (i in maxSubLayersMinus1 until 8) {
                br.skipBits(2)
            }
        }
        for (i in 0 until maxSubLayersMinus1) {
            if (subLayerProfilePresent[i]) br.skipBits(88)
            if (subLayerLevelPresent[i]) br.skipBits(8)
        }
    }

    private class BitReader(private val data: ByteArray) {
        private var bitOffset = 0

        fun readBit(): Int {
            val byteIdx = bitOffset ushr 3
            if (byteIdx >= data.size) throw IndexOutOfBoundsException("SPS truncated")
            val shift = 7 - (bitOffset and 7)
            bitOffset++
            return (data[byteIdx].toInt() ushr shift) and 1
        }

        fun readBits(count: Int): Int {
            var value = 0
            repeat(count) {
                value = (value shl 1) or readBit()
            }
            return value
        }

        fun skipBits(count: Int) {
            bitOffset += count
            if (bitOffset > data.size * 8) throw IndexOutOfBoundsException("SPS truncated")
        }

        fun readUe(): Int {
            var leadingZeros = 0
            while (readBit() == 0) {
                leadingZeros++
                if (leadingZeros > 31) throw IllegalArgumentException("Invalid Exp-Golomb code")
            }
            if (leadingZeros == 0) return 0
            return ((1 shl leadingZeros) - 1) + readBits(leadingZeros)
        }
    }
}

/**
 * Enforces the battle-tested IDR_QUEUE + per-frame SPS resolution gate so MediaCodec
 * never produces green macroblocks or stale-resolution frames during 2K <-> 360p transitions.
 */
class IdrGateStateMachine(
    private var targetDimensions: VideoDimensions? = null,
) {
    enum class Decision {
        DROP_AWAITING_IDR,
        DROP_WRONG_RESOLUTION,
        QUEUE_OK_KEYFRAME,
        QUEUE_OK_INTERFRAME,
    }

    var awaitingIdr: Boolean = true
        private set

    fun reset(newTarget: VideoDimensions? = targetDimensions) {
        targetDimensions = newTarget
        awaitingIdr = true
    }

    fun evaluate(annexB: ByteArray): Decision {
        val nals = HevcParser.parseNalUnits(annexB)
        if (nals.isEmpty()) {
            return if (awaitingIdr) Decision.DROP_AWAITING_IDR else Decision.DROP_WRONG_RESOLUTION
        }

        val spsNal = nals.firstOrNull { it.isSps }
        if (spsNal != null && targetDimensions != null) {
            val spsBytes = annexB.copyOfRange(spsNal.offset, spsNal.offset + spsNal.length)
            val parsed = HevcParser.parseSpsDimensions(spsBytes)
            if (parsed != null && parsed != targetDimensions) {
                return Decision.DROP_WRONG_RESOLUTION
            }
        }

        val isIrap = HevcParser.hasIrapKeyframe(nals)
        val hasParams = HevcParser.hasInlineParameterSets(nals)

        return if (awaitingIdr) {
            if (isIrap && hasParams) {
                Decision.QUEUE_OK_KEYFRAME
            } else {
                Decision.DROP_AWAITING_IDR
            }
        } else {
            if (isIrap && hasParams) Decision.QUEUE_OK_KEYFRAME else Decision.QUEUE_OK_INTERFRAME
        }
    }

    /** Called ONLY after MediaCodec.queueInputBuffer(...) succeeds without exception. */
    fun markKeyframeQueuedOk() {
        awaitingIdr = false
    }
}
