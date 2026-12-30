package com.example

import com.example.crypto.HexCodec
import com.example.crypto.X25519
import com.example.data.cloud.CloudAuthExpiredException
import com.example.data.cloud.XiaomiCloudApi
import com.example.ui.MiCameraViewModel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Base64

class MissTicketNegotiationTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun buildMissVendorAttempts_ordersHexAndB64AcrossThreeEndpoints() {
        val clientPubHex = "ab".repeat(32)
        val clientPubB64 = Base64.getEncoder().encodeToString(HexCodec.decode(clientPubHex))
        val reqKeyHex = "cd".repeat(16)
        val attempts = XiaomiCloudApi.buildMissVendorAttempts(
            did = "123456789",
            model = "isa.camera.hlc8",
            clientPubHex = clientPubHex,
            clientPubB64 = clientPubB64,
            reqKeyHex = reqKeyHex,
            deviceToken = "tok_example_01",
        )
        assertEquals(
            listOf("api_hex", "api_b64", "cam_hex", "cam_b64", "p2p_hex", "p2p_b64"),
            attempts.map { it.label },
        )
        assertEquals(XiaomiCloudApi.URL_MISS_GET_VENDOR_IN, attempts[0].url)
        assertEquals(XiaomiCloudApi.URL_MISS_GET_VENDOR_CAM_IN, attempts[2].url)
        assertEquals(XiaomiCloudApi.URL_GET_P2P_INFO_CAM_IN, attempts[4].url)

        val hexObj = json.parseToJsonElement(attempts[0].payloadJson).jsonObject
        assertEquals("123456789", hexObj["did"]?.jsonPrimitive?.content)
        assertEquals("isa.camera.hlc8", hexObj["model"]?.jsonPrimitive?.content)
        assertEquals("CS2_TUTK_MTP", hexObj["support_vendors"]?.jsonPrimitive?.content)
        assertEquals(clientPubHex, hexObj["public_key"]?.jsonPrimitive?.content)
        assertEquals(reqKeyHex, hexObj["req_key"]?.jsonPrimitive?.content)
        assertEquals(1, hexObj["p2pkey_version"]?.jsonPrimitive?.int)
        assertEquals("3.2.7.0", hexObj["miss_version"]?.jsonPrimitive?.content)
        assertEquals(clientPubHex, hexObj["app_pubkey"]?.jsonPrimitive?.content)
        assertEquals("tok_example_01", hexObj["token"]?.jsonPrimitive?.content)

        val b64Obj = json.parseToJsonElement(attempts[1].payloadJson).jsonObject
        assertEquals(clientPubHex, b64Obj["public_key"]?.jsonPrimitive?.content)
        assertEquals(clientPubB64, b64Obj["app_pubkey"]?.jsonPrimitive?.content)
        assertFalse(b64Obj["app_pubkey"]?.jsonPrimitive?.content!!.contains('\n'))
    }

    @Test
    fun parseMissTicketResponse_supportsNestedVendorVendorParamsCs2AndIntEnum() {
        val camKeys = X25519.generateKeyPair()
        val clientKeys = X25519.generateKeyPair()
        val camPubHex = HexCodec.encode(camKeys.publicKey)
        val clientPubHex = HexCodec.encode(clientKeys.publicKey)
        val rawSigBytes = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte())
        val sigB64 = Base64.getEncoder().encodeToString(rawSigBytes)

        val resp4 = json.parseToJsonElement(
            """
            {
              "code": 0,
              "result": {
                "vendor": {
                  "vendor": 4,
                  "vendor_params": {
                    "cs2": {
                      "p2p_id": "SYNTH001-123456-ABCDE",
                      "lan_port": 32108,
                      "device_public_key": "$camPubHex",
                      "device_sign": "$sigB64",
                      "expire_time": 1800000000
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        ).jsonObject

        val ticket4 = XiaomiCloudApi.parseMissTicketResponse(
            did = "cam_did_enum4",
            clientPubHex = clientPubHex,
            clientPrivKey = clientKeys.privateKey,
            respObj = resp4,
        )
        assertEquals("SYNTH001-123456-ABCDE", ticket4.p2pId)
        assertEquals("cs2", ticket4.vendor)
        assertEquals(camPubHex, ticket4.cameraPublicKeyHex)
        assertEquals("deadbeef", ticket4.signHex)
        assertEquals(1800000000L, ticket4.expireTimeEpochSec)
        assertEquals(64, ticket4.sessionKeyHex.length)

        val resp5 = json.parseToJsonElement(
            """
            {
              "code": 0,
              "result": {
                "vendor": 5,
                "p2p_info": {
                  "uid": "SYNTH002-999-XYZ",
                  "device_public": "$camPubHex",
                  "auth_sign": "0011AABB"
                }
              }
            }
            """.trimIndent(),
        ).jsonObject

        val ticket5 = XiaomiCloudApi.parseMissTicketResponse(
            did = "cam_did_enum5",
            clientPubHex = clientPubHex,
            clientPrivKey = clientKeys.privateKey,
            respObj = resp5,
        )
        assertEquals("SYNTH002-999-XYZ", ticket5.p2pId)
        assertEquals("cs2", ticket5.vendor)
        assertEquals(camPubHex, ticket5.cameraPublicKeyHex)
        assertEquals("0011aabb", ticket5.signHex)
    }

    @Test
    fun parseMissTicketResponse_supportsJsonStringParamsAndBase64PublicKey() {
        val camKeys = X25519.generateKeyPair()
        val clientKeys = X25519.generateKeyPair()
        val camPubB64 = Base64.getEncoder().encodeToString(camKeys.publicKey)
        val expectedCamPubHex = HexCodec.encode(camKeys.publicKey)
        val clientPubHex = HexCodec.encode(clientKeys.publicKey)

        val resp = json.parseToJsonElement(
            """
            {
              "code": 0,
              "result": {
                "vendor": "CS2",
                "vendor_params": "{\"p2p_id\":\"SYNTH-B64-01\",\"public_key\":\"$camPubB64\",\"sign\":\"sig_ok\"}"
              }
            }
            """.trimIndent(),
        ).jsonObject

        val ticket = XiaomiCloudApi.parseMissTicketResponse(
            did = "cam_did_b64",
            clientPubHex = clientPubHex,
            clientPrivKey = clientKeys.privateKey,
            respObj = resp,
        )
        assertEquals("SYNTH-B64-01", ticket.p2pId)
        assertEquals(expectedCamPubHex, ticket.cameraPublicKeyHex)
        assertEquals(64, ticket.sessionKeyHex.length)
    }

    @Test
    fun parseMissTicketResponse_missingFieldsErrorNotRedactedByLogSanitizer() {
        val clientKeys = X25519.generateKeyPair()
        val clientPubHex = HexCodec.encode(clientKeys.publicKey)
        val resp = json.parseToJsonElement(
            """{"code":0,"result":{"vendor":"CS2","vendor_params":{"foo":"bar"}}}""",
        ).jsonObject

        val err = try {
            XiaomiCloudApi.parseMissTicketResponse("d1", clientPubHex, clientKeys.privateKey, resp)
            throw AssertionError("Expected IOException")
        } catch (e: IOException) {
            e
        }
        val (code, detail) = MiCameraViewModel.extractSanitizedTicketErrorParts(err)
        assertEquals("invalid_fields", code)
        assertFalse("Must not be redacted: $detail", detail.contains("[REDACTED"))
        assertTrue("Expected key hint: $detail", detail.contains("p2p=0") && detail.contains("vendor"))
    }

    @Test
    fun shouldRetryAndIsInvalidParamError_matchSpec() {
        assertTrue(XiaomiCloudApi.isInvalidParamError(IOException("Cloud API code=-6: invalid param")))
        assertTrue(XiaomiCloudApi.isInvalidParamError(IOException("MISS ticket error: Cloud API code=-6")))
        assertFalse(XiaomiCloudApi.isInvalidParamError(IOException("Cloud API code=-60: other")))
        assertFalse(XiaomiCloudApi.isInvalidParamError(IOException("Cloud API code=-2: offline")))
        assertFalse(XiaomiCloudApi.isInvalidParamError(CloudAuthExpiredException("code=-6")))

        assertTrue(XiaomiCloudApi.shouldRetryMissAttempt(IOException("Cloud HTTP 404")))
        assertTrue(XiaomiCloudApi.shouldRetryMissAttempt(IOException("Cloud HTTP 400")))
        assertTrue(XiaomiCloudApi.shouldRetryMissAttempt(IOException("Cloud HTTP 503")))
        assertTrue(XiaomiCloudApi.shouldRetryMissAttempt(IOException("Invalid MISS ticket fields (p2p=0)")))
        assertTrue(XiaomiCloudApi.shouldRetryMissAttempt(java.net.SocketTimeoutException("timeout")))
        assertFalse(XiaomiCloudApi.shouldRetryMissAttempt(CloudAuthExpiredException("expired")))
    }

    @Test
    fun extractSanitizedTicketErrorParts_preservesReasonAndScrubsSecrets() {
        val synToken = List(28) { ('a' + (it % 26)) }.joinToString("")
        val err = IOException("MISS ticket error: Cloud API code=-6: invalid param token=$synToken")
        val (code, detail) = MiCameraViewModel.extractSanitizedTicketErrorParts(err)
        assertEquals("code_-6", code)
        assertTrue("Expected reason text preserved: $detail", detail.contains("invalid_param"))
        assertFalse("Secret token must be redacted: $detail", detail.contains(synToken))

        val (fieldCode, fieldDetail) = MiCameraViewModel.extractSanitizedTicketErrorParts(
            IOException("Invalid MISS ticket fields (p2p=0 pub=0 sig=0 k=vendor,params)"),
        )
        assertEquals("invalid_fields", fieldCode)
        assertTrue("Unexpected fieldDetail=$fieldDetail", fieldDetail.contains("p2p=0"))
        assertTrue("Unexpected fieldDetail=$fieldDetail", fieldDetail.contains("k=vendor,params"))
    }
}
