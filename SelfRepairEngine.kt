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
    private val baseBranch = "feature/opendroid-dynamic-island-foundation"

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
        val branch = baseBranch
        val encodedBranch = java.net.URLEncoder.encode(branch, "UTF-8")
        val tree = request("GET", "https://api.github.com/repos/$repo/git/trees/$encodedBranch?recursive=1", null)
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

    fun readSource(path: String, ref: String = baseBranch): String {
        require(path.isNotBlank() && !path.startsWith("/") && !path.contains("..")) { "مسیر فایل معتبر نیست." }
        val encoded = path.split("/").joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val result = request("GET", "https://api.github.com/repos/${repository()}/contents/$encoded?ref=$ref", null)
        check(result.optString("encoding") == "base64") { "قالب فایل سورس پشتیبانی نمی‌شود." }
        return String(Base64.decode(result.optString("content").replace("\n", ""), Base64.DEFAULT), Charsets.UTF_8)
    }

    fun createRepairBranch(branch: String): String {
        require(branch.matches(Regex("jarvis-repair-[0-9]{8}-[0-9]{6}"))) { "نام شاخه مجاز نیست." }
        val repo = repository()
        val encodedBase = java.net.URLEncoder.encode(baseBranch, "UTF-8")
        val ref = request("GET", "https://api.github.com/repos/$repo/git/ref/heads/$encodedBase", null)
        val sha = ref.optJSONObject("object")?.optString("sha").orEmpty()
        check(sha.isNotBlank()) { "نسخه پایه مخزن پیدا نشد." }
        request("POST", "https://api.github.com/repos/$repo/git/refs",
            JSONObject().put("ref", "refs/heads/$branch").put("sha", sha))
        return branch
    }

    data class ProposedPatch(val path: String, val summary: String, val content: String)

    /** Automatically selects the most relevant source file; large files are edited through a unique snippet patch. */
    fun proposeRepairAutomatically(task: String, ai: JarvisAgentCore): ProposedPatch {
        require(task.isNotBlank() && task.length <= 3000) { "شرح تغییر باید بین ۱ تا ۳۰۰۰ نویسه باشد." }
        val files = inspectSource().files
        val lower = task.lowercase()
        val preferred = when {
            listOf("صدا", "tts", "گوی", "تلفظ", "میکروفون").any { lower.contains(it) } ->
                listOf("MainActivity.kt", "WakeWordService.kt")
            listOf("جزیره", "شناور", "dynamic island").any { lower.contains(it) } ->
                listOf("DynamicIslandService.kt", "DynamicIslandSettingsActivity.kt", "MainActivity.kt")
            listOf("حافظه", "یادت", "فراموش").any { lower.contains(it) } ->
                listOf("JarvisMemoryStore.kt", "MainActivity.kt")
            listOf("صفحه", "بینایی", "تصویر", "اسکرین").any { lower.contains(it) } ->
                listOf("JarvisScreenVisionService.kt", "JarvisProviderRouter.kt", "MainActivity.kt")
            listOf("موسیقی", "آهنگ", "پخش").any { lower.contains(it) } ->
                listOf("MusicPlaybackService.kt", "MainActivity.kt")
            listOf("بیدارباش", "wake", "گوش به زنگ").any { lower.contains(it) } ->
                listOf("WakeWordService.kt", "MainActivity.kt")
            listOf("ارائه دهنده", "هوش آنلاین", "مدل", "provider", "ai").any { lower.contains(it) } ->
                listOf("JarvisProviderRouter.kt", "JarvisAgentCore.kt", "MainActivity.kt")
            listOf("گیت هاب", "خودترمیم", "github").any { lower.contains(it) } ->
                listOf("SelfRepairEngine.kt", "MainActivity.kt")
            else -> listOf("MainActivity.kt", "FeatureToggleStore.kt")
        }
        val available = files.map { it.path }.toSet()
        val target = preferred.firstOrNull { it in available }
            ?: files.firstOrNull { it.path.endsWith(".kt") && it.size <= 14_000 }?.path
            ?: throw IllegalStateException("هیچ فایل Kotlin قابل بررسی در شاخه فعال پیدا نشد.")
        val size = files.firstOrNull { it.path == target }?.size ?: 0L
        return if (size <= 14_000L) proposeRepair(target, task, ai)
            else proposeRepairSnippet(target, task, ai)
    }

    private fun proposeRepairSnippet(path: String, task: String, ai: JarvisAgentCore): ProposedPatch {
        val original = readSource(path)
        val lower = task.lowercase()
        val hints = when {
            listOf("صدا", "tts", "گوی", "تلفظ").any { lower.contains(it) } ->
                listOf("speak(", "TextToSpeech", "retryTts", "onInit", "showTts")
            listOf("جزیره", "شناور", "dynamic island").any { lower.contains(it) } ->
                listOf("DynamicIsland", "showFeatureToggleCenter", "showJarvisSettings")
            listOf("حافظه", "یادت", "فراموش").any { lower.contains(it) } ->
                listOf("handleMemoryCommand", "showMemoryCenter", "buildMemoryContext")
            listOf("صفحه", "بینایی", "تصویر", "اسکرین").any { lower.contains(it) } ->
                listOf("handleScreenReadCommand", "readCurrentScreen", "requestScreenImageAnalysis")
            listOf("موسیقی", "آهنگ", "پخش").any { lower.contains(it) } ->
                listOf("isMusicControlRequest", "playRandomLocalMusic", "sendMusicControl")
            listOf("بیدارباش", "wake", "گوش به زنگ").any { lower.contains(it) } ->
                listOf("toggleWakeMode", "startWakeServiceNow", "handleWakeDetected")
            listOf("ارائه دهنده", "هوش آنلاین", "مدل", "provider", "ai").any { lower.contains(it) } ->
                listOf("askLocal", "askConfiguredOnline", "showProviderRouterSettings")
            else -> listOf("handleCommand", "showFeatureToggleCenter", "showJarvisSettings")
        }
        val lines = original.lines()
        val hits = lines.indices.filter { index ->
            hints.any { hint -> lines[index].contains(hint, ignoreCase = true) }
        }.sortedBy { index ->
            val line = lines[index]
            when {
                line.contains("fun ") && line.contains("(") -> 0
                line.contains("private fun ") -> 0
                line.contains("override fun ") -> 1
                else -> 2
            }
        }.take(10).sorted()
        val ranges = mutableListOf<IntRange>()
        hits.forEach { index ->
            val start = (index - 10).coerceAtLeast(0)
            val end = (index + 18).coerceAtMost(lines.lastIndex)
            val previous = ranges.lastOrNull()
            if (previous != null && start <= previous.last + 2) {
                ranges[ranges.lastIndex] = previous.first..maxOf(previous.last, end)
            } else ranges.add(start..end)
        }
        if (ranges.isEmpty()) throw IllegalStateException("JARVIS نتوانست بخش مرتبط فایل بزرگ را با اطمینان پیدا کند؛ مسیر یا نام بخش را دقیق‌تر مشخص کن.")
        var context = ranges.joinToString("\n\n/* ... */\n\n") { range ->
            lines.subList(range.first, range.last + 1).joinToString("\n")
        }
        if (context.length > 12_000) context = context.take(12_000)
        val prompt = """
You are JARVIS Self-Repair, a careful Android/Kotlin maintainer.
Task: ${task.take(3000)}
Target file: $path
Repository: ${repository()}
Return ONLY JSON:
{"summary":"Persian explanation","search_text":"an exact unique snippet copied from the supplied source context","replacement_text":"complete replacement for that snippet"}
Rules:
- search_text must be copied byte-for-byte from the source context and must occur exactly once in the full file.
- replacement_text must be a complete Kotlin source fragment replacing only search_text.
- Do not change package declarations, unrelated functions, signing, secrets, CI, or security controls.
- If the change cannot be safely made within this context, return empty search_text and replacement_text and explain why.
Source context:
<source>
$context
</source>
""".trimIndent()
        val fence = Char(96).toString().repeat(3)
        val raw = ai.askOnline(prompt).trim().removePrefix(fence + "json").removePrefix(fence).removeSuffix(fence).trim()
        val json = try { JSONObject(raw) } catch (_: Exception) {
            val start = raw.indexOf('{')
            val end = raw.lastIndexOf('}')
            require(start >= 0 && end > start) { "خروجی اصلاحیه JSON معتبر نیست." }
            JSONObject(raw.substring(start, end + 1))
        }
        val search = json.optString("search_text")
        val replacement = json.optString("replacement_text")
        check(search.isNotBlank() && replacement.isNotBlank()) {
            json.optString("summary").ifBlank { "مدل نتوانست بخش یکتای امنی برای اصلاح پیدا کند." }
        }
        check(search.length <= 6000 && replacement.length <= 12000) { "اندازه قطعه اصلاحی بیش از حد مجاز است." }
        check(original.indexOf(search) >= 0 && original.indexOf(search) == original.lastIndexOf(search)) {
            "قطعه انتخاب‌شده در فایل یکتا نیست؛ هیچ تغییری اعمال نشد."
        }
        val updated = original.replace(search, replacement)
        check(updated.length <= 800_000) { "فایل اصلاح‌شده بیش از حد مجاز است." }
        return ProposedPatch(path, json.optString("summary").take(1000), updated)
    }


    /** Uses the configured online AI to draft a complete replacement for one source file. */
    fun proposeRepair(path: String, task: String, ai: JarvisAgentCore, ref: String = baseBranch): ProposedPatch {
        require(task.isNotBlank() && task.length <= 3000) { "شرح مشکل باید بین ۱ تا ۳۰۰۰ نویسه باشد." }
        require(path.endsWith(".kt") || path.endsWith(".gradle") || path.endsWith(".xml")) {
            "فعلاً فقط فایل‌های Kotlin، Gradle و XML قابل اصلاح‌اند."
        }
        val original = readSource(path, ref)
        check(original.length <= 14000) { "این فایل برای اصلاح یک‌مرحله‌ای بزرگ است؛ فایل کوچک‌تری انتخاب کن." }
        val prompt = """
You are JARVIS Self-Repair, an expert Android/Kotlin engineer.
Task: ${task.take(3000)}
Target file: $path
Repository: ${repository()}
Rules:
- Return ONLY one valid JSON object, no markdown fences.
- Exact schema: {"summary":"short explanation in Persian","file_content":"COMPLETE replacement file content"}
- file_content must be the entire corrected file, not a diff or partial snippet.
- Preserve package, existing behavior, public APIs and unrelated features.
- Do not add dependencies or permissions unless strictly necessary.
- Do not claim tests were run. Do not modify signing, secrets, CI workflow, or security controls.
- If the task cannot safely be solved from this file alone, set file_content to an empty string and explain why in summary.
Current complete source:
<source>
$original
</source>
""".trimIndent()
        val raw = ai.askOnline(prompt)
        val normalized = raw.trim()
            .removePrefix("```json").removePrefix("```")
            .removeSuffix("```").trim()
        val json = try { JSONObject(normalized) } catch (_: Exception) {
            val start = normalized.indexOf('{')
            val end = normalized.lastIndexOf('}')
            require(start >= 0 && end > start) { "هوش مصنوعی خروجی JSON معتبر نداد؛ اصلاحیه ساخته نشد." }
            JSONObject(normalized.substring(start, end + 1))
        }
        val content = json.optString("file_content").trim()
        val summary = json.optString("summary").trim()
        check(content.isNotBlank()) { summary.ifBlank { "مدل نتوانست اصلاح امنی تولید کند." } }
        check(content.length <= 800_000) { "اصلاحیه تولیدشده بیش از حد بزرگ است." }
        check(content.contains("package ") || path.endsWith(".xml") || path.endsWith(".gradle")) {
            "خروجی تولیدشده ساختار فایل Kotlin را ندارد."
        }
        return ProposedPatch(path, summary.take(1000), content)
    }

    fun createPullRequest(branch: String, title: String, body: String): String {
        require(branch.matches(Regex("jarvis-repair-[0-9]{8}-[0-9]{6}"))) { "شاخه تعمیر معتبر نیست." }
        val repo = repository()
        val response = request("POST", "https://api.github.com/repos/$repo/pulls",
            JSONObject().put("title", title.take(200)).put("head", branch)
                .put("base", baseBranch).put("body", body.take(5000)).put("draft", true))
        val url = response.optString("html_url")
        check(url.startsWith("https://github.com/")) { "GitHub آدرس PR معتبر برنگرداند." }
        return url
    }

    fun newRepairBranch(): String {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        return createRepairBranch("jarvis-repair-$stamp")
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

    /**
     * Recreates the complete Android project in a fresh CI workspace from the checked-in
     * source archive, reapplies every maintained source overlay, runs verification and
     * builds a signed update. The private release key remains only in GitHub Actions.
     */
    fun startBuild(branch: String, fullCompletionApproved: Boolean = false) {
        require(fullCompletionApproved) {
            "ساخت APK تا تکمیل همه قابلیت‌ها و تأیید صریح جداگانه کاربر قفل است."
        }
        require(branch.matches(Regex("jarvis-repair-[0-9]{8}-[0-9]{6}")) || branch == baseBranch) {
            "ساخت فقط از شاخه پایه یا شاخه تعمیر JARVIS مجاز است."
        }
        val repo = repository()
        val workflow = request("GET", "https://api.github.com/repos/$repo/actions/workflows/self-build.yml", null)
        val id = workflow.optLong("id", -1L)
        check(id > 0) { "گردش‌کار بازسازی کامل پروژه پیدا نشد." }
        val inputs = JSONObject()
            .put("full_completion_approved", true)
            .put("rebuild_reason", "Explicit user approval after full feature completion")
        request("POST", "https://api.github.com/repos/$repo/actions/workflows/$id/dispatches",
            JSONObject().put("ref", branch).put("inputs", inputs))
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
