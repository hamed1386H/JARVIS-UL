package com.chtai.assistant

import android.content.Context
import android.content.SharedPreferences

/**
 * Central registry for independently controlled JARVIS modules.
 *
 * A persisted preference is not proof that a feature is operational. Callers must
 * also check runtime readiness and required Android permissions before showing ON.
 * Features marked not implemented remain locked OFF until their implementation lands.
 */
class FeatureToggleStore(context: Context) {
    enum class Feature(
        val key: String,
        val titleFa: String,
        val implemented: Boolean,
        val defaultEnabled: Boolean = false
    ) {
        LOCAL_AI("feature_local_ai", "هوش محلی", true, true),
        ONLINE_AI("feature_online_ai", "هوش آنلاین", true),
        WAKE_WORD("feature_wake_word", "کلمه بیدارباش", true),
        LIVE_MODE("feature_live_mode", "حالت مکالمه زنده", true, true),
        VOICE_INPUT("feature_voice_input", "ورودی صوتی", true, true),
        VOICE_OUTPUT("feature_voice_output", "خروجی صوتی", true, true),
        MUSIC_CONTROL("feature_music_control", "کنترل موسیقی", true, true),
        DOWNLOAD_STATUS("feature_download_status", "وضعیت دانلود", true),
        DYNAMIC_ISLAND("feature_dynamic_island", "Dynamic Island", true),
        DYNAMIC_OVERLAY("feature_dynamic_overlay", "نمایش جزیره روی برنامه‌ها", true),
        DYNAMIC_BOOT("feature_dynamic_boot", "بازیابی جزیره پس از راه‌اندازی", true),
        SCREEN_VISION("feature_screen_vision", "بینایی و درک صفحه", true, true),
        READ_REMEMBER("feature_read_remember", "Read & Remember", true),
        MEMORY_WORKING("feature_memory_working", "حافظه موقت", true, true),
        MEMORY_LONG_TERM("feature_memory_long_term", "حافظه بلندمدت", true, true),
        MEMORY_HABITS("feature_memory_habits", "یادگیری عادت‌ها", true),
        MEMORY_SENSITIVE("feature_memory_sensitive", "حافظه حساس رمزنگاری‌شده", true),
        PROVIDER_FALLBACK("feature_provider_fallback", "تعویض خودکار سرویس هوش مصنوعی", true),
        LITERT_LM("feature_litert_lm", "مدل آفلاین LiteRT-LM", false),
        OLLAMA("feature_ollama", "اتصال محلی Ollama", false),
        MULTI_STEP_AGENT("feature_multi_step_agent", "اجرای دستورات چندمرحله‌ای", true, true),
        ROUTINE_AUTOMATION("feature_routine_automation", "روتین‌ها و خودکارسازی", false),
        GITHUB_AGENT("feature_github_agent", "عامل GitHub", true),
        SELF_REPAIR("feature_self_repair", "خودترمیم و خودارتقایی", true),
        DIAGNOSTICS("feature_diagnostics", "گزارش سلامت و عیب‌یابی", true, true)
    }

    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences("jarvis_feature_toggles", Context.MODE_PRIVATE)

    fun isImplemented(feature: Feature): Boolean = feature.implemented

    fun isEnabled(feature: Feature): Boolean {
        if (!feature.implemented) return false
        return preferences.getBoolean(feature.key, feature.defaultEnabled)
    }

    @Synchronized
    fun setEnabled(feature: Feature, enabled: Boolean) {
        require(feature.implemented) { "${feature.titleFa}: این قابلیت هنوز پیاده‌سازی نشده است." }
        check(preferences.edit().putBoolean(feature.key, enabled).commit()) {
            "ذخیره وضعیت ${feature.titleFa} ناموفق بود."
        }
    }

    fun all(): List<Feature> = Feature.values().toList()
}
