package com.example.updater

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.example.BuildConfig
import com.example.security.LogSanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

sealed interface UpdateCheckResult {
    data class Available(val manifest: UpdateManifest, val etag: String?) : UpdateCheckResult
    data class UpToDate(val etag: String?) : UpdateCheckResult
    data object Throttled : UpdateCheckResult
    data class Error(val message: String) : UpdateCheckResult
}

sealed interface UpdateDownloadResult {
    data class ReadyToInstall(val apkFile: File) : UpdateDownloadResult
    data class NeedsInstallPermission(val settingsIntent: Intent) : UpdateDownloadResult
    data class Failed(val message: String) : UpdateDownloadResult
}

/**
 * Background GitHub Releases updater with 12-hour ETag throttling,
 * SHA-256 verification, and Google TV Unknown Sources permission handling.
 */
class AppUpdater(
    context: Context,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build(),
) {
    private val appContext = context.applicationContext
    private val updatesDir = File(appContext.cacheDir, "updates").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true }

    fun pruneCache() {
        runCatching {
            updatesDir.listFiles()?.forEach { file ->
                if (file.isFile) file.delete()
            }
        }
    }

    suspend fun checkForUpdates(
        lastCheckedAtMs: Long,
        cachedEtag: String?,
        skippedVersionCode: Int,
        manual: Boolean = false,
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!manual && lastCheckedAtMs > 0L && now - lastCheckedAtMs < CHECK_INTERVAL_MS) {
            return@withContext UpdateCheckResult.Throttled
        }

        try {
            val reqBuilder = Request.Builder()
                .url(MANIFEST_URL)
                .header("Accept", "application/json")
            if (!manual && !cachedEtag.isNullOrBlank()) {
                reqBuilder.header("If-None-Match", cachedEtag)
            }
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 304) {
                    return@withContext UpdateCheckResult.UpToDate(cachedEtag)
                }
                if (!resp.isSuccessful) {
                    return@withContext UpdateCheckResult.Error("Update server returned HTTP ${resp.code}")
                }
                val body = resp.body?.string().orEmpty()
                val newEtag = resp.header("ETag") ?: cachedEtag
                val manifest = json.decodeFromString<UpdateManifest>(body)
                val newer = UpdateEvaluator.isNewer(
                    installedVersionCode = BuildConfig.VERSION_CODE,
                    installedVersionName = BuildConfig.VERSION_NAME,
                    remote = manifest,
                    skippedVersionCode = skippedVersionCode,
                    ignoreSkipped = manual,
                )
                if (newer) {
                    UpdateCheckResult.Available(manifest, newEtag)
                } else {
                    UpdateCheckResult.UpToDate(newEtag)
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, LogSanitizer.sanitize("Update check failed: ${e.message}"))
            UpdateCheckResult.Error("Unable to reach update server")
        }
    }

    suspend fun downloadAndVerify(
        manifest: UpdateManifest,
        onProgress: (Float) -> Unit = {},
    ): UpdateDownloadResult = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !appContext.packageManager.canRequestPackageInstalls()
        ) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${appContext.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return@withContext UpdateDownloadResult.NeedsInstallPermission(intent)
        }

        val partFile = File(updatesDir, "micam-${manifest.versionCode}.apk.part")
        val finalFile = File(updatesDir, "micam-${manifest.versionCode}.apk")
        runCatching { partFile.delete() }
        runCatching { finalFile.delete() }

        try {
            val req = Request.Builder().url(manifest.apkUrl).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext UpdateDownloadResult.Failed("Download failed (HTTP ${resp.code})")
                }
                val body = resp.body ?: return@withContext UpdateDownloadResult.Failed("Empty APK body")
                val totalBytes = body.contentLength()
                var downloaded = 0L
                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            downloaded += read
                            if (totalBytes > 0L) {
                                onProgress((downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f))
                            }
                        }
                        output.fd.sync()
                    }
                }
            }

            val actualHash = FileInputStream(partFile).use { UpdateEvaluator.computeSha256Hex(it) }
            if (!UpdateEvaluator.verifySha256(actualHash, manifest.sha256)) {
                partFile.delete()
                return@withContext UpdateDownloadResult.Failed("SHA-256 verification failed; download discarded")
            }

            if (!partFile.renameTo(finalFile)) {
                partFile.delete()
                return@withContext UpdateDownloadResult.Failed("Could not finalize verified APK")
            }
            UpdateDownloadResult.ReadyToInstall(finalFile)
        } catch (e: IOException) {
            partFile.delete()
            UpdateDownloadResult.Failed(LogSanitizer.sanitize("Download error: ${e.message}"))
        }
    }

    fun buildInstallIntent(apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            apkFile,
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    companion object {
        private const val TAG = "AppUpdater"
        const val MANIFEST_URL =
            "https://github.com/shbhmprdhi/MiCamera-TV/releases/latest/download/update-stable.json"
        const val CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L
    }
}
