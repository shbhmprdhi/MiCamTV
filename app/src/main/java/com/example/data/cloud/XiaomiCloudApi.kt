package com.example.data.cloud

import com.example.crypto.HSalsa20
import com.example.crypto.HexCodec
import com.example.crypto.Rc4
import com.example.crypto.X25519
import com.example.data.vault.CameraRecord
import com.example.data.vault.MissTicket
import com.example.data.vault.XiaomiSession
import com.example.security.LogSanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

class CloudAuthExpiredException : IOException("Xiaomi session expired")

/**
 * Xiaomi India region (i2.api.io.mi.com) cloud API client using RC4-drop1024 + SHA-256
 * signed POST requests with ssecurity + 12-byte nonce.
 */
class XiaomiCloudApi(
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()

    suspend fun fetchCameras(session: XiaomiSession): Result<List<CameraRecord>> =
        withContext(Dispatchers.IO) {
            try {
                val payload = buildJsonObject {
                    put("getVirtualModel", false)
                    put("getHuamiDevices", 0)
                    put("get_split_device", false)
                    put("support_smart_home", true)
                }.toString()
                val respObj = signedPost(session, PATH_DEVICE_LIST, payload)
                val list = respObj["result"]?.jsonObject?.get("list")?.jsonArray
                    ?: return@withContext Result.success(emptyList())

                val cameras = list.mapNotNull { elem ->
                    val obj = elem.jsonObject
                    val model = obj["model"]?.jsonPrimitive?.content.orEmpty()
                    val isCamera = model.contains("029b06", ignoreCase = true) ||
                        model.contains("camera", ignoreCase = true)
                    if (!isCamera) return@mapNotNull null

                    val did = obj["did"]?.jsonPrimitive?.content.orEmpty()
                    if (did.isBlank()) return@mapNotNull null
                    CameraRecord(
                        did = did,
                        name = obj["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: "Mi Camera",
                        model = model,
                        localIp = obj["localip"]?.jsonPrimitive?.content.orEmpty(),
                        token = obj["token"]?.jsonPrimitive?.content.orEmpty(),
                        isOnline = obj["isOnline"]?.jsonPrimitive?.booleanOrNull ?: true,
                    )
                }
                Result.success(cameras)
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

            val p2pId = resultObj["p2p_id"]?.jsonPrimitive?.content.orEmpty()
            val vendor = resultObj["vendor"]?.jsonPrimitive?.content?.lowercase() ?: "cs2"
            val port = resultObj["port"]?.jsonPrimitive?.intOrNull ?: 32108
            val camPubHex = resultObj["public_key"]?.jsonPrimitive?.content.orEmpty()
            val signHex = resultObj["sign"]?.jsonPrimitive?.content.orEmpty()
            val crcKey = resultObj["crc_key"]?.jsonPrimitive?.content.orEmpty()
            val license = resultObj["license"]?.jsonPrimitive?.content.orEmpty()
            val initString = resultObj["init_string"]?.jsonPrimitive?.content.orEmpty()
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
        } catch (e: CloudAuthExpiredException) {
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(IOException(LogSanitizer.sanitize("MISS ticket error: ${e.message}")))
        }
    }

    private fun signedPost(
        session: XiaomiSession,
        path: String,
        dataJson: String,
    ): JsonObject {
        val ssecurity = Base64.getDecoder().decode(session.ssecurityBase64)
        val nonce = ByteArray(12).also { random.nextBytes(it) }
        val nonceB64 = Base64.getEncoder().encodeToString(nonce)
        val signedNonce = computeSignedNonce(ssecurity, nonce)
        val signedNonceB64 = Base64.getEncoder().encodeToString(signedNonce)

        val rc4Hash = computeRc4Hash("POST", path, mapOf("data" to dataJson), signedNonceB64)
        val encDataB64 = Base64.getEncoder().encodeToString(
            Rc4.cryptDrop1024(signedNonce, dataJson.toByteArray(Charsets.UTF_8)),
        )
        val encRc4HashB64 = Base64.getEncoder().encodeToString(
            Rc4.cryptDrop1024(signedNonce, rc4Hash.toByteArray(Charsets.UTF_8)),
        )

        val formBody = FormBody.Builder()
            .add("rc4_hash__", encRc4HashB64)
            .add("signature", encRc4HashB64)
            .add("data", encDataB64)
            .add("_nonce", nonceB64)
            .add("ssecurity", session.ssecurityBase64)
            .build()

        val cookieHeader = buildString {
            append("userId=").append(session.userId)
            append("; serviceToken=").append(session.serviceToken)
            append("; locale=en_IN")
            append("; countryCode=IN")
        }

        val req = Request.Builder()
            .url(BASE_URL_IN + path)
            .header("User-Agent", USER_AGENT)
            .header("x-xiaomi-protocal-flag-cli", "PROTOCAL-HTTP2")
            .header("MIOT-ENCRYPT-ALGORITHM", "ENCRYPT-RC4")
            .header("Cookie", cookieHeader)
            .post(formBody)
            .build()

        val respBody = httpClient.newCall(req).execute().use { resp ->
            if (resp.code == 401 || resp.code == 403) {
                throw CloudAuthExpiredException()
            }
            if (!resp.isSuccessful) {
                throw IOException("Cloud HTTP ${resp.code}")
            }
            resp.body?.string().orEmpty()
        }

        val decrypted = try {
            val rawBytes = Base64.getDecoder().decode(respBody.trim())
            String(Rc4.cryptDrop1024(signedNonce, rawBytes), Charsets.UTF_8)
        } catch (_: Exception) {
            respBody
        }

        val parsed = json.parseToJsonElement(decrypted).jsonObject
        val code = parsed["code"]?.jsonPrimitive?.intOrNull ?: 0
        if (code == 401 || code == 70016 || code == 70020) {
            throw CloudAuthExpiredException()
        }
        return parsed
    }

    private fun computeSignedNonce(ssecurity: ByteArray, nonce: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(ssecurity)
        md.update(nonce)
        return md.digest()
    }

    private fun computeRc4Hash(
        method: String,
        path: String,
        params: Map<String, String>,
        signedNonceB64: String,
    ): String {
        val parts = mutableListOf(method.uppercase(), path)
        params.toSortedMap().forEach { (k, v) -> parts.add("$k=$v") }
        parts.add(signedNonceB64)
        val joined = parts.joinToString("&").toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-1").digest(joined)
        return Base64.getEncoder().encodeToString(digest)
    }

    companion object {
        private const val BASE_URL_IN = "https://i2.api.io.mi.com"
        private const val PATH_DEVICE_LIST = "/app/v2/home/device_list_page"
        private const val PATH_MISS_GET_VENDOR = "/app/v2/device/miss_get_vendor"
        private const val USER_AGENT =
            "Android-14-MiCameraTV-1.0.0 APP/com.xiaomi.smarthome APPV/80000"

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .build()
    }
}
