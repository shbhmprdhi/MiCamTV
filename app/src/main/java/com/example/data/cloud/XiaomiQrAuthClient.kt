package com.example.data.cloud

import com.example.data.vault.XiaomiSession
import com.example.security.LogSanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

data class QrLoginTicket(
    val loginUrl: String,
    val longPollUrl: String,
    val qrPngBytes: ByteArray,
    val timeoutSec: Int,
)

sealed interface QrPollResult {
    data class Authenticated(val session: XiaomiSession) : QrPollResult
    data object Expired : QrPollResult
    data class Failed(val message: String) : QrPollResult
}

/**
 * Xiaomi India (i2 / xiaomiio) Long-Polling QR Login client.
 * Fetches Xiaomi's pre-rendered PNG QR directly (zero external QR libraries).
 */
class XiaomiQrAuthClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var activeCall: okhttp3.Call? = null

    fun cancelActivePoll() {
        runCatching { activeCall?.cancel() }
        activeCall = null
    }

    suspend fun requestQrLogin(): Result<QrLoginTicket> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(QR_LOGIN_URL)
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            val bodyStr = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IOException("QR request failed (${resp.code})"))
                }
                resp.body?.string().orEmpty()
            }
            val obj = json.parseToJsonElement(stripXiaomiPrefix(bodyStr)).jsonObject
            val code = obj["code"]?.jsonPrimitive?.intOrNull ?: -1
            if (code != 0) {
                return@withContext Result.failure(IOException("Xiaomi QR service error ($code)"))
            }
            val loginUrl = obj["loginUrl"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val lpUrl = obj["lp"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val qrUrl = obj["qr"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val timeoutSec = obj["timeout"]?.jsonPrimitive?.intOrNull ?: 120
            if (lpUrl.isBlank() || qrUrl.isBlank()) {
                return@withContext Result.failure(IOException("Incomplete QR response from Xiaomi"))
            }

            val safeQrUrl = validateXiaomiHttpsUrl(qrUrl)
                ?: return@withContext Result.failure(IOException("Blocked untrusted QR image URL"))
            val safeLpUrl = validateXiaomiHttpsUrl(lpUrl)
                ?: return@withContext Result.failure(IOException("Blocked untrusted polling URL"))

            val qrReq = Request.Builder()
                .url(safeQrUrl)
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            val qrBytes = httpClient.newCall(qrReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IOException("QR image download failed (${resp.code})"))
                }
                val body = resp.body ?: return@withContext Result.failure(IOException("Empty QR image received"))
                val declared = body.contentLength()
                if (declared > MAX_QR_IMAGE_BYTES) {
                    return@withContext Result.failure(IOException("QR image exceeded safe size limit"))
                }
                val bytes = body.bytes()
                if (bytes.size > MAX_QR_IMAGE_BYTES) {
                    return@withContext Result.failure(IOException("QR image exceeded safe size limit"))
                }
                bytes
            }
            if (qrBytes.isEmpty()) {
                return@withContext Result.failure(IOException("Empty QR image received"))
            }
            Result.success(
                QrLoginTicket(
                    loginUrl = loginUrl,
                    longPollUrl = safeLpUrl.toString(),
                    qrPngBytes = qrBytes,
                    timeoutSec = timeoutSec.coerceIn(30, 300),
                ),
            )
        } catch (e: Exception) {
            Result.failure(IOException(LogSanitizer.sanitize("QR init error: ${e.message}")))
        }
    }

    suspend fun awaitQrConfirmation(longPollUrl: String): QrPollResult = withContext(Dispatchers.IO) {
        try {
            val safePollUrl = validateXiaomiHttpsUrl(longPollUrl)
                ?: return@withContext QrPollResult.Failed("Blocked untrusted polling URL")
            val pollClient = httpClient.newBuilder()
                .readTimeout(150, TimeUnit.SECONDS)
                .callTimeout(180, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder()
                .url(safePollUrl)
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            val call = pollClient.newCall(req)
            activeCall = call
            val bodyStr = call.execute().use { resp ->
                if (resp.code == 408 || resp.code == 504) {
                    return@withContext QrPollResult.Expired
                }
                if (!resp.isSuccessful) {
                    return@withContext QrPollResult.Failed("Polling failed (${resp.code})")
                }
                resp.body?.string().orEmpty()
            }
            activeCall = null

            val obj = json.parseToJsonElement(stripXiaomiPrefix(bodyStr)).jsonObject
            val code = obj["code"]?.jsonPrimitive?.intOrNull ?: -1
            if (code == 70016 || code == 70020 || code == 40009) {
                return@withContext QrPollResult.Expired
            }
            if (code != 0) {
                return@withContext QrPollResult.Failed("Sign-in declined or timed out ($code)")
            }

            val userId = obj["userId"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val cUserId = obj["cUserId"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val ssecurity = obj["ssecurity"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val passToken = obj["passToken"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val location = obj["location"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()

            if (location.isBlank() || ssecurity.isBlank() || userId.isBlank()) {
                return@withContext QrPollResult.Failed("Missing session confirmation data")
            }

            val serviceToken = exchangeLocationForServiceToken(location)
                ?: return@withContext QrPollResult.Failed("Unable to acquire service token")

            QrPollResult.Authenticated(
                XiaomiSession(
                    userId = userId,
                    cUserId = cUserId,
                    serviceToken = serviceToken,
                    ssecurityBase64 = ssecurity,
                    passToken = passToken,
                    updatedAtEpochMs = System.currentTimeMillis(),
                    passportDeviceId = XiaomiCloudApi.generatePassportDeviceId(),
                ),
            )
        } catch (e: IOException) {
            if (e.message?.contains("Canceled", ignoreCase = true) == true) {
                QrPollResult.Failed("Cancelled")
            } else {
                QrPollResult.Failed(LogSanitizer.sanitize("Network error: ${e.message}"))
            }
        } catch (e: Exception) {
            QrPollResult.Failed(LogSanitizer.sanitize("Sign-in error: ${e.javaClass.simpleName}"))
        } finally {
            activeCall = null
        }
    }

    suspend fun refreshServiceToken(existing: XiaomiSession): XiaomiSession? = withContext(Dispatchers.IO) {
        if (existing.passToken.isBlank() || existing.userId.isBlank()) return@withContext null
        try {
            val safeUserId = XiaomiCloudApi.sanitizeCookieValue(existing.userId)
            val safePassToken = XiaomiCloudApi.sanitizeCookieValue(existing.passToken)
            if (safeUserId.isEmpty() || safePassToken.isEmpty()) return@withContext null
            val req = Request.Builder()
                .url(SERVICE_LOGIN_URL)
                .header("User-Agent", USER_AGENT)
                .header("Cookie", "userId=$safeUserId; passToken=$safePassToken")
                .get()
                .build()
            val bodyStr = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                resp.body?.string().orEmpty()
            }
            val obj = json.parseToJsonElement(stripXiaomiPrefix(bodyStr)).jsonObject
            val code = obj["code"]?.jsonPrimitive?.intOrNull ?: -1
            if (code != 0) return@withContext null
            val location = obj["location"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val ssecurity = obj["ssecurity"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val passToken = obj["passToken"]?.jsonPrimitive?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() } ?: existing.passToken
            // Never pair a stale ssecurity with a freshly exchanged serviceToken.
            if (location.isBlank() || ssecurity.isBlank()) return@withContext null
            val serviceToken = exchangeLocationForServiceToken(location) ?: return@withContext null
            existing.copy(
                serviceToken = serviceToken,
                ssecurityBase64 = ssecurity,
                passToken = passToken,
                updatedAtEpochMs = System.currentTimeMillis(),
                passportDeviceId = existing.passportDeviceId.ifBlank { XiaomiCloudApi.generatePassportDeviceId() },
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun exchangeLocationForServiceToken(locationUrl: String): String? {
        var currentUrl = validateXiaomiHttpsUrl(locationUrl) ?: return null
        val noRedirectClient = httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        var capturedToken: String? = null
        repeat(4) {
            val req = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            noRedirectClient.newCall(req).execute().use { resp ->
                val cookies = resp.headers("Set-Cookie")
                for (cookie in cookies) {
                    val match = SERVICE_TOKEN_REGEX.find(cookie)
                    val value = match?.groupValues?.getOrNull(1).orEmpty().trim()
                    if (value.isNotEmpty() && !value.equals("deleted", ignoreCase = true)) {
                        capturedToken = value
                    }
                }
                if (capturedToken != null) {
                    return capturedToken
                }
                val nextLoc = resp.header("Location")
                if (!nextLoc.isNullOrBlank() && resp.code in 300..399) {
                    val resolved = resp.request.url.resolve(nextLoc) ?: return capturedToken
                    currentUrl = validateXiaomiHttpsUrl(resolved) ?: return capturedToken
                } else {
                    return capturedToken
                }
            }
        }
        return capturedToken
    }

    companion object {
        const val XIAOMI_PREFIX = "&&&START&&&"
        private const val MAX_QR_IMAGE_BYTES = 2 * 1024 * 1024
        private const val QR_LOGIN_URL =
            "https://account.xiaomi.com/longPolling/loginUrl?sid=xiaomiio&_json=true&_group=DEFAULT&_qrsize=260&locale=en_IN"
        private const val SERVICE_LOGIN_URL =
            "https://account.xiaomi.com/pass/serviceLogin?sid=xiaomiio&_json=true"
        private const val USER_AGENT = XiaomiCloudApi.USER_AGENT
        private val SERVICE_TOKEN_REGEX = Regex("""(?:^|;\s*)serviceToken=([^;\s]+)""")
        private val ALLOWED_XIAOMI_DOMAINS = listOf(
            "xiaomi.com",
            "mi.com",
            "mi-img.com",
            "miui.com",
        )

        fun validateXiaomiHttpsUrl(rawUrl: String): HttpUrl? =
            rawUrl.trim().toHttpUrlOrNull()?.let { validateXiaomiHttpsUrl(it) }

        fun validateXiaomiHttpsUrl(url: HttpUrl): HttpUrl? {
            if (!url.isHttps) return null
            val host = url.host.lowercase()
            val allowed = ALLOWED_XIAOMI_DOMAINS.any { domain ->
                host == domain || host.endsWith(".$domain")
            }
            return if (allowed) url else null
        }

        fun stripXiaomiPrefix(raw: String): String {
            val idx = raw.indexOf(XIAOMI_PREFIX)
            return if (idx >= 0) raw.substring(idx + XIAOMI_PREFIX.length).trim() else raw.trim()
        }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .build()
    }
}
