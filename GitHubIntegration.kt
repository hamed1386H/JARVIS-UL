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
            text = "درخواست تغییر خودکار از JARVIS"
            isAllCaps = false
            setOnClickListener { showAgentRequestDialog(owner.text.toString().trim(), repo.text.toString().trim(), status) }
        })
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
                    // Fine-grained PATs can be restricted from the /user endpoint.
                    // Verify the actual target repository instead of requiring user-profile scope.
                    val repository = api.get("/repos/$selectedOwner/$selectedRepo")
                    val account = repository.optJSONObject("owner")?.optString("login").orEmpty().ifBlank { selectedOwner }
                    "اتصال موفق شد. حساب مالک مخزن: $account\nمخزن: ${repository.optString("full_name", "$selectedOwner/$selectedRepo")}\nشاخه پیش‌فرض: ${repository.optString("default_branch", "نامشخص")}"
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
     * AI-assisted repository editing. JARVIS discovers candidate source files itself,
     * asks the configured online model to select and edit them, then requires explicit
     * user approval before writing any change to main. It never deletes files.
     */
    private fun showAgentRequestDialog(owner: String, repo: String, status: TextView) {
        if (!vault.hasToken()) {
            status.text = "ابتدا توکن GitHub را در همین صفحه ذخیره و اتصال را آزمایش کن."
            return
        }
        val agent = JarvisAgentCore(activity)
        if (!agent.isOnlineConfigured()) {
            status.text = "برای تحلیل و تولید تغییر کد، ابتدا هوش آنلاین را در تنظیمات JARVIS پیکربندی کن."
            return
        }
        val request = EditText(activity).apply {
            hint = "مثلاً: مشکل پخش صدای فارسی را پیدا کن و اصلاح کن"
            minLines = 3
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
        }
        AlertDialog.Builder(activity).setTitle("برنامه‌نویس خودکار JARVIS")
            .setMessage("درخواستت را بنویس. JARVIS خودش فایل‌های مرتبط را پیدا و تحلیل می‌کند. هیچ تغییری بدون تأیید نهایی تو روی main ثبت نمی‌شود.")
            .setView(request)
            .setPositiveButton("تحلیل و آماده‌سازی تغییر", null)
            .setNegativeButton("لغو", null)
            .create().also { dialog ->
                dialog.setOnShowListener {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val task = request.text.toString().trim()
                        if (task.isBlank()) {
                            status.text = "درخواست تغییر را بنویس."
                            return@setOnClickListener
                        }
                        dialog.dismiss()
                        prepareAgentChange(owner, repo, task, status, agent)
                    }
                }
                dialog.show()
            }
    }

    private fun prepareAgentChange(owner: String, repo: String, task: String, status: TextView, agent: JarvisAgentCore) {
        status.text = "JARVIS در حال بررسی ساختار مخزن و پیدا کردن فایل‌های مرتبط است…"
        worker.execute {
            try {
                val api = GitHubApi(vault.read())
                val tree = api.get("/repos/$owner/$repo/git/trees/main?recursive=1")
                    .optJSONArray("tree") ?: throw IOException("فهرست فایل‌های مخزن دریافت نشد.")
                val candidates = (0 until tree.length()).mapNotNull { tree.optJSONObject(it) }
                    .filter { it.optString("type") == "blob" }
                    .map { it.optString("path") }
                    .filter { path ->
                        val lower = path.lowercase()
                        (lower.endsWith(".kt") || lower.endsWith(".java") || lower.endsWith(".xml") ||
                            lower.endsWith(".gradle") || lower.endsWith(".kts") || lower.endsWith(".md")) &&
                            !lower.contains("/build/") && !lower.startsWith("build/")
                    }.take(700)
                if (candidates.isEmpty()) throw IOException("فایل سورس قابل بررسی در مخزن پیدا نشد.")
                val selectionPrompt = """
تو نقش مهندس ارشد اندروید پروژه JARVIS را داری. درخواست کاربر:
$task

فهرست مسیرهای موجود در مخزن:
${candidates.joinToString("\n")}

فقط مسیر فایل‌های واقعاً لازم را انتخاب کن؛ حداکثر 4 فایل. مسیر جدید نساز و فایل ناموجود انتخاب نکن.
فقط JSON معتبر برگردان، بدون Markdown: {"files":["path/one","path/two"]}
""".trimIndent()
                val selection = extractJsonObject(agent.askOnline(selectionPrompt, 24000, 12000))
                val selected = selection.optJSONArray("files") ?: throw IOException("مدل مسیر فایل‌های مرتبط را در قالب معتبر برنگرداند.")
                val allowed = candidates.toSet()
                val paths = (0 until selected.length()).mapNotNull { selected.optString(it).takeIf { p -> p in allowed } }.distinct().take(4)
                if (paths.isEmpty()) throw IOException("هیچ فایل معتبر و مرتبطی برای تغییر انتخاب نشد.")
                val filePayload = JSONArray()
                val original = linkedMapOf<String, JSONObject>()
                var totalChars = 0
                for (path in paths) {
                    val fileJson = api.getContentObject(owner, repo, path)
                    val content = api.decodeContent(fileJson)
                    totalChars += content.length
                    if (totalChars > 28000) throw IOException("حجم فایل‌های انتخاب‌شده برای یک مرحله زیاد است؛ درخواست را محدودتر کن.")
                    original[path] = fileJson
                    filePayload.put(JSONObject().put("path", path).put("content", content))
                }
                val editPrompt = """
تو مهندس ارشد اندروید هستی و باید درخواست را واقعاً در سورس پیاده‌سازی کنی.
درخواست کاربر:
$task

قواعد:
- فقط فایل‌های داده‌شده را تغییر بده؛ مسیر جدید یا فایل حذف‌شده نساز.
- تمام محتوای کامل هر فایل تغییرکرده را برگردان، نه diff و نه توضیح.
- کد Kotlin و Android را با نسخه‌ها و معماری موجود سازگار نگه دار.
- قابلیت‌های نامرتبط را حذف یا بازنویسی نکن.
- اسرار، توکن‌ها، کلید امضا و اطلاعات شخصی را وارد سورس نکن.
- اگر تغییر امن یا قابل انجام نیست، changes را خالی بگذار و علت را در summary بنویس.
- فقط JSON معتبر و بدون Markdown برگردان با این ساختار:
{"summary":"توضیح کوتاه فارسی","changes":[{"path":"مسیر دقیق یکی از فایل‌های ورودی","content":"تمام متن کامل فایل"}]}

فایل‌های فعلی:
$filePayload
""".trimIndent()
                val proposal = extractJsonObject(agent.askOnline(editPrompt, 42000, 48000))
                val changes = proposal.optJSONArray("changes") ?: throw IOException("پیشنهاد تغییر معتبر نیست.")
                val proposed = mutableListOf<Pair<String, String>>()
                for (i in 0 until changes.length()) {
                    val item = changes.optJSONObject(i) ?: continue
                    val path = item.optString("path")
                    val content = item.optString("content")
                    if (path !in original.keys || content.isBlank()) continue
                    proposed.add(path to content)
                }
                if (proposed.isEmpty()) throw IOException(proposal.optString("summary").ifBlank { "مدل تغییر قابل اعمالی پیشنهاد نکرد." })
                activity.runOnUiThread {
                    if (activity.isFinishing) return@runOnUiThread
                    val details = proposed.joinToString("\n") { "• ${it.first}  (${it.second.length} نویسه)" }
                    AlertDialog.Builder(activity).setTitle("بازبینی تغییر پیشنهادی JARVIS")
                        .setMessage("خلاصه: ${proposal.optString("summary")}\n\nفایل‌های تغییرکرده:\n$details\n\nبا تأیید تو، محتوای کامل این فایل‌ها روی شاخه main جایگزین و commit می‌شود. هیچ فایلی حذف نمی‌شود.")
                        .setPositiveButton("تأیید و ثبت روی main") { _, _ ->
                            status.text = "در حال ثبت تغییرهای تأییدشده روی main…"
                            worker.execute {
                                try {
                                    for ((path, content) in proposed) {
                                        api.updateFile(owner, repo, path, content, "JARVIS AI: implement requested change")
                                    }
                                    activity.runOnUiThread { if (!activity.isFinishing) status.text = "تغییرهای تأییدشده با موفقیت روی main ثبت شدند: ${proposed.size} فایل. برای استفاده، نسخه جدید باید Build و نصب شود." }
                                } catch (e: Exception) {
                                    activity.runOnUiThread { if (!activity.isFinishing) status.text = "ثبت تغییر کامل نشد: ${safeMessage(e)}؛ ممکن است بعضی فایل‌ها ثبت شده باشند." }
                                }
                            }
                        }
                        .setNegativeButton("لغو؛ ثبت نکن", null)
                        .show()
                }
            } catch (e: Exception) {
                activity.runOnUiThread { if (!activity.isFinishing) status.text = "آماده‌سازی تغییر خودکار ناموفق بود: ${safeMessage(e)}" }
            }
        }
    }

    private fun extractJsonObject(raw: String): JSONObject {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) throw IOException("پاسخ مدل JSON معتبر ندارد.")
        return try { JSONObject(raw.substring(start, end + 1)) }
        catch (_: Exception) { throw IOException("پاسخ مدل ناقص یا JSON آن نامعتبر است.") }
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

        fun getContentObject(owner: String, repo: String, path: String): JSONObject {
            val encoded = encodePath(path)
            val json = get("/repos/$owner/$repo/contents/$encoded?ref=main")
            if (json.optString("type") != "file") throw IOException("مسیر انتخاب‌شده یک فایل معمولی نیست.")
            return json
        }

        fun decodeContent(json: JSONObject): String {
            val encodedContent = json.optString("content").replace("\n", "")
            return String(Base64.decode(encodedContent, Base64.DEFAULT), Charsets.UTF_8)
        }

        fun getContent(owner: String, repo: String, path: String): String =
            decodeContent(getContentObject(owner, repo, path))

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
