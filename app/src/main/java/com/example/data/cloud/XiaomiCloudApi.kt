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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
        model: String = "",
        deviceToken: String = "",
        onAttemptTrace: ((step: String, code: String, durMs: Long) -> Unit)? = null,
    ): Result<MissTicket> = withContext(Dispatchers.IO) {
        try {
            val keyPair = X25519.generateKeyPair()
            val clientPubHex = HexCodec.encode(keyPair.publicKey)
            val clientPubB64 = Base64.getEncoder().encodeToString(keyPair.publicKey)
            val reqKeyHex = HexCodec.encode(ByteArray(16).also { random.nextBytes(it) })
            val attempts = buildMissVendorAttempts(
                did = did,
                model = model,
                clientPubHex = clientPubHex,
                clientPubB64 = clientPubB64,
                reqKeyHex = reqKeyHex,
                deviceToken = deviceToken,
            )

            var lastError: Exception? = null
            for (attempt in attempts) {
                val t0 = System.currentTimeMillis()
                try {
                    val respObj = signedPost(session, attempt.url, attempt.payloadJson)
                    val dur = (System.currentTimeMillis() - t0).coerceAtLeast(0L)
                    val ticket = parseMissTicketResponse(
                        did = did,
                        clientPubHex = clientPubHex,
                        clientPrivKey = keyPair.privateKey,
                        respObj = respObj,
                    )
                    onAttemptTrace?.invoke("ticket_ok", "${attempt.label}_${ticket.vendor}", dur)
                    return@withContext Result.success(ticket)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: CloudAuthExpiredException) {
                    throw e
                } catch (e: Exception) {
                    val dur = (System.currentTimeMillis() - t0).coerceAtLeast(0L)
                    lastError = e
                    val attemptCode = extractAttemptTraceCode(attempt.label, e)
                    onAttemptTrace?.invoke("ticket_try", attemptCode, dur)
                    if (!shouldRetryMissAttempt(e)) {
                        break
                    }
                }
            }
            val err = lastError ?: IOException("MISS ticket negotiation failed")
            Result.failure(IOException(LogSanitizer.sanitize("MISS ticket error: ${err.message}")))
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
        urlOrPath: String,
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
            path = urlOrPath,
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

        val fullUrl = if (urlOrPath.startsWith("https://", ignoreCase = true) ||
            urlOrPath.startsWith("http://", ignoreCase = true)
        ) {
            urlOrPath
        } else {
            BASE_URL_IN + urlOrPath
        }

        val req = Request.Builder()
            .url(fullUrl)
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
            val rawMsg = parsed["message"]?.jsonPrimitive?.contentOrNull
                ?: parsed["desc"]?.jsonPrimitive?.contentOrNull
                ?: ""
            val msg = sanitizeErrorSnippet(rawMsg)
            val suffix = if (msg.isNotEmpty()) ": $msg" else ""
            throw IOException("Cloud API code=$code$suffix".take(MAX_ERROR_CHARS))
        }
        return parsed
    }

    companion object {
        private const val BASE_URL_IN = "https://i2.api.io.mi.com"
        private const val PATH_DEVICE_LIST_PAGE = "/app/v2/home/device_list_page"
        private const val PATH_DEVICE_LIST_LEGACY = "/home/device_list"
        const val URL_MISS_GET_VENDOR_IN = "https://i2.api.io.mi.com/app/v2/device/miss_get_vendor"
        const val URL_MISS_GET_VENDOR_CAM_IN = "https://i2.business.smartcamera.api.io.mi.com/app/v2/device/miss_get_vendor"
        const val URL_GET_P2P_INFO_CAM_IN = "https://i2.business.smartcamera.api.io.mi.com/miot/camera/app/v2/get_p2p_info"
        private const val MISS_VERSION = "3.2.7.0"
        private const val MAX_DEVICE_PAGES = 10
        private const val MAX_ERROR_CHARS = 80
        private val INVALID_PARAM_CODE_REGEX = Regex("""code=-6(?:\D|$)""")
        private val CODE_REGEX = Regex("""code=(-?\d+)""")
        private val HEX_ONLY_REGEX = Regex("""^[0-9a-fA-F]+$""")
        const val USER_AGENT =
            "Android-14-10.5.201-Redmi-MiCamTV APP/com.xiaomi.mihome APPV/10.5.201"
        private val errorJson = Json { ignoreUnknownKeys = true }

        val MISS_VENDOR_ENDPOINTS = listOf(
            "api" to URL_MISS_GET_VENDOR_IN,
            "cam" to URL_MISS_GET_VENDOR_CAM_IN,
            "p2p" to URL_GET_P2P_INFO_CAM_IN,
        )

        data class MissVendorAttempt(
            val label: String,
            val url: String,
            val payloadJson: String,
        )

        /**
         * Builds ordered MISS vendor negotiation requests across the 3 verified endpoints
         * (`ext_hex_apppub` then `ext_b64_apppub`).
         */
        fun buildMissVendorAttempts(
            did: String,
            model: String,
            clientPubHex: String,
            clientPubB64: String,
            reqKeyHex: String,
            deviceToken: String = "",
        ): List<MissVendorAttempt> {
            val extHex = buildJsonObject {
                put("did", did)
                put("model", model)
                put("support_vendors", "CS2_TUTK_MTP")
                put("public_key", clientPubHex)
                put("req_key", reqKeyHex)
                put("p2pkey_version", 1)
                put("miss_version", MISS_VERSION)
                put("app_pubkey", clientPubHex)
                if (deviceToken.isNotBlank()) put("token", deviceToken)
            }.toString()

            val extB64 = buildJsonObject {
                put("did", did)
                put("model", model)
                put("support_vendors", "CS2_TUTK_MTP")
                put("public_key", clientPubHex)
                put("req_key", reqKeyHex)
                put("p2pkey_version", 1)
                put("miss_version", MISS_VERSION)
                put("app_pubkey", clientPubB64)
                if (deviceToken.isNotBlank()) put("token", deviceToken)
            }.toString()

            val out = mutableListOf<MissVendorAttempt>()
            for ((epTag, url) in MISS_VENDOR_ENDPOINTS) {
                out.add(MissVendorAttempt("${epTag}_hex", url, extHex))
                out.add(MissVendorAttempt("${epTag}_b64", url, extB64))
            }
            return out
        }

        /**
         * Parses a MISS vendor response across all known nested object layouts, integer vendor
         * enums, hex/Base64 camera public keys, and hex/Base64 signatures.
         */
        fun parseMissTicketResponse(
            did: String,
            clientPubHex: String,
            clientPrivKey: ByteArray,
            respObj: JsonObject,
        ): MissTicket {
            val rawResult = respObj["result"]?.let { elem -> asJsonObjectOrNull(elem) }
                ?: throw IOException("Missing MISS vendor payload")

            val vendorResolved = resolveVendorFromTree(rawResult)
            val candidates = collectVendorCandidateObjects(rawResult, vendorResolved)

            val p2pId = firstNonBlankAcross(
                candidates,
                "p2p_id",
                "p2pid",
                "p2pId",
                "uid",
                "did_str",
            )
            val port = firstIntAcross(candidates, "port", "lan_port", "p2p_port") ?: 32108
            val rawCamPub = firstNonBlankAcross(
                candidates,
                "device_public_key",
                "device_public",
                "dev_public_key",
                "public_key",
                "pub_key",
                "device_pubkey",
            )
            val camPubBytes = decode32ByteKey(rawCamPub)
            val camPubHex = if (camPubBytes != null) HexCodec.encode(camPubBytes) else ""

            val rawSign = firstNonBlankAcross(
                candidates,
                "sign",
                "signature",
                "device_sign",
                "auth_sign",
            )
            val signHex = normalizeSignToHex(rawSign)
            val crcKey = firstNonBlankAcross(candidates, "crc_key", "crcKey")
            val license = firstNonBlankAcross(candidates, "license", "p2p_license")
            val initString = firstNonBlankAcross(candidates, "init_string", "initstring", "init_str")
            val expireTime = firstLongAcross(candidates, "expires", "expire_time", "expiretime") ?: 0L

            if (p2pId.isBlank() || camPubBytes == null) {
                val topKeys = formatSafeKeyNames(rawResult)
                val nestedKeys = candidates.drop(1).flatMap { it.keys }
                    .distinct()
                    .filter { it.matches(SAFE_KEY_NAME_REGEX) }
                    .take(5)
                    .joinToString(",")
                val keyPart = listOf(topKeys, nestedKeys).filter { it.isNotEmpty() }.joinToString(",")
                    .take(28)
                throw IOException(
                    "Invalid MISS ticket fields (p2p=${if (p2pId.isNotBlank()) 1 else 0} pub=${camPubBytes?.size ?: rawCamPub.length} sig=${if (signHex.isNotBlank()) 1 else 0} k=$keyPart)",
                )
            }

            // Exact NaCl box.Precompute: HSalsa20(X25519(clientPriv, devPub), ByteArray(16))
            val sharedSecret = X25519.scalarMult(clientPrivKey, camPubBytes)
            val sessionKey = HSalsa20.deriveSessionKey(sharedSecret)

            return MissTicket(
                did = did,
                p2pId = p2pId,
                vendor = vendorResolved.ifBlank { "cs2" },
                port = port,
                cameraPublicKeyHex = camPubHex,
                clientPrivateKeyHex = HexCodec.encode(clientPrivKey),
                clientPublicKeyHex = clientPubHex,
                sessionKeyHex = HexCodec.encode(sessionKey),
                signHex = signHex,
                crcKey = crcKey,
                license = license,
                initString = initString,
                expireTimeEpochSec = expireTime,
                fetchedAtEpochMs = System.currentTimeMillis(),
            )
        }

        private val SAFE_KEY_NAME_REGEX = Regex("""^[A-Za-z0-9_]{1,16}$""")

        private fun formatSafeKeyNames(obj: JsonObject): String =
            obj.keys.filter { it.matches(SAFE_KEY_NAME_REGEX) }.take(5).joinToString(",")

        private fun asJsonObjectOrNull(elem: JsonElement?): JsonObject? = when (elem) {
            is JsonObject -> elem
            is JsonPrimitive -> if (elem.isString) {
                val raw = elem.content.trim()
                if (raw.startsWith("{")) {
                    runCatching { errorJson.parseToJsonElement(raw).jsonObject }.getOrNull()
                } else {
                    null
                }
            } else {
                null
            }
            else -> null
        }

        private fun resolveVendorFromTree(rawResult: JsonObject): String {
            val vendorElem = rawResult["vendor"]
            val vendorObj = asJsonObjectOrNull(vendorElem)
            val candidates = buildList {
                if (vendorElem is JsonPrimitive) add(vendorElem)
                rawResult["vendor_name"]?.let { if (it is JsonPrimitive) add(it) }
                rawResult["p2p_vendor"]?.let { if (it is JsonPrimitive) add(it) }
                vendorObj?.get("vendor")?.let { if (it is JsonPrimitive) add(it) }
                vendorObj?.get("name")?.let { if (it is JsonPrimitive) add(it) }
                rawResult["vendor_params"]?.let { asJsonObjectOrNull(it) }?.get("vendor")?.let {
                    if (it is JsonPrimitive) add(it)
                }
                vendorObj?.get("vendor_params")?.let { asJsonObjectOrNull(it) }?.get("vendor")?.let {
                    if (it is JsonPrimitive) add(it)
                }
            }
            for (prim in candidates) {
                val intVal = prim.intOrNull
                if (intVal != null) {
                    return mapVendorEnum(intVal)
                }
                val s = prim.contentOrNull?.trim().orEmpty()
                if (s.isNotEmpty()) {
                    s.toIntOrNull()?.let { return mapVendorEnum(it) }
                    val low = s.lowercase()
                    return when {
                        low.contains("cs2") -> "cs2"
                        low.contains("tutk") -> "tutk"
                        low.contains("mtp") -> "mtp"
                        else -> low
                    }
                }
            }
            return "cs2"
        }

        private fun mapVendorEnum(code: Int): String = when (code) {
            4, 5 -> "cs2"
            1 -> "tutk"
            3 -> "mtp"
            else -> "cs2"
        }

        private fun collectVendorCandidateObjects(
            rawResult: JsonObject,
            vendorName: String,
        ): List<JsonObject> {
            val out = mutableListOf<JsonObject>()
            fun addIfPresent(obj: JsonObject?) {
                if (obj != null && out.none { it === obj }) out.add(obj)
            }

            val vendorParams = asJsonObjectOrNull(rawResult["vendor_params"])
            val vendorObj = asJsonObjectOrNull(rawResult["vendor"])
            val vendorVendorParams = asJsonObjectOrNull(vendorObj?.get("vendor_params"))
            val p2pInfo = asJsonObjectOrNull(rawResult["p2p_info"])
            val dataObj = asJsonObjectOrNull(rawResult["data"])

            addIfPresent(rawResult)
            addIfPresent(vendorParams)
            addIfPresent(vendorObj)
            addIfPresent(vendorVendorParams)
            addIfPresent(p2pInfo)
            addIfPresent(dataObj)

            // Vendor-named sub-objects: result.vendor.vendor_params.<v>, result.vendor_params.<v>, result.<v>, result.vendor.<v>
            val vKeys = listOf(vendorName, vendorName.uppercase(), "cs2", "CS2", "tutk", "TUTK", "mtp", "MTP").distinct()
            val parents = listOfNotNull(vendorVendorParams, vendorParams, rawResult, vendorObj, p2pInfo, dataObj)
            for (parent in parents) {
                for (vk in vKeys) {
                    addIfPresent(asJsonObjectOrNull(parent[vk]))
                }
            }

            // Fallback: check vendor arrays if present
            for (arrayKey in listOf("vendors", "list", "vendor_list")) {
                val arr = rawResult[arrayKey] as? JsonArray ?: continue
                val cs2Match = arr.firstOrNull { item ->
                    val o = item as? JsonObject ?: return@firstOrNull false
                    firstNonBlankAcross(listOf(o), "vendor", "vendor_name", "name")
                        .contains("cs2", ignoreCase = true)
                } as? JsonObject
                addIfPresent(cs2Match ?: (arr.firstOrNull() as? JsonObject))
            }
            return out
        }

        private fun firstNonBlankAcross(objs: List<JsonObject>, vararg keys: String): String {
            for (obj in objs) {
                for (k in keys) {
                    val v = runCatching { obj[k]?.jsonPrimitive?.contentOrNull }.getOrNull()
                    if (!v.isNullOrBlank()) return v.trim()
                }
            }
            return ""
        }

        private fun firstIntAcross(objs: List<JsonObject>, vararg keys: String): Int? {
            for (obj in objs) {
                for (k in keys) {
                    val v = runCatching { obj[k]?.jsonPrimitive?.intOrNull }.getOrNull()
                    if (v != null) return v
                }
            }
            return null
        }

        private fun firstLongAcross(objs: List<JsonObject>, vararg keys: String): Long? {
            for (obj in objs) {
                for (k in keys) {
                    val v = runCatching { obj[k]?.jsonPrimitive?.longOrNull }.getOrNull()
                    if (v != null) return v
                }
            }
            return null
        }

        internal fun decode32ByteKey(raw: String): ByteArray? {
            val cleaned = raw.trim()
            if (cleaned.isEmpty()) return null
            if (cleaned.length == 64 && HEX_ONLY_REGEX.matches(cleaned)) {
                return runCatching { HexCodec.decode(cleaned) }.getOrNull()?.takeIf { it.size == 32 }
            }
            return runCatching { Base64.getDecoder().decode(cleaned) }.getOrNull()?.takeIf { it.size == 32 }
        }

        internal fun normalizeSignToHex(raw: String): String {
            val cleaned = raw.trim()
            if (cleaned.isEmpty()) return ""
            if (cleaned.length % 2 == 0 && HEX_ONLY_REGEX.matches(cleaned)) {
                return cleaned.lowercase()
            }
            val decoded = runCatching { Base64.getDecoder().decode(cleaned) }.getOrNull()
            return if (decoded != null && decoded.isNotEmpty()) HexCodec.encode(decoded) else cleaned
        }

        fun isInvalidParamError(err: Throwable): Boolean {
            if (err is CloudAuthExpiredException) return false
            val msg = err.message.orEmpty()
            return INVALID_PARAM_CODE_REGEX.containsMatchIn(msg)
        }

        internal fun shouldRetryMissAttempt(err: Throwable): Boolean {
            if (err is CloudAuthExpiredException) return false
            if (isInvalidParamError(err)) return true
            val msg = err.message.orEmpty()
            return msg.contains("Invalid MISS ticket", ignoreCase = true) ||
                msg.contains("Missing MISS vendor", ignoreCase = true) ||
                msg.contains("Cloud HTTP 404") ||
                msg.contains("Cloud HTTP 400") ||
                msg.contains("Cloud HTTP 5") ||
                msg.contains("Unable to resolve host", ignoreCase = true) ||
                err is java.net.SocketTimeoutException ||
                err is java.net.ConnectException
        }

        private fun extractAttemptTraceCode(label: String, err: Throwable): String {
            val msg = err.message.orEmpty()
            val code = CODE_REGEX.find(msg)?.groupValues?.get(1)
            return if (code != null) "${label}_$code".take(32) else "${label}_${err.javaClass.simpleName}".take(32)
        }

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
