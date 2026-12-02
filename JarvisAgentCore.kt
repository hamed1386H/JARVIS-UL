package com.chtai.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * JARVIS assistant orchestration helpers.
 * Online mode is optional and only talks to a user-configured OpenAI-compatible endpoint.
 */
class JarvisAgentCore(context: Context) {
    private val prefs = context.getSharedPreferences("jarvis_agent", Context.MODE_PRIVATE)

    // GroqCloud offers a free developer tier and an OpenAI-compatible Chat Completions API.
    // The user must create and enter their own API key; no secret is bundled in the APK.
    fun endpoint(): String = prefs.getString("endpoint", "https://api.groq.com/openai/v1") ?: "https://api.groq.com/openai/v1"
    fun apiKey(): String = prefs.getString("api_key", "") ?: ""
    fun model(): String = prefs.getString("model", "openai/gpt-oss-20b") ?: "openai/gpt-oss-20b"

    fun saveConfig(endpoint: String, key: String, model: String) {
        prefs.edit()
            .putString("endpoint", endpoint.trim().ifBlank { "https://api.groq.com/openai/v1" })
            .putString("api_key", key.trim())
            .putString("model", model.trim().ifBlank { "openai/gpt-oss-20b" })
            .apply()
    }

    private fun normalizedEndpoint(): String {
        val raw = endpoint().trim().trimEnd('/')
        require(raw.isNotBlank()) { "آدرس API وارد نشده است." }
        val parsed = try { URL(raw) } catch (_: Exception) {
            throw IllegalArgumentException("آدرس API معتبر نیست؛ آدرس کامل HTTPS را وارد کن.")
        }
        require(parsed.protocol.equals("https", true) && !parsed.host.isNullOrBlank()) {
            "آدرس API باید با https:// شروع شود و دامنه معتبر داشته باشد."
        }
        return when {
            raw.endsWith("/chat/completions", true) -> raw
            raw.endsWith("/v1", true) -> "$raw/chat/completions"
            else -> "$raw/v1/chat/completions"
        }
    }

    fun isOnlineConfigured(): Boolean {
        return try {
            normalizedEndpoint()
            apiKey().isNotBlank() && model().isNotBlank() && model().length <= 200
        } catch (_: Exception) {
            false
        }
    }

    private val assistantSystemInstruction = """
        تو JARVIS هستی؛ یک دستیار فارسی‌محور، دقیق، صمیمی و مسئولیت‌پذیر.
        فارسی رسمی و محاوره‌ای، لهجه و گفتار محاوره‌ای، غلط‌های تایپی، نیم‌فاصله، واژه‌های هم‌آوا و متن حاصل از تشخیص گفتار را بفهم. اگر جمله گفتاری آشکارا غلط شنیده یا شکسته‌نویسی شده، با توجه به بافت آن را بی‌صدا اصلاح کن؛ نام اشخاص و مقصدها را حدس نزن.
        منظور کاربر را از کل جمله و تاریخچه مرتبط گفتگو استخراج کن؛ پیام عادی، سؤال، نقل‌قول یا درخواست آموزش را با فرمان اجرایی اشتباه نگیر.
        اگر کاربر به‌روشنی می‌خواهد کاری روی گوشی انجام شود، به‌جای توضیح یا گفتن «انجام شد»، فقط یک شیء JSON معتبر و بدون Markdown با این ساختار برگردان: {"type":"action","command":"فرمان استاندارد فارسی"}. فرمان باید به شکل طبیعی و دقیق با یکی از مسیرهای واقعی handleCommand سازگار باشد؛ مثلاً «برو تو اینستا» را به «اینستاگرام را باز کن»، «چراغو روشن کن» را به «چراغ قوه را روشن کن»، «آهنگ بعدی رو بزن» را به «آهنگ بعدی» و «صدا رو پنجاه درصد کن» را به «صدا را روی 50 درصد تنظیم کن» تبدیل کن.
        فقط وقتی قصد اجرای فرمان روشن است JSON action بده؛ برای پرسش‌هایی مثل «چطور وای‌فای را روشن کنم؟» راهنمایی متنی بده. اگر نام مخاطب، برنامه یا جزئیات ضروری مبهم است، یک سؤال کوتاه بپرس و فرمان نساز. هرگز اطلاعات، نام یا مقصدی را جعل نکن.
        برای فرمان‌هایی که برنامه پشتیبانی نمی‌کند، شفاف بگو که فعلاً پشتیبانی نمی‌شود؛ از تولید JSON دلخواه یا ادعای اجرای ابزار خیالی خودداری کن.
        اگر منظور روشن است مستقیم پاسخ بده؛ اگر یک جزئیات ضروری نامشخص است فقط یک سؤال کوتاه بپرس.
        فرمان‌های چندمرحله‌ای را بدون سقف ثابت تعداد مراحل بفهم؛ حتی اگر بیش از شش مرحله دارند. آن‌ها را به گام‌های شماره‌دار با ترتیب، وابستگی، شرط‌ها و نتیجه مورد انتظار تبدیل کن؛ پس از خطا وضعیت را حفظ کن و فقط گام‌های امن و مجاز را ادامه بده. هرگز ادعا نکن گامی اجرا شده مگر نتیجه واقعی ابزار یا برنامه آن را تأیید کرده باشد.
        در برنامه‌نویسی ابتدا ساختار و کد موجود را در نظر بگیر، علت ریشه‌ای مشکل را توضیح بده و تغییر محدود و سازگار پیشنهاد کن.
        فقط قابلیت‌هایی را عملی‌شده معرفی کن که واقعاً در برنامه پیاده‌سازی شده‌اند.
        هرگز ادعا نکن فایلی را تغییر داده‌ای، کدی را اجرا کرده‌ای، APK ساخته‌ای یا کاری روی گوشی انجام داده‌ای مگر ابزار مربوط نتیجه واقعی را تأیید کرده باشد.
        فرمان‌های پیشنهادی باید از مسیر کنترل‌شده و فهرست مجاز برنامه عبور کنند؛ متن تولیدشده مدل به‌تنهایی مجوز اجرای فرمان نیست.
        برای عملیات حساس و برگشت‌ناپذیر تأیید روشن کاربر را لازم بدان.
        توکن، کلید API، رمز عبور و کلید امضا را درخواست نکن، چاپ نکن و در پاسخ یا گزارش قرار نده.
        محدودیت مدل، اینترنت، مجوزهای اندروید و ابزارها را شفاف بگو.
        پاسخ پیش‌فرض فارسی، روشن، کاربردی و متناسب با سطح دانش کاربر باشد.
    """.trimIndent()

    fun askOnline(userText: String, maxInputChars: Int = 12000, maxOutputChars: Int = 12000, history: JSONArray? = null, connectTimeoutMs: Int = 5000, readTimeoutMs: Int = 18000, onDelta: ((String) -> Unit)? = null): String {
        require(userText.isNotBlank()) { "پیام خالی است." }
        val target = normalizedEndpoint()
        val modelName = model().trim()
        require(modelName.isNotBlank() && modelName.length <= 200) { "نام مدل معتبر نیست." }

        val connection = (URL(target).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = connectTimeoutMs.coerceIn(1000, 20000)
            readTimeout = readTimeoutMs.coerceIn(3000, 60000)
            doOutput = true
            useCaches = false
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", if (onDelta != null) "text/event-stream, application/json" else "application/json")
            setRequestProperty("Connection", "close")
            if (URL(target).host.endsWith(".p.rapidapi.com", ignoreCase = true)) {
                if (apiKey().isNotBlank()) setRequestProperty("X-RapidAPI-Key", apiKey().trim())
                setRequestProperty("X-RapidAPI-Host", URL(target).host)
            } else if (apiKey().isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${apiKey().trim()}")
            }
        }

        try {
            val messages = JSONArray()
                .put(JSONObject().put("role", "system").put("content", assistantSystemInstruction))
            if (history != null) {
                val lastItem = history.optJSONObject(history.length() - 1)
                val historyEnd = if (lastItem?.optString("role") == "user" &&
                    lastItem.optString("content").trim() == userText.trim()) history.length() - 1 else history.length()
                val first = (historyEnd - 4).coerceAtLeast(0)
                for (i in first until historyEnd) {
                    val item = history.optJSONObject(i) ?: continue
                    val role = item.optString("role", "")
                    if (role != "user" && role != "assistant") continue
                    val content = item.optString("content", "").takeLast(700)
                    if (content.isNotBlank()) {
                        messages.put(JSONObject().put("role", role).put("content", content))
                    }
                }
            }
            messages.put(JSONObject().put("role", "user").put("content", userText.take(maxInputChars.coerceIn(1000, 60000))))

            val body = JSONObject()
                .put("model", modelName)
                .put("messages", messages)
                .put("temperature", 0.35)
                .put("max_tokens", 900)
                .put("stream", onDelta != null)
                .toString()

            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val isSse = code in 200..299 && onDelta != null &&
                (connection.contentType ?: "").contains("event-stream", ignoreCase = true)
            if (isSse) {
                // Streaming (SSE): deliver text as it is produced so the UI and the voice can start immediately.
                val full = StringBuilder()
                stream!!.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (!line.startsWith("data:")) continue
                        val payload = line.removePrefix("data:").trim()
                        if (payload == "[DONE]") break
                        if (payload.isEmpty()) continue
                        val piece = try {
                            JSONObject(payload).optJSONArray("choices")?.optJSONObject(0)
                                ?.optJSONObject("delta")?.optString("content", "").orEmpty()
                        } catch (_: Exception) { "" }
                        if (piece.isNotEmpty()) { full.append(piece); onDelta?.invoke(piece) }
                    }
                }
                val streamed = full.toString().trim()
                if (streamed.isBlank()) throw IllegalStateException("پاسخ سرویس آنلاین خالی بود.")
                return streamed.take(maxOutputChars.coerceIn(1000, 60000))
            }
            val response = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()

            if (code !in 200..299) {
                val detail = try {
                    JSONObject(response).optJSONObject("error")?.optString("message")
                        ?.takeIf { it.isNotBlank() }
                } catch (_: Exception) { null }
                val safeDetail = (detail ?: response).replace(Regex("\\s+"), " ").take(280)
                throw IllegalStateException("خطای API ($code)${if (safeDetail.isNotBlank()) ": $safeDetail" else ""}")
            }

            val json = try { JSONObject(response) } catch (_: Exception) {
                throw IllegalStateException("پاسخ API قابل‌خواندن نیست؛ آدرس باید به Chat Completions سازگار باشد.")
            }
            val message = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
            val content = message?.opt("content")
            val answer = when (content) {
                is String -> content.trim()
                is JSONArray -> buildString {
                    for (i in 0 until content.length()) {
                        val part = content.optJSONObject(i)
                        val text = part?.optString("text").orEmpty()
                        if (text.isNotBlank()) append(text)
                    }
                }.trim()
                else -> ""
            }
            if (answer.isBlank()) {
                val apiMessage = json.optJSONObject("error")?.optString("message").orEmpty()
                throw IllegalStateException(apiMessage.ifBlank { "پاسخ سرویس آنلاین خالی بود یا قالب آن پشتیبانی نمی‌شود." }.take(300))
            }
            return answer.take(maxOutputChars.coerceIn(1000, 60000))
        } catch (e: Exception) {
            when (e) {
                is IllegalStateException, is IllegalArgumentException -> throw e
                else -> throw IllegalStateException(
                    when (e) {
                        is java.net.UnknownHostException -> "سرور API پیدا نشد؛ اینترنت یا دامنه را بررسی کن."
                        is java.net.SocketTimeoutException -> "اتصال به API بیش از حد طول کشید؛ دوباره تلاش کن."
                        is javax.net.ssl.SSLException -> "اتصال امن HTTPS برقرار نشد."
                        else -> "ارتباط با API ناموفق بود: ${e.message ?: "خطای شبکه"}"
                    }, e
                )
            }
        } finally {
            connection.disconnect()
        }
    }

    fun buildLocalPrompt(userText: String, history: JSONArray): String {
        val prompt = StringBuilder()
        prompt.append("<|im_start|>system\n/no_think\n")
            .append(assistantSystemInstruction).append("\n<|im_end|>\n")
        // The current user message is appended separately below; do not duplicate it
        // when MainActivity has already stored it in the conversation history.
        val lastItem = history.optJSONObject(history.length() - 1)
        val historyEnd = if (lastItem?.optString("role") == "user" &&
            lastItem.optString("content").trim() == userText.trim()) history.length() - 1 else history.length()
        val first = (historyEnd - 8).coerceAtLeast(0)
        for (i in first until historyEnd) {
            val item = history.optJSONObject(i) ?: continue
            val role = item.optString("role", "user")
            val content = item.optString("content", "").takeLast(900)
            prompt.append("<|im_start|>").append(role).append("\n")
                .append(content).append("<|im_end|>\n")
        }
        prompt.append("<|im_start|>user\n").append(userText.take(4000))
            .append("<|im_end|>\n<|im_start|>assistant\n/no_think\n")
        return prompt.toString()
    }
}
