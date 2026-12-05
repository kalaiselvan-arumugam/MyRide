package com.kalaiselvan.ride.utils

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.kalaiselvan.ride.logs.LogStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Metadata for an available application update published on GitHub.
 */
data class AppUpdateInfo(
    val latestVersionName: String,
    val releaseTitle: String,
    val releaseNotes: String,
    val downloadUrl: String,
    val isNewer: Boolean,
    val expectedSha256: String? = null
)

object AppUpdateManager {

    private const val TAG = "MyRideUpdate"
    private const val GITHUB_REPO = "kalaiselvan-arumugam/MyRide"
    private const val GITHUB_API_LATEST = "https://api.github.com/repos/$GITHUB_REPO/releases/latest"

    /**
     * Checks GitHub for the latest published release and compares it with the currently installed version.
     */
    suspend fun checkForUpdate(context: Context): Result<AppUpdateInfo?> = withContext(Dispatchers.IO) {
        try {
            val currentVersion = try {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
            } catch (_: Exception) {
                "1.0.0"
            }

            val url = URL(GITHUB_API_LATEST)
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "MyRide-Android-$currentVersion")
            }

            val responseCode = conn.responseCode
            if (responseCode != HttpURLConnection.HTTP_OK) {
                LogStore.logEvent("UpdateCheck: GitHub API returned $responseCode")
                return@withContext Result.failure(IllegalStateException("HTTP $responseCode from GitHub"))
            }

            val responseBody = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()

            val json = JSONObject(responseBody)
            val tagName = json.optString("tag_name", "").removePrefix("v").trim()
            val releaseTitle = json.optString("name", "v$tagName")
            val releaseBody = json.optString("body", "")

            // Choose the appropriate APK asset based on debuggable build type
            val isDebuggable = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
            val targetAssetName = if (isDebuggable) "debug.apk" else "release.apk"

            var chosenDownloadUrl = ""
            var chosenDigest: String? = null
            val assetsArray = json.optJSONArray("assets")
            if (assetsArray != null) {
                for (i in 0 until assetsArray.length()) {
                    val asset = assetsArray.getJSONObject(i)
                    val name = asset.optString("name", "")
                    val downloadUrl = asset.optString("browser_download_url", "")
                    if (name.endsWith(targetAssetName, ignoreCase = true) && isAllowedDownloadUrl(downloadUrl)) {
                        chosenDownloadUrl = downloadUrl
                        chosenDigest = parseSha256Digest(asset.optString("digest", ""))
                        break
                    }
                }
                // Fallback to any APK asset in release if exact match not found
                if (chosenDownloadUrl.isBlank()) {
                    for (i in 0 until assetsArray.length()) {
                        val asset = assetsArray.getJSONObject(i)
                        val name = asset.optString("name", "")
                        val downloadUrl = asset.optString("browser_download_url", "")
                        if (name.endsWith(".apk", ignoreCase = true) && isAllowedDownloadUrl(downloadUrl)) {
                            chosenDownloadUrl = downloadUrl
                            chosenDigest = parseSha256Digest(asset.optString("digest", ""))
                            break
                        }
                    }
                }
            }

            val isNewer = isVersionNewer(currentVersion, tagName)
            Log.d(TAG, "Current: $currentVersion, Latest: $tagName, isNewer: $isNewer")

            if (isNewer && chosenDownloadUrl.isNotBlank()) {
                val info = AppUpdateInfo(
                    latestVersionName = tagName,
                    releaseTitle = releaseTitle,
                    releaseNotes = releaseBody,
                    downloadUrl = chosenDownloadUrl,
                    isNewer = true,
                    expectedSha256 = chosenDigest
                )
                Result.success(info)
            } else {
                Result.success(null)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Check for update failed: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * SemVer-style version comparison (e.g. 1.0.2 > 1.0.1).
     */
    fun isVersionNewer(current: String, latest: String): Boolean {
        if (latest.isBlank()) return false
        val currParts = current.split(".").mapNotNull { it.toIntOrNull() }
        val latestParts = latest.split(".").mapNotNull { it.toIntOrNull() }

        val length = maxOf(currParts.size, latestParts.size)
        for (i in 0 until length) {
            val c = currParts.getOrElse(i) { 0 }
            val l = latestParts.getOrElse(i) { 0 }
            if (l > c) return true
            if (l < c) return false
        }
        return false
    }

    internal fun isAllowedDownloadUrl(url: String): Boolean {
        val parsed = try {
            java.net.URI(url.trim())
        } catch (_: Exception) {
            return false
        }
        if (!parsed.scheme.equals("https", ignoreCase = true)) return false
        val host = parsed.host?.lowercase() ?: return false
        return host == "github.com" ||
            host.endsWith(".github.com") ||
            host == "githubusercontent.com" ||
            host.endsWith(".githubusercontent.com")
    }

    internal fun parseSha256Digest(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim().removePrefix("sha256:").lowercase()
        return if (cleaned.length == 64 && cleaned.all { it in '0'..'9' || it in 'a'..'f' }) cleaned else null
    }

    internal fun computeFileSha256(file: java.io.File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    @Suppress("DEPRECATION")
    private fun verifyApkMatchesInstalledSigner(context: Context, apkFile: java.io.File): Boolean {
        return try {
            val pm = context.packageManager
            val flags = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                android.content.pm.PackageManager.GET_SIGNATURES
            }
            val installedInfo = pm.getPackageInfo(context.packageName, flags)
            val archiveInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return false
            if (archiveInfo.packageName != context.packageName) return false

            val installedHashes = extractSignerHashes(installedInfo)
            val archiveHashes = extractSignerHashes(archiveInfo)
            installedHashes.isNotEmpty() && installedHashes == archiveHashes
        } catch (e: Exception) {
            Log.e(TAG, "Signer verification failed: ${e.message}")
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun extractSignerHashes(info: android.content.pm.PackageInfo): Set<String> {
        val sigs = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            info.signatures
        } ?: return emptySet()
        val md = java.security.MessageDigest.getInstance("SHA-256")
        return sigs.map { sig ->
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    /**
     * Downloads the release APK into app cache/updates with progress callbacks (0..100).
     */
    suspend fun downloadApkInApp(
        context: Context,
        downloadUrl: String,
        versionName: String,
        expectedSha256: String? = null,
        onProgress: (Int) -> Unit
    ): Result<java.io.File> = withContext(Dispatchers.IO) {
        try {
            if (!isAllowedDownloadUrl(downloadUrl)) {
                return@withContext Result.failure(SecurityException("Untrusted update URL"))
            }
            val updatesDir = java.io.File(context.cacheDir, "updates").apply { mkdirs() }
            updatesDir.listFiles()?.forEach { it.delete() }
            val outFile = java.io.File(updatesDir, "MyRide-v$versionName.apk")

            val conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 20000
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("User-Agent", "MyRide-Android-Updater")
            }

            if (conn.responseCode !in 200..299) {
                return@withContext Result.failure(IllegalStateException("HTTP ${conn.responseCode}"))
            }

            val totalBytes = conn.contentLengthLong.takeIf { it > 0 } ?: -1L
            var downloaded = 0L
            var lastPct = -1

            conn.inputStream.use { input ->
                java.io.FileOutputStream(outFile).use { output ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (totalBytes > 0) {
                            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                withContext(Dispatchers.Main) { onProgress(pct) }
                            }
                        }
                    }
                }
            }
            conn.disconnect()

            if (!expectedSha256.isNullOrBlank()) {
                val actualSha256 = computeFileSha256(outFile)
                if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
                    outFile.delete()
                    return@withContext Result.failure(SecurityException("APK SHA-256 mismatch"))
                }
            }

            if (!verifyApkMatchesInstalledSigner(context, outFile)) {
                outFile.delete()
                return@withContext Result.failure(SecurityException("APK signing certificate mismatch"))
            }

            withContext(Dispatchers.Main) { onProgress(100) }
            LogStore.logEvent("Update: Downloaded & verified MyRide v$versionName (${outFile.length()} bytes)")
            Result.success(outFile)
        } catch (e: Exception) {
            Log.e(TAG, "In-app APK download failed: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * Launches Android's native package installer for the downloaded APK via FileProvider.
     */
    fun installDownloadedApk(context: Context, apkFile: java.io.File) {
        try {
            if (!verifyApkMatchesInstalledSigner(context, apkFile)) {
                LogStore.logEvent("Update: Blocked install — APK signer mismatch")
                apkFile.delete()
                return
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                !context.packageManager.canRequestPackageInstalls()
            ) {
                val permIntent = Intent(
                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                context.startActivity(permIntent)
                return
            }

            val apkUri = androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
            LogStore.logEvent("Update: Launched package installer for ${apkFile.name}")
        } catch (e: Exception) {
            Log.e(TAG, "Install launch failed: ${e.message}")
        }
    }

    /**
     * Fallback: Directs the user to the verified GitHub release asset download in the system browser.
     */
    fun downloadAndInstall(context: Context, downloadUrl: String, versionName: String) {
        try {
            if (!isAllowedDownloadUrl(downloadUrl)) {
                LogStore.logEvent("Update: Blocked untrusted browser download URL")
                return
            }
            val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(browserIntent)
            LogStore.logEvent("Update: Launched browser download for MyRide v$versionName")
        } catch (e: Exception) {
            Log.e(TAG, "Browser download launch failed: ${e.message}")
        }
    }
}

