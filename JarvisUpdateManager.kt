package com.chtai.assistant

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Downloads a verified JARVIS release. Installation always requires an explicit user action. */
class JarvisUpdateManager(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("jarvis_auto_update", Context.MODE_PRIVATE)

    enum class InstallResult { LAUNCHED, PERMISSION_REQUIRED, NO_FILE, FAILED }

    fun checkAndDownload(
        onStatus: (String) -> Unit,
        onReady: (File) -> Unit,
        onNoUpdate: () -> Unit,
        onError: (String) -> Unit
    ) {
        Thread {
            try {
                val current = if (Build.VERSION.SDK_INT >= 28) {
                    app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    app.packageManager.getPackageInfo(app.packageName, 0).versionCode.toLong()
                }
                val release = getJson("https://api.github.com/repos/hamed1386H/JARVIS-UL/releases/latest")
                val body = release.optString("body")
                val versionCode = Regex("JARVIS_VERSION_CODE=(\\d+)").find(body)
                    ?.groupValues?.getOrNull(1)?.toLongOrNull()
                    ?: error("اطلاعات نسخه در انتشار GitHub موجود نیست.")
                if (versionCode <= current) {
                    onNoUpdate()
                    return@Thread
                }
                val expectedSha = Regex("JARVIS_SHA256=([a-fA-F0-9]{64})").find(body)
                    ?.groupValues?.getOrNull(1)?.lowercase()
                    ?: error("اثر انگشت فایل آپدیت در اطلاعات انتشار موجود نیست.")
                val assets = release.optJSONArray("assets") ?: error("فایل APK در انتشار پیدا نشد.")
                var downloadUrl: String? = null
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    if (asset.optString("name") == "JARVIS-1.8.4.apk") {
                        downloadUrl = asset.optString("browser_download_url")
                        break
                    }
                }
                val assetUrl = downloadUrl?.takeIf { it.startsWith("https://") }
                    ?: error("فایل APK معتبر در انتشار پیدا نشد.")
                onStatus("نسخه جدید پیدا شد؛ در حال دانلود خودکار APK…")
                val dir = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: app.filesDir
                if (!dir.exists()) dir.mkdirs()
                val temp = File(dir, "JARVIS-update.apk.part")
                val target = File(dir, "JARVIS-update.apk")
                download(assetUrl, temp)
                if (sha256(temp) != expectedSha) {
                    temp.delete()
                    error("بررسی SHA-256 ناموفق بود؛ فایل دانلودشده رد شد.")
                }
                val archive = app.packageManager.getPackageArchiveInfo(temp.absolutePath, 0)
                    ?: error("فایل دانلودشده APK معتبر نیست.")
                if (archive.packageName != app.packageName) {
                    temp.delete()
                    error("شناسه برنامه APK با JARVIS مطابقت ندارد.")
                }
                val archiveVersion = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else {
                    @Suppress("DEPRECATION")
                    archive.versionCode.toLong()
                }
                if (archiveVersion != versionCode) {
                    temp.delete()
                    error("شماره نسخه داخل APK با اطلاعات انتشار یکسان نیست.")
                }
                if (target.exists()) target.delete()
                if (!temp.renameTo(target)) error("ذخیره فایل آپدیت ناموفق بود.")
                prefs.edit().putString("downloaded_apk", target.absolutePath)
                    .putLong("downloaded_version", versionCode).apply()
                onReady(target)
            } catch (e: Exception) {
                onError(e.message ?: "خطای ناشناخته")
            }
        }.start()
    }

    fun installDownloaded(activity: Activity): InstallResult {
        val path = prefs.getString("downloaded_apk", "").orEmpty()
        val file = path.takeIf { it.isNotBlank() }?.let(::File)
        if (file == null || !file.isFile || file.length() <= 0L) return InstallResult.NO_FILE
        return try {
            if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.packageName)))
                return InstallResult.PERMISSION_REQUIRED
            }
            val uri = FileProvider.getUriForFile(activity, activity.packageName + ".fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
            InstallResult.LAUNCHED
        } catch (_: Exception) {
            InstallResult.FAILED
        }
    }

    private fun getJson(url: String): JSONObject {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 30000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "JARVIS-Android-Updater")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        try {
            val code = connection.responseCode
            val text = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) error("GitHub پاسخ $code برگرداند.")
            return JSONObject(text)
        } finally {
            connection.disconnect()
        }
    }

    private fun download(url: String, destination: File) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20000
            readTimeout = 60000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "JARVIS-Android-Updater")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) error("دانلود APK با خطای HTTP $code متوقف شد.")
            if (connection.contentLengthLong > 150L * 1024L * 1024L) error("حجم APK از حد ایمن بیشتر است.")
            connection.inputStream.use { input ->
                destination.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > 150L * 1024L * 1024L) error("حجم دانلود از حد ایمن بیشتر شد.")
                        output.write(buffer, 0, count)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
