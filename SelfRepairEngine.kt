package com.chtai.assistant

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Controlled self-development bridge.
 * GitHub credentials are encrypted with an Android Keystore AES-GCM key.
 * Changes are restricted to a dedicated branch; release signing secrets never enter the app.
 */
class SelfRepairEngine(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("jarvis_self_repair", Context.MODE_PRIVATE)
    private val alias = "jarvis_self_repair_token_v1"

    data class SourceFile(val path: String, val size: Long)
    data class RepositorySnapshot(val branch: String, val files: List<SourceFile>)

    fun repository(): String = prefs.getString("repository", "hamed1386H/JARVIS-UL").orEmpty()

    fun saveConfiguration(repository: String, token: String) {
        val normalized = repository.trim().removePrefix("https://github.com/").trimEnd('/')
        require(normalized.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) {
            "نام مخزن باید به شکل owner/repository باشد."
        }
        prefs.edit().putString("repository", normalized).apply()
        if (token.isNotBlank()) prefs.edit().putString("token", encrypt(token.trim())).apply()
    }

    fun isConfigured(): Boolean = repository().contains("/") && runCatching { decrypt(prefs.getString("token", "").orEmpty()) }.getOrNull().orEmpty().isNotBlank()

    fun inspectSource(): RepositorySnapshot {
        val repo = repository()
        val branch = request("GET", "https://api.github.com/repos/$repo", null)
            .optString("default_branch", "main")
        val tree = request("GET", "https://api.github.com/repos/$repo/git/trees/$branch?recursive=1", null)
        check(!tree.optBoolean("truncated", false)) { "فهرست سورس ناقص برگشت؛ بررسی کامل انجام نشد." }
        val entries = tree.optJSONArray("tree") ?: JSONArray()
        val files = mutableListOf<SourceFile>()
        for (i in 0 until entries.length()) {
            val item = entries.optJSONObject(i) ?: continue
            val path = item.optString("path")
            if (item.optString("type") == "blob" &&
                (path.endsWith(".kt") || path.endsWith(".gradle") || path.endsWith(".yml") ||
                 path.endsWith(".xml") || path.endsWith(".cpp")) &&
                !path.contains("/build/") && !path.contains("/.gradle/")) {
                files.add(SourceFile(path, item.optLong("size", 0L)))
            }
        }
        return RepositorySnapshot(branch, files)
    }

    fun readSource(path: String, ref: String = "main"): String {
        require(path.isNotBlank() && !path.startsWith("/") && !path.contains("..")) { "مسیر فایل معتبر نیست." }
        val encoded = path.split("/").joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val result = request("GET", "https://api.github.com/repos/${repository()}/contents/$encoded?ref=$ref", null)
        check(result.optString("encoding") == "base64") { "قالب فایل سورس پشتیبانی نمی‌شود." }
        return String(Base64.decode(result.optString("content").replace("\n", ""), Base64.DEFAULT), Charsets.UTF_8)
    }

    fun createRepairBranch(branch: String): String {
        require(branch.matches(Regex("jarvis-repair-[0-9]{8}-[0-9]{6}"))) { "نام شاخه مجاز نیست." }
        val repo = repository()
        val base = request("GET", "https://api.github.com/repos/$repo", null).optString("default_branch", "main")
        val ref = request("GET", "https://api.github.com/repos/$repo/git/ref/heads/$base", null)
        val sha = ref.optJSONObject("object")?.optString("sha").orEmpty()
        check(sha.isNotBlank()) { "نسخه پایه مخزن پیدا نشد." }
        request("POST", "https://api.github.com/repos/$repo/git/refs",
            JSONObject().put("ref", "refs/heads/$branch").put("sha", sha))
        return branch
    }

    /** Writes only to a non-protected repair branch. Call only after explicit user approval. */
    fun writeApprovedFile(branch: String, path: String, content: String, message: String) {
        require(branch.startsWith("jarvis-repair-")) { "فقط شاخه تعمیر مجاز است." }
        require(path.isNotBlank() && !path.startsWith("/") && !path.contains("..")) { "مسیر فایل معتبر نیست." }
        require(content.length <= 800_000) { "حجم اصلاحیه بیش از حد مجاز است." }
        val repo = repository()
        val encoded = path.split("/").joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val url = "https://api.github.com/repos/$repo/contents/$encoded"
        val current = runCatching { request("GET", "$url?ref=$branch", null) }.getOrNull()
        val body = JSONObject()
            .put("message", message.take(120))
            .put("content", Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
            .put("branch", branch)
        current?.optString("sha")?.takeIf { it.isNotBlank() }?.let { body.put("sha", it) }
        request("PUT", url, body)
    }

    /** Starts the existing protected APK workflow; signing secrets stay in GitHub Actions. */
    fun startBuild(branch: String) {
        require(branch.startsWith("jarvis-repair-")) { "ساخت فقط از شاخه تعمیر مجاز است." }
        val repo = repository()
        val workflow = request("GET", "https://api.github.com/repos/$repo/actions/workflows/build.yml", null)
        val id = workflow.optLong("id", -1L)
        check(id > 0) { "گردش‌کار ساخت APK پیدا نشد." }
        request("POST", "https://api.github.com/repos/$repo/actions/workflows/$id/dispatches",
            JSONObject().put("ref", branch))
    }

    private fun request(method: String, url: String, body: JSONObject?): JSONObject {
        val token = decrypt(prefs.getString("token", "").orEmpty())
        check(token.isNotBlank()) { "ابتدا دسترسی GitHub را در تنظیمات خودترمیم ذخیره کن." }
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15000
            readTimeout = 30000
            doInput = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val text = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val detail = runCatching { JSONObject(text).optString("message") }.getOrNull().orEmpty()
                throw IllegalStateException("GitHub ($code): ${detail.ifBlank { "درخواست ناموفق بود" }.take(220)}")
            }
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            connection.disconnect()
        }
    }

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build())
        return generator.generateKey()
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String {
        if (value.isBlank()) return ""
        val all = Base64.decode(value, Base64.DEFAULT)
        require(all.size > 12) { "اطلاعات دسترسی ذخیره‌شده معتبر نیست." }
        val iv = all.copyOfRange(0, 12)
        val data = all.copyOfRange(12, all.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(data), Charsets.UTF_8)
    }
}
