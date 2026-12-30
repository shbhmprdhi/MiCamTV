package com.example.security

/**
 * Scrubs sensitive credentials, keys, camera UIDs, raw CS2 punch dumps,
 * and LAN IPv4 addresses from all log messages and error strings.
 */
object LogSanitizer {
    private val keyValueSecretRegex = Regex(
        pattern = """(?i)(serviceToken|passToken|ssecurity|crc_key|sign|public_key|privateKey|private_key|password|token|authorization|cookie|set-cookie|PassportDeviceId|p2p_id|init_string|license|cUserId|userId|did|uid)\s*[:=]\s*("?)[^",\s;&}]+\2""",
    )
    private val jsonSecretRegex = Regex(
        pattern = """(?i)"(serviceToken|passToken|ssecurity|crc_key|sign|public_key|privateKey|private_key|password|token|license|init_string|p2p_id|did)"\s*:\s*"[^"]*"""",
    )
    private val cs2HexDumpRegex = Regex(
        pattern = """(?i)\bf1\s*(?:41|42|43)(?:\s+[0-9a-f]{2}){4,}""",
    )
    private val ipv4Regex = Regex(
        pattern = """\b(?:\d{1,3}\.){3}\d{1,3}\b""",
    )
    private val longSecretRegex = Regex(
        pattern = """[A-Za-z0-9+/=_-]{36,}""",
    )

    fun sanitize(input: String?): String {
        if (input.isNullOrEmpty()) return ""
        var out = input
        out = cs2HexDumpRegex.replace(out, "[REDACTED_CS2_FRAME]")
        out = jsonSecretRegex.replace(out) { m -> "\"${m.groupValues[1]}\":\"[REDACTED]\"" }
        out = keyValueSecretRegex.replace(out) { m -> "${m.groupValues[1]}=[REDACTED]" }
        out = ipv4Regex.replace(out, "[REDACTED_IP]")
        out = longSecretRegex.replace(out) { m ->
            val v = m.value
            val isPlainApiPath = v.startsWith('/') &&
                !v.contains('+') &&
                !v.contains('=') &&
                v.matches(SAFE_API_PATH_REGEX)
            if (isPlainApiPath) v else "[REDACTED_SECRET]"
        }
        return out
    }

    private val SAFE_API_PATH_REGEX = Regex("""^/[a-z0-9/_.-]+$""")
}
