package com.example.data.vault

import android.content.Context
import android.util.Log
import com.example.security.LogSanitizer
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

/**
 * Single atomic Tink-encrypted JSON vault (`micam_tv_vault.aead` in filesDir)
 * backed by Android Keystore using lean AeadConfig (AES256_GCM) ONLY.
 */
class TinkVaultStore(context: Context) {
    private val appContext = context.applicationContext
    private val vaultFile = File(appContext.filesDir, VAULT_FILE_NAME)
    private val tempFile = File(appContext.filesDir, "$VAULT_FILE_NAME.tmp")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var aeadInstance: Aead? = null

    private fun getAead(): Aead {
        val existing = aeadInstance
        if (existing != null) return existing
        synchronized(this) {
            val recheck = aeadInstance
            if (recheck != null) return recheck
            // Register ONLY AeadConfig (AES256_GCM) — zero StreamingAead overhead.
            AeadConfig.register()
            val keysetHandle = AndroidKeysetManager.Builder()
                .withSharedPref(appContext, KEYSET_PREF_NAME, KEYSET_ALIAS)
                .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
                .withMasterKeyUri(MASTER_KEY_URI)
                .build()
                .keysetHandle
            val created = keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
            aeadInstance = created
            return created
        }
    }

    @Synchronized
    fun load(): VaultState {
        if (!vaultFile.exists()) return VaultState()
        return try {
            val ciphertext = vaultFile.readBytes()
            val plaintext = getAead().decrypt(ciphertext, AAD)
            json.decodeFromString<VaultState>(String(plaintext, Charsets.UTF_8))
        } catch (e: Exception) {
            Log.w(TAG, LogSanitizer.sanitize("Vault load failed; starting fresh: ${e.javaClass.simpleName}"))
            VaultState()
        }
    }

    @Synchronized
    fun save(state: VaultState) {
        try {
            val plaintext = json.encodeToString(state).toByteArray(Charsets.UTF_8)
            val ciphertext = getAead().encrypt(plaintext, AAD)
            FileOutputStream(tempFile).use { fos ->
                fos.write(ciphertext)
                fos.fd.sync()
            }
            if (!tempFile.renameTo(vaultFile)) {
                vaultFile.writeBytes(ciphertext)
                tempFile.delete()
            }
        } catch (e: Exception) {
            Log.e(TAG, LogSanitizer.sanitize("Vault save failed: ${e.javaClass.simpleName}"))
            tempFile.delete()
        }
    }

    @Synchronized
    fun clear() {
        runCatching { vaultFile.delete() }
        runCatching { tempFile.delete() }
    }

    companion object {
        private const val TAG = "TinkVaultStore"
        private const val VAULT_FILE_NAME = "micam_tv_vault.aead"
        private const val KEYSET_PREF_NAME = "micam_tv_tink_keyset"
        private const val KEYSET_ALIAS = "micam_tv_aead_keyset"
        private const val MASTER_KEY_URI = "android-keystore://micam_tv_master_key"
        private val AAD = "micam_tv_vault_v1".toByteArray(Charsets.UTF_8)
    }
}
