package com.chtai.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Multi-provider AI router. Credentials are encrypted by JarvisSecretStore. */
class JarvisProviderRouter(context: Context) {
    enum class Protocol { OPENAI, ANTHROPIC, GEMINI, COHERE, OLLAMA }
    data class Provider(val id: String, val title: String, val defaultEndpoint: String,
        val defaultModel: String, val protocol: Protocol, val needsKey: Boolean)

    val providers = listOf(
        Provider("openai", "OpenAI", "https://api.openai.com/v1", "gpt-4o-mini", Protocol.OPENAI, true),
        Provider("claude", "Anthropic Claude", "https://api.anthropic.com/v1", "claude-3-5-haiku-latest", Protocol.ANTHROPIC, true),
        Provider("gemini", "Google Gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.0-flash", Protocol.GEMINI, true),
        Provider("groq", "Groq", "https://api.groq.com/openai/v1", "openai/gpt-oss-20b", Protocol.OPENAI, true),
        Provider("deepseek", "DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat", Protocol.OPENAI, true),
        Provider("mistral", "Mistral", "https://api.mistral.ai/v1", "mistral-small-latest", Protocol.OPENAI, true),
        Provider("openrouter", "OpenRouter", "https://openrouter.ai/api/v1", "openai/gpt-4o-mini", Protocol.OPENAI, true),
        Provider("together", "Together AI", "https://api.together.xyz/v1", "meta-llama/Llama-3.3-70B-Instruct-Turbo", Protocol.OPENAI, true),
        Provider("cohere", "Cohere", "https://api.cohere.com/v2", "command-r7b-12-2024", Protocol.COHERE, true),
        Provider("github_copilot", "GitHub Copilot", "https://api.githubcopilot.com", "gpt-4o", Protocol.OPENAI, true),
        Provider("opencode_go", "OpenCode Go", "", "", Protocol.OPENAI, true),
        Provider("ollama", "Ollama محلی", "http://localhost:11434", "moondream:1.8b", Protocol.OLLAMA, false),
        Provider("custom", "سرویس سفارشی", "", "", Protocol.OPENAI, true)
    )

    private val prefs = context.applicationContext.getSharedPreferences("jarvis_provider_router_v1", Context.MODE_PRIVATE)
    private val secrets = JarvisSecretStore(context)

    fun isEnabled(id: String): Boolean = prefs.getBoolean("enabled." + id, false)
    fun endpoint(id: String): String = prefs.getString("endpoint." + id, provider(id).defaultEndpoint).orEmpty()
    fun model(id: String): String = prefs.getString("model." + id, provider(id).defaultModel).orEmpty()
    fun apiKey(id: String): String = secrets.get("provider." + id + ".api_key")

    fun configure(id: String, enabled: Boolean, endpoint: String, model: String, key: String) {
        val p = provider(id)
        val cleanEndpoint = endpoint.trim().trimEnd('/')
        if (enabled) {
            val parsed = URL(cleanEndpoint)
            val localOllamaHttp = p.protocol == Protocol.OLLAMA &&
                parsed.protocol.equals("http", true) && parsed.host.equals("localhost", true)
            require(parsed.protocol.equals("https", true) || localOllamaHttp) {
                "برای امنیت، آدرس سرویس باید HTTPS باشد؛ فقط Ollama روی localhost می‌تواند HTTP باشد."
            }
            require(model.isNotBlank() && model.length <= 200) { "نام مدل معتبر نیست." }
            if (p.needsKey) require(key.isNotBlank()) { "کلید این سرویس وارد نشده است." }
        }
        prefs.edit().putBoolean("enabled." + id, enabled)
            .putString("endpoint." + id, cleanEndpoint)
            .putString("model." + id, model.trim()).apply()
        secrets.put("provider." + id + ".api_key", key.trim())
    }

    fun priority(): List<String> {
        val saved = prefs.getString("priority", "").orEmpty().split(",")
            .filter { id -> providers.any { it.id == id } }
        return (saved + providers.map { it.id }).distinct()
    }

    fun setPriority(ids: List<String>) {
        require(ids.all { id -> providers.any { it.id == id } })
        prefs.edit().putString("priority", ids.distinct().joinToString(",")).apply()
    }

    private fun isConfigured(p: Provider): Boolean =
        isEnabled(p.id) && endpoint(p.id).isNotBlank() && model(p.id).isNotBlank() &&
            (!p.needsKey || apiKey(p.id).isNotBlank())

    fun configuredCount(): Int = providers.count { isConfigured(it) }
    fun configuredRemoteCount(): Int = providers.count { it.id != "ollama" && isConfigured(it) }
    fun isOllamaConfigured(): Boolean = isConfigured(provider("ollama"))

    fun askOllama(userText: String): String {
        require(isOllamaConfigured()) { "اتصال Ollama محلی فعال و پیکربندی نشده است." }
        return request(provider("ollama"), userText)
    }

    fun ask(userText: String, allowFallback: Boolean = true): String {
        require(userText.isNotBlank()) { "پیام خالی است." }
        val candidates = priority().map { provider(it) }.filter { p ->
            p.id != "ollama" && isConfigured(p)
        }
        if (candidates.isEmpty()) throw IllegalStateException("هیچ سرویس ابری فعال و پیکربندی‌شده‌ای وجود ندارد.")
        val failures = mutableListOf<String>()
        for (p in candidates.take(if (allowFallback) providers.size else 1)) {
            try { return request(p, userText) }
            catch (e: Exception) { failures.add(p.title + ": " + (e.message ?: "خطای نامشخص").take(150)) }
        }
        throw IllegalStateException("تمام سرویس‌های فعال ناموفق بودند:\n" + failures.joinToString("\n"))
    }


    /** Sends an ephemeral screenshot only to a user-configured vision-capable provider. */
    fun analyzeImage(prompt: String, imageBase64: String, allowFallback: Boolean = true): String {
        require(prompt.isNotBlank() && imageBase64.isNotBlank()) { "متن یا تصویر برای تحلیل موجود نیست." }
        require(imageBase64.length <= 2_100_000) { "تصویر برای ارسال بیش از حد بزرگ است." }
        val visionIds = setOf("openai", "claude", "gemini", "mistral", "openrouter", "together", "ollama", "custom")
        val candidates = priority().map { provider(it) }.filter { p ->
            p.id in visionIds && isConfigured(p)
        }
        if (candidates.isEmpty()) throw IllegalStateException("هیچ سرویس بینایی فعال نیست؛ Gemini، Claude، OpenAI یا یک مدل Ollama بینایی‌دار را پیکربندی کن.")
        val failures = mutableListOf<String>()
        for (p in candidates.take(if (allowFallback) providers.size else 1)) {
            try { return requestImage(p, prompt, imageBase64) }
            catch (e: Exception) { failures.add(p.title + ": " + (e.message ?: "خطای نامشخص").take(120)) }
        }
        throw IllegalStateException("تحلیل تصویر با سرویس‌های فعال ناموفق بود:\n" + failures.joinToString("\n"))
    }

    private fun requestImage(p: Provider, prompt: String, imageBase64: String): String {
        val base = endpoint(p.id).trimEnd('/')
        val key = apiKey(p.id)
        val url = when (p.protocol) {
            Protocol.OPENAI -> if (base.endsWith("/chat/completions")) base else base + "/chat/completions"
            Protocol.ANTHROPIC -> if (base.endsWith("/messages")) base else base + "/messages"
            Protocol.GEMINI -> base + "/models/" + model(p.id) + ":generateContent?key=" + URLEncoder.encode(key, "UTF-8")
            Protocol.OLLAMA -> if (base.endsWith("/api/chat")) base else base + "/api/chat"
            Protocol.COHERE -> throw IllegalStateException("این اتصال فعلاً ورودی تصویر را پشتیبانی نمی‌کند.")
        }
        val systemPrompt = "You are JARVIS, a careful screen understanding assistant. Describe only what is visible. Do not infer hidden or sensitive details. Reply in Persian."
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 8000; readTimeout = 30000
            doOutput = true; useCaches = false
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            if (key.isNotBlank()) when (p.protocol) {
                Protocol.ANTHROPIC -> { setRequestProperty("x-api-key", key); setRequestProperty("anthropic-version", "2023-06-01") }
                Protocol.GEMINI -> Unit
                else -> setRequestProperty("Authorization", "Bearer " + key)
            }
            if (p.id == "github_copilot") {
                setRequestProperty("editor-version", "vscode/1.95.0")
                setRequestProperty("editor-plugin-version", "copilot-chat/0.22.0")
                setRequestProperty("copilot-integration-id", "vscode-chat")
                setRequestProperty("user-agent", "GitHubCopilotChat/0.22.0")
            }
        }
        try {
            val body = when (p.protocol) {
                Protocol.OPENAI -> JSONObject().put("model", model(p.id))
                    .put("messages", JSONArray()
                        .put(JSONObject().put("role", "system").put("content", systemPrompt))
                        .put(JSONObject().put("role", "user").put("content", JSONArray()
                            .put(JSONObject().put("type", "text").put("text", prompt.take(3000)))
                            .put(JSONObject().put("type", "image_url").put("image_url",
                                JSONObject().put("url", "data:image/jpeg;base64," + imageBase64)))))
                    .put("max_tokens", 1000).toString()
                Protocol.ANTHROPIC -> JSONObject().put("model", model(p.id)).put("max_tokens", 1000)
                    .put("system", systemPrompt)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", JSONArray()
                        .put(JSONObject().put("type", "text").put("text", prompt.take(3000)))
                        .put(JSONObject().put("type", "image").put("source", JSONObject()
                            .put("type", "base64").put("media_type", "image/jpeg").put("data", imageBase64))))).toString()
                Protocol.GEMINI -> JSONObject()
                    .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
                    .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray()
                        .put(JSONObject().put("text", prompt.take(3000)))
                        .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", imageBase64)))))).toString()
                Protocol.OLLAMA -> JSONObject().put("model", model(p.id))
                    .put("messages", JSONArray()
                        .put(JSONObject().put("role", "system").put("content", systemPrompt))
                        .put(JSONObject().put("role", "user").put("content", prompt.take(3000)).put("images", JSONArray().put(imageBase64))))
                    .put("stream", false).toString()
                Protocol.COHERE -> throw IllegalStateException("Unsupported image protocol")
            }
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IllegalStateException("HTTP " + code + ": " + raw.take(200))
            val json = JSONObject(raw)
            val answer = when (p.protocol) {
                Protocol.OPENAI -> json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content").orEmpty()
                Protocol.ANTHROPIC -> json.optJSONArray("content")?.optJSONObject(0)?.optString("text").orEmpty()
                Protocol.GEMINI -> json.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")
                    ?.optJSONArray("parts")?.optJSONObject(0)?.optString("text").orEmpty()
                Protocol.OLLAMA -> json.optJSONObject("message")?.optString("content").orEmpty()
                Protocol.COHERE -> ""
            }.trim()
            if (answer.isBlank()) throw IllegalStateException("پاسخ تحلیل تصویر خالی بود.")
            return answer.take(8000)
        } finally { connection.disconnect() }
    }

    private fun request(p: Provider, prompt: String): String {
        val base = endpoint(p.id).trimEnd('/')
        val key = apiKey(p.id)
        val url = when (p.protocol) {
            Protocol.OPENAI -> if (base.endsWith("/chat/completions")) base else base + "/chat/completions"
            Protocol.ANTHROPIC -> if (base.endsWith("/messages")) base else base + "/messages"
            Protocol.GEMINI -> base + "/models/" + model(p.id) + ":generateContent?key=" + URLEncoder.encode(key, "UTF-8")
            Protocol.COHERE -> if (base.endsWith("/chat")) base else base + "/chat"
            Protocol.OLLAMA -> if (base.endsWith("/api/chat")) base else base + "/api/chat"
        }
        val systemPrompt = "You are JARVIS, a Persian-first Android assistant. Reply in Persian unless requested otherwise. Never claim an action happened unless the app confirms it. For multi-step supported phone actions, return JSON only: {\"type\":\"plan\",\"steps\":[{\"command\":\"...\"}]}; max 8 steps. For normal questions, answer naturally."
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 8000; readTimeout = 20000
            doOutput = true; useCaches = false
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            if (key.isNotBlank()) when (p.protocol) {
                Protocol.ANTHROPIC -> { setRequestProperty("x-api-key", key); setRequestProperty("anthropic-version", "2023-06-01") }
                Protocol.GEMINI -> Unit
                else -> setRequestProperty("Authorization", "Bearer " + key)
            }
            if (p.id == "github_copilot") {
                setRequestProperty("editor-version", "vscode/1.95.0")
                setRequestProperty("editor-plugin-version", "copilot-chat/0.22.0")
                setRequestProperty("copilot-integration-id", "vscode-chat")
                setRequestProperty("user-agent", "GitHubCopilotChat/0.22.0")
            }
        }
        try {
            val body = when (p.protocol) {
                Protocol.OPENAI -> JSONObject().put("model", model(p.id))
                    .put("messages", JSONArray()
                        .put(JSONObject().put("role", "system").put("content", systemPrompt))
                        .put(JSONObject().put("role", "user").put("content", prompt.take(12000))))
                    .put("temperature", 0.35).put("stream", false).toString()
                Protocol.ANTHROPIC -> JSONObject().put("model", model(p.id)).put("max_tokens", 1200)
                    .put("system", systemPrompt)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt.take(12000)))).toString()
                Protocol.GEMINI -> JSONObject()
                    .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
                    .put("contents", JSONArray().put(JSONObject().put("parts",
                    JSONArray().put(JSONObject().put("text", prompt.take(12000)))))).toString()
                Protocol.COHERE -> JSONObject().put("model", model(p.id))
                    .put("messages", JSONArray()
                        .put(JSONObject().put("role", "system").put("content", systemPrompt))
                        .put(JSONObject().put("role", "user").put("content", prompt.take(12000)))).toString()
                Protocol.OLLAMA -> JSONObject().put("model", model(p.id))
                    .put("messages", JSONArray()
                        .put(JSONObject().put("role", "system").put("content", systemPrompt))
                        .put(JSONObject().put("role", "user").put("content", prompt.take(12000))))
                    .put("stream", false).toString()
            }
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IllegalStateException("HTTP " + code + ": " + raw.take(220))
            val json = JSONObject(raw)
            val answer = when (p.protocol) {
                Protocol.OPENAI -> json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content").orEmpty()
                Protocol.ANTHROPIC -> json.optJSONArray("content")?.optJSONObject(0)?.optString("text").orEmpty()
                Protocol.GEMINI -> json.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")
                    ?.optJSONArray("parts")?.optJSONObject(0)?.optString("text").orEmpty()
                Protocol.COHERE -> json.optJSONObject("message")?.optJSONArray("content")
                    ?.optJSONObject(0)?.optString("text").orEmpty()
                Protocol.OLLAMA -> json.optJSONObject("message")?.optString("content").orEmpty()
            }.trim()
            if (answer.isBlank()) throw IllegalStateException("پاسخ خالی یا قالب پاسخ ناشناخته بود.")
            return answer.take(12000)
        } finally { connection.disconnect() }
    }

    private fun provider(id: String): Provider = providers.firstOrNull { it.id == id }
        ?: throw IllegalArgumentException("ارائه‌دهنده ناشناخته است: " + id)
}
