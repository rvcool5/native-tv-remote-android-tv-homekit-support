package com.homekit.tvbridge.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.homekit.tvbridge.BuildConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Checks GitHub Releases (auto-detected from git remote at build time) for a newer APK
 * matching the current build flavor (`sony` or `universal`), downloads it to cacheDir
 * with progress callbacks, and launches Android's package installer via FileProvider.
 */
object GitHubUpdater {
    private const val TAG = "GitHubUpdater"
    private const val UPDATES_DIR = "updates"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    data class ReleaseInfo(
        val tagName: String,
        val version: String,
        val htmlUrl: String,
        val assetName: String,
        val downloadUrl: String,
        val assetSizeBytes: Long
    )

    sealed class CheckResult {
        data class UpdateAvailable(val release: ReleaseInfo) : CheckResult()
        data class UpToDate(val currentVersion: String, val latestTag: String) : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    val owner: String get() = BuildConfig.GITHUB_OWNER
    val repo: String get() = BuildConfig.GITHUB_REPO
    val flavorToken: String get() = if (BuildConfig.UNIVERSAL_MODE) "universal" else "sony"
    val latestApiUrl: String get() = "https://api.github.com/repos/$owner/$repo/releases/latest"
    val latestPageUrl: String get() = "https://github.com/$owner/$repo/releases/latest"

    /**
     * Queries GitHub Releases latest endpoint and compares `tag_name` against
     * `BuildConfig.VERSION_NAME` (ignoring leading 'v' and flavor suffix).
     */
    fun checkForUpdate(): CheckResult {
        if (owner.isBlank() || repo.isBlank()) {
            return CheckResult.Error("GitHub repository not configured")
        }

        return try {
            val request = Request.Builder()
                .url(latestApiUrl)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "NativeTVRemote/${BuildConfig.VERSION_NAME}")
                .get()
                .build()

            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return CheckResult.Error("GitHub HTTP ${response.code}")
                }
                val json = JSONObject(body)
                val tagName = json.optString("tag_name", "").trim()
                if (tagName.isBlank()) {
                    return CheckResult.Error("Latest release missing tag_name")
                }
                val htmlUrl = json.optString("html_url", latestPageUrl)
                val current = BuildConfig.VERSION_NAME
                val remoteNorm = normalizeVersion(tagName)
                val localNorm = normalizeVersion(current)

                if (compareVersions(remoteNorm, localNorm) <= 0) {
                    return CheckResult.UpToDate(currentVersion = localNorm, latestTag = tagName)
                }

                val assets = json.optJSONArray("assets")
                val token = flavorToken.lowercase()
                var matchedName: String? = null
                var matchedUrl: String? = null
                var matchedSize = -1L

                if (assets != null) {
                    var fallbackName: String? = null
                    var fallbackUrl: String? = null
                    var fallbackSize = -1L
                    for (i in 0 until assets.length()) {
                        val asset = assets.optJSONObject(i) ?: continue
                        val name = asset.optString("name", "")
                        val url = asset.optString("browser_download_url", "")
                        if (name.endsWith(".apk", ignoreCase = true) &&
                            name.contains(token, ignoreCase = true) &&
                            url.isNotBlank()
                        ) {
                            if (name.startsWith("NativeTVRemote-", ignoreCase = true)) {
                                matchedName = name
                                matchedUrl = url
                                matchedSize = asset.optLong("size", -1L)
                                break
                            } else if (fallbackName == null) {
                                fallbackName = name
                                fallbackUrl = url
                                fallbackSize = asset.optLong("size", -1L)
                            }
                        }
                    }
                    if (matchedName == null && fallbackName != null) {
                        matchedName = fallbackName
                        matchedUrl = fallbackUrl
                        matchedSize = fallbackSize
                    }
                }

                if (matchedName == null || matchedUrl == null) {
                    return CheckResult.Error(
                        "Update $tagName found, but no $token APK asset attached"
                    )
                }

                CheckResult.UpdateAvailable(
                    ReleaseInfo(
                        tagName = tagName,
                        version = remoteNorm,
                        htmlUrl = htmlUrl,
                        assetName = matchedName,
                        downloadUrl = matchedUrl,
                        assetSizeBytes = matchedSize
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Update check failed", e)
            CheckResult.Error("${e.javaClass.simpleName}: ${e.message ?: "network error"}")
        }
    }

    /**
     * Downloads the release APK into `context.cacheDir/updates/`.
     * Invokes [onProgress] with percent (0..100), or -1 if total size is unknown.
     */
    fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        onProgress: (percent: Int, downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File {
        val dir = File(context.cacheDir, UPDATES_DIR).apply {
            if (exists()) {
                listFiles()?.forEach { runCatching { it.delete() } }
            } else {
                mkdirs()
            }
        }

        val safeName = release.assetName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val targetFile = File(dir, safeName)

        val request = Request.Builder()
            .url(release.downloadUrl)
            .header("Accept", "application/octet-stream")
            .header("User-Agent", "HomeKitTvBridge/${BuildConfig.VERSION_NAME}")
            .get()
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("Download failed: HTTP ${response.code}")
            }
            val body = response.body ?: throw IllegalStateException("Empty download body")
            val total = if (body.contentLength() > 0L) body.contentLength() else release.assetSizeBytes

            body.byteStream().use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buffer = ByteArray(8 * 1024)
                    var downloaded = 0L
                    var lastPercent = -2
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val percent = if (total > 0L) {
                            ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                        } else {
                            -1
                        }
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onProgress(percent, downloaded, total)
                        }
                    }
                    output.flush()
                }
            }
        }

        if (!targetFile.exists() || targetFile.length() == 0L) {
            throw IllegalStateException("Downloaded APK is empty")
        }
        return targetFile
    }

    fun canInstallPackages(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun createUnknownSourcesIntent(context: Context): Intent {
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun launchInstaller(context: Context, apkFile: File) {
        val authority = "${context.packageName}.fileprovider"
        val apkUri = FileProvider.getUriForFile(context, authority, apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }

    internal fun normalizeVersion(raw: String): String {
        return raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .trim()
    }

    internal fun compareVersions(a: String, b: String): Int {
        val partsA = a.split('.').map { it.toIntOrNull() ?: 0 }
        val partsB = b.split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(partsA.size, partsB.size)
        for (i in 0 until maxLen) {
            val va = partsA.getOrElse(i) { 0 }
            val vb = partsB.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }
}
