package com.example.updater

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.example.BuildConfig
import com.example.security.LogSanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
            if (manual) {
                reqBuilder.header("Cache-Control", "no-cache")
            } else if (!cachedEtag.isNullOrBlank()) {
                reqBuilder.header("If-None-Match", cachedEtag)
            }
            var manifestResult: UpdateCheckResult? = null
            var newEtag: String? = cachedEtag
            var shouldTryGitHubApi = false
            var sawValidManifest = false

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                when {
                    resp.code == 304 -> {
                        if (!manual) return@withContext UpdateCheckResult.UpToDate(cachedEtag)
                        shouldTryGitHubApi = true
                    }
                    !resp.isSuccessful -> {
                        shouldTryGitHubApi = true
                    }
                    else -> {
                        val body = resp.body?.string().orEmpty()
                        newEtag = resp.header("ETag") ?: cachedEtag
                        val manifest = runCatching { json.decodeFromString<UpdateManifest>(body) }.getOrNull()
                        if (manifest == null) {
                            shouldTryGitHubApi = true
                        } else {
                            sawValidManifest = true
                            val newer = UpdateEvaluator.isNewer(
                                installedVersionCode = BuildConfig.VERSION_CODE,
                                installedVersionName = BuildConfig.VERSION_NAME,
                                remote = manifest,
                                skippedVersionCode = skippedVersionCode,
                                ignoreSkipped = manual,
                            )
                            if (newer) {
                                manifestResult = UpdateCheckResult.Available(manifest, newEtag)
                            } else if (manual) {
                                // Double-check GitHub Releases API on manual tap in case update-stable.json was stale.
                                shouldTryGitHubApi = true
                            } else {
                                manifestResult = UpdateCheckResult.UpToDate(newEtag)
                            }
                        }
                    }
                }
            }

            if (manifestResult != null) {
                return@withContext manifestResult!!
            }

            if (shouldTryGitHubApi) {
                val fallbackManifest = fetchLatestFromGitHubApi(manual = manual)
                if (fallbackManifest != null) {
                    val newer = UpdateEvaluator.isNewer(
                        installedVersionCode = BuildConfig.VERSION_CODE,
                        installedVersionName = BuildConfig.VERSION_NAME,
                        remote = fallbackManifest,
                        skippedVersionCode = skippedVersionCode,
                        ignoreSkipped = manual,
                    )
                    return@withContext if (newer) {
                        UpdateCheckResult.Available(fallbackManifest, newEtag)
                    } else {
                        UpdateCheckResult.UpToDate(newEtag)
                    }
                }
            }

            if (sawValidManifest) {
                UpdateCheckResult.UpToDate(newEtag)
            } else {
                UpdateCheckResult.Error("Unable to read latest release from GitHub")
            }
        } catch (e: Exception) {
            Log.d(TAG, LogSanitizer.sanitize("Update check failed: ${e.message}"))
            UpdateCheckResult.Error("Unable to reach update server")
        }
    }

    private fun fetchLatestFromGitHubApi(manual: Boolean): UpdateManifest? {
        val reqBuilder = Request.Builder()
            .url(GITHUB_API_LATEST_URL)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
        if (manual) {
            reqBuilder.header("Cache-Control", "no-cache")
        }
        val bodyStr = runCatching {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.string().orEmpty()
            }
        }.getOrNull() ?: return null

        val parsed = UpdateEvaluator.parseGitHubRelease(bodyStr) ?: return null
        if (validateApkDownloadUrl(parsed.apkUrl) == null) return null

        val resolvedSha = parsed.sha256FromDigest ?: parsed.sha256SumsUrl?.let { sumsUrl ->
            fetchSha256FromSums(sumsUrl, parsed.apkName)
        } ?: return null

        return UpdateManifest(
            versionCode = parsed.versionCode,
            versionName = parsed.versionName,
            apkUrl = parsed.apkUrl,
            sha256 = resolvedSha,
            releaseNotes = parsed.releaseNotes,
        )
    }

    private fun fetchSha256FromSums(sumsUrl: String, apkName: String): String? {
        var currentUrl = validateApkDownloadUrl(sumsUrl) ?: return null
        val redirectClient = httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        for (hop in 0 until MAX_REDIRECT_HOPS) {
            val req = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            val resp = runCatching { redirectClient.newCall(req).execute() }.getOrNull() ?: return null
            if (resp.code in 300..399) {
                val nextLoc = resp.header("Location")
                resp.close()
                val resolved = nextLoc?.let { currentUrl.resolve(it) } ?: return null
                currentUrl = validateApkDownloadUrl(resolved) ?: return null
            } else {
                resp.use {
                    if (!it.isSuccessful) return null
                    val body = it.body?.string().orEmpty()
                    if (body.length > 64 * 1024) return null
                    return UpdateEvaluator.parseSha256Sums(body, apkName)
                }
            }
        }
        return null
    }

    suspend fun downloadAndVerify(
        manifest: UpdateManifest,
        onProgress: (Float) -> Unit = {},
    ): UpdateDownloadResult = withContext(Dispatchers.IO) {
        if (!appContext.packageManager.canRequestPackageInstalls()) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${appContext.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return@withContext UpdateDownloadResult.NeedsInstallPermission(intent)
        }

        val safeInitialUrl = validateApkDownloadUrl(manifest.apkUrl)
            ?: return@withContext UpdateDownloadResult.Failed("Blocked untrusted update download URL")
        if (!UpdateEvaluator.isValidSha256Hex(manifest.sha256)) {
            return@withContext UpdateDownloadResult.Failed("Update manifest missing valid SHA-256 checksum")
        }

        val partFile = File(updatesDir, "micam-${manifest.versionCode}.apk.part")
        val finalFile = File(updatesDir, "micam-${manifest.versionCode}.apk")
        runCatching { partFile.delete() }
        runCatching { finalFile.delete() }

        val redirectClient = httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        try {
            var currentUrl: HttpUrl = safeInitialUrl
            var response: okhttp3.Response? = null
            for (hop in 0 until MAX_REDIRECT_HOPS) {
                val req = Request.Builder()
                    .url(currentUrl)
                    .header("User-Agent", USER_AGENT)
                    .get()
                    .build()
                val resp = redirectClient.newCall(req).execute()
                if (resp.code in 300..399) {
                    val nextLoc = resp.header("Location")
                    resp.close()
                    if (nextLoc.isNullOrBlank()) {
                        return@withContext UpdateDownloadResult.Failed("Invalid redirect from update server")
                    }
                    val resolved = currentUrl.resolve(nextLoc)
                        ?: return@withContext UpdateDownloadResult.Failed("Malformed update redirect URL")
                    currentUrl = validateApkDownloadUrl(resolved)
                        ?: return@withContext UpdateDownloadResult.Failed("Blocked untrusted update redirect")
                } else {
                    response = resp
                    break
                }
            }
            val finalResp = response
                ?: return@withContext UpdateDownloadResult.Failed("Too many redirects from update server")

            finalResp.use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext UpdateDownloadResult.Failed("Download failed (HTTP ${resp.code})")
                }
                val body = resp.body ?: return@withContext UpdateDownloadResult.Failed("Empty APK body")
                val totalBytes = body.contentLength()
                if (totalBytes > MAX_APK_BYTES) {
                    return@withContext UpdateDownloadResult.Failed("Update APK exceeds maximum allowed size")
                }
                var downloaded = 0L
                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            downloaded += read
                            if (downloaded > MAX_APK_BYTES) {
                                partFile.delete()
                                return@withContext UpdateDownloadResult.Failed("Update APK exceeds maximum allowed size")
                            }
                            output.write(buf, 0, read)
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
        private const val MAX_REDIRECT_HOPS = 5
        private const val MAX_APK_BYTES = 100L * 1024L * 1024L
        const val MANIFEST_URL =
            "https://github.com/shbhmprdhi/MiCamTV/releases/latest/download/update-stable.json"
        const val GITHUB_API_LATEST_URL =
            "https://api.github.com/repos/shbhmprdhi/MiCamTV/releases/latest"
        private val USER_AGENT = "MiCamTV/${BuildConfig.VERSION_NAME} (Android TV)"
        const val CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L

        private val ALLOWED_RELEASE_ASSET_HOSTS = setOf(
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
        )

        fun validateApkDownloadUrl(rawUrl: String): HttpUrl? =
            rawUrl.trim().toHttpUrlOrNull()?.let { validateApkDownloadUrl(it) }

        fun validateApkDownloadUrl(url: HttpUrl): HttpUrl? {
            if (!url.isHttps) return null
            val host = url.host.lowercase()
            val isRepoRelease = host == "github.com" &&
                url.encodedPath.startsWith("/shbhmprdhi/MiCamTV/releases/")
            val isAssetHost = host in ALLOWED_RELEASE_ASSET_HOSTS
            return if (isRepoRelease || isAssetHost) url else null
        }
    }
}
