package com.chtai.assistant

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/** Daily reminders that ask the user before executing a saved JARVIS command. */
class JarvisRoutineStore(context: Context) {
    data class Routine(val id: String, val hour: Int, val minute: Int, val command: String)

    private val app = context.applicationContext
    private val secrets = JarvisSecretStore(app)

    @Synchronized fun all(): List<Routine> {
        val raw = secrets.get(KEY_ROUTINES)
        if (raw.isBlank()) return emptyList()
        val array = JSONArray(raw)
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val hour = item.optInt("hour", -1)
            val minute = item.optInt("minute", -1)
            val command = item.optString("command").trim()
            if (hour !in 0..23 || minute !in 0..59 || command.isBlank()) null
            else Routine(item.optString("id"), hour, minute, command)
        }
    }

    @Synchronized fun addDaily(hour: Int, minute: Int, command: String): Routine {
        require(hour in 0..23 && minute in 0..59)
        val clean = command.trim()
        require(clean.isNotBlank() && clean.length <= 160)
        val routine = Routine(java.util.UUID.randomUUID().toString(), hour, minute, clean)
        val items = all().toMutableList()
        items.add(routine)
        save(items)
        try {
            schedule(routine)
        } catch (error: Exception) {
            items.removeAll { it.id == routine.id }
            save(items)
            throw error
        }
        return routine
    }

    @Synchronized fun remove(id: String): Boolean {
        val items = all().toMutableList()
        val removed = items.removeAll { it.id == id }
        if (removed) {
            cancelAlarm(id)
            save(items)
        }
        return removed
    }

    @Synchronized fun rescheduleAll() {
        all().forEach { schedule(it) }
    }

    @Synchronized fun cancelAllAlarms() {
        all().forEach { cancelAlarm(it.id) }
    }

    private fun save(items: List<Routine>) {
        val array = JSONArray()
        items.forEach { item ->
            array.put(JSONObject().put("id", item.id).put("hour", item.hour)
                .put("minute", item.minute).put("command", item.command))
        }
        secrets.put(KEY_ROUTINES, array.toString())
    }

    private fun schedule(routine: Routine) {
        val calendar = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, routine.hour)
            set(Calendar.MINUTE, routine.minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
        }
        val alarm = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarm.setAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            calendar.timeInMillis,
            pendingIntent(routine.id, PendingIntent.FLAG_UPDATE_CURRENT)
        )
    }

    private fun cancelAlarm(id: String) {
        val alarm = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(app, JarvisRoutineReceiver::class.java).setAction(ACTION_FIRE)
        val flags = PendingIntent.FLAG_NO_CREATE or
            if (android.os.Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        val existing = PendingIntent.getBroadcast(app, id.hashCode(), intent, flags)
        if (existing != null) alarm.cancel(existing)
    }

    private fun pendingIntent(id: String, flag: Int): PendingIntent {
        val intent = Intent(app, JarvisRoutineReceiver::class.java)
            .setAction(ACTION_FIRE).putExtra(EXTRA_ROUTINE_ID, id)
        return PendingIntent.getBroadcast(
            app, id.hashCode(), intent,
            flag or if (android.os.Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        )
    }

    companion object {
        const val ACTION_FIRE = "com.chtai.assistant.ROUTINE_FIRE"
        const val EXTRA_ROUTINE_ID = "routine_id"
        private const val KEY_ROUTINES = "jarvis_daily_routines_v1"
    }
}
