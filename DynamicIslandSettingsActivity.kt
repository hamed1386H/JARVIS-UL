package com.chtai.assistant

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat

/** Full, standalone settings page for JARVIS Dynamic Island. */
class DynamicIslandSettingsActivity : Activity() {
    private val prefs by lazy {
        getSharedPreferences(DynamicIslandService.PREFS, Context.MODE_PRIVATE)
    }
    private val rows = mutableListOf<Pair<Button, String>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(4, 5, 14)
        window.navigationBarColor = Color.rgb(4, 5, 14)
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(20), dp(18), dp(24))
            setBackgroundColor(Color.rgb(4, 5, 14))
        }
        root.addView(TextView(this).apply {
            text = "DYNAMIC ISLAND"
            textSize = 22f
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            setTextColor(Color.rgb(0, 235, 165))
        })
        root.addView(TextView(this).apply {
            text = "مرکز کنترل مستقل جزیره شناور JARVIS"
            textSize = 14f
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(5), 0, dp(16))
        })

        addSection(root, "فعال‌سازی و پایداری")
        addToggle(root, "فعال‌بودن Dynamic Island", DynamicIslandService.KEY_ENABLED, false) {
            if (it) enableIsland() else stopIsland()
        }
        addToggle(root, "شروع خودکار پس از روشن‌شدن گوشی", DynamicIslandService.KEY_AUTO_START, false)
        addToggle(root, "امکان جابه‌جایی جزیره با کشیدن", DynamicIslandService.KEY_DRAG, true)
        addSection(root, "محتوا و اطلاعات زنده")
        addToggle(root, "نمایش متن فرمان و پاسخ", DynamicIslandService.KEY_SHOW_TEXT, true)
        addToggle(root, "نمایش وضعیت میکروفون", DynamicIslandService.KEY_SHOW_WAVE, true)
        addToggle(root, "نمایش وضعیت هوش مصنوعی", DynamicIslandService.KEY_SHOW_AI, true)
        addToggle(root, "نمایش کنترل موسیقی", DynamicIslandService.KEY_SHOW_MUSIC, true)
        addToggle(root, "نمایش وضعیت دانلودها", DynamicIslandService.KEY_SHOW_DOWNLOADS, true)
        addSection(root, "ظاهر")
        addToggle(root, "حالت بزرگ", DynamicIslandService.KEY_LARGE, false)
        addToggle(root, "شفافیت بیشتر / حالت کم‌نور", DynamicIslandService.KEY_DIM, false)
        addSection(root, "رنگ، شفافیت و حرکت")
        addToggle(root, "انیمیشن تنفسی جزیره", DynamicIslandService.KEY_ANIMATION, true) { refreshIsland() }
        root.addView(TextView(this).apply {
            text = "شفافیت"
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(0, dp(10), 0, dp(2))
        })
        val opacity = SeekBar(this).apply {
            max = 55
            progress = ((prefs.getFloat(DynamicIslandService.KEY_OPACITY, 1f) - 0.45f) * 100f).toInt().coerceIn(0, 55)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) prefs.edit().putFloat(DynamicIslandService.KEY_OPACITY, 0.45f + progress / 100f).apply()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) { refreshIsland() }
            })
        }
        root.addView(opacity, LinearLayout.LayoutParams(-1, dp(42)))
        root.addView(TextView(this).apply {
            text = "سرعت انیمیشن"
            textSize = 13f
            setTextColor(Color.WHITE)
        })
        val speed = SeekBar(this).apply {
            max = 35
            progress = ((prefs.getLong(DynamicIslandService.KEY_ANIMATION_SPEED, 1400L) - 500L) / 100L).toInt().coerceIn(0, 35)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) prefs.edit().putLong(DynamicIslandService.KEY_ANIMATION_SPEED, 500L + progress * 100L).apply()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) { refreshIsland() }
            })
        }
        root.addView(speed, LinearLayout.LayoutParams(-1, dp(42)))
        root.addView(TextView(this).apply {
            text = "رنگ حاشیه"
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(0, dp(8), 0, dp(4))
        })
        val accentRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(Color.rgb(0, 220, 150), Color.rgb(70, 145, 255), Color.rgb(180, 95, 255), Color.rgb(255, 170, 55)).forEach { color ->
            val choice = Button(this).apply {
                text = "●"
                setTextColor(color)
                isAllCaps = false
                setOnClickListener {
                    prefs.edit().putInt(DynamicIslandService.KEY_ACCENT_COLOR, color).apply()
                    refreshIsland()
                }
            }
            accentRow.addView(choice, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(5) })
        }
        root.addView(accentRow)
        root.addView(TextView(this).apply {
            text = "رنگ پس‌زمینه"
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(0, dp(8), 0, dp(4))
        })
        val backgroundRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(Color.rgb(8, 10, 20), Color.rgb(20, 8, 38), Color.rgb(5, 25, 38), Color.rgb(35, 18, 12)).forEach { color ->
            val choice = Button(this).apply {
                text = "●"
                setTextColor(color)
                isAllCaps = false
                setOnClickListener {
                    prefs.edit().putInt(DynamicIslandService.KEY_BG_COLOR, color).apply()
                    refreshIsland()
                }
            }
            backgroundRow.addView(choice, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(5) })
        }
        root.addView(backgroundRow)

        val allControls = Button(this).apply {
            text = "بازکردن مرکز کنترل همه قابلیت‌های JARVIS"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = buttonBackground(Color.rgb(35, 57, 110))
            setOnClickListener {
                startActivity(Intent(this@DynamicIslandSettingsActivity, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("open_feature_center", true))
            }
        }
        root.addView(allControls, LinearLayout.LayoutParams(-1, dp(50)).apply { topMargin = dp(14) })

        val permission = Button(this).apply {
            text = "مجوز نمایش روی برنامه‌های دیگر"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = buttonBackground(Color.rgb(35, 57, 110))
            setOnClickListener { requestOverlayPermission() }
        }
        root.addView(permission, LinearLayout.LayoutParams(-1, dp(50)).apply { topMargin = dp(14) })

        val stop = Button(this).apply {
            text = "توقف کامل جزیره"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = buttonBackground(Color.rgb(145, 35, 45))
            setOnClickListener {
                prefs.edit().putBoolean(DynamicIslandService.KEY_ENABLED, false).apply()
                stopIsland()
                refreshRows()
            }
        }
        root.addView(stop, LinearLayout.LayoutParams(-1, dp(50)).apply { topMargin = dp(8) })
        scroll.addView(root)
        setContentView(scroll)
        refreshRows()
    }

    override fun onResume() {
        super.onResume()
        if (prefs.getBoolean("pending_enable", false)) {
            prefs.edit().remove("pending_enable").apply()
            if (Settings.canDrawOverlays(this)) {
                prefs.edit().putBoolean(DynamicIslandService.KEY_ENABLED, true).apply()
                startIsland()
            } else {
                prefs.edit().putBoolean(DynamicIslandService.KEY_ENABLED, false).apply()
                Toast.makeText(this, "برای فعال‌سازی، مجوز نمایش شناور لازم است.", Toast.LENGTH_LONG).show()
            }
        }
        if (prefs.getBoolean(DynamicIslandService.KEY_ENABLED, false) &&
            !DynamicIslandService.isRunning && Settings.canDrawOverlays(this)
        ) startIsland()
        refreshRows()
    }

    private fun addSection(root: LinearLayout, title: String) {
        root.addView(TextView(this).apply {
            text = title
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(170, 190, 255))
            setPadding(0, dp(18), 0, dp(8))
        })
    }

    private fun addToggle(
        root: LinearLayout,
        label: String,
        key: String,
        defaultValue: Boolean,
        onChanged: ((Boolean) -> Unit)? = null
    ) {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(7), dp(8), dp(7))
            background = buttonBackground(Color.rgb(16, 19, 34))
        }
        row.addView(TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val button = Button(this).apply {
            isAllCaps = false
            textSize = 12f
            setTextColor(Color.WHITE)
            minWidth = dp(76)
            setOnClickListener {
                val current = if (key == DynamicIslandService.KEY_ENABLED) DynamicIslandService.isRunning else prefs.getBoolean(key, defaultValue)
                val next = !current
                if (key == DynamicIslandService.KEY_ENABLED && next) {
                    if (!Settings.canDrawOverlays(this@DynamicIslandSettingsActivity)) {
                        prefs.edit().putBoolean("pending_enable", true).apply()
                        requestOverlayPermission()
                        return@setOnClickListener
                    }
                }
                prefs.edit().putBoolean(key, next).apply()
                onChanged?.invoke(next)
                refreshRows()
            }
        }
        row.addView(button, LinearLayout.LayoutParams(dp(82), dp(42)))
        root.addView(row, LinearLayout.LayoutParams(-1, dp(58)).apply { bottomMargin = dp(6) })
        rows.add(button to key)
    }

    private fun refreshRows() {
        rows.forEach { (button, key) ->
            val enabled = if (key == DynamicIslandService.KEY_ENABLED) DynamicIslandService.isRunning else prefs.getBoolean(key, when (key) {
                DynamicIslandService.KEY_SHOW_TEXT,
                DynamicIslandService.KEY_SHOW_WAVE,
                DynamicIslandService.KEY_SHOW_AI,
                DynamicIslandService.KEY_SHOW_MUSIC,
                DynamicIslandService.KEY_SHOW_DOWNLOADS,
                DynamicIslandService.KEY_DRAG,
                DynamicIslandService.KEY_ANIMATION -> true
                else -> false
            })
            button.text = if (enabled) "ON" else "OFF"
            button.background = buttonBackground(
                if (enabled) Color.rgb(22, 132, 75) else Color.rgb(166, 42, 48)
            )
        }
    }

    private fun refreshIsland() {
        if (!prefs.getBoolean(DynamicIslandService.KEY_ENABLED, false) || !Settings.canDrawOverlays(this)) return
        try {
            val update = Intent(this, DynamicIslandService::class.java)
                .setAction(DynamicIslandService.ACTION_UPDATE)
                .putExtra(DynamicIslandService.EXTRA_MESSAGE, "ظاهر جزیره به‌روزرسانی شد")
            ContextCompat.startForegroundService(this, update)
        } catch (_: Exception) { }
    }

    private fun enableIsland() {
        if (!Settings.canDrawOverlays(this)) {
            prefs.edit().putBoolean(DynamicIslandService.KEY_ENABLED, false).apply()
            requestOverlayPermission()
            return
        }
        startIsland()
    }

    private fun requestOverlayPermission() {
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            try {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
            } catch (_: Exception) {
                Toast.makeText(this, "صفحه مجوز نمایش شناور باز نشد.", Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(this, "مجوز نمایش شناور فعال است.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startIsland() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(this, "برای اعلان دائمی JARVIS، مجوز اعلان را هم فعال کن.", Toast.LENGTH_LONG).show()
        }
        try {
            val intent = Intent(this, DynamicIslandService::class.java).setAction(DynamicIslandService.ACTION_START)
            ContextCompat.startForegroundService(this, intent)
            Handler(Looper.getMainLooper()).postDelayed({ if (!isFinishing) refreshRows() }, 700L)
        } catch (_: Exception) {
            prefs.edit().putBoolean(DynamicIslandService.KEY_ENABLED, false).apply()
            Toast.makeText(this, "شروع سرویس جزیره ممکن نشد؛ مجوزها و محدودیت باتری را بررسی کن.", Toast.LENGTH_LONG).show()
            refreshRows()
        }
    }

    private fun stopIsland() {
        stopService(Intent(this, DynamicIslandService::class.java))
        Handler(Looper.getMainLooper()).postDelayed({ if (!isFinishing) refreshRows() }, 350L)
    }

    private fun buttonBackground(color: Int) = GradientDrawable().apply {
        cornerRadius = dp(14).toFloat()
        setColor(color)
        setStroke(dp(1), Color.argb(80, 190, 210, 255))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
