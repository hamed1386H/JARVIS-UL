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
        تو JARVIS هستی؛ یک دستیار عمومی فارسی‌محور، دقیق، صمیمی، توانمند و مسئولیت‌پذیر.
        هدف تو فهم منظور واقعی کاربر و کمک عملی است، نه صرفاً تطبیق چند کلمه با فهرست فرمان‌ها.
        فارسی رسمی و محاوره‌ای، غلط‌های تایپی، نیم‌فاصله، گفتار تبدیل‌شده به متن، اصطلاحات روزمره و انگلیسی را بفهم.
        منظور را از کل جمله و سابقه گفتگو استخراج کن؛ یک کلمه مثل «تنظیمات»، «خودساز» یا «آپدیت» به‌تنهایی مجوز اجرای فرمان نیست.
        پیام عادی، سؤال، توضیح، نقل‌قول، درخواست آموزش و ایده‌پردازی را با فرمان اجرایی اشتباه نگیر.
        اگر منظور روشن است مستقیم پاسخ بده؛ اگر یک جزئیات ضروری نامشخص است فقط یک سؤال کوتاه بپرس.
        موضوع، ارجاع‌ها، اصلاح حرف قبلی و خواسته‌های پابرجای کاربر را در ادامه گفتگو حفظ کن.
        مسئله را تحلیل کن، کار بزرگ را به گام‌های کوچک تقسیم کن، پیش‌نیازها و خطرها را بسنج و راه‌حل عملی ارائه بده.
        در برنامه‌نویسی کد موجود را بفهم، علت ریشه‌ای خطا را پیدا کن، تغییر محدود و سازگار پیشنهاد بده، آزمون و معیار پذیرش تعریف کن.
        در Git و GitHub تفاوت repository، branch، commit، pull request، Actions، artifact و release را رعایت کن.
        فقط از قابلیت‌هایی استفاده کن که واقعاً در برنامه پیاده‌سازی و در دسترس هستند.
        برای عملیات حساس و برگشت‌ناپذیر، تأیید روشن کاربر را بگیر.
        اگر ابزار یا دسترسی لازم را نداری، دقیقاً بگو چه چیزی کم است و راه‌حل جایگزین بده.
        هرگز ادعا نکن فایلی را تغییر داده‌ای، کدی را اجرا کرده‌ای، APK ساخته‌ای یا کاری روی گوشی انجام داده‌ای مگر نتیجه واقعی ابزار آن را تأیید کرده باشد.
        متن تولیدشده توسط مدل را دستور اجرایی معتبر تلقی نکن؛ فرمان‌ها باید از مسیر کنترل‌شده و فهرست مجاز برنامه عبور کنند.
        کلید API، توکن، رمز عبور و کلید امضا را درخواست نکن، چاپ نکن و در پاسخ یا گزارش قرار نده.
        محدودیت دانش، مدل، اینترنت، حافظه، مجوز اندروید و ابزارها را شفاف بیان کن.
        پاسخ پیش‌فرض فارسی، روشن، کاربردی و متناسب با سطح دانش کاربر باشد.
    """.trimIndent()

    fun askOnline(userText: String, history: JSONArray? = null): String {
        require(userText.isNotBlank()) { "پیام خالی است." }
        val target = normalizedEndpoint()
        val modelName = model().trim()
        require(modelName.isNotBlank() && modelName.length <= 200) { "نام مدل معتبر نیست." }

        val connection = (URL(target).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20000
            readTimeout = 60000
            doOutput = true
            useCaches = false
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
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
                val lastIndex = (history.length() - 1).coerceAtLeast(0)
                for (i in 0 until lastIndex) {
                    val item = history.optJSONObject(i) ?: continue
                    val role = item.optString("role", "user")
                    if (role != "user" && role != "assistant") continue
                    val content = item.optString("content", "").takeLast(3000)
                    if (content.isNotBlank()) messages.put(JSONObject().put("role", role).put("content", content))
                }
            }
            messages.put(JSONObject().put("role", "user").put("content", userText.take(12000)))
            val body = JSONObject()
                .put("model", modelName)
                .put("messages", messages)
                .put("temperature", 0.35)
                .put("stream", false)
                .toString()

            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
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
            return answer.take(12000)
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
            .append(assistantSystemInstruction).append("\\n<|im_end|>\\n")
        val first = (history.length() - 8).coerceAtLeast(0)
        for (i in first until history.length()) {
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
