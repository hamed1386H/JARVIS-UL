package com.chtai.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Small persistent, user-confirmed command queue. It never executes a step by itself. */
class JarvisTaskPlanner(context: Context) {
    data class PlanStep(val command: String)
    private val prefs = context.applicationContext.getSharedPreferences("jarvis_task_planner_v1", Context.MODE_PRIVATE)
    private val secrets = JarvisSecretStore(context)

    @Synchronized fun prepare(commands: List<String>) {
        require(commands.size in 1..8) { "برنامه باید بین ۱ تا ۸ مرحله داشته باشد." }
        val clean = commands.map { it.trim() }
        require(clean.all { it.isNotBlank() && it.length <= 160 }) { "یکی از مراحل برنامه معتبر نیست." }
        val array = JSONArray()
        clean.forEach { array.put(it) }
        secrets.put("active_task_plan", array.toString())
        check(prefs.edit().remove("steps").putInt("index", 0)
            .putBoolean("active", true).putBoolean("paused", false).commit())
    }

    @Synchronized fun current(): PlanStep? {
        if (!prefs.getBoolean("active", false) || prefs.getBoolean("paused", false)) return null
        val steps = readSteps()
        val index = prefs.getInt("index", 0)
        return steps.getOrNull(index)?.let { PlanStep(it) }
    }

    @Synchronized fun next(): PlanStep? {
        val steps = readSteps()
        val index = prefs.getInt("index", 0) + 1
        if (index >= steps.size) {
            cancel()
            return null
        }
        prefs.edit().putInt("index", index).apply()
        return current()
    }

    @Synchronized fun pause() {
        if (prefs.getBoolean("active", false)) prefs.edit().putBoolean("paused", true).apply()
    }

    @Synchronized fun resume(): PlanStep? {
        if (prefs.getBoolean("active", false)) prefs.edit().putBoolean("paused", false).apply()
        return current()
    }

    @Synchronized fun cancel() {
        secrets.remove("active_task_plan")
        prefs.edit().remove("steps").remove("index").putBoolean("active", false)
            .putBoolean("paused", false).commit()
    }

    fun isActive(): Boolean = prefs.getBoolean("active", false)
    fun isPaused(): Boolean = prefs.getBoolean("paused", false)
    fun totalSteps(): Int = readSteps().size
    fun currentIndex(): Int = prefs.getInt("index", 0)

    private fun readSteps(): List<String> {
        val raw = try { secrets.get("active_task_plan") } catch (_: Exception) { "" }
        if (raw.isBlank()) return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { array.optString(it).takeIf { value -> value.isNotBlank() } }
        } catch (_: Exception) { emptyList() }
    }

    companion object {
        fun parseModelPlan(raw: String): List<String>? {
            return try {
            val fence = Char(96).toString().repeat(3)
            val cleaned = raw.trim().removePrefix(fence + "json").removePrefix(fence).removeSuffix(fence).trim()
            val start = cleaned.indexOf('{')
            val end = cleaned.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            val obj = JSONObject(cleaned.substring(start, end + 1))
            if (obj.optString("type") != "plan") return null
            val array = obj.optJSONArray("steps") ?: return null
            if (array.length() !in 1..8) return null
            (0 until array.length()).map { i ->
                val item = array.optJSONObject(i) ?: throw IllegalArgumentException("مرحله برنامه ساختار نادرست دارد.")
                item.optString("command").trim().also {
                    require(it.isNotBlank() && it.length <= 160)
                }
            }
            } catch (_: Exception) { null }
        }
    }
}
