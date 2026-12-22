package com.nearexpiry.manager.utils

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks the project's GitHub Releases for a newer build and, if found,
 * downloads the signed APK and hands it to the system installer.
 *
 * Android can't silently update a sideloaded app — the system installer
 * prompt always appears — but this automates the check + download so the
 * user just taps "Install".
 *
 * Requires:
 *  • REQUEST_INSTALL_PACKAGES permission (manifest)
 *  • a FileProvider authority "<package>.fileprovider"
 *  • the downloaded APK to be signed with the SAME release key as the
 *    installed app (it is — every CI build uses the fixed keystore), so it
 *    installs as an in-place update.
 */
object AppUpdater {

    // GitHub repo that publishes the releases.
    private const val OWNER = "acbikram"
    private const val REPO = "Near-exp"
    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/$OWNER/$REPO/releases/latest"

    data class UpdateInfo(
        val versionName: String,   // e.g. "1.3"
        val versionCode: Long,     // parsed from the release (tag or body)
        val apkUrl: String,        // browser_download_url of the .apk asset
        val notes: String          // release body / changelog
    )

    sealed class CheckResult {
        data class UpdateAvailable(val info: UpdateInfo) : CheckResult()
        object UpToDate : CheckResult()
        object NoRelease : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    /**
     * Queries the latest release and compares to [currentVersionCode].
     *
     * Version comparison uses versionCode. The release must encode it; we
     * read it from the tag if it's of the form "v1.3+4" or a "versionCode: N"
     * line in the body, else we fall back to comparing the numeric parts of
     * the versionName tag against [currentVersionName].
     */
    suspend fun check(
        currentVersionCode: Long,
        currentVersionName: String
    ): CheckResult = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "NearExpiry-Updater")
                connectTimeout = 15000
                readTimeout = 15000
            }
            val code = conn.responseCode
            if (code == 404) return@withContext CheckResult.NoRelease
            if (code != 200) {
                runCatching { conn.errorStream?.close() }
                return@withContext CheckResult.Error("GitHub returned HTTP $code")
            }

            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)

            val tag = json.optString("tag_name", json.optString("name", ""))
            // A release with no usable tag/name is malformed (e.g. a stray or
            // incompletely-published GitHub Release) — never offer it as an
            // update; that's what previously showed "Update available: v"
            // with a blank version.
            if (tag.isBlank()) return@withContext CheckResult.NoRelease
            val notes = json.optString("body", "")
            // Find the first .apk asset.
            val assets = json.optJSONArray("assets")
            var apkUrl: String? = null
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    val name = a.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = a.optString("browser_download_url", null)
                        break
                    }
                }
            }
            if (apkUrl.isNullOrBlank()) return@withContext CheckResult.NoRelease

            val releaseVersionCode = parseVersionCode(tag, notes)
            val releaseVersionName = tag.removePrefix("v").substringBefore("+").trim()

            val isNewer = if (releaseVersionCode != null) {
                releaseVersionCode > currentVersionCode
            } else {
                compareVersionNames(releaseVersionName, currentVersionName) > 0
            }

            if (isNewer) {
                val finalVersionName = releaseVersionName.ifBlank { tag }
                // Belt-and-suspenders: never present an update with a blank
                // display version, even if isNewer resolved to true.
                if (finalVersionName.isBlank()) return@withContext CheckResult.NoRelease
                CheckResult.UpdateAvailable(
                    UpdateInfo(
                        versionName = finalVersionName,
                        versionCode = releaseVersionCode ?: 0L,
                        apkUrl = apkUrl,
                        notes = notes
                    )
                )
            } else {
                CheckResult.UpToDate
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            CheckResult.Error(e.message ?: "Update check failed")
        } finally {
            conn?.disconnect()
        }
    }

    /** Reads a versionCode from a "v1.3+4" tag suffix or a "versionCode: N" body line. */
    private fun parseVersionCode(tag: String, body: String): Long? {
        Regex("""\+(\d+)""").find(tag)?.groupValues?.get(1)?.toLongOrNull()?.let { return it }
        Regex("""versionCode[:\s]+(\d+)""", RegexOption.IGNORE_CASE)
            .find(body)?.groupValues?.get(1)?.toLongOrNull()?.let { return it }
        return null
    }

    /** Compares dotted version names (e.g. "1.3" vs "1.2"). Returns >0 if a>b. */
    fun compareVersionNames(a: String, b: String): Int {
        val coreA = a.substringBefore("-").substringBefore("+")
        val coreB = b.substringBefore("-").substringBefore("+")
        val pa = coreA.split(".").map { it.toIntOrNull() ?: 0 }
        val pb = coreB.split(".").map { it.toIntOrNull() ?: 0 }
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x - y
        }
        val preA = a.substringAfter("-", "")
        val preB = b.substringAfter("-", "")
        return when {
            preA.isEmpty() && preB.isNotEmpty() -> 1
            preA.isNotEmpty() && preB.isEmpty() -> -1
            else -> preA.compareTo(preB)
        }
    }

    private const val APK_DIR = "updates"
    private val SAFE_VERSION_RE = Regex("^[A-Za-z0-9._-]+$")

    private fun updatesDir(context: Context): File =
        File(context.cacheDir, APK_DIR).apply { mkdirs() }

    private fun sanitizeVersionName(versionName: String): String {
        val trimmed = versionName.trim()
        require(trimmed.isNotEmpty() && !trimmed.contains("..") && SAFE_VERSION_RE.matches(trimmed)) {
            "Invalid update version name"
        }
        return trimmed
    }

    /** Versioned filename so we can tell which version a stored APK is. */
    private fun apkFileFor(context: Context, versionName: String): File {
        val safe = sanitizeVersionName(versionName)
        val dir = updatesDir(context)
        val file = File(dir, "near-expiry-$safe.apk")
        check(file.canonicalFile.parentFile == dir.canonicalFile) {
            "Invalid update APK path"
        }
        return file
    }

    @Suppress("DEPRECATION")
    private fun isValidApkArchive(context: Context, file: File): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        val info = runCatching {
            context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
        }.getOrNull() ?: return false
        return info.packageName == context.packageName
    }

    /**
     * Returns the already-downloaded APK for [versionName] if it exists and is
     * a valid APK for this package, else null.
     */
    fun downloadedApk(context: Context, versionName: String): File? {
        val file = runCatching { apkFileFor(context, versionName) }.getOrNull() ?: return null
        if (!file.exists()) return null
        return if (isValidApkArchive(context, file)) {
            file
        } else {
            file.delete()
            null
        }
    }

    /**
     * Deletes stored update APKs that are no longer useful — specifically any
     * whose versionCode (or versionName if archive metadata is unavailable) is
     * the same as or older than the running build.
     */
    @Suppress("DEPRECATION")
    fun cleanupInstalledApks(
        context: Context,
        currentVersionName: String,
        currentVersionCode: Long = com.nearexpiry.manager.BuildConfig.VERSION_CODE.toLong()
    ) {
        updatesDir(context).listFiles()?.forEach { f ->
            if (!f.name.endsWith(".apk")) return@forEach
            val archiveCode = runCatching {
                context.packageManager.getPackageArchiveInfo(f.absolutePath, 0)?.longVersionCode
            }.getOrNull()
            if (archiveCode != null) {
                if (archiveCode <= currentVersionCode) f.delete()
            } else {
                val v = f.name.removePrefix("near-expiry-").removeSuffix(".apk")
                if (compareVersionNames(v, currentVersionName) <= 0) f.delete()
            }
        }
    }

    /**
     * Deletes any stored update APKs except the one for [keepVersionName]
     * (pass null to delete all).
     */
    fun cleanupOldApks(context: Context, keepVersionName: String?) {
        val keep = keepVersionName?.let { runCatching { apkFileFor(context, it).name }.getOrNull() }
        updatesDir(context).listFiles()?.forEach { f ->
            if (f.name.endsWith(".apk") && f.name != keep) f.delete()
        }
    }

    /**
     * Downloads the APK for [versionName] from [apkUrl] to cache, reporting
     * 0f..1f progress. Returns the saved file. If a valid file already exists
     * it is reused (no re-download).
     */
    suspend fun download(
        context: Context,
        apkUrl: String,
        versionName: String,
        onProgress: (Float) -> Unit = {}
    ): File = withContext(Dispatchers.IO) {
        downloadedApk(context, versionName)?.let {
            onProgress(1f)
            return@withContext it
        }
        val target = apkFileFor(context, versionName)
        val part = File(target.path + ".part")
        if (part.exists()) part.delete()

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                setRequestProperty("User-Agent", "NearExpiry-Updater")
                connectTimeout = 20000
                readTimeout = 60000
                instanceFollowRedirects = true
            }
            conn.connect()
            if (conn.responseCode !in 200..299) {
                runCatching { conn.errorStream?.close() }
                throw IllegalStateException("Download failed: HTTP ${conn.responseCode}")
            }
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: -1L

            var downloaded = 0L
            conn.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        if (total > 0) onProgress(downloaded.toFloat() / total)
                    }
                }
            }
            if (downloaded <= 0L || part.length() <= 0L) {
                part.delete()
                throw IllegalStateException("Downloaded APK is empty")
            }
            if (total > 0L && downloaded != total) {
                part.delete()
                throw IllegalStateException("Downloaded APK is incomplete ($downloaded/$total bytes)")
            }
            if (!isValidApkArchive(context, part)) {
                part.delete()
                throw IllegalStateException("Downloaded APK is invalid or corrupted")
            }
            if (target.exists() && !target.delete()) {
                part.delete()
                throw IllegalStateException("Could not replace the cached update APK")
            }
            // File.renameTo can fail silently on some filesystems; never report a
            // successful download unless the completed APK is actually in place.
            if (!part.renameTo(target)) {
                try {
                    part.copyTo(target, overwrite = true)
                } catch (e: Exception) {
                    target.delete()
                    throw e
                } finally {
                    if (!part.delete()) part.deleteOnExit()
                }
            }
            if (!isValidApkArchive(context, target)) {
                target.delete()
                throw IllegalStateException("Downloaded APK could not be saved")
            }
            onProgress(1f)
            target
        } catch (e: Exception) {
            part.delete()
            throw e
        } finally {
            conn?.disconnect()
        }
    }

    /** Launches the system installer for an already-downloaded [apkFile]. */
    suspend fun install(context: Context, apkFile: File) = withContext(Dispatchers.Main) {
        val apkUri = FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
    }

    /** Downloads (or reuses) then immediately installs. */
    suspend fun downloadAndInstall(
        context: Context,
        apkUrl: String,
        versionName: String,
        onProgress: (Float) -> Unit = {}
    ) {
        val file = download(context, apkUrl, versionName, onProgress)
        install(context, file)
    }
}
