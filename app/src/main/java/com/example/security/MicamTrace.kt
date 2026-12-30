package com.example.security

import android.os.Debug
import android.os.Trace
import android.util.Log
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight ADB-controlled verbose logging and Perfetto (`android.os.Trace`) helper.
 *
 * Enable on Release builds via:
 *   `adb shell setprop log.tag.MiCamTrace VERBOSE`
 * Disable via:
 *   `adb shell setprop log.tag.MiCamTrace WARN`
 *
 * Zero UI bloat, zero external dependencies, zero file writes. Every line passes through
 * [LogSanitizer] so tokens, keys, DIDs, UIDs, and LAN IPs are never emitted.
 */
object MicamTrace {
    const val TAG = "MiCamTrace"
    private const val MAX_SECTION_CHARS = 127
    private const val QUALITY_DEDUPE_WINDOW_MS = 1_000L

    private data class QualityLogKey(
        val signature: String,
        val loggedAtMs: Long,
    )

    private val lastQualityLogs = ConcurrentHashMap<String, QualityLogKey>()

    fun isVerbose(): Boolean = runCatching {
        Log.isLoggable(TAG, Log.VERBOSE)
    }.getOrDefault(false)

    fun isTraceActive(): Boolean = runCatching {
        Trace.isEnabled() || isVerbose()
    }.getOrDefault(false)

    inline fun <T> section(name: String, block: () -> T): T {
        val active = isTraceActive()
        if (active) {
            beginSectionSafe(name)
        }
        return try {
            block()
        } finally {
            if (active) {
                endSectionSafe()
            }
        }
    }

    fun beginSectionSafe(name: String) {
        runCatching {
            val safe = if (name.length > MAX_SECTION_CHARS) name.substring(0, MAX_SECTION_CHARS) else name
            Trace.beginSection(safe)
        }
    }

    fun endSectionSafe() {
        runCatching { Trace.endSection() }
    }

    fun logBack(screen: String, action: String, consumed: Boolean, durationMs: Long) {
        if (!isVerbose()) return
        emit(formatBackEvent(screen, action, consumed, durationMs))
    }

    fun logScreen(fromScreen: String, toScreen: String, reason: String, durationMs: Long = 0L) {
        if (!isVerbose()) return
        emit(formatScreenEvent(fromScreen, toScreen, reason, durationMs))
    }

    fun logQuality(
        camLabel: String,
        requested: String,
        actual: String,
        txCmd: String,
        reason: String,
        site: String = "policy",
    ) {
        if (!isVerbose()) return
        val safeCam = sanitizeCamLabel(camLabel)
        val sig = "$requested|$actual|$txCmd|$reason"
        val now = System.currentTimeMillis()
        if (!shouldEmitQualityLog(safeCam, sig, now)) return
        emit(formatQualityEvent(safeCam, requested, actual, txCmd, reason, site))
    }

    internal fun shouldEmitQualityLog(
        safeCam: String,
        signature: String,
        nowMs: Long,
    ): Boolean {
        val prev = lastQualityLogs[safeCam]
        if (prev != null && prev.signature == signature && nowMs - prev.loggedAtMs < QUALITY_DEDUPE_WINDOW_MS) {
            return false
        }
        if (lastQualityLogs.size > 16) {
            lastQualityLogs.clear()
        }
        lastQualityLogs[safeCam] = QualityLogKey(signature, nowMs)
        return true
    }

    internal fun resetQualityLogGuardForTest() {
        lastQualityLogs.clear()
    }

    fun logPerf(
        camLabel: String,
        resolution: String,
        codecName: String,
        isHw: Boolean,
        fps: Float,
        droppedFrames: Long,
        idrDrops: Long,
        avgMs: Float,
        maxMs: Float,
        queueDepth: Int,
    ) {
        if (!isVerbose()) return
        val rt = Runtime.getRuntime()
        val heapMb = ((rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)).toFloat()
        val nativeHeapMb = runCatching { Debug.getNativeHeapAllocatedSize() / (1024.0 * 1024.0) }
            .getOrDefault(0.0).toFloat()
        emit(
            formatPerfEvent(
                camLabel = camLabel,
                resolution = resolution,
                codecName = codecName,
                isHw = isHw,
                fps = fps,
                droppedFrames = droppedFrames,
                idrDrops = idrDrops,
                avgMs = avgMs,
                maxMs = maxMs,
                queueDepth = queueDepth,
                heapMb = heapMb,
                nativeHeapMb = nativeHeapMb,
            ),
        )
    }

    fun logLifecycle(event: String, detail: String = "") {
        if (!isVerbose()) return
        emit(formatLifecycleEvent(event, detail))
    }

    fun logHotkey(event: String, detail: String = "") {
        if (!isVerbose()) return
        emit(formatHotkeyEvent(event, detail))
    }

    fun logCs2(
        camLabel: String,
        step: String,
        code: String = "",
        durMs: Long = 0L,
        err: String = "",
        pingsSent: Long? = null,
    ) {
        if (!isVerbose()) return
        emit(formatCs2Event(camLabel, step, code, durMs, err, pingsSent))
    }

    fun logMiss(camLabel: String, step: String, bytes: Int? = null, durMs: Long = 0L, err: String = "") {
        if (!isVerbose()) return
        emit(formatMissEvent(camLabel, step, bytes, durMs, err))
    }

    fun logHevc(
        camLabel: String,
        step: String,
        codec: String = "none",
        hw: Boolean = false,
        w: Int = 0,
        h: Int = 0,
        err: String = "",
    ) {
        if (!isVerbose()) return
        emit(formatHevcEvent(camLabel, step, codec, hw, w, h, err))
    }

    fun logSurface(camLabel: String, step: String) {
        if (!isVerbose()) return
        emit(formatSurfaceEvent(camLabel, step))
    }

    private fun emit(raw: String) {
        runCatching { Log.v(TAG, LogSanitizer.sanitize(raw)) }
    }

    // --- Pure-Kotlin sanitized formatters (unit-testable on JVM without Robolectric) ---

    fun sanitizeCamLabel(rawLabel: String?, index: Int? = null): String {
        if (index != null && index >= 0) return "cam$index"
        val cleaned = rawLabel.orEmpty()
            .replace(Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b"""), "")
            .replace(Regex("""[0-9]{6,}"""), "")
            .replace(Regex("""[^A-Za-z0-9_-]+"""), "_")
            .trim('_')
            .take(16)
        return cleaned.ifEmpty { "cam" }
    }

    fun formatBackEvent(screen: String, action: String, consumed: Boolean, durationMs: Long): String =
        LogSanitizer.sanitize("event=back screen=$screen action=$action consumed=$consumed durMs=$durationMs")

    fun formatScreenEvent(fromScreen: String, toScreen: String, reason: String, durationMs: Long): String =
        LogSanitizer.sanitize("event=screen from=$fromScreen to=$toScreen reason=$reason durMs=$durationMs")

    fun formatQualityEvent(
        camLabel: String,
        requested: String,
        actual: String,
        txCmd: String,
        reason: String,
        site: String = "policy",
    ): String = LogSanitizer.sanitize(
        "event=quality cam=${sanitizeCamLabel(camLabel)} req=$requested actual=$actual tx=$txCmd reason=$reason site=$site",
    )

    fun formatCs2Event(
        camLabel: String,
        step: String,
        code: String = "",
        durMs: Long = 0L,
        err: String = "",
        pingsSent: Long? = null,
    ): String = LogSanitizer.sanitize(
        buildString {
            append("event=cs2 step=").append(step)
            append(" cam=").append(sanitizeCamLabel(camLabel))
            if (code.isNotBlank()) append(" code=").append(code.take(32))
            if (pingsSent != null) append(" pingsSent=").append(pingsSent)
            append(" durMs=").append(durMs)
            if (err.isNotBlank()) append(" err=").append(err.take(40))
        },
    )

    fun formatMissEvent(
        camLabel: String,
        step: String,
        bytes: Int? = null,
        durMs: Long = 0L,
        err: String = "",
    ): String = LogSanitizer.sanitize(
        buildString {
            append("event=miss step=").append(step)
            append(" cam=").append(sanitizeCamLabel(camLabel))
            if (bytes != null) append(" bytes=").append(bytes)
            append(" durMs=").append(durMs)
            if (err.isNotBlank()) append(" err=").append(err.take(40))
        },
    )

    fun formatHevcEvent(
        camLabel: String,
        step: String,
        codec: String = "none",
        hw: Boolean = false,
        w: Int = 0,
        h: Int = 0,
        err: String = "",
    ): String {
        val safeCodec = codec.ifBlank { "none" }.replace(Regex("""\s+"""), "_")
        return LogSanitizer.sanitize(
            buildString {
                append("event=hevc step=").append(step)
                append(" cam=").append(sanitizeCamLabel(camLabel))
                append(" codec=").append(safeCodec)
                append(" hw=").append(hw)
                append(" w=").append(w)
                append(" h=").append(h)
                if (err.isNotBlank()) append(" err=").append(err.take(40))
            },
        )
    }

    fun formatSurfaceEvent(camLabel: String, step: String): String =
        LogSanitizer.sanitize("event=surface step=$step cam=${sanitizeCamLabel(camLabel)}")

    fun formatPerfEvent(
        camLabel: String,
        resolution: String,
        codecName: String,
        isHw: Boolean,
        fps: Float,
        droppedFrames: Long,
        idrDrops: Long,
        avgMs: Float,
        maxMs: Float,
        queueDepth: Int,
        heapMb: Float,
        nativeHeapMb: Float,
    ): String {
        val kind = if (isHw) "HW" else "SW"
        val safeCodec = codecName.ifBlank { "none" }.replace(Regex("""\s+"""), "_")
        return LogSanitizer.sanitize(
            String.format(
                Locale.US,
                "event=perf cam=%s res=%s codec=%s(%s) fps=%.1f drop=%d idrDrop=%d avgMs=%.1f maxMs=%.1f qDepth=%d heapMb=%.1f nativeMb=%.1f",
                sanitizeCamLabel(camLabel),
                resolution,
                safeCodec,
                kind,
                fps,
                droppedFrames,
                idrDrops,
                avgMs,
                maxMs,
                queueDepth,
                heapMb,
                nativeHeapMb,
            ),
        )
    }

    fun formatLifecycleEvent(event: String, detail: String = ""): String =
        LogSanitizer.sanitize(
            if (detail.isBlank()) "event=lifecycle name=$event" else "event=lifecycle name=$event $detail",
        )

    fun formatHotkeyEvent(event: String, detail: String = ""): String =
        LogSanitizer.sanitize(
            if (detail.isBlank()) "event=hotkey name=$event" else "event=hotkey name=$event $detail",
        )
}
