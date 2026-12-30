package com.example.data.cloud

import com.example.crypto.HSalsa20
import com.example.crypto.HexCodec
import com.example.crypto.Rc4
import com.example.crypto.X25519
import com.example.data.vault.CameraRecord
import com.example.data.vault.MissTicket
import com.example.data.vault.XiaomiSession
import com.example.security.LogSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

class CloudAuthExpiredException(message: String = "Xiaomi session expired. Re-login required.") : IOException(message)

data class SignedMiioFields(
    val nonceB64: String,
    val signedNonce: ByteArray,
    val encDataB64: String,
    val encRc4HashB64: String,
    val signatureB64: String,
)

/**
 * Xiaomi India region (i2.api.io.mi.com) cloud API client implementing the exact
 * MiIO ENCRYPT-RC4 (RC4-drop1024 + SHA-256 signedNonce + SHA-1 rc4_hash__/signature) spec.
 */
class XiaomiCloudApi(
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()
    private val fallbackPassportDeviceId: String by lazy { generatePassportDeviceId() }

    suspend fun fetchCameras(session: XiaomiSession): Result<List<CameraRecord>> =
        withContext(Dispatchers.IO) {
            try {
                val pageList = mutableListOf<JsonElement>()
                var startDid = ""
                var page = 0
                while (page < MAX_DEVICE_PAGES) {
                    val pagePayload = buildJsonObject {
                        put("getVirtualModel", false)
                        put("getHuamiDevices", 0)
                        put("get_split_device", false)
                        put("support_smart_home", true)
                        if (startDid.isNotBlank()) {
                            put("start_did", startDid)
                        }
                    }.toString()
                    val pageObj = signedPost(session, PATH_DEVICE_LIST_PAGE, pagePayload)
                    pageList.addAll(extractDeviceList(pageObj))
                    val resultObj = pageObj["result"]?.jsonObject
                    val hasMore = resultObj?.get("has_more")?.jsonPrimitive?.booleanOrNull == true
                    val nextDid = resultObj?.get("next_start_did")?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (!hasMore || nextDid.isBlank() || nextDid == startDid) break
                    startDid = nextDid
                    page++
                }

                val allDevices = if (pageList.isNotEmpty()) {
                    pageList
                } else {
                    // Fallback to legacy device_list endpoint for accounts whose cameras live there
                    val legacyPayload = buildJsonObject {
                        put("getVirtualModel", false)
                        put("getHuamiDevices", 0)
                    }.toString()
                    val legacyObj = runCatching {
                        signedPost(session, PATH_DEVICE_LIST_LEGACY, legacyPayload)
                    }.getOrNull()
                    if (legacyObj != null) extractDeviceList(legacyObj) else emptyList()
                }

                val cameras = allDevices.mapNotNull { elem ->
                    val obj = elem.jsonObject
                    val model = obj["model"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val specType = obj["spec_type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val isCamera = model.contains("029b06", ignoreCase = true) ||
                        model.contains("chuangmi.camera", ignoreCase = true) ||
                        model.contains("camera", ignoreCase = true) ||
                        specType.contains("camera", ignoreCase = true)
                    if (!isCamera) return@mapNotNull null

                    val did = obj["did"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (did.isBlank()) return@mapNotNull null
                    val online = parseOnlineFlag(obj["isOnline"])
                    CameraRecord(
                        did = did,
                        name = obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "Mi Camera",
                        model = model,
                        localIp = obj["localip"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        token = obj["token"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        isOnline = online,
                    )
                }.distinctBy { it.did }

                if (cameras.isEmpty() && allDevices.isNotEmpty()) {
                    return@withContext Result.failure(
                        IOException("Found ${allDevices.size} Xiaomi devices, but 0 matching cameras"),
                    )
                }
                Result.success(cameras)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CloudAuthExpiredException) {
                Result.failure(e)
            } catch (e: Exception) {
                Result.failure(IOException(LogSanitizer.sanitize("Device list error: ${e.message}")))
            }
        }

    suspend fun fetchMissTicket(
        session: XiaomiSession,
        did: String,
    ): Result<MissTicket> = withContext(Dispatchers.IO) {
        try {
            val keyPair = X25519.generateKeyPair()
            val clientPubHex = HexCodec.encode(keyPair.publicKey)
            val payload = buildJsonObject {
                put("did", did)
                put("app_pubkey", clientPubHex)
                put("support_vendor", "CS2")
                put("support_encrypt", 1)
            }.toString()
            val respObj = signedPost(session, PATH_MISS_GET_VENDOR, payload)
            val resultObj = respObj["result"]?.jsonObject
                ?: return@withContext Result.failure(IOException("Missing MISS vendor payload"))

            val p2pId = resultObj["p2p_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val vendor = resultObj["vendor"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: "cs2"
            val port = resultObj["port"]?.jsonPrimitive?.intOrNull ?: 32108
            val camPubHex = resultObj["public_key"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val signHex = resultObj["sign"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val crcKey = resultObj["crc_key"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val license = resultObj["license"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val initString = resultObj["init_string"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val expireTime = resultObj["expire_time"]?.jsonPrimitive?.longOrNull ?: 0L

            if (p2pId.isBlank() || camPubHex.length != 64) {
                return@withContext Result.failure(IOException("Invalid MISS ticket fields"))
            }
            val camPubBytes = HexCodec.decode(camPubHex)
            val sharedSecret = X25519.scalarMult(keyPair.privateKey, camPubBytes)
            val sessionKey = HSalsa20.deriveSessionKey(sharedSecret)

            Result.success(
                MissTicket(
                    did = did,
                    p2pId = p2pId,
                    vendor = vendor,
                    port = port,
                    cameraPublicKeyHex = camPubHex,
                    clientPrivateKeyHex = HexCodec.encode(keyPair.privateKey),
                    clientPublicKeyHex = clientPubHex,
                    sessionKeyHex = HexCodec.encode(sessionKey),
                    signHex = signHex,
                    crcKey = crcKey,
                    license = license,
                    initString = initString,
                    expireTimeEpochSec = expireTime,
                    fetchedAtEpochMs = System.currentTimeMillis(),
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudAuthExpiredException) {
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(IOException(LogSanitizer.sanitize("MISS ticket error: ${e.message}")))
        }
    }

    private fun extractDeviceList(respObj: JsonObject): List<JsonElement> {
        val resultObj = respObj["result"]?.jsonObject ?: return emptyList()
        return resultObj["list"]?.jsonArray
            ?: resultObj["devices"]?.jsonArray
            ?: emptyList()
    }

    private fun parseOnlineFlag(elem: JsonElement?): Boolean {
        val prim = elem?.jsonPrimitive ?: return true
        prim.booleanOrNull?.let { return it }
        prim.intOrNull?.let { return it != 0 }
        return prim.content.equals("true", ignoreCase = true) || prim.content == "1"
    }

    private fun signedPost(
        session: XiaomiSession,
        path: String,
        dataJson: String,
    ): JsonObject {
        val cleanSsecurityB64 = session.ssecurityBase64.trim()
        val ssecurity = try {
            if (cleanSsecurityB64.isEmpty()) throw IllegalArgumentException("empty ssecurity")
            Base64.getDecoder().decode(cleanSsecurityB64)
        } catch (_: Exception) {
            throw CloudAuthExpiredException("Re-login required (invalid session key)")
        }

        val nonce = generateMiioNonce(System.currentTimeMillis(), random)
        val signed = buildSignedFormFields(
            method = "POST",
            path = path,
            dataJson = dataJson,
            ssecurity = ssecurity,
            nonce12 = nonce,
        )

        // Exact MIoT ENCRYPT-RC4 form body encoded cleanly via OkHttp FormBody.Builder.
        val formBody = FormBody.Builder()
            .add("data", signed.encDataB64)
            .add("rc4_hash__", signed.encRc4HashB64)
            .add("signature", signed.signatureB64)
            .add("ssecurity", cleanSsecurityB64)
            .add("_nonce", signed.nonceB64)
            .build()

        val safeUserId = sanitizeCookieValue(session.userId)
        val safeServiceToken = sanitizeCookieValue(session.serviceToken)
        if (safeUserId.isEmpty() || safeServiceToken.isEmpty()) {
            throw CloudAuthExpiredException()
        }
        val safeDeviceId = sanitizeCookieValue(session.passportDeviceId)
            .ifEmpty { fallbackPassportDeviceId }
        val cookieHeader = buildString {
            append("userId=").append(safeUserId)
            append("; serviceToken=").append(safeServiceToken)
            append("; yetAnotherServiceToken=").append(safeServiceToken)
            append("; locale=en_IN")
            append("; PassportDeviceId=").append(safeDeviceId)
        }

        val req = Request.Builder()
            .url(BASE_URL_IN + path)
            .header("User-Agent", USER_AGENT)
            .header("Accept-Encoding", "identity")
            .header("x-xiaomi-protocal-flag-cli", "PROTOCAL-HTTP2")
            .header("MIOT-ENCRYPT-ALGORITHM", "ENCRYPT-RC4")
            .header("Cookie", cookieHeader)
            .post(formBody)
            .build()

        val (httpCode, respBody) = httpClient.newCall(req).execute().use { resp ->
            resp.code to resp.body?.string().orEmpty()
        }

        if (httpCode == 401 || httpCode == 403) {
            val detail = parseSanitizedCloudError(httpCode, respBody, signed.signedNonce)
            throw CloudAuthExpiredException("Re-login required ($detail)")
        }
        if (httpCode !in 200..299) {
            val detail = parseSanitizedCloudError(httpCode, respBody, signed.signedNonce)
            if (httpCode == 400 && isAuthOrSignatureError(detail)) {
                throw CloudAuthExpiredException("Re-login required ($detail)")
            }
            throw IOException(detail)
        }

        if (respBody.isBlank()) {
            throw IOException("Empty response from Xiaomi Cloud")
        }

        val decrypted = try {
            val rawBytes = Base64.getDecoder().decode(respBody.trim())
            String(Rc4.cryptDrop1024(signed.signedNonce, rawBytes), Charsets.UTF_8)
        } catch (_: Exception) {
            respBody
        }

        val parsed = json.parseToJsonElement(decrypted).jsonObject
        val code = parsed["code"]?.jsonPrimitive?.intOrNull ?: 0
        if (code == 401 || code == 70016 || code == 70020) {
            throw CloudAuthExpiredException()
        }
        if (code != 0) {
            val msg = sanitizeErrorSnippet(parsed["message"]?.jsonPrimitive?.contentOrNull.orEmpty())
            val suffix = if (msg.isNotEmpty()) ": $msg" else ""
            throw IOException("Cloud API code=$code$suffix".take(MAX_ERROR_CHARS))
        }
        return parsed
    }

    companion object {
        private const val BASE_URL_IN = "https://i2.api.io.mi.com"
        private const val PATH_DEVICE_LIST_PAGE = "/app/v2/home/device_list_page"
        private const val PATH_DEVICE_LIST_LEGACY = "/home/device_list"
        private const val PATH_MISS_GET_VENDOR = "/app/v2/device/miss_get_vendor"
        private const val MAX_DEVICE_PAGES = 10
        private const val MAX_ERROR_CHARS = 80
        const val USER_AGENT =
            "Android-14-10.5.201-Redmi-MiCamTV APP/com.xiaomi.mihome APPV/10.5.201"
        private val errorJson = Json { ignoreUnknownKeys = true }

        fun generatePassportDeviceId(): String =
            UUID.randomUUID().toString().replace("-", "").take(16).uppercase()

        fun sanitizeCookieValue(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.any { it == '\r' || it == '\n' || it == ';' || it.code < 0x20 }) {
                return ""
            }
            return trimmed
        }

        /**
         * Strips the leading `/app/` prefix required by Xiaomi's MIoT ENCRYPT-RC4 signature spec.
         * Also accepts a full HTTPS URL and extracts its encoded path first.
         */
        fun normalizeSignaturePath(urlOrPath: String): String {
            val rawPath = if (urlOrPath.startsWith("http://", ignoreCase = true) ||
                urlOrPath.startsWith("https://", ignoreCase = true)
            ) {
                urlOrPath.toHttpUrlOrNull()?.encodedPath ?: urlOrPath
            } else {
                urlOrPath
            }
            return when {
                rawPath.startsWith("/app/") -> "/" + rawPath.removePrefix("/app/")
                rawPath == "/app" -> "/"
                else -> rawPath
            }
        }

        /**
         * Xiaomi MiIO 12-byte nonce: 8 random bytes + 4-byte big-endian (epochMs / 60_000).
         */
        fun generateMiioNonce(epochMs: Long, random: SecureRandom = SecureRandom()): ByteArray {
            val nonce = ByteArray(12)
            val prefix = ByteArray(8).also { random.nextBytes(it) }
            System.arraycopy(prefix, 0, nonce, 0, 8)
            val minute = (epochMs / 60_000L).toInt()
            nonce[8] = ((minute ushr 24) and 0xFF).toByte()
            nonce[9] = ((minute ushr 16) and 0xFF).toByte()
            nonce[10] = ((minute ushr 8) and 0xFF).toByte()
            nonce[11] = (minute and 0xFF).toByte()
            return nonce
        }

        /**
         * Builds MiIO ENCRYPT-RC4 signed form fields:
         *  1. signedNonce = SHA-256(ssecurity || nonce12)
         *  2. rc4_hash__ (plaintext) = Base64(SHA-1("POST&<path-no-app>&data=<plain>&<signedNonceB64>"))
         *  3. Encrypt both `data` and `rc4_hash__` with fresh RC4-drop1024(signedNonce)
         *  4. signature = Base64(SHA-1("POST&<path-no-app>&data=<encData>&rc4_hash__=<encRc4Hash>&<signedNonceB64>"))
         */
        fun buildSignedFormFields(
            method: String,
            path: String,
            dataJson: String,
            ssecurity: ByteArray,
            nonce12: ByteArray,
        ): SignedMiioFields {
            require(nonce12.size == 12) { "MiIO nonce must be 12 bytes" }
            val md256 = MessageDigest.getInstance("SHA-256")
            md256.update(ssecurity)
            md256.update(nonce12)
            val signedNonce = md256.digest()
            val b64 = Base64.getEncoder()
            val nonceB64 = b64.encodeToString(nonce12)
            val signedNonceB64 = b64.encodeToString(signedNonce)

            val plainParams = linkedMapOf("data" to dataJson)
            val rc4HashPlain = computeSha1Signature(
                method = method,
                path = path,
                params = plainParams,
                signedNonceB64 = signedNonceB64,
            )

            val encParams = linkedMapOf(
                "data" to b64.encodeToString(
                    Rc4.cryptDrop1024(signedNonce, dataJson.toByteArray(Charsets.UTF_8)),
                ),
                "rc4_hash__" to b64.encodeToString(
                    Rc4.cryptDrop1024(signedNonce, rc4HashPlain.toByteArray(Charsets.UTF_8)),
                ),
            )

            val signatureB64 = computeSha1Signature(
                method = method,
                path = path,
                params = encParams,
                signedNonceB64 = signedNonceB64,
            )

            return SignedMiioFields(
                nonceB64 = nonceB64,
                signedNonce = signedNonce,
                encDataB64 = encParams.getValue("data"),
                encRc4HashB64 = encParams.getValue("rc4_hash__"),
                signatureB64 = signatureB64,
            )
        }

        fun computeSha1Signature(
            method: String,
            path: String,
            params: Map<String, String>,
            signedNonceB64: String,
        ): String {
            val normalizedPath = normalizeSignaturePath(path)
            val parts = mutableListOf(method.uppercase(), normalizedPath)
            // Preserve insertion order (data before rc4_hash__).
            params.forEach { (k, v) -> parts.add("$k=$v") }
            parts.add(signedNonceB64)
            val joined = parts.joinToString("&").toByteArray(Charsets.UTF_8)
            val digest = MessageDigest.getInstance("SHA-1").digest(joined)
            return Base64.getEncoder().encodeToString(digest)
        }

        /**
         * Parses only JSON `code` and `message` fields from an HTTP error response, sanitizes via
         * LogSanitizer, and truncates to max 80 characters so tokens/cookies/raw bodies never leak.
         */
        fun parseSanitizedCloudError(
            httpCode: Int,
            rawBody: String,
            signedNonce: ByteArray? = null,
        ): String {
            val base = "Cloud HTTP $httpCode"
            if (rawBody.isBlank()) return base

            val candidate = if (signedNonce != null) {
                runCatching {
                    val rawBytes = Base64.getDecoder().decode(rawBody.trim())
                    String(Rc4.cryptDrop1024(signedNonce, rawBytes), Charsets.UTF_8)
                }.getOrDefault(rawBody)
            } else {
                rawBody
            }

            val obj = runCatching { errorJson.parseToJsonElement(candidate.trim()).jsonObject }.getOrNull()
                ?: return base
            val errCode = obj["code"]?.jsonPrimitive?.intOrNull
            val errMsg = sanitizeErrorSnippet(obj["message"]?.jsonPrimitive?.contentOrNull.orEmpty())
            val detail = when {
                errCode != null && errMsg.isNotEmpty() -> "code=$errCode $errMsg"
                errCode != null -> "code=$errCode"
                errMsg.isNotEmpty() -> errMsg
                else -> ""
            }
            return if (detail.isNotEmpty()) "$base ($detail)".take(MAX_ERROR_CHARS) else base
        }

        private fun sanitizeErrorSnippet(raw: String): String =
            LogSanitizer.sanitize(raw.trim().replace(Regex("""\s+"""), " "))

        private fun isAuthOrSignatureError(detail: String): Boolean {
            val lower = detail.lowercase()
            return lower.contains("invalid signature") ||
                lower.contains("signature") ||
                lower.contains("expired") ||
                lower.contains("unauthorized") ||
                lower.contains("auth") ||
                lower.contains("servicetoken") ||
                lower.contains("code=401") ||
                lower.contains("code=70016") ||
                lower.contains("code=70020")
        }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .build()
    }
}
