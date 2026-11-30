package com.chtai.assistant

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject
import org.json.JSONArray

/**
 * User-controlled GitHub access for JARVIS.
 * Tokens are encrypted with an Android Keystore AES-GCM key and are never logged.
 * Repository writes always require a separate confirmation in the UI.
 */
class JarvisGitHubSettings(private val activity: Activity) {
    private val prefs = activity.getSharedPreferences("jarvis_github", Context.MODE_PRIVATE)
    private val vault = GitHubTokenVault(activity)
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()

    fun show() {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 12, 28, 8)
        }
        val explanation = TextView(activity).apply {
            text = "اتصال امن به GitHub برای خواندن فایل‌های مخزن و ثبت تغییرات. توکن فقط روی همین گوشی و به‌صورت رمزگذاری‌شده ذخیره می‌شود. برای مخزن JARVIS دسترسی Contents را روی Read and write قرار بده."
            textSize = 14f
        }
        root.addView(explanation)
        val token = EditText(activity).apply {
            hint = if (vault.hasToken()) "توکن ذخیره شده؛ برای جایگزینی، توکن جدید را وارد کن" else "توکن Fine-grained GitHub"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        root.addView(token, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        val owner = EditText(activity).apply {
            setText(prefs.getString("owner", "hamed1386H"))
            hint = "نام صاحب مخزن"
            setSingleLine(true)
        }
        root.addView(owner)
        val repo = EditText(activity).apply {
            setText(prefs.getString("repo", "JARVIS-UL"))
            hint = "نام مخزن"
            setSingleLine(true)
        }
        root.addView(repo)
        val status = TextView(activity).apply {
            text = if (vault.hasToken()) "توکن رمزگذاری‌شده ذخیره شده است؛ برای آزمایش اتصال دکمه زیر را بزن." else "هنوز توکنی ذخیره نشده است."
            textSize = 13f
            setPadding(0, 12, 0, 8)
        }
        root.addView(status)
        root.addView(android.widget.Button(activity).apply {
            text = "پیش‌نمایش و ثبت تغییر در شاخه main"
            isAllCaps = false
            setOnClickListener { showWriteDialog(owner.text.toString().trim(), repo.text.toString().trim(), status) }
        })

        val dialog = AlertDialog.Builder(activity)
            .setTitle("اتصال GitHub به JARVIS")
            .setView(root)
            .setPositiveButton("ذخیره و آزمایش", null)
            .setNeutralButton("خواندن فایل", null)
            .setNegativeButton("بستن", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val newToken = token.text.toString().trim()
                val selectedOwner = owner.text.toString().trim()
                val selectedRepo = repo.text.toString().trim()
                if (selectedOwner.isBlank() || selectedRepo.isBlank()) {
                    status.text = "نام صاحب مخزن و نام مخزن را کامل کن."
                    return@setOnClickListener
                }
                if (newToken.isNotBlank()) {
                    try { vault.save(newToken) } catch (e: Exception) {
                        status.text = "ذخیره امن توکن ناموفق بود: ${safeMessage(e)}"
                        return@setOnClickListener
                    }
                }
                if (!vault.hasToken()) {
                    status.text = "ابتدا یک Fine-grained token وارد کن."
                    return@setOnClickListener
                }
                prefs.edit().putString("owner", selectedOwner).putString("repo", selectedRepo).apply()
                status.text = "در حال آزمایش اتصال به GitHub…"
                runRequest(status) {
                    val api = GitHubApi(vault.read())
                    val user = api.get("/user").optString("login", "کاربر")
                    val repository = api.get("/repos/$selectedOwner/$selectedRepo")
                    "اتصال موفق شد. حساب: $user\nمخزن: ${repository.optString("full_name", "$selectedOwner/$selectedRepo")}\nشاخه پیش‌فرض: ${repository.optString("default_branch", "نامشخص")}"
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val selectedOwner = owner.text.toString().trim()
                val selectedRepo = repo.text.toString().trim()
                if (!vault.hasToken()) {
                    status.text = "ابتدا توکن GitHub را ذخیره و اتصال را آزمایش کن."
                    return@setOnClickListener
                }
                prefs.edit().putString("owner", selectedOwner).putString("repo", selectedRepo).apply()
                openGitHubBrowser(selectedOwner, selectedRepo, status, "")
            }
        }
        dialog.show()
    }

    /**
     * Browse the repository tree on main. Users can open folders and files without typing paths.
     */
    private fun openGitHubBrowser(owner: String, repo: String, status: TextView, path: String) {
        status.text = if (path.isBlank()) "در حال دریافت فهرست فایل‌های مخزن…" else "در حال باز کردن پوشه $path…"
        worker.execute {
            try {
                val entries = GitHubApi(vault.read()).listContents(owner, repo, path)
                val names = mutableListOf<String>()
                val paths = mutableListOf<String>()
                val isDirectory = mutableListOf<Boolean>()
                if (path.isNotBlank()) {
                    names.add("⬅ پوشه بالاتر")
                    paths.add(path.substringBeforeLast('/', ""))
                    isDirectory.add(true)
                }
                val sorted = (0 until entries.length()).mapNotNull { index ->
                    entries.optJSONObject(index)
                }.sortedWith(compareBy<JSONObject> { if (it.optString("type") == "dir") 0 else 1 }
                    .thenBy { it.optString("name").lowercase() })
                for (entry in sorted) {
                    val name = entry.optString("name")
                    val type = entry.optString("type")
                    if (name.isBlank() || (type != "dir" && type != "file")) continue
                    names.add((if (type == "dir") "📁 " else "📄 ") + name)
                    paths.add(entry.optString("path"))
                    isDirectory.add(type == "dir")
                }
                activity.runOnUiThread {
                    if (activity.isFinishing) return@runOnUiThread
                    status.text = "فهرست دریافت شد: ${names.size} مورد"
                    val title = if (path.isBlank()) "مخزن $owner/$repo · شاخه main" else "پوشه: $path"
                    AlertDialog.Builder(activity)
                        .setTitle(title)
                        .setItems(names.toTypedArray()) { _, which ->
                            val selectedPath = paths[which]
                            if (isDirectory[which]) {
                                openGitHubBrowser(owner, repo, status, selectedPath)
                            } else {
                                status.text = "در حال خواندن ${names[which]}…"
                                runRequest(status) {
                                    val content = GitHubApi(vault.read()).getContent(owner, repo, selectedPath)
                                    activity.runOnUiThread {
                                        if (!activity.isFinishing) {
                                            val preview = TextView(activity).apply {
                                                text = content.take(30000)
                                                textSize = 12f
                                                setTextIsSelectable(true)
                                                setPadding(24, 16, 24, 16)
                                            }
                                            val scroll = android.widget.ScrollView(activity).apply { addView(preview) }
                                            AlertDialog.Builder(activity).setTitle(selectedPath)
                                                .setView(scroll).setPositiveButton("بستن", null).show()
                                        }
                                    }
                                    "فایل خوانده شد: $selectedPath"
                                }
                            }
                        }
                        .setNegativeButton("بستن", null)
                        .show()
                }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    if (!activity.isFinishing) status.text = "دریافت فهرست GitHub ناموفق بود: ${safeMessage(e)}"
                }
            }
        }
    }

    private fun showWriteDialog(owner: String, repo: String, status: TextView) {
        if (!vault.hasToken()) {
            status.text = "ابتدا اتصال GitHub را با یک توکن معتبر آزمایش کن."
            return
        }
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 8, 24, 8)
        }
        val path = EditText(activity).apply { hint = "مسیر فایل در مخزن، مثلاً docs/notes.md"; setSingleLine(true) }
        val message = EditText(activity).apply { setText("Update file via JARVIS"); hint = "پیام commit"; setSingleLine(true) }
        val content = EditText(activity).apply {
            hint = "محتوای کامل فایل جدید"
            minLines = 8
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        form.addView(path)
        form.addView(message)
        form.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        AlertDialog.Builder(activity).setTitle("آماده‌سازی تغییر در GitHub")
            .setMessage("محتوای فایل به‌صورت commit روی شاخه main ثبت می‌شود. فایل موجود جایگزین می‌شود؛ فایل جدید نیز ساخته می‌شود.")
            .setView(form)
            .setPositiveButton("بررسی و ادامه") { _, _ ->
                val filePath = path.text.toString().trim()
                val commitMessage = message.text.toString().trim()
                val fileContent = content.text.toString()
                if (filePath.isBlank() || commitMessage.isBlank()) {
                    status.text = "مسیر فایل و پیام commit الزامی است."
                    return@setPositiveButton
                }
                AlertDialog.Builder(activity).setTitle("تأیید نهایی ثبت تغییر")
                    .setMessage("این تغییر مستقیماً روی شاخه main مخزن $owner/$repo ثبت می‌شود.\\n\\nفایل: $filePath\\nپیام: $commitMessage\\n\\nفقط اگر تغییر را بررسی کرده‌ای تأیید کن.")
                    .setPositiveButton("بله، ثبت کن") { _, _ ->
                        status.text = "در حال ثبت commit روی main…"
                        runRequest(status) {
                            GitHubApi(vault.read()).updateFile(owner, repo, filePath, fileContent, commitMessage)
                            "تغییر با موفقیت روی main ثبت شد: $filePath"
                        }
                    }.setNegativeButton("لغو", null).show()
            }.setNegativeButton("لغو", null).show()
    }

    private fun runRequest(status: TextView, work: () -> String) {
        worker.execute {
            try {
                val message = work()
                activity.runOnUiThread { if (!activity.isFinishing) status.text = message }
            } catch (e: Exception) {
                activity.runOnUiThread { if (!activity.isFinishing) status.text = "خطای GitHub: ${safeMessage(e)}" }
            }
        }
    }

    private fun safeMessage(error: Exception): String =
        (error.message ?: "خطای ناشناخته").replace(Regex("(token|authorization)\\s*[:=]?\\s*\\S+", RegexOption.IGNORE_CASE), "اطلاعات محرمانه").take(260)

    private class GitHubApi(private val token: String) {
        private fun request(method: String, path: String, body: JSONObject? = null): JSONObject {
            val connection = (URL("https://api.github.com" + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 15000
                readTimeout = 30000
                useCaches = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", "JARVIS-Android")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            try {
                if (body != null) connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val response = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    val detail = try { JSONObject(response).optString("message") } catch (_: Exception) { "" }
                    throw IOException("GitHub HTTP $code: ${detail.ifBlank { "درخواست رد شد؛ مجوز توکن را بررسی کن." }}")
                }
                return if (response.isBlank()) JSONObject() else JSONObject(response)
            } finally {
                connection.disconnect()
            }
        }

        fun get(path: String): JSONObject = request("GET", path)

        fun listContents(owner: String, repo: String, path: String): JSONArray {
            val encoded = if (path.isBlank()) "" else "/" + encodePath(path)
            val connection = (URL("https://api.github.com/repos/$owner/$repo/contents$encoded?ref=main").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15000
                readTimeout = 30000
                useCaches = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", "JARVIS-Android")
            }
            try {
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val response = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    val detail = try { JSONObject(response).optString("message") } catch (_: Exception) { "" }
                    throw IOException("GitHub HTTP $code: ${detail.ifBlank { "درخواست رد شد؛ دسترسی Contents را بررسی کن." }}")
                }
                return JSONArray(response)
            } finally {
                connection.disconnect()
            }
        }

        fun getContent(owner: String, repo: String, path: String): String {
            val encoded = encodePath(path)
            val json = get("/repos/$owner/$repo/contents/$encoded")
            if (json.optString("type") != "file") throw IOException("مسیر انتخاب‌شده یک فایل معمولی نیست.")
            val encodedContent = json.optString("content").replace("\n", "")
            return String(Base64.decode(encodedContent, Base64.DEFAULT), Charsets.UTF_8)
        }

        fun updateFile(owner: String, repo: String, path: String, content: String, message: String) {
            val encoded = encodePath(path)
            val existing = try { get("/repos/$owner/$repo/contents/$encoded") } catch (e: IOException) {
                if (!e.message.orEmpty().contains("HTTP 404")) throw e
                null
            }
            val payload = JSONObject()
                .put("message", message)
                .put("content", Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                .put("branch", "main")
            if (existing != null) payload.put("sha", existing.optString("sha"))
            request("PUT", "/repos/$owner/$repo/contents/$encoded", payload)
        }

        private fun encodePath(path: String): String = path.split("/")
            .filter { it.isNotBlank() }
            .joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
    }

    private class GitHubTokenVault(context: Context) {
        private val prefs = context.getSharedPreferences("jarvis_github_secure", Context.MODE_PRIVATE)
        private val alias = "jarvis_github_token_aes_v1"

        fun hasToken(): Boolean = !prefs.getString("encrypted_token", null).isNullOrBlank()

        fun save(token: String) {
            require(token.isNotBlank()) { "توکن خالی است." }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
            val packed = cipher.iv + encrypted
            prefs.edit().putString("encrypted_token", Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
        }

        fun read(): String {
            val packed = Base64.decode(prefs.getString("encrypted_token", null)
                ?: throw IllegalStateException("توکنی ذخیره نشده است."), Base64.DEFAULT)
            require(packed.size > 12) { "داده توکن ذخیره‌شده معتبر نیست." }
            val iv = packed.copyOfRange(0, 12)
            val encrypted = packed.copyOfRange(12, packed.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            return String(cipher.doFinal(encrypted), Charsets.UTF_8)
        }

        private fun getOrCreateKey(): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = store.getKey(alias, null) as? SecretKey
            if (existing != null) return existing
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(KeyGenParameterSpec.Builder(
                alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build())
            return generator.generateKey()
        }
    }
}
