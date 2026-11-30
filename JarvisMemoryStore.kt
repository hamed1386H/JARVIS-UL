package com.chtai.assistant

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties

/**
 * Four-layer private memory for JARVIS.
 *
 * Working memory is session-scoped. Episodic, semantic, habit and explicitly
 * sensitive memories are persisted as one AES-GCM encrypted payload. The AES key
 * never leaves Android Keystore. No cloud sync is performed by this class.
 */
class JarvisMemoryStore(context: Context) {
    enum class Layer(val key: String, val titleFa: String, val persistent: Boolean) {
        WORKING("working", "حافظه موقت", false),
        EPISODIC("episodic", "خاطرات و رویدادها", true),
        SEMANTIC("semantic", "دانسته‌ها و ترجیحات", true),
        HABITS("habits", "عادت‌ها", true),
        SENSITIVE("sensitive", "اطلاعات حساس رمزنگاری‌شده", true)
    }

    data class Entry(val id: String, val layer: Layer, val text: String, val createdAt: Long)

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("jarvis_memory_v1", Context.MODE_PRIVATE)
    private val working = mutableListOf<Entry>()
    private val lock = Any()
    private val keyAlias = "jarvis_memory_aes_gcm_v1"

    fun remember(text: String, layer: Layer = Layer.SEMANTIC): Entry = synchronized(lock) {
        val clean = text.trim()
        require(clean.isNotBlank()) { "متن حافظه خالی است." }
        require(clean.length <= 4000) { "هر یادداشت حداکثر ۴۰۰۰ نویسه باشد." }
        val entry = Entry(java.util.UUID.randomUUID().toString(), layer, clean, System.currentTimeMillis())
        if (layer == Layer.WORKING) {
            working.add(entry)
            while (working.size > 30) working.removeAt(0)
        } else {
            val all = readPersistent().toMutableList()
            all.add(entry)
            while (all.size > 500) all.removeAt(0)
            writePersistent(all)
        }
        entry
    }

    /**
     * Learn only coarse, allow-listed usage categories. Raw commands, contact names,
     * message text and other personal payloads are deliberately never retained here.
     * A visible habit suggestion is created after three observations.
     */
    fun observeHabit(category: String): Entry? = synchronized(lock) {
        val titles = mapOf(
            "music" to "استفاده مکرر از کنترل موسیقی",
            "app_launch" to "بازکردن مکرر برنامه‌ها با فرمان صوتی",
            "weather" to "بررسی مکرر وضعیت آب‌وهوا",
            "download" to "پیگیری مکرر دانلودها",
            "screen_read" to "استفاده مکرر از خواندن صفحه"
        )
        val title = titles[category] ?: return null
        val all = readPersistent().toMutableList()
        val marker = "__habit_signal__:$category:"
        val old = all.firstOrNull { it.layer == Layer.HABITS && it.text.startsWith(marker) }
        val now = System.currentTimeMillis()
        val withinWindow = old != null && now - old.createdAt <= 14L * 24L * 60L * 60L * 1000L
        val count = if (withinWindow) (old?.text?.substringAfterLast(':')?.toIntOrNull() ?: 0) + 1 else 1
        if (old != null) all.removeAll { it.id == old.id }
        all.add(Entry(old?.id ?: java.util.UUID.randomUUID().toString(), Layer.HABITS,
            marker + count, now))
        val alreadySuggested = all.any {
            it.layer == Layer.HABITS && it.text == "الگوی تکراری شناسایی شد: $title"
        }
        var suggestion: Entry? = null
        if (count >= 3 && !alreadySuggested) {
            suggestion = Entry(java.util.UUID.randomUUID().toString(), Layer.HABITS,
                "الگوی تکراری شناسایی شد: $title", System.currentTimeMillis())
            all.add(suggestion)
        }
        while (all.size > 500) all.removeAt(0)
        writePersistent(all)
        suggestion
    }

    fun recall(query: String = "", limit: Int = 30): List<Entry> = synchronized(lock) {
        val q = query.trim().lowercase()
        (working.toList() + readPersistent())
            .asReversed()
            .filterNot { it.text.startsWith("__habit_signal__:") }
            .filter { q.isBlank() || it.text.lowercase().contains(q) }
            .take(limit.coerceIn(1, 100))
    }

    fun forget(id: String): Boolean = synchronized(lock) {
        val workingRemoved = working.removeAll { it.id == id }
        val all = readPersistent().toMutableList()
        val before = all.size
        all.removeAll { it.id == id }
        if (all.size != before) writePersistent(all)
        workingRemoved || all.size != before
    }

    fun clearAll() = synchronized(lock) {
        working.clear()
        prefs.edit().remove(KEY_DATA).commit()
    }

    fun counts(): Map<Layer, Int> = synchronized(lock) {
        val all = working.toList() + readPersistent()
        Layer.values().associateWith { layer ->
            all.count { it.layer == layer && !it.text.startsWith("__habit_signal__:") }
        }
    }

    private fun readPersistent(): List<Entry> {
        val encoded = prefs.getString(KEY_DATA, "").orEmpty()
        if (encoded.isBlank()) return emptyList()
        val plain = decrypt(encoded)
        val array = JSONArray(plain)
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val layer = Layer.values().firstOrNull { it.key == item.optString("layer") } ?: continue
                if (layer == Layer.WORKING) continue
                add(Entry(
                    item.optString("id"),
                    layer,
                    item.optString("text"),
                    item.optLong("createdAt")
                ))
            }
        }
    }

    private fun writePersistent(entries: List<Entry>) {
        val array = JSONArray()
        entries.filter { it.layer.persistent }.forEach { entry ->
            array.put(JSONObject()
                .put("id", entry.id)
                .put("layer", entry.layer.key)
                .put("text", entry.text)
                .put("createdAt", entry.createdAt))
        }
        val encrypted = encrypt(array.toString())
        check(prefs.edit().putString(KEY_DATA, encrypted).commit()) {
            "ذخیره امن حافظه JARVIS انجام نشد."
        }
    }

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build())
        return generator.generateKey()
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val payload = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String {
        val payload = Base64.decode(value, Base64.NO_WRAP)
        require(payload.size > 12) { "داده رمزنگاری‌شده حافظه معتبر نیست." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, payload.copyOfRange(0, 12)))
        return String(cipher.doFinal(payload.copyOfRange(12, payload.size)), Charsets.UTF_8)
    }

    companion object { private const val KEY_DATA = "encrypted_memory_payload" }
}
