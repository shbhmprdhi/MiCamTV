package com.example.data.vault

import kotlinx.serialization.Serializable

@Serializable
data class XiaomiSession(
    val userId: String,
    val cUserId: String,
    val serviceToken: String,
    val ssecurityBase64: String,
    val passToken: String,
    val updatedAtEpochMs: Long,
    val passportDeviceId: String = "",
)

@Serializable
data class MissTicket(
    val did: String,
    val p2pId: String,
    val vendor: String = "cs2",
    val port: Int = 32108,
    val cameraPublicKeyHex: String,
    val clientPrivateKeyHex: String,
    val clientPublicKeyHex: String,
    val sessionKeyHex: String,
    val signHex: String,
    val crcKey: String = "",
    val license: String = "",
    val initString: String = "",
    val expireTimeEpochSec: Long = 0L,
    val fetchedAtEpochMs: Long = 0L,
) {
    fun needsRefresh(nowEpochSec: Long = System.currentTimeMillis() / 1000L): Boolean {
        if (p2pId.isBlank() || sessionKeyHex.length != 64 || signHex.isBlank()) return true
        if (expireTimeEpochSec <= 0L) {
            // Without an explicit expiry, refresh tickets older than 7 days.
            val ageSec = nowEpochSec - (fetchedAtEpochMs / 1000L)
            return ageSec >= 7L * 24L * 3600L
        }
        // Refresh within 24 hours of expiry.
        return nowEpochSec >= (expireTimeEpochSec - 24L * 3600L)
    }
}

@Serializable
data class CameraRecord(
    val did: String,
    val name: String,
    val model: String,
    val localIp: String = "",
    val token: String = "",
    val isOnline: Boolean = true,
    val ticket: MissTicket? = null,
)

@Serializable
data class UpdaterPrefs(
    val lastCheckedAtEpochMs: Long = 0L,
    val cachedEtag: String? = null,
    val skippedVersionCode: Int = 0,
)

@Serializable
data class VaultState(
    val session: XiaomiSession? = null,
    val cameras: List<CameraRecord> = emptyList(),
    val updaterPrefs: UpdaterPrefs = UpdaterPrefs(),
)
