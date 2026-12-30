package com.example

import com.example.crypto.X25519
import com.example.crypto.HexCodec
import com.example.data.cloud.CloudAuthExpiredException
import com.example.data.cloud.XiaomiCloudApi
import com.example.ui.MiCameraViewModel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class MissTicketNegotiationTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun buildMissVendorAttempts_ordersVariantsAndGuardsRpcPath() {
        val clientPubHex = "ab".repeat(32)
        val reqKeyHex = "cd".repeat(16)
        val attempts = XiaomiCloudApi.buildMissVendorAttempts(
            did = "123456789",
            clientPubHex = clientPubHex,
            reqKeyHex = reqKeyHex,
            deviceToken = "tok_example_01",
        )
        assertEquals(listOf("v2_pub", "v2_app", "v2_tutk", "rpc_sync"), attempts.map { it.label })

        val firstObj = json.parseToJsonElement(attempts[0].payloadJson).jsonObject
        assertEquals("/app/v2/device/miss_get_vendor", attempts[0].path)
        assertEquals(clientPubHex, firstObj["public_key"]?.jsonPrimitive?.content)
        assertEquals("CS2", firstObj["support_vendors"]?.jsonPrimitive?.content)
        assertEquals("3.2.7.0", firstObj["miss_version"]?.jsonPrimitive?.content)
        assertEquals("tok_example_01", firstObj["token"]?.jsonPrimitive?.content)

        val secondObj = json.parseToJsonElement(attempts[1].payloadJson).jsonObject
        assertEquals(clientPubHex, secondObj["app_pubkey"]?.jsonPrimitive?.content)
        assertEquals("CS2", secondObj["support_vendors"]?.jsonPrimitive?.content)

        val thirdObj = json.parseToJsonElement(attempts[2].payloadJson).jsonObject
        assertEquals("TUTK_CS2_MTP", thirdObj["support_vendor"]?.jsonPrimitive?.content)

        val rpcObj = json.parseToJsonElement(attempts[3].payloadJson).jsonObject
        assertEquals("/app/home/rpc/123456789", attempts[3].path)
        assertEquals("/home/rpc/123456789", XiaomiCloudApi.normalizeSignaturePath(attempts[3].path))
        assertEquals("_sync.miss_get_vendor", rpcObj["method"]?.jsonPrimitive?.content)
    }

    @Test
    fun buildMissVendorAttempts_skipsRpcOnUnsafeDid() {
        val attempts = XiaomiCloudApi.buildMissVendorAttempts(
            did = "../evil",
            clientPubHex = "ab".repeat(32),
            reqKeyHex = "cd".repeat(16),
        )
        assertEquals(listOf("v2_pub", "v2_app", "v2_tutk"), attempts.map { it.label })
    }

    @Test
    fun parseMissTicketResponse_supportsAliasesAndNestedVendorInfo() {
        val camKeys = X25519.generateKeyPair()
        val clientKeys = X25519.generateKeyPair()
        val camPubHex = HexCodec.encode(camKeys.publicKey)
        val clientPubHex = HexCodec.encode(clientKeys.publicKey)

        val resp = json.parseToJsonElement(
            """
            {
              "code": 0,
              "result": {
                "vendor_info": {
                  "p2pid": "SYNTH-UID-001",
                  "vendor": "CS2",
                  "port": 32108,
                  "device_pubkey": "$camPubHex",
                  "app_sign": "sig_hex_placeholder",
                  "crcKey": "crc_placeholder",
                  "init_str": "init_placeholder",
                  "expiretime": 1800000000
                }
              }
            }
            """.trimIndent(),
        ).jsonObject

        val ticket = XiaomiCloudApi.parseMissTicketResponse(
            did = "cam_did_test",
            clientPubHex = clientPubHex,
            clientPrivKey = clientKeys.privateKey,
            respObj = resp,
        )
        assertEquals("SYNTH-UID-001", ticket.p2pId)
        assertEquals("cs2", ticket.vendor)
        assertEquals(camPubHex, ticket.cameraPublicKeyHex)
        assertEquals("sig_hex_placeholder", ticket.signHex)
        assertEquals("crc_placeholder", ticket.crcKey)
        assertEquals("init_placeholder", ticket.initString)
        assertEquals(1800000000L, ticket.expireTimeEpochSec)
        assertEquals(64, ticket.sessionKeyHex.length)
    }

    @Test
    fun isInvalidParamError_matchesOnlyExactMinus6() {
        assertTrue(XiaomiCloudApi.isInvalidParamError(IOException("Cloud API code=-6: invalid param")))
        assertTrue(XiaomiCloudApi.isInvalidParamError(IOException("MISS ticket error: Cloud API code=-6")))
        assertFalse(XiaomiCloudApi.isInvalidParamError(IOException("Cloud API code=-60: other")))
        assertFalse(XiaomiCloudApi.isInvalidParamError(IOException("Cloud API code=-2: offline")))
        assertFalse(XiaomiCloudApi.isInvalidParamError(CloudAuthExpiredException("code=-6")))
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
            IOException("Invalid MISS ticket fields (p2pOk=false pubLen=0 sigOk=false)"),
        )
        assertEquals("invalid_fields", fieldCode)
        assertTrue("Unexpected fieldDetail=$fieldDetail", fieldDetail.contains("p2pOk=false"))
        assertTrue("Unexpected fieldDetail=$fieldDetail", fieldDetail.contains("sigOk=false"))
    }
}
