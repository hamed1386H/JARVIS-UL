package com.chtai.assistant

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.app.DownloadManager
import android.os.Environment
import android.database.Cursor
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioFormat
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.provider.ContactsContract
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.view.WindowCompat
import android.view.Gravity
import android.view.View
import android.widget.*
import android.graphics.Color
import android.graphics.Typeface
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

// JARVIS 1.5.2: self-diagnostics, private crash logging, safe recovery and permission center.
class MainActivity : Activity(), TextToSpeech.OnInitListener {
    private lateinit var status: TextView
    private lateinit var orbView: JarvisOrbView
    private lateinit var dynamicIsland: TextView
    private val voiceCaptureActive = java.util.concurrent.atomic.AtomicBoolean(false)
    private val voiceCaptureGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var voiceCaptureStartedAtMs = 0L
    private val whisperLoadActive = java.util.concurrent.atomic.AtomicBoolean(false)
    private lateinit var log: TextView
    private lateinit var chatScroll: ScrollView
    private lateinit var input: EditText
    private lateinit var tts: TextToSpeech
    private val cloudTts by lazy { PersianCloudTts(this) }
    private val speechExecutor = Executors.newSingleThreadExecutor()
    private var cloudPlayer: android.media.MediaPlayer? = null
    private var speechRecognizer: SpeechRecognizer? = null
    @Volatile private var androidRecognitionActive = false
    @Volatile private var androidRecognitionStartedAtMs = 0L
    private var ttsReady = false
    private var selectedTtsEnginePackage = ""
    private var ttsFallbackAttempted = false
    private fun selectedTtsMode(): String = prefs.getString("tts_engine_mode", "device") ?: "device"
    // JARVIS 1.6.7: resolve the AvaCore provider selected in Android TTS settings.
    private fun findAvaCoreTtsPackage(): String? {
        return try {
            val services = packageManager.queryIntentServices(
                Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE),
                PackageManager.MATCH_ALL
            )
            // Prefer the engine explicitly selected by the user in Android's TTS settings.
            // AvaCore may publish a localized app label and a service class name that does
            // not contain "AvaTtsService", so package-name-only matching is insufficient.
            val systemDefault = Settings.Secure.getString(contentResolver, "tts_default_synth").orEmpty()
            val defaultService = services.firstOrNull {
                it.serviceInfo.packageName == systemDefault
            }
            if (defaultService != null) {
                val appLabel = try {
                    packageManager.getApplicationLabel(defaultService.serviceInfo.applicationInfo).toString()
                } catch (_: Exception) { "" }
                val serviceName = defaultService.serviceInfo.name
                if (appLabel.contains("ava", ignoreCase = true) ||
                    appLabel.contains("آوا", ignoreCase = true) ||
                    serviceName.contains("AvaTtsService", ignoreCase = true) ||
                    systemDefault.contains("avacore", ignoreCase = true)
                ) return defaultService.serviceInfo.packageName
            }
            services.firstOrNull { item ->
                item.serviceInfo.name.contains("AvaTtsService", ignoreCase = true) ||
                    item.serviceInfo.packageName.contains("avacore", ignoreCase = true) ||
                    try {
                        val label = packageManager.getApplicationLabel(item.serviceInfo.applicationInfo).toString()
                        label.contains("AvaCore", ignoreCase = true) || label.contains("آوا", ignoreCase = true)
                    } catch (_: Exception) { false }
            }?.serviceInfo?.packageName
        } catch (_: Exception) { null }
    }
    private fun preferredDeviceTtsPackage(): String {
        val installed = try {
            packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), PackageManager.MATCH_ALL)
                .map { it.serviceInfo.packageName }.distinct()
        } catch (_: Exception) { emptyList() }
        val ava = findAvaCoreTtsPackage()
        val saved = prefs.getString("tts_device_engine_package", "").orEmpty()
        if (saved.isNotBlank() && saved in installed && saved != ava) return saved
        return installed.firstOrNull { it.contains("xiaomi", true) || it.contains("miui", true) || it.contains("mibrain", true) }
            ?: installed.firstOrNull { it == "com.google.android.tts" }
            ?: installed.firstOrNull { it != ava }.orEmpty()
    }
    private fun initializeTtsEngine() {
        val mode = selectedTtsMode()
        val engine = when (mode) {
            "avacore" -> findAvaCoreTtsPackage().orEmpty()
            else -> preferredDeviceTtsPackage()
        }
        selectedTtsEnginePackage = engine
        ttsReady = false
        ttsFallbackAttempted = false
        try {
            tts = if (engine.isBlank()) TextToSpeech(this, this) else TextToSpeech(this, this, engine)
            if (mode == "avacore" && engine.isBlank() && ::status.isInitialized) {
                status.post { status.text = "موتور آواکور نصب نیست یا سرویس گفتار آن در دسترس نیست؛ انتخاب فعلی حفظ شد." }
            }
        } catch (e: Exception) {
            ttsReady = false
            if (::status.isInitialized) status.text = "راه‌اندازی موتور گفتار ناموفق بود: " + (e.message ?: "خطا")
        }
    }
    private fun setTtsEngineMode(mode: String) {
        if (mode !in setOf("avacore", "api", "device")) return
        if (mode == "avacore" && findAvaCoreTtsPackage().isNullOrBlank()) {
            reply("موتور آواکور روی گوشی پیدا نشد؛ برنامه AvaCore را نصب و سرویس گفتارش را فعال کن. انتخاب فعلی تغییر نکرد.")
            return
        }
        if (mode == "api" && !cloudTts.isConfigured()) {
            prefs.edit().putString("tts_engine_mode", "api").apply()
            showPersianCloudTtsSettings()
            status.text = "برای فعال‌کردن موتور API، کلید سرویس را وارد کن."
            return
        }
        prefs.edit().putString("tts_engine_mode", mode).apply()
        try { if (::tts.isInitialized) { tts.stop(); tts.shutdown() } } catch (_: Exception) {}
        pendingSpeech = null
        cloudSpeechPending = false
        if (mode == "device") {
            val devicePackage = preferredDeviceTtsPackage()
            if (devicePackage.isNotBlank()) prefs.edit().putString("tts_device_engine_package", devicePackage).apply()
        }
        initializeTtsEngine()
        val label = when (mode) { "avacore" -> "آواکور آفلاین"; "api" -> "API آنلاین"; else -> "موتور صدای گوشی" }
        status.text = "در حال راه‌اندازی " + label + "…"
        if (mode == "api") reply("موتور صدای API انتخاب شد.")
        else pendingSpeech = "موتور " + label + " انتخاب شد."
    }
    @Volatile private var pendingSpeech: String? = null
    @Volatile private var cloudSpeechPending = false
    private var wakeMode = false
    @Volatile private var voiceSessionActive = false
    private var voiceDialog: AlertDialog? = null
    private var liveRecognitionFailures = 0
    @Volatile private var lastSpeechError = ""
    private var liveRetryTask: Runnable? = null
    private var liveTimeoutTask: Runnable? = null
    private var voiceOrb: JarvisOrbView? = null
    private var chatShellView: View? = null
    private var chatComposerView: View? = null
    private val executor = Executors.newSingleThreadExecutor()
    // Dedicated queue: native model loading must never block online replies.
    private val aiExecutor = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("cht_ai", Context.MODE_PRIVATE) }
    private val aiRequestActive = java.util.concurrent.atomic.AtomicBoolean(false)
    private val pendingAiPrompts = java.util.concurrent.ConcurrentLinkedQueue<String>().apply {
        try {
            val saved = JSONArray(prefs.getString("pending_ai_prompts", "[]"))
            for (i in 0 until saved.length()) saved.optString(i).takeIf { it.isNotBlank() }?.let { offer(it) }
        } catch (_: Exception) {}
    }
    private val aiRequestGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var localModelLoading = false
    private val speechWatchdog = android.os.Handler(android.os.Looper.getMainLooper())
    private var speechWatchdogTask: Runnable? = null
    private var wakeWasRunningBeforeVoiceSession = false
    // Keep continuous microphone capture/transcription off the AI/model worker queue.
    private val voiceExecutor = Executors.newSingleThreadExecutor()
    private val requestMic = 102
    private val requestCorePermissions = 103
    private var permissionStatusView: TextView? = null
    private var firstLaunchPermissionFlowPending = false
    private var torchOn = false
    private var dndOn = false
    // Keep a short, user-visible conversation context so the AI can follow follow-up questions.
    private val conversation = JSONArray()
    private val maxHistoryMessages = 12
    private val localAi = LocalAiEngine()
    private val agentCore by lazy { JarvisAgentCore(this) }
    private val whisper = WhisperEngine()
    private val requestWhisperModel = 106
    private val requestDownloadFolder = 108
    private val requestDownloadsAccess = 113
    private val requestSmsContacts = 109
    private val requestContactAction = 110
    private val requestMediaShare = 112
    private var pendingSmsRecipient = ""
    private var pendingSmsNumber = ""
    private var pendingSmsBody = ""
    private var pendingContactAction = "sms"
    private val PREF_DOWNLOAD_TREE = "jarvis_download_tree_uri"
    private val whisperModelFile by lazy { java.io.File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir, WHISPER_MODEL_FILENAME) }
    @Volatile private var activityVisible = false
    private val requestLocalModel = 105
    private val localModelFile by lazy {
        val base = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: java.io.File(filesDir, "models")
        java.io.File(base, MODEL_FILENAME)
    }
    private var modelReceiverRegistered = false
    private var wakeReceiverRegistered = false
    private var automationResultReceiverRegistered = false
    @Volatile private var wakePromptPending = false
    @Volatile private var wakeCommandInProgress = false
    private val wakeDetectedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == WakeWordService.ACTION_WAKE_DETECTED && activityVisible) {
                wakePromptPending = true
                reply("در خدمتم، بگو چه کاری انجام بدهم")
            }
        }
    }
    private val automationResultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val success = intent?.getBooleanExtra(JarvisAccessibilityService.EXTRA_SUCCESS, false) ?: false
            val message = if (success) "فرمان کنترل برنامه انجام شد." else "برنامه مقصد فرمان را نپذیرفت؛ روی بخش موردنظر تمرکز کن و دوباره بگو."
            if (::status.isInitialized) {
                status.text = message
                addLog("JARVIS", message)
            }
        }
    }
    private val modelDownloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == DownloadManager.ACTION_DOWNLOAD_COMPLETE) {
                val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
                if (id == prefs.getLong(KEY_WHISPER_DOWNLOAD_ID, -2L)) handleWhisperDownloadComplete(id) else handleModelDownloadComplete(id)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Persist uncaught app crashes before delegating to Android's normal crash handler.
        val previousCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            recordJarvisError("uncaught:" + thread.name, error)
            previousCrashHandler?.uncaughtException(thread, error)
        }
        // AvaCore is preferred for offline Persian output when its TTS service is installed.
        // Existing explicit choices are preserved; a fresh install prefers AvaCore.
        if (!prefs.contains("tts_engine_mode")) {
            prefs.edit().putString("tts_engine_mode", if (findAvaCoreTtsPackage() != null) "avacore" else "device").apply()
        }
        initializeTtsEngine()
        restoreConversation()
        buildUi()
        handleIncomingShareIntent(intent)
        registerModelDownloadReceiver()
        autoLoadLocalModel()
        autoLoadWhisperModel()
        window.decorView.post { startFirstLaunchPermissionFlow() }
    }

    private fun buildUi() {
        window.statusBarColor = Color.rgb(2, 2, 9)
        window.navigationBarColor = Color.rgb(2, 2, 9)
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        // Restore normal window fitting on Android 15 edge-to-edge devices; resize for the IME.
        WindowCompat.setDecorFitsSystemWindows(window, true)
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(38), dp(18), dp(12))
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(2, 2, 10), Color.rgb(8, 5, 22), Color.rgb(1, 3, 12))
            )
        }
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(actionButton("☰", "منوی جارویس") { showJarvisMenu() }, LinearLayout.LayoutParams(dp(48), dp(44)))
        val brand = TextView(this).apply {
            text = "J A R V I S"; textSize = 23f; letterSpacing = 0.28f; gravity = Gravity.CENTER
            setTextColor(Color.rgb(245, 244, 255)); typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        }
        header.addView(brand, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(actionButton("⚙", "تنظیمات JARVIS") { openJarvisSettingsSafely() }, LinearLayout.LayoutParams(dp(48), dp(44)))
        root.addView(header)
        dynamicIsland = TextView(this).apply {
            text = "●  JARVIS  ·  آماده‌باش"; textSize = 11f; letterSpacing = 0.04f; gravity = Gravity.CENTER
            setTextColor(Color.rgb(220, 208, 255)); setPadding(dp(22), dp(10), dp(22), dp(10))
            background = glass(Color.rgb(7, 6, 18), Color.rgb(116, 65, 205), 30); elevation = dp(10).toFloat()
        }
        root.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(14), 0, dp(4))
            addView(dynamicIsland, LinearLayout.LayoutParams(-2, -2))
        })
        val orbStage = FrameLayout(this).apply { clipChildren = false; clipToPadding = false }
        orbView = JarvisOrbView(this)
        orbView.setOnClickListener { if (isJarvisSpeaking()) interruptSpeechAndListen() else toggleVoiceConversation() }
        orbStage.addView(orbView, FrameLayout.LayoutParams(-1, -1))
        root.addView(orbStage, LinearLayout.LayoutParams(-1, 0, 1f))
        status = TextView(this).apply {
            text = "برای صحبت، روی گوی نورانی بزن"; textSize = 13f; gravity = Gravity.CENTER
            setTextColor(Color.rgb(177, 183, 215)); setPadding(dp(8), dp(2), dp(8), dp(12))
        }
        root.addView(status)
        lateinit var composer: LinearLayout
        lateinit var chatToggle: Button
        val chatShell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glass(Color.argb(225, 10, 8, 25), Color.rgb(90, 56, 160), 22)
            setPadding(dp(13), dp(10), dp(13), dp(10)); visibility = View.GONE
        }.also { chatShellView = it }
        val chatHeader = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        chatHeader.addView(TextView(this).apply {
            text = "گفتگوی JARVIS"; textSize = 12f; setTextColor(Color.rgb(203, 194, 235)); typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, -2, 1f))
        chatShell.addView(chatHeader)
        val divider = View(this).apply { setBackgroundColor(Color.rgb(47, 37, 78)) }
        chatShell.addView(divider, LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(7); bottomMargin = dp(5) })
        log = TextView(this).apply {
            text = "سلام، من JARVIS هستم.\nبرای شروع، صحبت کن یا پیامت را بنویس."
            textSize = 14f; setLineSpacing(dp(4).toFloat(), 1.02f); setTextColor(Color.rgb(235, 234, 250))
            setPadding(dp(3), dp(4), dp(3), dp(6)); gravity = Gravity.TOP or Gravity.START
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL
        }
        chatScroll = ScrollView(this).apply {
            isFillViewport = true; overScrollMode = View.OVER_SCROLL_NEVER; isVerticalScrollBarEnabled = true
            addView(log); setBackgroundColor(Color.TRANSPARENT)
        }
        chatShell.addView(chatScroll, LinearLayout.LayoutParams(-1, dp(142)))
        root.addView(chatShell, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
        composer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = glass(Color.rgb(10, 8, 24), Color.rgb(108, 66, 185), 24)
            setPadding(dp(8), dp(5), dp(7), dp(5)); visibility = View.GONE
        }.also { chatComposerView = it }
        input = EditText(this).apply {
            hint = "پیامت را برای JARVIS بنویس…"; setHintTextColor(Color.rgb(130, 128, 160))
            setTextColor(Color.WHITE); textSize = 14f; setSingleLine(true); setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(Color.TRANSPARENT); imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL
        }
        composer.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        input.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                chatShell.visibility = View.VISIBLE
                composer.visibility = View.VISIBLE
                chatToggle.text = "بستن چت"
                chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
            }
        }
        input.setOnEditorActionListener { _, actionId, event ->
            val sendByIme = actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND ||
                (event?.keyCode == android.view.KeyEvent.KEYCODE_ENTER && event.action == android.view.KeyEvent.ACTION_DOWN)
            if (sendByIme) { sendTextMessage(); true } else false
        }
        composer.addView(actionButton("➤", "ارسال پیام") { sendTextMessage() }, LinearLayout.LayoutParams(dp(48), dp(44)))
        root.addView(composer, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        chatToggle = actionButton("چت", "نمایش گفتگوی متنی") {
            val show = chatShell.visibility != View.VISIBLE
            chatShell.visibility = if (show) View.VISIBLE else View.GONE
            composer.visibility = if (show) View.VISIBLE else View.GONE
            chatToggle.text = if (show) "بستن چت" else "چت"
            if (show) {
                input.requestFocus()
                input.post {
                    chatScroll.fullScroll(View.FOCUS_DOWN)
                    (getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                        ?.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                }
            } else {
                (getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                    ?.hideSoftInputFromWindow(input.windowToken, 0)
                input.clearFocus()
            }
        }
        val bottomControls = LinearLayout(this).apply { gravity = Gravity.CENTER; orientation = LinearLayout.HORIZONTAL }
        bottomControls.addView(chatToggle, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        bottomControls.addView(actionButton("🎙", "شروع مکالمه صوتی پیوسته؛ برای توقف دوباره همین دکمه را بزن") { toggleVoiceConversation() }, LinearLayout.LayoutParams(0, dp(52), 1f))
        root.addView(bottomControls)
        setContentView(root)
    }

    private fun openJarvisSettingsSafely() {
        try { showJarvisSettings() } catch (e: Exception) {
            Toast.makeText(this, "باز کردن تنظیمات ممکن نشد؛ دوباره تلاش کن.", Toast.LENGTH_LONG).show()
        }
    }

    private fun showJarvisMenu() {
        val items = arrayOf("خانه و دستیار صوتی", "گفتگوی متنی", "تنظیمات", "برنامه‌های گوشی", "درباره JARVIS")
        AlertDialog.Builder(this).setTitle("منوی JARVIS").setItems(items) { _, which ->
            when (which) {
                0 -> { setJarvisMode(JarvisOrbView.Mode.IDLE); status.text = "برای صحبت، روی گوی نورانی بزن" }
                1 -> status.text = "برای باز کردن گفتگوی متنی، دکمه «چت» پایین صفحه را بزن"
                2 -> openJarvisSettingsSafely()
                3 -> showApps()
                4 -> AlertDialog.Builder(this).setTitle("درباره JARVIS")
                    .setMessage("دستیار هوشمند صوتی و متنی فارسی\nبا پشتیبانی از مدل محلی و موتور آنلاین اختیاری.")
                    .setPositiveButton("باشه", null).show()
            }
        }.setNegativeButton("بستن", null).show()
    }

    private fun setJarvisMode(mode: JarvisOrbView.Mode) {
        if (::orbView.isInitialized) orbView.setMode(mode)
        voiceOrb?.setMode(mode)
        if (!::dynamicIsland.isInitialized) return
        val label = when (mode) {
            JarvisOrbView.Mode.IDLE -> "●  JARVIS  ·  آماده‌باش"
            JarvisOrbView.Mode.LISTENING -> "◉  در حال گوش‌دادن به صدای تو…"
            JarvisOrbView.Mode.THINKING -> "✧  در حال پردازش فرمان…"
            JarvisOrbView.Mode.SPEAKING -> "♫  JARVIS در حال صحبت…"
        }
        dynamicIsland.text = label
        val active = mode != JarvisOrbView.Mode.IDLE
        dynamicIsland.setPadding(dp(if (active) 25 else 20), dp(if (active) 12 else 9), dp(if (active) 25 else 20), dp(if (active) 12 else 9))
        val stroke = when (mode) {
            JarvisOrbView.Mode.LISTENING -> Color.rgb(45, 190, 235)
            JarvisOrbView.Mode.THINKING -> Color.rgb(150, 91, 245)
            JarvisOrbView.Mode.SPEAKING -> Color.rgb(70, 205, 190)
            JarvisOrbView.Mode.IDLE -> Color.rgb(105, 75, 190)
        }
        dynamicIsland.background = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.rgb(9, 9, 24)); cornerRadius = dp(28).toFloat(); setStroke(dp(1), stroke)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun glass(fill: Int, stroke: Int, radiusDp: Int): android.graphics.drawable.GradientDrawable = android.graphics.drawable.GradientDrawable().apply { setColor(fill); cornerRadius = dp(radiusDp).toFloat(); setStroke(dp(1), stroke) }
    private fun showJarvisSettings() {
        val scroll = ScrollView(this).apply { isFillViewport = true; setBackgroundColor(Color.rgb(3, 5, 17)) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(18))
        }
        scroll.addView(root)
        root.addView(TextView(this).apply {
            text = "J A R V I S  /  CONTROL CENTER"
            textSize = 11f; letterSpacing = 0.18f
            setTextColor(Color.rgb(90, 218, 245)); setPadding(dp(4), dp(4), dp(4), dp(12))
        })
        fun section(title: String, subtitle: String, actions: List<Pair<String, () -> Unit>>) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(13), dp(12), dp(13), dp(12))
                background = android.graphics.drawable.GradientDrawable(
                    android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                    intArrayOf(Color.rgb(14, 24, 48), Color.rgb(8, 12, 29))
                ).apply { cornerRadius = dp(18).toFloat(); setStroke(dp(1), Color.rgb(36, 91, 128)) }
                elevation = dp(5).toFloat()
            }
            card.addView(TextView(this).apply {
                text = title; textSize = 16f; typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.rgb(225, 243, 255))
            })
            card.addView(TextView(this).apply {
                text = subtitle; textSize = 11f
                setTextColor(Color.rgb(133, 169, 197)); setPadding(0, dp(3), 0, dp(9))
            })
            actions.forEach { (label, action) ->
                val button = actionButton(label, label, action)
                button.gravity = Gravity.CENTER_VERTICAL or Gravity.START
                button.textSize = 13f
                card.addView(button, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(4) })
            }
            root.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(11) })
        }
        section("01  ·  VOICE & CONVERSATION", "گفتگوی زنده، صدای فارسی و موتور تشخیص", listOf(
            "شروع / پایان مکالمه صوتی زنده" to { toggleVoiceConversation() },
            "قطع فوری صحبت و گوش‌دادن به دستور جدید" to { interruptSpeechAndListen() },
            "انتخاب موتور صدای JARVIS (آواکور / API / گوشی)" to { showTtsEnginePicker() },
            "انتخاب صدای خروجی JARVIS" to { showVoicePicker() },
            "تنظیم صدای فارسی آنلاین" to { showPersianCloudTtsSettings() },
            "فعال‌سازی موتور Whisper" to { promptWhisperModelDownload() }
        ))
        section("02  ·  INTELLIGENCE CORE", "مدل محلی و اتصال هوش آنلاین", listOf(
            "دانلود / فعال‌سازی مدل محلی Qwen" to { promptRecommendedModelDownload() },
            "انتخاب فایل مدل GGUF" to { selectLocalModel() },
            "اجازه خواندن پوشه Downloads" to { requestDownloadsFolderAccess() },
            "بررسی و انتخاب مدل آفلاین از Downloads" to { showDownloadedOfflineModels() },
            "تخلیه مدل از حافظه" to { unloadLocalModel() },
            "تنظیم موتور هوش آنلاین و API" to { showOnlineAiSettings() }
        ))
        section("03  ·  WAKE & BACKGROUND", "فرمان بیدارباش و پایداری سرویس", listOf(
            "فعال / غیرفعال کردن گوش‌به‌زنگ" to { toggleWakeMode() },
            "تغییر فرمان بیدارباش" to { showWakePhraseSettings() },
            "باتری، شروع خودکار و صفحه قفل" to { showBackgroundPersistenceOptions() }
        ))
        section("04  ·  DEVICE ACCESS", "مجوزهای اندروید با ورود مستقیم به صفحه تنظیم مربوطه", listOf(
            "مرکز مجوزهای گوشی" to { showPermissionCenter() },
            "تنظیمات اعلان‌های JARVIS" to {
                try { startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)) }
                catch (_: Exception) { openAppDetails() }
            },
            "صفحه اطلاعات و مجوزهای برنامه" to { openAppDetails() },
            "تنظیمات باتری گوشی" to { openSettings(Settings.ACTION_BATTERY_SAVER_SETTINGS) }
        ))
        section("05  ·  SYSTEM & PRIVACY", "کنترل‌های گوشی و مدیریت داده", listOf(
            "برنامه‌های نصب‌شده" to { showApps() },
            "تنظیمات اینترنت و Wi-Fi" to { openWifi() },
            "پاک‌کردن تاریخچه گفتگو" to { clearConversation() },
            "درباره JARVIS" to { showAboutJarvis() }
        ))

        section("06  ·  SELF DIAGNOSTICS", "گزارش خطا، بررسی سلامت و بازیابی امن جارویس", listOf(
            "بررسی کامل سلامت جارویس" to { showJarvisDiagnostics() },
            "عیب‌یابی و تعمیر خودکار" to { diagnoseAndRepairJarvis() },
            "ساخت و ارسال گزارش خطا به ChatGPT" to { shareJarvisDiagnosticReport() },
            "باز کردن مرکز مجوزها" to { showPermissionCenter() }
        ))
        section("07  ·  APP AUTOMATION", "کنترل برنامه‌ها فقط پس از فعال‌سازی دستی سرویس دسترس‌پذیری اندروید", listOf(
            "فعال‌سازی کنترل برنامه‌ها" to { showAccessibilityConsent() },
            "انتخاب عکس یا ویس و ارسال به برنامه دیگر" to { chooseMediaToShare() },
            "اشتراک‌گذاری متن با برنامه‌ها" to {
                val field = EditText(this).apply { hint = "متنی که می‌خوای بفرستی"; minLines = 2 }
                AlertDialog.Builder(this).setTitle("ارسال متن").setView(field)
                    .setPositiveButton("انتخاب برنامه") { _, _ ->
                        val send = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, field.text.toString()) }
                        startActivity(Intent.createChooser(send, "ارسال متن با برنامه دلخواه"))
                    }.setNegativeButton("لغو", null).show()
            },
            "وضعیت مجوز کنترل برنامه‌ها" to {
                status.text = if (isAutomationEnabled()) "مجوز کنترل برنامه‌ها فعال است." else "مجوز کنترل برنامه‌ها هنوز فعال نشده است."
            },
            "باز کردن تنظیمات VPN" to { openVpnSettingsForUser() }
        ))
        val modesCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(13), dp(12), dp(13), dp(12))
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(14, 24, 48), Color.rgb(8, 12, 29))
            ).apply { cornerRadius = dp(18).toFloat(); setStroke(dp(1), Color.rgb(36, 91, 128)) }
            elevation = dp(5).toFloat()
        }
        modesCard.addView(TextView(this).apply {
            text = "07  ·  FEATURE SWITCHES"; textSize = 16f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(225, 243, 255))
        })
        modesCard.addView(TextView(this).apply {
            text = "قابلیت‌های دائمی را از اینجا روشن یا خاموش کن؛ انتخاب‌ها ذخیره می‌شوند."
            textSize = 11f; setTextColor(Color.rgb(133, 169, 197))
            setPadding(0, dp(3), 0, dp(8))
        })
        fun addModeSwitch(label: String, description: String, checked: Boolean, onChanged: (Boolean) -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(7), dp(2), dp(7))
            }
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(this).apply {
                text = label; textSize = 14f; typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.rgb(225, 237, 250))
            })
            texts.addView(TextView(this).apply {
                text = description; textSize = 10f; setTextColor(Color.rgb(133, 169, 197))
            })
            row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            val control = Switch(this).apply {
                isChecked = checked
                setOnCheckedChangeListener { _, enabled -> onChanged(enabled) }
            }
            row.addView(control)
            modesCard.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        addModeSwitch(
            "گوش‌به‌زنگ و فرمان بیدارباش",
            "شنیدن «جارویس» حتی در حالت صفحه‌خاموش",
            isWakeServiceRunning() || prefs.getBoolean("wake_mode_enabled", false)
        ) { enabled ->
            if (enabled) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ||
                    (android.os.Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)) {
                    reply("برای روشن‌کردن گوش‌به‌زنگ، مجوز میکروفون و اعلان را فعال کن.")
                    prefs.edit().putBoolean("wake_mode_enabled", false).apply()
                } else startWakeServiceNow()
            } else {
                wakeMode = false
                prefs.edit().putBoolean("wake_mode_enabled", false).apply()
                stopService(Intent(this, WakeWordService::class.java))
                status.text = "گوش‌به‌زنگ خاموش شد."
            }
        }
        addModeSwitch(
            "هوش آنلاین",
            "استفاده از API تنظیم‌شده برای پاسخ‌گویی",
            prefs.getBoolean("online_ai_enabled", true)
        ) { enabled ->
            prefs.edit().putBoolean("online_ai_enabled", enabled).apply()
            reply(if (enabled) "هوش آنلاین فعال شد." else "هوش آنلاین خاموش شد؛ در صورت فعال بودن، هوش محلی استفاده می‌شود.")
        }
        addModeSwitch(
            "هوش مصنوعی محلی",
            "اجازه استفاده از مدل Qwen روی گوشی",
            prefs.getBoolean("local_ai_enabled", true)
        ) { enabled ->
            prefs.edit().putBoolean("local_ai_enabled", enabled).apply()
            reply(if (enabled) "هوش محلی فعال شد." else "هوش محلی غیرفعال شد.")
        }
        root.addView(modesCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(11) })
        AlertDialog.Builder(this).setTitle("JARVIS  ·  Control Center")
            .setView(scroll).setNegativeButton("بستن", null).show()
    }

    private fun showWakePhraseSettings() {
        val current = prefs.getString("wake_phrase", "جارویس") ?: "جارویس"
        val field = EditText(this).apply {
            setText(current)
            hint = "مثلاً: جارویس یا دستیار"
            textSize = 17f
            setSingleLine(true)
            setSelection(text.length)
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(4))
            addView(TextView(this@MainActivity).apply {
                text = "عبارتی را وارد کن که JARVIS با شنیدن آن بیدار شود. بهتر است کوتاه و واضح باشد."
                textSize = 13f
                setTextColor(Color.LTGRAY)
            })
            addView(field, LinearLayout.LayoutParams(-1, dp(52)))
        }
        AlertDialog.Builder(this).setTitle("تغییر فرمان بیدار باش")
            .setView(panel)
            .setPositiveButton("ذخیره") { _, _ ->
                val phrase = field.text.toString().trim().lowercase()
                    .replace("ي", "ی").replace("ك", "ک")
                if (phrase.length < 2 || phrase.length > 32) {
                    reply("عبارت بیدارباش باید بین ۲ تا ۳۲ نویسه باشد.")
                } else {
                    prefs.edit().putString("wake_phrase", phrase).apply()
                    reply("فرمان بیدارباش به «$phrase» تغییر کرد. سرویس گوش‌به‌زنگ را یک‌بار خاموش و روشن کن.")
                }
            }
            .setNeutralButton("بازگشت به جارویس") { _, _ ->
                prefs.edit().putString("wake_phrase", "جارویس").apply()
                reply("فرمان بیدارباش به جارویس برگشت.")
            }
            .setNegativeButton("لغو", null).show()
    }


    // Local diagnostic log; private to this app and never uploaded automatically.
    private fun recordJarvisError(source: String, error: Throwable) {
        try {
            val file = java.io.File(filesDir, "jarvis_diagnostics.log")
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(java.util.Date())
            synchronized(this) {
                file.appendText("\\n[" + stamp + "] " + source + ": " + error.javaClass.simpleName + ": " + error.message + "\\n" + android.util.Log.getStackTraceString(error).take(12000) + "\\n")
                if (file.length() > 512000L) file.writeText(file.readText().takeLast(256000))
            }
        } catch (_: Exception) {}
    }

    private fun diagnosticReport(): String {
        fun granted(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        fun state(ok: Boolean, good: String = "سالم", bad: String = "نیازمند بررسی") = if (ok) "✓ $good" else "✗ $bad"
        val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val micOk = granted(Manifest.permission.RECORD_AUDIO)
        val noticeOk = android.os.Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)
        val contactsOk = granted(Manifest.permission.READ_CONTACTS)
        val phoneOk = granted(Manifest.permission.CALL_PHONE)
        val smsOk = granted(Manifest.permission.SEND_SMS)
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)
        val wakeRunning = isWakeServiceRunning()
        val wakeWanted = prefs.getBoolean("wake_mode_enabled", false)
        val whisperOk = whisperModelFile.isFile && whisperModelFile.length() > 15000000L
        val localOk = isValidGguf(localModelFile, 100000000L)
        val faVoice = try { tts.voices?.any { it.locale.language == "fa" } == true } catch (_: Exception) { false }
        val outputReady = ttsReady || cloudTts.isConfigured()
        val speechRecognitionOk = try { SpeechRecognizer.isRecognitionAvailable(this) } catch (_: Exception) { false }
        val speechProviders = try {
            packageManager.queryIntentServices(Intent(android.speech.RecognitionService.SERVICE_INTERFACE), PackageManager.MATCH_ALL)
                .map { it.serviceInfo.packageName }.distinct().joinToString().ifBlank { "سرویس مشخصی پیدا نشد" }
        } catch (_: Exception) { "قابل شناسایی نیست" }
        val internetOk = try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val network = cm.activeNetwork
            val caps = network?.let { cm.getNetworkCapabilities(it) }
            caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) { false }
        val textInputOk = ::input.isInitialized
        val version = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "نامشخص" } catch (_: Exception) { "نامشخص" }
        val logFile = java.io.File(filesDir, "jarvis_diagnostics.log")
        val errorText = try { if (logFile.isFile) logFile.readText().takeLast(12000) else "خطای ثبت‌شده‌ای وجود ندارد." } catch (_: Exception) { "خواندن فایل خطا ممکن نشد." }
        return buildString {
            appendLine("گزارش عیب‌یابی JARVIS")
            appendLine("نسخه: $version")
            appendLine("گوشی: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} / اندروید ${android.os.Build.VERSION.RELEASE}")
            appendLine()
            appendLine("وضعیت بخش‌ها:")
            appendLine("ورودی متنی و صفحه چت: ${state(textInputOk)}")
            appendLine("مجوز میکروفون: ${state(micOk)}")
            appendLine("مجوز اعلان‌ها: ${state(noticeOk)}")
            appendLine("موتور تشخیص گفتار اندروید (اولویت اصلی): ${state(speechRecognitionOk)}")
            appendLine("سرویس‌های نصب‌شده گفتار: $speechProviders")
            appendLine("اینترنت معتبر: ${state(internetOk)}")
            appendLine("خطای اخیر گفتار: ${lastSpeechError.ifBlank { "موردی ثبت نشده" }}")
            appendLine("مدل Whisper آفلاین (برای گوش‌به‌زنگ): ${state(whisperOk)} / حجم: ${whisperModelFile.length()} بایت")
            appendLine("اجرای سرویس گوش‌به‌زنگ: ${state(wakeRunning)}")
            appendLine("تنظیم گوش‌به‌زنگ: ${state(wakeWanted, "فعال", "خاموش")}")
            appendLine("محدودیت باتری برداشته شده: ${state(batteryOk)}")
            appendLine("دسترسی مخاطبین: ${state(contactsOk)}")
            appendLine("مجوز تماس: ${state(phoneOk)}")
            appendLine("مجوز ارسال پیامک: ${state(smsOk)}")
            appendLine("مدل هوش مصنوعی محلی: ${state(localOk)} / بارگذاری‌شده: ${state(localAi.isLoaded())}")
            appendLine()
            appendLine("وضعیت صدای خروجی (فقط بررسی؛ تنظیمات صدا تغییر داده نمی‌شود):")
            appendLine("موتور گفتار آماده: ${state(outputReady)}")
            appendLine("صدای فارسی نصب‌شده روی گوشی: ${state(faVoice)}")
            appendLine("صدای فارسی آنلاین تنظیم‌شده: ${state(cloudTts.isConfigured())}")
            appendLine()
            appendLine("خطاهای ثبت‌شده اخیر:")
            appendLine(errorText)
            appendLine()
            appendLine("راهنما: علامت ✓ یعنی آن مورد در زمان بررسی در دسترس بوده است؛ علامت ✗ یعنی باید بررسی یا فعال شود.")
            appendLine("حریم خصوصی: گزارش فقط با انتخاب خودت از طریق اشتراک‌گذاری ارسال می‌شود.")
        }
    }

    private fun showJarvisDiagnostics() {
        val report = try { diagnosticReport() } catch (e: Exception) {
            recordJarvisError("diagnostic_report", e)
            "گزارش‌گیری با خطا روبه‌رو شد: " + (e.message ?: "خطای ناشناخته")
        }
        val view = ScrollView(this).apply {
            addView(TextView(this@MainActivity).apply {
                text = report
                textSize = 12f
                setTextColor(Color.WHITE)
                setPadding(dp(16), dp(12), dp(16), dp(12))
                textDirection = View.TEXT_DIRECTION_FIRST_STRONG_LTR
            })
        }
        AlertDialog.Builder(this).setTitle("سلامت و عیب‌یابی JARVIS")
            .setView(view)
            .setPositiveButton("ارسال گزارش") { _, _ -> shareJarvisDiagnosticReport() }
            .setNeutralButton("تعمیر خودکار") { _, _ -> diagnoseAndRepairJarvis() }
            .setNegativeButton("بستن", null).show()
        val lines = report.lines()
        val statusLines = lines.filter { it.startsWith("✗") || it.startsWith("✓") }
        val errorIndex = lines.indexOfFirst { it.contains("خطاهای ثبت‌شده اخیر") }
        val recentErrors = if (errorIndex >= 0) lines.drop(errorIndex + 1)
            .filter { it.isNotBlank() && !it.startsWith("راهنما:") && !it.startsWith("حریم خصوصی:") }
            .takeLast(5).joinToString("؛ ") { it.take(180) } else ""
        val spoken = buildString {
            append("گزارش عیب‌یابی جارویس. ")
            statusLines.forEach { append(it).append(". ") }
            if (recentErrors.isNotBlank()) append("خطاهای اخیر: ").append(recentErrors)
            else append("خطای ثبت‌شده‌ای در گزارش پیدا نشد.")
        }.take(2600)
        speak(spoken)
    }

    private fun shareJarvisDiagnosticReport() {
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "گزارش عیب‌یابی JARVIS")
                putExtra(Intent.EXTRA_TEXT, diagnosticReport())
            }
            startActivity(Intent.createChooser(send, "گزارش را با ChatGPT یا برنامه دلخواه به اشتراک بگذار"))
        } catch (e: Exception) {
            recordJarvisError("share_diagnostic_report", e)
            Toast.makeText(this, "اشتراک‌گذاری گزارش ممکن نشد.", Toast.LENGTH_LONG).show()
        }
    }

    private fun diagnoseAndRepairJarvis() {
        try {
            val missingMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            val missingNotice = android.os.Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            if (missingMic || missingNotice) {
                showPermissionCenter()
                reply("برای تعمیر کامل، مجوز میکروفون و اعلان را از صفحه اندروید تأیید کن.")
                return
            }
            if (!whisperModelFile.isFile || whisperModelFile.length() <= 15000000L) {
                if (!localAi.isLoaded() && isValidGguf(localModelFile, 100000000L)) autoLoadLocalModel()
                AlertDialog.Builder(this).setTitle("مدل گفتار نصب نیست")
                    .setMessage("برای فعال شدن گوش‌به‌زنگ، مدل Whisper را از تنظیمات جارویس دانلود کن.")
                    .setPositiveButton("تنظیمات جارویس") { _, _ -> openJarvisSettingsSafely() }
                    .setNegativeButton("بستن", null).show()
                return
            }

            // The user explicitly requested hands-free standby. Self-repair restores that
            // preference and restarts the foreground microphone service while the Activity is visible.
            wakeMode = true
            prefs.edit().putBoolean("wake_mode_enabled", true).apply()
            if (isWakeServiceRunning()) stopService(Intent(this, WakeWordService::class.java))
            window.decorView.postDelayed({
                startWakeServiceNow()
                window.decorView.postDelayed({
                    if (isWakeServiceRunning()) {
                        reply("سرویس گوش‌به‌زنگ راه‌اندازی شد. اگر با خاموش شدن صفحه قطع شد، اجازه باتری را هم فعال کن.")
                    } else {
                        wakeMode = false
                        prefs.edit().putBoolean("wake_mode_enabled", false).apply()
                        recordJarvisError("self_repair_verify",
                            IllegalStateException("Foreground wake service did not appear in running services after start request"))
                        reply("تعمیر کامل نشد؛ سرویس گوش‌به‌زنگ بالا نیامد. گزارش خطا ثبت شد؛ گزارش عیب‌یابی را ارسال کن.")
                    }
                }, 2500)
            }, 700)
            if (!localAi.isLoaded() && isValidGguf(localModelFile, 100000000L)) autoLoadLocalModel()
            offerBatteryUnrestrictedForWake()
        } catch (e: Exception) {
            recordJarvisError("self_repair", e)
            reply("تعمیر خودکار کامل نشد؛ خطا در گزارش داخلی ثبت شد.")
        }
    }

    private fun offerBatteryUnrestrictedForWake() {
        if (android.os.Build.VERSION.SDK_INT < 23) return
        val power = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        if (power.isIgnoringBatteryOptimizations(packageName)) return
        AlertDialog.Builder(this)
            .setTitle("اجازه اجرای پایدار در پس‌زمینه")
            .setMessage("برای اینکه JARVIS هنگام خاموش بودن صفحه و در حالت آماده‌باش متوقف نشود، محدودیت باتری را بردار. اندروید صفحه تأیید خودش را نمایش می‌دهد و تصمیم نهایی با توست.")
            .setPositiveButton("باز کردن اجازه باتری") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                } catch (_: Exception) {
                    showBackgroundPersistenceOptions()
                }
            }
            .setNegativeButton("بعداً", null)
            .show()
    }

    private fun showAboutJarvis() {
        AlertDialog.Builder(this).setTitle("درباره JARVIS")
            .setMessage("دستیار هوشمند فارسی با گفتگوی متنی، ورودی و خروجی صوتی، هوش محلی و اتصال آنلاین اختیاری.")
            .setPositiveButton("باشه", null).show()
    }

    private fun showTtsHelp() {
        AlertDialog.Builder(this).setTitle("فعال‌سازی صدای فارسی")
            .setMessage("اگر موتور گفتار گوشی فارسی ندارد، از گزینه «تنظیم صدای فارسی آنلاین» استفاده کن. این قابلیت به کلید جداگانه ElevenLabs نیاز دارد؛ کلید Groq برای تولید صدای فارسی پشتیبانی نمی‌شود.")
            .setPositiveButton("تنظیم صدای فارسی آنلاین") { _, _ -> showPersianCloudTtsSettings() }
            .setNegativeButton("تنظیمات گفتار گوشی") { _, _ ->
                try { startActivity(Intent("com.android.settings.TTS_SETTINGS")) }
                catch (_: Exception) { openSettings(Settings.ACTION_SETTINGS) }
            }.show()
    }

    private fun showPersianCloudTtsSettings() {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(4)) }
        val key = EditText(this).apply {
            hint = "کلید API سرویس صدای فارسی ElevenLabs"
            setText(cloudTts.apiKey())
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            textSize = 13f
        }
        val voice = EditText(this).apply {
            hint = "شناسه صدای مردانه (اختیاری؛ پیش‌فرض Adam)"
            setText(cloudTts.voiceId())
            textSize = 13f
        }
        panel.addView(TextView(this).apply {
            text = "برای گفتار فارسی آنلاین از مدل Eleven v3 و صدای مردانه Adam استفاده می‌شود. صدای فارسی گوشی لازم نیست. کلید API فقط روی گوشی ذخیره می‌شود؛ شناسه پیش‌فرض به‌صورت خودکار تنظیم شده و معمولاً نیازی به تغییر آن نیست."
            setTextColor(Color.LTGRAY); textSize = 13f
        })
        panel.addView(TextView(this).apply {
            text = "دریافت کلید: elevenlabs.io/app/developers/api-keys"
            setTextColor(Color.CYAN); textSize = 13f; setPadding(0, dp(8), 0, dp(8))
            setOnClickListener { try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://elevenlabs.io/app/developers/api-keys"))) } catch (_: Exception) {} }
        })
        panel.addView(key); panel.addView(voice)
        AlertDialog.Builder(this).setTitle("صدای فارسی JARVIS").setView(panel)
            .setPositiveButton("ذخیره") { _, _ ->
                cloudTts.saveConfig(key.text.toString(), voice.text.toString())
                if (cloudTts.isConfigured()) {
                    val queued = pendingSpeech
                    pendingSpeech = null
                    reply(queued?.takeIf { it.isNotBlank() } ?: "صدای فارسی آنلاین ذخیره شد؛ سلام قربان، در خدمتم.")
                } else reply("کلید API و شناسه صدا را کامل وارد کن.")
            }
            .setNeutralButton("پاک‌کردن") { _, _ -> cloudTts.saveConfig("", ""); reply("صدای فارسی آنلاین غیرفعال شد.") }
            .setNegativeButton("بستن", null).show()
    }

    private fun weightParams() = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(3, 3, 3, 3) }
    private fun actionButton(label: String, content: String, action: () -> Unit): Button = Button(this).apply {
        text = label
        textSize = 17f
        isAllCaps = false
        setTextColor(Color.rgb(239, 241, 255))
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        stateListAnimator = null
        background = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.rgb(42, 38, 91), Color.rgb(24, 30, 65))
        ).apply {
            cornerRadius = dp(15).toFloat()
            setStroke(dp(1), Color.rgb(89, 94, 165))
        }
        setPadding(dp(8), dp(5), dp(8), dp(5))
        contentDescription = content
        setOnClickListener { action() }
    }

    private fun addLog(who: String, message: String) {
        val wasNearBottom = if (::chatScroll.isInitialized) {
            val child = chatScroll.getChildAt(0)
            child == null || child.height - (chatScroll.scrollY + chatScroll.height) <= dp(48)
        } else true
        log.append("\n\n$who: $message")
        // Keep the newest message in view unless the user is deliberately reading older messages.
        if (::chatScroll.isInitialized && wasNearBottom) chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun sendTextMessage() {
        val message = input.text?.toString()?.trim().orEmpty()
        if (message.isBlank()) return
        input.setText("")
        addLog("شما", message)
        addConversationMessage("user", message)
        handleCommand(message)
    }

    private fun showPermissionCenter() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 8, 24, 8)
        }
        val explanation = TextView(this).apply {
            text = "مجوزها را خود برنامه آماده می‌کند و صفحه رسمی اندروید را باز می‌کند. هیچ مجوزی مخفیانه یا خودکار تأیید نمی‌شود. پس از انتخاب «اجازه دادن» یا فعال‌سازی در تنظیمات، به JARVIS برگرد و «مجوز داده شد / بررسی دوباره» را بزن."
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 12)
        }
        content.addView(explanation)
        permissionStatusView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.rgb(150, 235, 190))
            setPadding(0, 4, 0, 12)
        }
        content.addView(permissionStatusView)
        val runtimeButton = Button(this).apply {
            text = "۱) اجازه میکروفون و دوربین (چراغ‌قوه)"
            isAllCaps = false
            setOnClickListener { requestCorePermissionsNow() }
        }
        content.addView(runtimeButton)
        val writeButton = Button(this).apply {
            text = "۲) اجازه تغییر تنظیمات سیستم (روشنایی)"
            isAllCaps = false
            setOnClickListener { requestWriteSettings() }
        }
        content.addView(writeButton)
        val dndButton = Button(this).apply {
            text = "۳) اجازه حالت مزاحم نشو"
            isAllCaps = false
            setOnClickListener { openDndPermissionSettings() }
        }
        content.addView(dndButton)
        val verifyButton = Button(this).apply {
            text = "✓ مجوز داده شد / بررسی دوباره"
            isAllCaps = false
            setOnClickListener { updatePermissionStatus(); reply("وضعیت مجوزها بررسی شد") }
        }
        content.addView(verifyButton)
        val persistenceButton = Button(this).apply {
            text = "۴) پایداری سرویس در پس‌زمینه (باتری / شروع خودکار)"
            isAllCaps = false
            setOnClickListener { showBackgroundPersistenceOptions() }
        }
        content.addView(persistenceButton)
        content.addView(Button(this).apply {
            text = "۵) اجازه اعلان‌های JARVIS"
            isAllCaps = false
            setOnClickListener {
                if (android.os.Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 107)
                else reply("مجوز اعلان‌ها از قبل فعال است")
            }
        })
        updatePermissionStatus()
        AlertDialog.Builder(this)
            .setTitle("مرکز مجوزهای JARVIS")
            .setView(content)
            .setPositiveButton("بستن", null)
            .show()
    }

    private fun startFirstLaunchPermissionFlow() {
        if (prefs.getBoolean("initial_permissions_prompted", false)) return
        prefs.edit().putBoolean("initial_permissions_prompted", true).apply()
        firstLaunchPermissionFlowPending = true
        addLog("JARVIS", "برای فعال‌سازی امکانات صوتی و کنترلی، مجوزهای لازم را درخواست می‌کنم.")
        requestCorePermissionsNow()
    }

    private fun finishFirstLaunchPermissionFlow() {
        if (!firstLaunchPermissionFlowPending) return
        firstLaunchPermissionFlowPending = false
        updatePermissionStatus()
        showPermissionCenter()
    }

    private fun requestCorePermissionsNow() {
        val requested = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.SEND_SMS
        )
        if (android.os.Build.VERSION.SDK_INT >= 33) requested.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = requested.distinct().filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            updatePermissionStatus()
            finishFirstLaunchPermissionFlow()
            return
        }
        ActivityCompat.requestPermissions(this, missing.toTypedArray(), requestCorePermissions)
    }

    private fun showBackgroundPersistenceOptions() {
        val choices = arrayOf("حذف محدودیت بهینه‌سازی باتری", "باز کردن تنظیمات شروع خودکار شیائومی", "اجازه نمایش JARVIS روی صفحه قفل", "صفحه اطلاعات برنامه")
        AlertDialog.Builder(this).setTitle("پایداری JARVIS")
            .setItems(choices) { _, which ->
                when (which) {
                    0 -> {
                        try {
                            if (android.os.Build.VERSION.SDK_INT >= 23) {
                                val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
                                if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                                } else reply("محدودیت بهینه‌سازی باتری قبلاً برداشته شده است")
                            }
                        } catch (_: Exception) { openAppDetails() }
                    }
                    1 -> {
                        try {
                            val intent = Intent().apply {
                                component = android.content.ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(intent)
                        } catch (_: Exception) { openAppDetails() }
                    }
                    2 -> {
                        if (android.os.Build.VERSION.SDK_INT >= 34) {
                            try { startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName"))) }
                            catch (_: Exception) { openAppDetails() }
                        } else reply("این مجوز در نسخه اندروید گوشی تو نیاز نیست.")
                    }
                    else -> openAppDetails()
                }
            }.setNegativeButton("بستن", null).show()
    }

    private fun openAppDetails() {
        try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
        catch (_: Exception) { openSettings(Settings.ACTION_SETTINGS) }
    }

    private fun openDndPermissionSettings() {
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        } catch (_: Exception) {
            reply("صفحه مجوز مزاحم نشو در این نسخه اندروید باز نشد")
        }
    }

    private fun hasDndAccess(): Boolean {
        val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
        return android.os.Build.VERSION.SDK_INT < 23 || nm.isNotificationPolicyAccessGranted
    }

    private fun updatePermissionStatus() {
        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val camera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val write = Settings.System.canWrite(this)
        val dnd = hasDndAccess()
        val notifications = android.os.Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        permissionStatusView?.text = "وضعیت فعلی:\n${if (mic) "✓" else "○"} میکروفون\n${if (camera) "✓" else "○"} دوربین / چراغ‌قوه\n${if (notifications) "✓" else "○"} اعلان‌ها\n${if (write) "✓" else "○"} تغییر تنظیمات سیستم / روشنایی\n${if (dnd) "✓" else "○"} حالت مزاحم نشو\n\nعلامت ✓ یعنی مجوز فعال است."
    }

    override fun onResume() {
        super.onResume()
        activityVisible = true
        updatePermissionStatus()
        if (::status.isInitialized) {
            val result = prefs.getString("last_automation_result", "").orEmpty()
            val resultAt = prefs.getLong("last_automation_result_at", 0L)
            if (result.isNotBlank() && System.currentTimeMillis() - resultAt < 120000L) {
                status.text = if (result == "success") "آخرین فرمان در برنامه مقصد اجرا شد." else "آخرین فرمان در برنامه مقصد اجرا نشد."
                prefs.edit().remove("last_automation_result").remove("last_automation_result_at").apply()
            } else if (isAutomationEnabled()) status.text = "کنترل برنامه‌ها آماده است."
        }
        if (!automationResultReceiverRegistered) {
            ContextCompat.registerReceiver(this, automationResultReceiver, IntentFilter(JarvisAccessibilityService.ACTION_RESULT), ContextCompat.RECEIVER_NOT_EXPORTED)
            automationResultReceiverRegistered = true
        }
        scanGrantedDownloadFolder()
        if (!wakeReceiverRegistered) {
            ContextCompat.registerReceiver(this, wakeDetectedReceiver,
                IntentFilter(WakeWordService.ACTION_WAKE_DETECTED), ContextCompat.RECEIVER_NOT_EXPORTED)
            wakeReceiverRegistered = true
        }
        wakeMode = prefs.getBoolean("wake_mode_enabled", false)
        handleWakeIntent(intent)
        if (wakeMode && !voiceSessionActive && !wakePromptPending && !isWakeServiceRunning()) startWakeServiceNow()
        if (voiceSessionActive && !androidRecognitionActive && !voiceCaptureActive.get() && !isJarvisSpeaking()) {
            android.os.Handler(mainLooper).postDelayed({
                if (voiceSessionActive && activityVisible && !isJarvisSpeaking()) beginListening()
            }, 700)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleWakeIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun handleWakeIntent(source: Intent?) {
        if (source?.getBooleanExtra(EXTRA_WAKE_DETECTED, false) == true) {
            source.removeExtra(EXTRA_WAKE_DETECTED)
            if (!wakePromptPending) {
                wakePromptPending = true
                if (activityVisible && !isFinishing) reply("بله قربان، گوش می‌دهم.")
            }
        }
    }

    override fun onPause() {
        activityVisible = false
        if (wakeReceiverRegistered) {
            try { unregisterReceiver(wakeDetectedReceiver) } catch (_: Exception) {}
            wakeReceiverRegistered = false
        }
        if (automationResultReceiverRegistered) {
            try { unregisterReceiver(automationResultReceiver) } catch (_: Exception) {}
            automationResultReceiverRegistered = false
        }
        if (voiceSessionActive) {
            // Hand off from the foreground conversation to the persistent wake-word
            // service when the app is backgrounded or the screen is turned off.
            voiceSessionActive = false
            androidRecognitionActive = false
            destroySpeechRecognizer()
            try { voiceDialog?.dismiss() } catch (_: Exception) {}
            voiceDialog = null
            voiceOrb = null
            if (prefs.getBoolean("wake_mode_enabled", false)) startWakeServiceNow()
        } else if (androidRecognitionActive) {
            androidRecognitionActive = false
            destroySpeechRecognizer()
        }
        super.onPause()
    }

    private fun toggleVoiceConversation() {
        if (voiceSessionActive) {
            voiceSessionActive = false
            androidRecognitionActive = false
            destroySpeechRecognizer()
            if (wakeWasRunningBeforeVoiceSession && prefs.getBoolean("wake_mode_enabled", true)) {
                wakeWasRunningBeforeVoiceSession = false
                startWakeServiceNow()
            }
            try { tts.stop() } catch (_: Exception) {}
            try { cloudPlayer?.stop(); cloudPlayer?.release() } catch (_: Exception) {}
            cloudPlayer = null
            voiceDialog?.dismiss()
            voiceDialog = null
            voiceOrb = null
            chatShellView?.visibility = View.VISIBLE
            chatComposerView?.visibility = View.VISIBLE
            setJarvisMode(JarvisOrbView.Mode.IDLE)
            status.text = "مکالمه صوتی بسته شد؛ حالت چت فعال است."
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), requestMic)
            return
        }
        wakeWasRunningBeforeVoiceSession = isWakeServiceRunning()
        if (wakeWasRunningBeforeVoiceSession) stopService(Intent(this, WakeWordService::class.java))
        voiceSessionActive = true
        liveRecognitionFailures = 0
        lastSpeechError = ""
        liveRetryTask?.let { speechWatchdog.removeCallbacks(it) }; liveRetryTask = null
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(12), dp(18), dp(16))
            setBackgroundColor(Color.rgb(3, 7, 20))
        }
        val orb = JarvisOrbView(this).also { voiceOrb = it }
        orb.setOnClickListener { if (isJarvisSpeaking()) interruptSpeechAndListen() else toggleVoiceConversation() }
        panel.addView(orb, LinearLayout.LayoutParams(-1, dp(300)))
        panel.addView(TextView(this).apply {
            text = "مکالمه زنده فعال است"
            textSize = 15f; gravity = Gravity.CENTER
            setTextColor(Color.rgb(105, 235, 190))
            setPadding(0, dp(8), 0, dp(14))
        })
        panel.addView(Button(this).apply {
            text = "پایان مکالمه"; isAllCaps = false
            setOnClickListener { toggleVoiceConversation() }
        }, LinearLayout.LayoutParams(-1, dp(50)))
        voiceDialog = AlertDialog.Builder(this)
            .setTitle("JARVIS · مکالمه صوتی زنده")
            .setView(panel)
            .setOnCancelListener { if (voiceSessionActive) toggleVoiceConversation() }
            .create()
        voiceDialog?.show()
        voiceDialog?.window?.setLayout((resources.displayMetrics.widthPixels * 0.92f).toInt(), -2)
        beginListening()
    }

    private fun beginListening() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), requestMic)
            return
        }
        if (androidRecognitionActive) {
            val elapsed = android.os.SystemClock.elapsedRealtime() - androidRecognitionStartedAtMs
            if (androidRecognitionStartedAtMs > 0L && elapsed > 30000L) {
                recordJarvisError("speech_watchdog_timeout", IllegalStateException("Android recognizer exceeded 30 seconds"))
                androidRecognitionActive = false
                destroySpeechRecognizer()
                lastSpeechError = "موتور گفتار پاسخ نداد؛ تلاش مجدد."
                if (voiceSessionActive) scheduleLiveRecognitionRetry(900L)
            } else return
        }
        if (voiceCaptureActive.get()) {
            val captureAge = android.os.SystemClock.elapsedRealtime() - voiceCaptureStartedAtMs
            if (voiceCaptureStartedAtMs > 0L && captureAge > 45000L) {
                // A native/offline transcription can occasionally stall without returning.
                // Invalidate that turn so it cannot execute late, and release the UI lock.
                voiceCaptureGeneration.incrementAndGet()
                voiceCaptureStartedAtMs = 0L
                voiceCaptureActive.set(false)
                if (!voiceSessionActive) status.text = "تبدیل صدای قبلی متوقف شد؛ دوباره گوش می‌دهم…"
            } else {
                if (!voiceSessionActive) status.text = "صدای قبلی هنوز در حال پردازش است؛ کمی صبر کن…"
                speechWatchdog.postDelayed({
                    if (activityVisible && !isFinishing && !voiceCaptureActive.get() &&
                        !androidRecognitionActive && !isJarvisSpeaking()) beginListening()
                }, 1200L)
                return
            }
        }
        // Android system speech provider is primary. Whisper remains for wake-word standby only.
        val available = try { SpeechRecognizer.isRecognitionAvailable(this) } catch (_: Exception) { false }
        if (available) startAndroidSpeechRecognition() else {
            lastSpeechError = "موتور تشخیص گفتار اندروید در دسترس نیست."
            recordJarvisError("speech_service_unavailable", IllegalStateException(lastSpeechError))
            setJarvisMode(JarvisOrbView.Mode.IDLE)
            status.text = lastSpeechError + " سرویس گفتار فارسی گوشی را فعال کن."
            if (voiceSessionActive) scheduleLiveRecognitionRetry(2500L)
        }
    }

    private fun startAndroidSpeechRecognition() {
        try {
            speechRecognizer?.destroy()
            // Respect the speech provider selected in Android settings; prioritize the Persian system engine.
            val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer = recognizer
            androidRecognitionActive = true
            androidRecognitionStartedAtMs = android.os.SystemClock.elapsedRealtime()
            setJarvisMode(JarvisOrbView.Mode.LISTENING)
            if (!voiceSessionActive) status.text = "در حال گوش‌دادن؛ فارسی صحبت کن…"
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    runOnUiThread { if (androidRecognitionActive && !voiceSessionActive) status.text = "JARVIS گوش می‌دهد؛ صحبت کن…" }
                }
                override fun onBeginningOfSpeech() {
                    runOnUiThread { if (androidRecognitionActive && !voiceSessionActive) status.text = "صدایت دریافت شد…" }
                }
                override fun onRmsChanged(rmsdB: Float) {
                    val level = ((rmsdB + 2f) / 14f).coerceIn(0f, 1f)
                    runOnUiThread { if (androidRecognitionActive && ::orbView.isInitialized) orbView.setAudioLevel(level) }
                }
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    runOnUiThread {
                        if (androidRecognitionActive) {
                            liveTimeoutTask?.let { speechWatchdog.removeCallbacks(it) }
                            setJarvisMode(JarvisOrbView.Mode.THINKING)
                            status.text = if (voiceSessionActive) "" else "در حال تبدیل گفتار فارسی به متن…"
                        }
                    }
                }
                override fun onError(error: Int) {
                    runOnUiThread {
                        if (!androidRecognitionActive || isFinishing) return@runOnUiThread
                        androidRecognitionActive = false
                        androidRecognitionStartedAtMs = 0L
                        liveTimeoutTask?.let { speechWatchdog.removeCallbacks(it) }
                        destroySpeechRecognizer()
                        val reason = when (error) {
                            SpeechRecognizer.ERROR_NETWORK -> "خطای شبکه"
                            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "پایان مهلت اینترنت"
                            SpeechRecognizer.ERROR_NO_MATCH -> "گفتار تشخیص داده نشد"
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "صدایی دریافت نشد"
                            SpeechRecognizer.ERROR_AUDIO -> "خطای میکروفون"
                            SpeechRecognizer.ERROR_CLIENT -> "خطای موتور گفتار"
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "موتور گفتار مشغول است"
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "مجوز میکروفون کافی نیست"
                            else -> "خطای شماره $error"
                        }
                        lastSpeechError = "$reason (کد $error)"
                        recordJarvisError("android_speech_error", IllegalStateException(lastSpeechError))
                        voiceOrb?.setAudioLevel(0f)
                        if (voiceSessionActive) {
                            setJarvisMode(JarvisOrbView.Mode.LISTENING)
                            status.text = "اتصال گفتار ناپایدار شد؛ در حال اتصال مجدد…"
                            scheduleLiveRecognitionRetry((700L * (1 shl liveRecognitionFailures.coerceAtMost(3))).coerceAtMost(5000L))
                        } else {
                            setJarvisMode(JarvisOrbView.Mode.IDLE)
                            status.text = "تشخیص گفتار ناموفق بود: $reason. اینترنت و موتور فارسی اندروید را بررسی کن."
                        }
                    }
                }
                override fun onResults(results: Bundle?) {
                    runOnUiThread {
                        if (!androidRecognitionActive || isFinishing) return@runOnUiThread
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()?.trim().orEmpty()
                        androidRecognitionActive = false
                        destroySpeechRecognizer()
                        liveTimeoutTask?.let { speechWatchdog.removeCallbacks(it) }
                        if (text.length >= 2) {
                            liveRecognitionFailures = 0
                            lastSpeechError = ""
                            if (::orbView.isInitialized) orbView.setAudioLevel(0f)
                            if (!voiceSessionActive) {
                                addLog("شما", text)
                                addConversationMessage("user", text)
                            }
                            handleCommand(text)
                            if (voiceSessionActive) resumeVoiceAfterCommand()
                        } else {
                            lastSpeechError = "موتور گفتار نتیجه متنی برنگرداند."
                            recordJarvisError("android_speech_empty_result", IllegalStateException(lastSpeechError))
                            if (voiceSessionActive) scheduleLiveRecognitionRetry(500L)
                            else {
                                setJarvisMode(JarvisOrbView.Mode.IDLE)
                                status.text = "متنی دریافت نشد؛ دوباره تلاش کن."
                            }
                        }
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fa-IR")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "fa-IR")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, if (voiceSessionActive) 1400L else 700L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, if (voiceSessionActive) 1000L else 450L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, if (voiceSessionActive) 400L else 250L)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            }
            recognizer.startListening(intent)
            liveTimeoutTask?.let { speechWatchdog.removeCallbacks(it) }
            val timeout = Runnable {
                if (voiceSessionActive && androidRecognitionActive && activityVisible && !isFinishing) {
                    androidRecognitionActive = false
                    recordJarvisError("speech_no_callback_timeout", IllegalStateException("No callback from Android speech provider"))
                    destroySpeechRecognizer()
                    lastSpeechError = "موتور گفتار پاسخ نداد."
                    scheduleLiveRecognitionRetry(900L)
                }
            }
            liveTimeoutTask = timeout
            speechWatchdog.postDelayed(timeout, 30000L)
        } catch (e: Exception) {
            androidRecognitionActive = false
            destroySpeechRecognizer()
            lastSpeechError = e.message ?: e.javaClass.simpleName
            recordJarvisError("android_speech_start", e)
            if (voiceSessionActive) scheduleLiveRecognitionRetry(1500L)
            else { setJarvisMode(JarvisOrbView.Mode.IDLE); status.text = "شروع موتور گفتار ناموفق بود: $lastSpeechError" }
        }
    }

    private fun scheduleLiveRecognitionRetry(delayMs: Long) {
        if (!voiceSessionActive || !activityVisible || isFinishing) return
        liveRetryTask?.let { speechWatchdog.removeCallbacks(it) }
        liveRecognitionFailures = (liveRecognitionFailures + 1).coerceAtMost(5)
        val task = Runnable {
            liveRetryTask = null
            if (voiceSessionActive && activityVisible && !isFinishing &&
                !androidRecognitionActive && !voiceCaptureActive.get() && !isJarvisSpeaking()) beginListening()
        }
        liveRetryTask = task
        speechWatchdog.postDelayed(task, delayMs.coerceIn(400L, 6000L))
    }

    private fun destroySpeechRecognizer() {
        try { speechRecognizer?.cancel() } catch (_: Exception) {}
        try { speechRecognizer?.destroy() } catch (_: Exception) {}
        androidRecognitionActive = false
        androidRecognitionStartedAtMs = 0L
        liveTimeoutTask?.let { speechWatchdog.removeCallbacks(it) }
        liveTimeoutTask = null
        speechRecognizer = null
        if (::orbView.isInitialized) orbView.setAudioLevel(0f)
    }

    private fun startWhisperFallback() {
        if (voiceCaptureActive.get()) return
        if (!WhisperEngine.isAvailable()) {
            reply("سرویس گفتار اندروید در دسترس نیست و موتور آفلاین Whisper هم فعال نیست.")
            return
        }
        if (!whisper.isLoaded()) {
            if (whisperLoadActive.get()) {
                status.text = "مدل آفلاین فارسی هنوز در حال بارگذاری است…"
                return
            }
            if (whisperModelFile.isFile && whisperModelFile.length() > 15000000L) {
                loadWhisperModel(whisperModelFile)
                return
            }
            promptWhisperModelDownload()
            return
        }
        captureAndTranscribe()
    }

    private fun captureAndTranscribe() {
        if (!activityVisible || !whisper.isLoaded()) return
        if (!voiceCaptureActive.compareAndSet(false, true)) {
            status.text = "در حال پردازش صدای قبلی هستم…"
            return
        }
        val captureGeneration = voiceCaptureGeneration.incrementAndGet()
        voiceCaptureStartedAtMs = android.os.SystemClock.elapsedRealtime()
        status.text = "JARVIS گوش می‌دهد؛ واضح و نزدیک صحبت کن."
        setJarvisMode(JarvisOrbView.Mode.LISTENING)
        try {
            voiceExecutor.execute {
                var recorder: AudioRecord? = null
                var recordingStarted = false
                try {
                    val rate = 16000
                    val minBuffer = AudioRecord.getMinBufferSize(
                        rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                    )
                    check(minBuffer > 0) { "ضبط صدای ۱۶ کیلوهرتز در دسترس نیست." }
                    recorder = AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuffer * 2, 12800)
                    )
                    check(recorder.state == AudioRecord.STATE_INITIALIZED) { "میکروفون آماده نشد." }
                    val chunk = ShortArray(320)
                    val samples = ArrayList<Float>(rate * 10)
                    var started = false
                    var silenceMs = 0
                    var elapsedMs = 0
                    recorder.startRecording()
                    recordingStarted = true
                    while (elapsedMs < 12000 && (!started || silenceMs < 900)) {
                        val n = recorder.read(chunk, 0, chunk.size)
                        if (n == AudioRecord.ERROR_INVALID_OPERATION || n == AudioRecord.ERROR_BAD_VALUE ||
                            n == AudioRecord.ERROR_DEAD_OBJECT) {
                            throw IllegalStateException("ارتباط میکروفون قطع شد؛ دوباره تلاش کن.")
                        }
                        if (n <= 0) continue
                        var energy = 0.0
                        for (i in 0 until n) {
                            val sample = chunk[i].toFloat() / 32768f
                            samples.add(sample)
                            energy += chunk[i].toDouble() * chunk[i].toDouble()
                        }
                        val rms = kotlin.math.sqrt(energy / n).toInt()
                        // Higher threshold rejects room noise that Whisper otherwise hallucinates as words.
                        if (rms > 650) {
                            started = true
                            silenceMs = 0
                        } else if (started) {
                            silenceMs += n * 1000 / rate
                        }
                        elapsedMs += n * 1000 / rate
                        val level = (rms / 5000f).coerceIn(0f, 1f)
                        runOnUiThread { if (::orbView.isInitialized) orbView.setAudioLevel(level) }
                    }
                    if (!started) throw IllegalStateException("صدای واضحی دریافت نشد؛ نزدیک‌تر و بلندتر صحبت کن.")
                    if (recordingStarted && recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder.stop()
                        recordingStarted = false
                    }
                    val audio = FloatArray(samples.size) { samples[it] }
                    if (audio.size < rate * 1 / 2) throw IllegalStateException("صدای ضبط‌شده کوتاه بود؛ دوباره بگو.")
                    runOnUiThread {
                        if (::orbView.isInitialized) {
                            orbView.setAudioLevel(0f)
                            setJarvisMode(JarvisOrbView.Mode.THINKING)
                        }
                        status.text = if (voiceSessionActive) "" else "در حال تبدیل صدای فارسی به متن…"
                    }
                    val words = whisper.transcribe(audio).trim()
                    runOnUiThread {
                        if (!activityVisible || captureGeneration != voiceCaptureGeneration.get()) return@runOnUiThread
                        if (words.isNotBlank() && words.length >= 2) {
                            if (!voiceSessionActive) addLog("شما", words)
                            handleCommand(words)
                        } else {
                            status.text = "گفتار واضحی تشخیص داده نشد؛ دوباره صحبت کن."
                            setJarvisMode(JarvisOrbView.Mode.IDLE)
                            if (voiceSessionActive && activityVisible && !isFinishing) {
                                android.os.Handler(mainLooper).postDelayed({
                                    if (voiceSessionActive && activityVisible && !isFinishing && !isJarvisSpeaking()) beginListening()
                                }, 600)
                            }
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (activityVisible) {
                            status.text = "تشخیص صدا ناموفق بود."
                            reply("مشکل میکروفون یا تبدیل گفتار: " + (e.message ?: "خطای ناشناخته"))
                        }
                    }
                } finally {
                    try {
                        if (recordingStarted && recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                            recorder.stop()
                        }
                    } catch (_: Exception) { }
                    try { recorder?.release() } catch (_: Exception) { }
                    if (captureGeneration == voiceCaptureGeneration.get()) {
                        voiceCaptureStartedAtMs = 0L
                        voiceCaptureActive.set(false)
                    }
                    runOnUiThread {
                        if (captureGeneration != voiceCaptureGeneration.get()) return@runOnUiThread
                        if (::orbView.isInitialized) {
                            orbView.setAudioLevel(0f)
                            if (!::tts.isInitialized || !tts.isSpeaking) {
                                setJarvisMode(JarvisOrbView.Mode.IDLE)
                            }
                        }
                        // Re-arm only after AudioRecord is released and the capture lock is cleared.
                        // Previously finishSpeechTurn() could call beginListening() too early,
                        // while voiceCaptureActive was still true, leaving live mode stuck after one turn.
                        if (voiceSessionActive && activityVisible && !isFinishing) {
                            android.os.Handler(mainLooper).postDelayed({
                                if (voiceSessionActive && activityVisible && !isFinishing &&
                                    !voiceCaptureActive.get() && !androidRecognitionActive && !isJarvisSpeaking()) {
                                    beginListening()
                                }
                            }, 350)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            voiceCaptureActive.set(false)
            status.text = "شروع میکروفون ممکن نشد؛ دوباره تلاش کن."
            reply("شروع ضبط صدا ناموفق بود: " + (e.message ?: "خطای ناشناخته"))
        }
    }

    private fun autoLoadWhisperModel() {
        if (whisperModelFile.isFile && whisperModelFile.length() > 15000000L && WhisperEngine.isAvailable()) {
            loadWhisperModel(whisperModelFile)
        }
    }

    private fun promptWhisperModelDownload() {
        showModelDownloadDialog(
            title = "مدل چندزبانه تشخیص گفتار Whisper",
            description = "مدل چندزبانه Whisper Base حدود ۱۴۲ مگابایت است؛ دقت بهتر از Tiny، با مصرف حافظه و زمان پردازش بیشتر. دانلود مستقیم یا دانلود با Chrome و ADM را انتخاب کن.",
            url = WHISPER_MODEL_URL,
            fileName = WHISPER_MODEL_FILENAME,
            isWhisper = true
        )
    }

    private fun showModelDownloadDialog(
        title: String,
        description: String,
        url: String,
        fileName: String,
        isWhisper: Boolean
    ) {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        panel.addView(TextView(this).apply {
            text = description
            textSize = 14f
            setTextColor(Color.rgb(220, 226, 248))
            setLineSpacing(dp(4).toFloat(), 1f)
        })
        panel.addView(TextView(this).apply {
            text = "لینک مستقیم دانلود"
            textSize = 12f
            setTextColor(Color.rgb(154, 174, 238))
            setPadding(0, dp(14), 0, dp(5))
        })
        panel.addView(TextView(this).apply {
            text = url
            textSize = 11f
            setTextColor(Color.rgb(111, 215, 229))
            setTextIsSelectable(true)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = glass(Color.rgb(7, 12, 27), Color.rgb(45, 70, 112), 12)
        })
        panel.addView(Button(this).apply {
            text = "کپی لینک مستقیم"
            isAllCaps = false
            setOnClickListener { copyDirectModelLink(url, fileName) }
        }, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(9) })
        panel.addView(Button(this).apply {
            text = "انتخاب فایل مدل از گوشی"
            isAllCaps = false
            setOnClickListener {
                if (isWhisper) selectWhisperModelFile() else selectLocalModel()
            }
        }, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(5) })

        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(panel)
            .setPositiveButton("باز کردن لینک دانلود") { _, _ ->
                try {
                    val view = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply { addCategory(Intent.CATEGORY_BROWSABLE) }
                    startActivity(Intent.createChooser(view, "دانلود فایل مدل با مرورگر یا ADM"))
                } catch (_: Exception) { copyDirectModelLink(url, fileName) }
            }
            .setNeutralButton("دانلود مستقیم داخل JARVIS") { _, _ ->
                if (isWhisper) enqueueWhisperDownload() else enqueueRecommendedModelDownload()
            }
            .setNegativeButton("بستن", null)
            .create()
        dialog.show()
    }

    private fun copyDirectModelLink(url: String, label: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText(label, url))
        reply("لینک مستقیم کپی شد.")
    }

    private fun ensureDownloadFolderPermissionThenChooseApp() {
        val saved = prefs.getString(PREF_DOWNLOAD_TREE, null)
        if (!saved.isNullOrBlank()) {
            launchExternalModelChooser()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("اتصال خودکار فایل دانلودشده")
            .setMessage("برای اینکه بعد از دانلود با Chrome یا ADM فایل بدون انتخاب دستی وارد JARVIS شود، فقط یک‌بار پوشه Downloads را انتخاب و اجازه دسترسی بده. سپس برنامه فایل مدل را خودکار پیدا و وارد می‌کند.")
            .setPositiveButton("انتخاب پوشه Downloads") { _, _ ->
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                startActivityForResult(intent, requestDownloadFolder)
            }
            .setNegativeButton("لغو", null).show()
    }

    private fun requestDownloadsFolderAccess() {
        AlertDialog.Builder(this)
            .setTitle("اجازه دسترسی به پوشه دانلودها")
            .setMessage("فقط پوشه‌ای که خودت در انتخاب‌گر اندروید مشخص می‌کنی برای JARVIS قابل خواندن می‌شود. دسترسی به بقیه حافظه گوشی داده نمی‌شود. این اجازه برای پیدا کردن و وارد کردن مدل‌های آفلاین استفاده می‌شود.")
            .setPositiveButton("انتخاب پوشه Downloads") { _, _ ->
                try {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                    startActivityForResult(intent, requestDownloadsAccess)
                } catch (e: Exception) {
                    reply("باز کردن انتخاب‌گر پوشه ممکن نشد: ${e.message ?: "خطا"}")
                }
            }
            .setNegativeButton("فعلاً نه", null)
            .show()
    }

    private fun showDownloadedOfflineModels() {
        val raw = prefs.getString(PREF_DOWNLOAD_TREE, null)
        if (raw.isNullOrBlank()) {
            requestDownloadsFolderAccess()
            return
        }
        status.text = "در حال بررسی مدل‌های پوشه Downloads…"
        executor.execute {
            try {
                val files = findOfflineModelDocuments(Uri.parse(raw), 4)
                runOnUiThread {
                    if (files.isEmpty()) {
                        AlertDialog.Builder(this)
                            .setTitle("مدل سازگاری پیدا نشد")
                            .setMessage("در پوشه انتخاب‌شده فایل GGUF برای هوش محلی یا فایل BIN برای Whisper پیدا نکردم. می‌توانی پوشه دیگری انتخاب کنی یا فایل مدل را جداگانه انتخاب کنی.")
                            .setPositiveButton("تغییر پوشه") { _, _ -> requestDownloadsFolderAccess() }
                            .setNegativeButton("بستن", null).show()
                        return@runOnUiThread
                    }
                    val labels = files.map { item ->
                        val size = if (item.length > 0) String.format(Locale.US, "%.1f MB", item.length / 1048576.0) else "اندازه نامشخص"
                        "${item.name}  •  $size"
                    }.toTypedArray()
                    AlertDialog.Builder(this)
                        .setTitle("مدل‌های پیدا‌شده در Downloads")
                        .setItems(labels) { _, which ->
                            val selected = files[which]
                            when {
                                selected.name.endsWith(".gguf", true) -> copyAndLoadLocalModel(selected.uri)
                                selected.name.endsWith(".bin", true) -> importWhisperModel(selected.uri)
                                else -> reply("این نوع فایل هنوز توسط موتور آفلاین فعلی پشتیبانی نمی‌شود.")
                            }
                        }
                        .setNegativeButton("بستن", null).show()
                }
            } catch (e: Exception) {
                runOnUiThread { reply("خواندن پوشه Downloads ناموفق بود: ${e.message ?: "خطا"}") }
            }
        }
    }

    private fun findOfflineModelDocuments(treeUri: Uri, depth: Int): List<ModelDocument> {
        val found = ArrayList<ModelDocument>()
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        fun walk(parentId: String, remaining: Int) {
            if (remaining < 0 || found.size >= 40) return
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
            )
            contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                while (cursor.moveToNext() && found.size < 40) {
                    val id = cursor.getString(idCol)
                    val name = cursor.getString(nameCol) ?: ""
                    val mime = cursor.getString(mimeCol) ?: ""
                    val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        walk(id, remaining - 1)
                    } else if (name.endsWith(".gguf", true) || name.endsWith(".bin", true)) {
                        found.add(ModelDocument(DocumentsContract.buildDocumentUriUsingTree(treeUri, id), name, false, size))
                    }
                }
            }
        }
        walk(rootId, depth)
        return found
    }

    private fun launchExternalModelChooser() {
        val kind = prefs.getString("pending_external_model", "whisper") ?: "whisper"
        val url = if (kind == "qwen") MODEL_URL else WHISPER_MODEL_URL
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply { addCategory(Intent.CATEGORY_BROWSABLE) }
        try {
            startActivity(Intent.createChooser(intent, "برای دانلود مدل JARVIS کدام برنامه را باز کنم؟"))
        } catch (e: Exception) {
            reply("برنامه دانلود سازگار پیدا نشد؛ لینک مستقیم را کپی کن.")
        }
    }

    private data class ModelDocument(val uri: Uri, val name: String, val isDirectory: Boolean, val length: Long)

    private fun scanGrantedDownloadFolder() {
        val raw = prefs.getString(PREF_DOWNLOAD_TREE, null) ?: return
        val treeUri = Uri.parse(raw)
        executor.execute {
            try {
                val kind = prefs.getString("pending_external_model", "") ?: ""
                if (kind.isBlank()) return@execute
                val expected = if (kind == "qwen") MODEL_FILENAME else WHISPER_MODEL_FILENAME
                val found = findModelDocument(treeUri, expected, 4) ?: return@execute
                val target = if (kind == "qwen") localModelFile else whisperModelFile
                if (target.isFile && target.length() == found.length) return@execute
                val temp = java.io.File(target.parentFile, target.name + ".importing")
                target.parentFile?.mkdirs()
                contentResolver.openInputStream(found.uri)?.use { input ->
                    temp.outputStream().buffered(1024 * 1024).use { output -> input.copyTo(output, 1024 * 1024) }
                } ?: throw IllegalStateException("فایل دانلودشده قابل خواندن نیست")
                if (kind == "qwen") {
                    require(temp.length() > 1_000_000_000L) { "فایل GGUF هنوز کامل دانلود نشده است" }
                    temp.inputStream().use { stream ->
                        val magic = ByteArray(4)
                        require(stream.read(magic) == 4 && String(magic, Charsets.US_ASCII) == "GGUF") { "فایل دانلودشده GGUF نیست" }
                    }
                } else require(temp.length() > 50_000_000L) { "فایل Whisper هنوز کامل دانلود نشده است" }
                if (target.exists()) target.delete()
                check(temp.renameTo(target)) { "ذخیره فایل مدل ناموفق بود" }
                prefs.edit().remove("pending_external_model").apply()
                if (kind == "qwen") {
                    prefs.edit().putString("local_model_path", target.absolutePath).putBoolean("local_ai_enabled", true).apply()
                    runOnUiThread { reply("مدل Qwen از پوشه دانلودها به‌صورت خودکار وارد شد؛ در حال فعال‌سازی…"); loadLocalModel(target) }
                } else runOnUiThread { reply("مدل Whisper از پوشه دانلودها به‌صورت خودکار وارد شد؛ در حال بارگذاری…"); loadWhisperModel(target) }
            } catch (e: Exception) {
                runOnUiThread { status.text = "واردسازی خودکار مدل: ${e.message ?: "در انتظار تکمیل دانلود"}" }
            }
        }
    }

    private fun findModelDocument(treeUri: Uri, expectedName: String, depth: Int): ModelDocument? {
        if (depth < 0) return null
        val parentId = try { DocumentsContract.getTreeDocumentId(treeUri) } catch (_: Exception) { return null }
        return findModelDocumentInFolder(treeUri, parentId, expectedName, depth)
    }

    private fun findModelDocumentInFolder(treeUri: Uri, parentId: String, expectedName: String, depth: Int): ModelDocument? {
        if (depth < 0) return null
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )
        contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            while (cursor.moveToNext()) {
                val id = cursor.getString(idCol)
                val name = cursor.getString(nameCol) ?: ""
                val mime = cursor.getString(mimeCol) ?: ""
                val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                if (mime != DocumentsContract.Document.MIME_TYPE_DIR && name == expectedName)
                    return ModelDocument(uri, name, false, size)
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    val nested = findModelDocumentInFolder(treeUri, id, expectedName, depth - 1)
                    if (nested != null) return nested
                }
            }
        }
        return null
    }

    private fun openWhisperInChrome() {
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(WHISPER_MODEL_URL)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            setPackage("com.android.chrome")
        }
        try { startActivity(view) }
        catch (_: Exception) { launchExternalModelChooser() }
    }

    private fun shareWhisperModelLink() {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "مدل فارسی Whisper برای JARVIS")
            putExtra(Intent.EXTRA_TEXT, WHISPER_MODEL_URL)
        }
        startActivity(Intent.createChooser(send, "ارسال لینک با ADM یا برنامه دیگر"))
    }

    private fun copyWhisperModelLink() = copyDirectModelLink(WHISPER_MODEL_URL, WHISPER_MODEL_FILENAME)

    private fun enqueueWhisperDownload() {
        try {
            whisperModelFile.parentFile?.mkdirs()
            val request = DownloadManager.Request(Uri.parse(WHISPER_MODEL_URL))
                .setTitle("دانلود مدل فارسی Whisper")
                .setDescription("مدل تشخیص گفتار فارسی JARVIS")
                .setAllowedOverMetered(true).setAllowedOverRoaming(false)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, WHISPER_MODEL_FILENAME)
            val id = (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            prefs.edit().putLong(KEY_WHISPER_DOWNLOAD_ID, id).apply()
            reply("دانلود مدل فارسی Whisper آغاز شد؛ پس از پایان خودکار بارگذاری می‌شود.")
        } catch (e: Exception) { reply("شروع دانلود Whisper ممکن نشد: " + (e.message ?: "خطا")) }
    }

    private fun selectWhisperModelFile() {
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "application/octet-stream" }
        startActivityForResult(pick, requestWhisperModel)
    }

    private fun importWhisperModel(uri: Uri) {
        status.text = "در حال وارد کردن مدل Whisper…"
        voiceExecutor.execute {
            val temporary = java.io.File(whisperModelFile.parentFile, whisperModelFile.name + ".importing")
            val backup = java.io.File(whisperModelFile.parentFile, whisperModelFile.name + ".backup")
            var oldMoved = false
            try {
                whisperModelFile.parentFile?.mkdirs()
                contentResolver.openInputStream(uri)?.use { input ->
                    temporary.outputStream().buffered(1024 * 1024).use { output -> input.copyTo(output, 1024 * 1024) }
                } ?: throw IllegalStateException("فایل انتخاب‌شده قابل خواندن نیست.")
                require(temporary.isFile && temporary.length() > 15000000L) { "فایل انتخاب‌شده اندازه مدل Whisper را ندارد." }
                if (backup.exists()) backup.delete()
                if (whisperModelFile.exists()) {
                    check(whisperModelFile.renameTo(backup)) { "پشتیبان‌گیری از مدل قبلی ناموفق بود؛ فایل قبلی حفظ شد." }
                    oldMoved = true
                }
                check(temporary.renameTo(whisperModelFile)) { "ذخیره مدل جدید ناموفق بود." }
                try {
                    whisper.load(whisperModelFile.absolutePath)
                } catch (loadError: Exception) {
                    whisperModelFile.delete()
                    if (oldMoved && backup.renameTo(whisperModelFile)) {
                        try { whisper.load(whisperModelFile.absolutePath) } catch (_: Exception) {}
                        oldMoved = false
                    }
                    throw loadError
                }
                if (backup.exists()) backup.delete()
                runOnUiThread { reply("مدل Whisper بارگذاری شد؛ تشخیص گفتار آفلاین آماده است.") }
            } catch (e: Exception) {
                try { temporary.delete() } catch (_: Exception) {}
                if (oldMoved && !whisperModelFile.exists()) {
                    try { backup.renameTo(whisperModelFile) } catch (_: Exception) {}
                }
                runOnUiThread { reply("وارد کردن مدل Whisper ناموفق بود: " + (e.message ?: "خطا") + "؛ مدل قبلی تا حد امکان حفظ شد.") }
            }
        }
    }

    private fun loadWhisperModel(file: java.io.File) {
        if (!whisperLoadActive.compareAndSet(false, true)) {
            status.text = "مدل فارسی در حال آماده‌سازی است…"
            return
        }
        status.text = "در حال بارگذاری مدل فارسی Whisper…"
        try {
            voiceExecutor.execute {
                try {
                    whisper.load(file.absolutePath)
                    runOnUiThread {
                        status.text = "مدل تشخیص فارسی آماده است."
                        if (activityVisible) captureAndTranscribe()
                    }
                } catch (e: Exception) {
                    runOnUiThread { reply("بارگذاری مدل گفتار ناموفق بود: " + (e.message ?: "خطا")) }
                } finally {
                    whisperLoadActive.set(false)
                }
            }
        } catch (e: Exception) {
            whisperLoadActive.set(false)
            reply("صف پردازش صوتی آماده نیست؛ برنامه را دوباره باز کن.")
        }
    }

    private fun handleWhisperDownloadComplete(id: Long) {
        if (id != prefs.getLong(KEY_WHISPER_DOWNLOAD_ID, -1L)) return
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        manager.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
            if (cursor.moveToFirst() && cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) == DownloadManager.STATUS_SUCCESSFUL &&
                whisperModelFile.isFile && whisperModelFile.length() > 15000000L) {
                prefs.edit().remove(KEY_WHISPER_DOWNLOAD_ID).apply()
                loadWhisperModel(whisperModelFile)
            } else { prefs.edit().remove(KEY_WHISPER_DOWNLOAD_ID).apply(); reply("دانلود مدل Whisper کامل یا معتبر نبود.") }
        }
    }

    private fun toggleWakeMode() {
        if (isWakeServiceRunning()) {
            wakeMode = false
            prefs.edit().putBoolean("wake_mode_enabled", false).apply()
            stopService(Intent(this, WakeWordService::class.java))
            reply("گوش‌به‌زنگ خاموش شد")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), requestMic)
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 104)
            return
        }
        startWakeServiceNow()
    }

    private fun startWakeServiceNow() {
        try {
            wakeMode = true
            prefs.edit().putBoolean("wake_mode_enabled", true).apply()
            ContextCompat.startForegroundService(this, Intent(this, WakeWordService::class.java))
            status.text = "گوش‌به‌زنگ فعال است؛ بگو جارویس"
        } catch (_: Exception) {
            wakeMode = false
            prefs.edit().putBoolean("wake_mode_enabled", false).apply()
            reply("فعال‌سازی سرویس ممکن نشد؛ مجوز میکروفون، اعلان و محدودیت باتری را بررسی کن")
        }
    }

    private fun isWakeServiceRunning(): Boolean {
        val manager = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
        return manager.getRunningServices(Int.MAX_VALUE).any { it.service.className == WakeWordService::class.java.name }
    }

    private fun showTtsEnginePicker() {
        val avaAvailable = !findAvaCoreTtsPackage().isNullOrBlank()
        val current = selectedTtsMode()
        val choices = arrayOf(
            if (avaAvailable) "آواکور آفلاین" else "آواکور آفلاین (نصب نیست)",
            "API آنلاین",
            "موتور صدای فعلی گوشی"
        )
        val values = listOf("avacore", "api", "device")
        AlertDialog.Builder(this).setTitle("انتخاب موتور صدای JARVIS")
            .setSingleChoiceItems(choices, values.indexOf(current).coerceAtLeast(0)) { dialog, which ->
                dialog.dismiss()
                if (values[which] == "avacore" && !avaAvailable) {
                    reply("سرویس گفتار آواکور پیدا نشد. ابتدا AvaCore را نصب کن.")
                } else setTtsEngineMode(values[which])
            }
            .setNegativeButton("بستن", null).show()
    }

    private fun showVoicePicker() {
        val voices = try { tts.voices?.filter { it.locale.language == "fa" }?.sortedByDescending { it.quality } ?: emptyList() } catch (_: Exception) { emptyList() }
        if (voices.isEmpty()) {
            AlertDialog.Builder(this).setTitle("صدای فارسی نصب نیست")
                .setMessage("روی این گوشی صدای فارسی محلی پیدا نشد. برای اینکه JARVIS واقعاً فارسی صحبت کند، صدای آنلاین مردانه را تنظیم کن.")
                .setPositiveButton("تنظیم صدای فارسی آنلاین") { _, _ -> showPersianCloudTtsSettings() }
                .setNegativeButton("بستن", null).show()
            return
        }
        val labels = voices.map { v ->
            val lang = if (v.locale.language == "fa") "فارسی" else "English"
            val quality = when (v.quality) { android.speech.tts.Voice.QUALITY_HIGH -> "کیفیت بالا"; android.speech.tts.Voice.QUALITY_NORMAL -> "معمولی"; else -> "کیفیت پایه" }
            "$lang • ${v.name} • $quality"
        }.toTypedArray()
        val selected = prefs.getString("tts_voice", "")
        val checked = voices.indexOfFirst { it.name == selected }.coerceAtLeast(0)
        AlertDialog.Builder(this).setTitle("انتخاب صدای JARVIS")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val voice = voices[which]
                val result = tts.setVoice(voice)
                if (result == TextToSpeech.SUCCESS) {
                    prefs.edit().putString("tts_voice", voice.name).apply()
                    reply("صدا تغییر کرد؛ سلام، من JARVIS هستم")
                } else reply("این صدا قابل فعال‌سازی نیست")
                dialog.dismiss()
            }.setNegativeButton("بستن", null).show()
    }

    @Deprecated("Deprecated Android callback kept for compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == requestLocalModel && resultCode == RESULT_OK) {
            val uri = data?.data
            if (uri != null) copyAndLoadLocalModel(uri) else reply("فایلی انتخاب نشد")
            return
        }
        if (requestCode == requestDownloadsAccess && resultCode == RESULT_OK) {
            val uri = data?.data
            if (uri != null) {
                try {
                    val readGrant = (data?.flags ?: 0) and Intent.FLAG_GRANT_READ_URI_PERMISSION
                    contentResolver.takePersistableUriPermission(uri, readGrant)
                    prefs.edit().putString(PREF_DOWNLOAD_TREE, uri.toString()).apply()
                    reply("دسترسی خواندن پوشه انتخاب‌شده ذخیره شد. حالا می‌توانم مدل‌های آفلاین داخل آن را بررسی کنم.")
                    showDownloadedOfflineModels()
                } catch (e: Exception) {
                    reply("ذخیره اجازه خواندن پوشه ناموفق بود: ${e.message ?: "خطا"}")
                }
            }
            return
        }
        if (requestCode == requestDownloadFolder && resultCode == RESULT_OK) {
            val uri = data?.data
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    prefs.edit().putString(PREF_DOWNLOAD_TREE, uri.toString()).apply()
                    launchExternalModelChooser()
                } catch (e: Exception) { reply("اجازه پوشه دانلود ذخیره نشد: ${e.message ?: "خطا"}") }
            }
            return
        }
        if (requestCode == requestMediaShare && resultCode == RESULT_OK) {
            val uri = data?.data
            if (uri != null) shareUriWithApps(uri) else status.text = "فایلی انتخاب نشد."
            return
        }
        if (requestCode == requestWhisperModel && resultCode == RESULT_OK) {
            val uri = data?.data
            if (uri != null) importWhisperModel(uri) else reply("فایلی انتخاب نشد")
            return
        }
    }

    private fun normalize(s: String): String = s.lowercase(Locale("fa", "IR"))
        .replace("ي", "ی").replace("ك", "ک").replace("‌", " ").replace("ؤ", "و")
        .replace(Regex("[\\u064B-\\u065F\\u0670]"), "")
        .replace("ة", "ه")
        .replace("۰", "0").replace("۱", "1").replace("۲", "2").replace("۳", "3").replace("۴", "4").replace("۵", "5").replace("۶", "6").replace("۷", "7").replace("۸", "8").replace("۹", "9")

    // Correct only clear one-character mistakes in a small command vocabulary.
    // This catches omitted final letters without rewriting arbitrary names or message text.
    private fun correctCommandTypos(value: String): String {
        val vocabulary = listOf(
            "جارویس", "گزارش", "اشکال", "خطاها", "خطا", "عیب", "یابی", "تعمیر",
            "خودکار", "تنظیمات", "میکروفون", "گوش", "چراغ", "فلش", "فلاش",
            "بلوتوث", "تماس", "بگیر", "بزن", "پیامک", "پیام", "بفرست", "ارسال",
            "روشن", "خاموش", "روشنایی", "باتری", "برنامه", "هواشناسی", "جستجو",
            "سرچ", "مخاطب", "اینترنت", "آنلاین", "محلی", "مدل", "دانلود"
        )
        fun distanceOne(a: String, b: String): Boolean {
            if (kotlin.math.abs(a.length - b.length) > 1 || a == b) return false
            var i = 0; var j = 0; var edits = 0
            while (i < a.length && j < b.length) {
                if (a[i] == b[j]) { i++; j++; continue }
                edits++
                if (edits > 1) return false
                when {
                    a.length == b.length -> { i++; j++ }
                    a.length > b.length -> i++
                    else -> j++
                }
            }
            if (i < a.length || j < b.length) edits++
            return edits == 1
        }
        return normalize(value).split(Regex("\\s+")).joinToString(" ") { word ->
            if (word.length < 4 || word in vocabulary) word
            else {
                val matches = vocabulary.filter { distanceOne(word, it) }
                if (matches.size == 1) matches.first() else word
            }
        }
    }

    private fun handleIncomingShareIntent(source: Intent?) {
        if (source == null) return
        val action = source.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        val mime = source.type.orEmpty()
        val sharedText = source.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        @Suppress("DEPRECATION")
        val uri = source.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        source.action = null
        when {
            mime.startsWith("image/") && uri != null -> analyzeSharedImage(uri)
            mime.startsWith("audio/") && uri != null -> transcribeSharedAudio(uri, mime)
            sharedText.isNotBlank() -> {
                addLog("شما", sharedText)
                addConversationMessage("user", sharedText)
                askLocal(sharedText)
            }
            else -> {
                status.text = "فایل دریافت شد، اما نوع آن پشتیبانی نمی‌شود."
                addLog("JARVIS", status.text.toString())
            }
        }
    }

    private fun analyzeSharedImage(uri: Uri) {
        if (!agentCore.isOnlineConfigured() || !prefs.getBoolean("online_ai_enabled", true)) {
            status.text = "برای تحلیل عکس، اتصال هوش آنلاین را در تنظیمات فعال کن."
            addLog("JARVIS", status.text.toString())
            return
        }
        status.text = "عکس دریافت شد؛ دارم بررسیش می‌کنم…"
        executor.execute {
            try {
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                val boundsStream = contentResolver.openInputStream(uri) ?: throw IllegalStateException("خواندن تصویر ممکن نشد.")
                boundsStream.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
                val maxSide = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
                var sample = 1
                while (maxSide / sample > 1400) sample *= 2
                val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                var bitmap = contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, options) }
                    ?: throw IllegalStateException("قالب تصویر پشتیبانی نمی‌شود.")
                if (maxOf(bitmap.width, bitmap.height) > 1400) {
                    val scale = 1400f / maxOf(bitmap.width, bitmap.height)
                    val scaled = android.graphics.Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
                        (bitmap.height * scale).toInt().coerceAtLeast(1), true)
                    if (scaled !== bitmap) bitmap.recycle()
                    bitmap = scaled
                }
                val output = java.io.ByteArrayOutputStream()
                bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, output)
                bitmap.recycle()
                val encoded = android.util.Base64.encodeToString(output.toByteArray(), android.util.Base64.NO_WRAP)
                val answer = agentCore.askOnlineImage("این تصویر را با دقت بررسی کن و به فارسی محاوره‌ای توضیح بده چه چیزی در آن دیده می‌شود. اگر سؤال مشخصی داده نشده، توصیف کوتاه و مفید ارائه کن.", encoded)
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    val natural = normalizePersianOutput(answer)
                    addLog("JARVIS", natural)
                    addConversationMessage("assistant", natural)
                    status.text = "بررسی عکس تموم شد."
                    speak(natural)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing) {
                        status.text = "تحلیل عکس انجام نشد: " + (e.message ?: "خطای سرویس")
                        addLog("JARVIS", status.text.toString())
                    }
                }
            }
        }
    }

    private fun transcribeSharedAudio(uri: Uri, mime: String) {
        if (!agentCore.isOnlineConfigured() || !prefs.getBoolean("online_ai_enabled", true)) {
            status.text = "برای فهم ویس، اتصال هوش آنلاین را فعال کن."
            addLog("JARVIS", status.text.toString())
            return
        }
        status.text = "ویس دریافت شد؛ دارم به متن تبدیلش می‌کنم…"
        executor.execute {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= 25 * 1024 * 1024) { "حجم ویس بیشتر از ۲۵ مگابایت است." }
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                } ?: throw IllegalStateException("خواندن فایل صوتی ممکن نشد.")
                val name = queryDisplayName(uri) ?: "voice.m4a"
                val transcript = agentCore.transcribeAudio(bytes, mime, name)
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    addLog("متن ویس", transcript)
                    addConversationMessage("user", "متن فایل صوتی: " + transcript)
                    status.text = "ویس تبدیل شد؛ دارم مفهومش رو بررسی می‌کنم…"
                    askLocal("این متن از فایل صوتی کاربر به دست آمده؛ منظور و درخواستش را بررسی کن و پاسخ بده:\n" + transcript)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing) {
                        status.text = "خواندن ویس ناموفق بود: " + (e.message ?: "خطا")
                        addLog("JARVIS", status.text.toString())
                    }
                }
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) { null }
    }

    private fun chooseMediaToShare() {
        try {
            val pick = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "*/*"
                addCategory(Intent.CATEGORY_OPENABLE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivityForResult(Intent.createChooser(pick, "عکس، ویس یا فایل را انتخاب کن"), requestMediaShare)
        } catch (_: Exception) { status.text = "بازکردن انتخاب‌گر فایل ممکن نشد." }
    }

    private fun shareUriWithApps(uri: Uri) {
        try {
            val mime = contentResolver.getType(uri) ?: "*/*"
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = android.content.ClipData.newUri(contentResolver, "JARVIS media", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "ارسال فایل با برنامه دلخواه"))
        } catch (_: Exception) { status.text = "اشتراک‌گذاری فایل ممکن نشد." }
    }

    private fun isAutomationEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        return enabled.split(':').any { entry ->
            val component = android.content.ComponentName.unflattenFromString(entry)
            component?.packageName == packageName && component.className.endsWith("JarvisAccessibilityService")
        }
    }

    private fun showAccessibilityConsent() {
        AlertDialog.Builder(this)
            .setTitle("مجوز کنترل برنامه‌ها")
            .setMessage("برای لمس دکمه‌ها و نوشتن متن در برنامه‌های دیگر، اندروید به سرویس دسترس‌پذیری JARVIS نیاز دارد. این مجوز قدرتمند است؛ JARVIS فقط فرمانی را که خودت می‌گویی اجرا می‌کند و محتوای صفحه یا رمزها را جمع‌آوری یا ارسال نمی‌کند. فعال‌سازی فقط با انتخاب خودت انجام می‌شود.")
            .setPositiveButton("رفتن به تنظیمات") { _, _ ->
                try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                catch (_: Exception) { status.text = "بازکردن تنظیمات دسترس‌پذیری ممکن نشد." }
            }
            .setNegativeButton("فعلاً نه", null)
            .show()
    }

    private fun sendAutomationCommand(action: String, value: String = ""): Boolean {
        if (!isAutomationEnabled()) {
            showAccessibilityConsent()
            return false
        }
        val command = Intent(JarvisAccessibilityService.ACTION_AUTOMATE).setPackage(packageName)
            .putExtra(JarvisAccessibilityService.EXTRA_ACTION, action)
            .putExtra(JarvisAccessibilityService.EXTRA_VALUE, value)
        return try { sendBroadcast(command); true } catch (_: Exception) { false }
    }

    private fun openVpnSettingsForUser() {
        try {
            startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
            status.text = "تنظیمات VPN باز شد؛ اتصال فیلترشکن را خودت تأیید کن."
        } catch (_: Exception) {
            status.text = "تنظیمات VPN در این نسخه اندروید در دسترس نیست."
        }
    }

    private fun handleCommand(raw: String) {
        val corrected = correctCommandTypos(raw)
        val q = normalize(corrected).trim()
        // Engine commands are shared by typed input and live speech transcription.
        if (q.contains("موتور صدای فعلی") || q.contains("موتور صدا رو بررسی") || q.contains("وضعیت موتور صدا")) {
            val label = when (selectedTtsMode()) {
                "avacore" -> if (findAvaCoreTtsPackage() != null && ttsReady) "آواکور آفلاین (آماده)" else "آواکور انتخاب شده، اما آماده نیست"
                "api" -> if (cloudTts.isConfigured()) "API آنلاین (تنظیم شده)" else "API انتخاب شده، اما کلید تنظیم نشده"
                else -> "موتور صدای گوشی (" + selectedTtsEnginePackage.ifBlank { "پیش‌فرض" } + ")"
            }
            reply("موتور صدای فعلی: " + label)
            return
        }
        if ((q.contains("موتور صدا") || q.contains("صدای جارویس") || q.contains("صدای خروجی")) &&
            (q.contains("آوا کور") || q.contains("آواکور") || q.contains("آفلاین"))) {
            setTtsEngineMode("avacore")
            return
        }
        if ((q.contains("موتور صدا") || q.contains("صدای جارویس") || q.contains("صدای خروجی")) &&
            (q.contains("api") || q.contains("آنلاین") || q.contains("ای پی آی"))) {
            setTtsEngineMode("api")
            return
        }
        if ((q.contains("موتور صدا") || q.contains("صدای جارویس") || q.contains("صدای خروجی")) &&
            (q.contains("گوشی") || q.contains("سیستم") || q.contains("قبلی") || q.contains("پیش فرض"))) {
            setTtsEngineMode("device")
            return
        }
        if (q.contains("از موتور آفلاین استفاده کن") || q.contains("موتور آفلاین رو فعال کن") ||
            q.contains("موتور آفلاین را فعال کن")) {
            setTtsEngineMode("avacore")
            return
        }
        if (q.contains("تنظیمات تشخیص گفتار") || q.contains("تنظیمات تبدیل گفتار به متن")) {
            try { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }
            catch (_: Exception) { openSettings(Settings.ACTION_SETTINGS) }
            status.text = "تنظیمات ورودی و تشخیص گفتار اندروید باز شد."
            return
        }
        if (q.contains("مدل هوش مصنوعی آفلاین") && (q.contains("تغییر") || q.contains("انتخاب"))) {
            selectLocalModel()
            return
        }
        if (q.contains("تنظیمات صدا") || q.contains("تنظیم صدای جارویس")) {
            showTtsEnginePicker()
            return
        }
        if (q.contains("انتخاب موتور صدا") || q.contains("تنظیم موتور صدا")) {
            showTtsEnginePicker()
            return
        }
        if (q.contains("ادامه صف") || q.contains("ادامه کارهای قبلی")) {
            val next = pendingAiPrompts.poll()
            persistPendingAiPrompts()
            if (next != null) askLocal(next) else status.text = "درخواستی در صف باقی نمونده."
            return
        }
        if (q.contains("ساکت شو") || q.contains("حرف نزن") || q == "صبر کن" || q.contains("قطع صحبت")) {
            interruptSpeechAndListen()
            return
        }
        if (q == "جارویس" || q == "هی جارویس" || q == "سلام جارویس" || q == "بیدار شو" || q == "بیدار" ||
            q == "جارویس بیدار شو" || q == "جارویس گوش کن") {
            reply("در خدمتم")
            return
        }
        if (q.contains("عیب یابی") || q.contains("عیب‌یابی") || q.contains("گزارش خطا") ||
            q.contains("گزارش اشکال") || q.contains("از خودت گزارش بگیر") ||
            q.contains("سلامت جارویس")) {
            showJarvisDiagnostics()
            return
        }
        if (q.contains("تعمیر خودکار") || q.contains("خودت رو تعمیر کن") || q.contains("خودت را تعمیر کن")) {
            diagnoseAndRepairJarvis()
            return
        }
        if (q.contains("ارسال گزارش") || q.contains("گزارشت رو بفرست") || q.contains("گزارش خودت")) {
            shareJarvisDiagnosticReport()
            return
        }
        if (q.contains("تنظیمات جارویس") || q.contains("تنظیمات خودت") || q.contains("تنظیمات داخلی") || q == "تنظیمات دستیار") {
            openJarvisSettingsSafely()
            reply("مرکز تنظیمات جارویس باز شد.")
            return
        }
        val googleQuery = extractGoogleSearchQuery(corrected)
        if (!googleQuery.isNullOrBlank()) { openGoogleSearch(googleQuery); return }
        if (q.contains("هواشناسی") || q.contains("آب و هوا") || q.contains("اب و هوا") || q.contains("وضعیت هوا")) {
            val place = Regex("""(?:در|برای|شهر)\s+(.+?)(?:\s+(?:رو|را)?\s*(?:چک کن|بررسی کن))?$""").find(q)?.groupValues?.get(1)?.trim().orEmpty()
            openGoogleSearch(if (place.isBlank()) "هواشناسی امروز" else "هواشناسی $place")
            return
        }
        val callRecipient = parseCallRequest(corrected)
        if (!callRecipient.isNullOrBlank()) { beginContactAction(callRecipient, "", "call"); return }
        if ((q.contains("تماس") || q.contains("زنگ") || q.contains("تلفن")) &&
            (q.contains("بگیر") || q.contains("بزن"))) {
            reply("نام مخاطب را واضح بگو؛ مثلاً: جارویس، به علی زنگ بزن.")
            return
        }
        val smsRequest = parseSmsRequest(corrected)
        if (smsRequest != null) { beginContactAction(smsRequest.first, smsRequest.second, "sms"); return }
        if (q.contains("پیام") || q.contains("پیامک") || q.contains("اس ام اس") || q.contains("sms")) {
            reply("برای انجام پیام، نام مخاطب و متن پیام را کامل بنویس یا بگو. مثال: به علی پیام بده سلام.")
            return
        }
        val appAndText = Regex("""(?:برو تو|باز کن)\s+(.+?)\s+و\s+(?:بنویس|تایپ کن)\s+(.+)$""").find(corrected)
        if (appAndText != null) {
            val appName = appAndText.groupValues[1].trim()
            val textToType = appAndText.groupValues[2].trim()
            if (!isAutomationEnabled()) { showAccessibilityConsent(); return }
            launchAppByName(appName)
            speechWatchdog.postDelayed({
                if (!isFinishing) sendAutomationCommand("type", textToType)
            }, 2200L)
            return
        }
        if (q.contains("فیلترشکن") || q.contains("وی پی ان") || q.contains("vpn")) {
            openVpnSettingsForUser()
            return
        }
        val tapMatch = Regex("""(?:روی|رو)\s+(.+?)\s+(?:بزن|کلیک کن)$""").find(q)
        if (tapMatch != null) {
            if (sendAutomationCommand("tap", tapMatch.groupValues[1].trim())) status.text = "درخواست لمس ارسال شد."
            return
        }
        if (q.startsWith("بنویس ") || q.startsWith("تایپ کن ")) {
            val textToType = q.removePrefix("بنویس ").removePrefix("تایپ کن ").trim()
            if (sendAutomationCommand("type", textToType)) status.text = "درخواست نوشتن متن ارسال شد."
            return
        }
        if (q == "برگرد" || q == "بازگشت" || q == "برگرد عقب") {
            sendAutomationCommand("back")
            return
        }
        if (q == "برو خانه" || q == "صفحه اصلی" || q == "برو صفحه اصلی") {
            sendAutomationCommand("home")
            return
        }
        val requestedApp = extractAppLaunchTarget(q)
        if (requestedApp != null) {
            if (requestedApp.isBlank()) reply("نام برنامه را هم بگو")
            else launchAppByName(requestedApp)
            return
        }
        when {
            q.contains("وای فای") || q.contains("wifi") -> { reply("پنل وای‌فای را باز می‌کنم؛ تغییر اتصال را از همان‌جا تأیید کن"); openWifi() }
            q.contains("بلوتوث") -> { reply("تنظیمات بلوتوث را باز می‌کنم"); openSettings(Settings.ACTION_BLUETOOTH_SETTINGS) }
            q.contains("چراغ") || q.contains("فلش") -> {
                if (q.contains("خاموش")) setTorch(false) else if (q.contains("روشن")) setTorch(true) else toggleTorch()
            }
            q.contains("روشنایی") || q.contains("نور صفحه") -> {
                val percent = Regex("(\\d{1,3})").find(q)?.value?.toIntOrNull()
                if (percent != null) setBrightness(percent.coerceIn(1, 100)) else brightnessDialog()
            }
            q.contains("صدا") || q.contains("ولوم") || q.contains("بلندی") -> {
                val percent = Regex("(\\d{1,3})").find(q)?.value?.toIntOrNull()
                if (percent != null) setVolume(percent.coerceIn(0, 100)) else volumeDialog()
            }
            q.contains("مزاحم نشو") || q.contains("عدم مزاحمت") -> openDnd()
            q.contains("برنامه ها") || q.contains("اپلیکیشن") || q.contains("فهرست برنامه") -> showApps()
            q.contains("تنظیمات باتری") || q.contains("باتری") -> openSettings(Settings.ACTION_BATTERY_SAVER_SETTINGS)
            q.contains("تنظیمات") -> openSettings(Settings.ACTION_SETTINGS)
            else -> askLocal(corrected)
        }
    }


    // SMS is sent directly only after Android grants SEND_SMS; otherwise the composer is opened.
    private fun parseSmsRequest(raw: String): Pair<String, String>? {
        val q = normalize(raw).replace(Regex("[،,؛;]+"), " ").replace(Regex("\\s+"), " ").trim()
        val recipientPatterns = listOf(
            Regex("""به\s+(.+?)\s+(?:پیام\s*(?:بده|بفرست|ارسال\s*کن)|پیامک\s*(?:بده|بفرست|ارسال\s*کن)|اس\s*ام\s*اس\s*(?:بده|بفرست|ارسال\s*کن))"""),
            Regex("""(?:پیام|پیامک)\s+به\s+(.+?)\s+(?:بده|بفرست|ارسال\s+کن)""")
        )
        val recipientMatch = recipientPatterns.firstNotNullOfOrNull { it.find(q) } ?: return null
        val recipient = recipientMatch.groupValues[1].trim().trim(',', '،', '.', '!')
        val bodyMatch = Regex("""(?:و\s*)?(?:بنویس|متن(?:ش)?(?:\s+این)?(?:\s+باشه)?|بگو|بفرست)\s*[:：،,-]*\s*(.+)$""").find(q)
        val trailingBody = q.substring(recipientMatch.range.last + 1)
            .trim().trimStart('،', ',', ':', '：', '-', ' ')
        val body = (bodyMatch?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() } ?: trailingBody)
            .removePrefix("مثلا ").removePrefix("مثلاً ").trim()
        if (recipient.isBlank() || body.isBlank()) {
            reply("نام مخاطب یا متن پیام کامل نیست. مثال: به علی پیام بده، بگو کجایی؟")
            return Pair("", "")
        }
        return Pair(recipient, body)
    }

    private fun parseCallRequest(raw: String): String? {
        // Normalize Persian ASR punctuation, wake words and polite suffixes before parsing.
        val q = normalize(raw)
            .replace(Regex("[،,؛;.!؟?]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .replace(Regex("^(?:(?:هی|سلام)\\s+)?جارویس[\\s،,:-]*"), "")
            .replace(Regex("^(?:لطفا|لطفاً|خواهشا|خواهشاً)\\s+"), "")
            .replace(Regex("\\s+(?:لطفا|لطفاً|خواهشا|خواهشاً)$"), "")
            .trim()
        // Kotlin raw regex strings use a single backslash (\\s is only for quoted strings).
        val patterns = listOf(
            Regex("""^(?:به|با)\s+(.+?)\s+(?:(?:رو|را)\s+)?(?:زنگ\s+بزن(?:ید)?|تماس\s+بگیر(?:ید)?|تلفن\s+کن(?:ید)?)$"""),
            Regex("""^(.+?)\s+(?:رو|را)\s+(?:تماس\s+بگیر(?:ید)?|زنگ\s+بزن(?:ید)?)$"""),
            Regex("""^(.+?)\s+(?:تماس\s+بگیر(?:ید)?|زنگ\s+بزن(?:ید)?)$""")
        )
        return patterns.firstNotNullOfOrNull { pattern ->
            pattern.find(q)?.groupValues?.get(1)?.trim()?.trim('،', ',', '.', '!')
                ?.takeIf { it.isNotBlank() && it.length <= 60 }
        }
    }

    private fun beginContactAction(recipient: String, body: String, action: String) {
        if (recipient.isBlank() || (action == "sms" && body.isBlank())) { reply("نام مخاطب و متن پیام را کامل بگو؛ مثال: به علی پیام بده، بنویس سلام"); return }
        pendingSmsRecipient = recipient; pendingSmsBody = body; pendingContactAction = action
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_CONTACTS), requestSmsContacts)
            reply("برای پیدا کردن مخاطب، اجازه دسترسی به مخاطبین را بده."); return
        }
        openContactForAction(recipient, body, action)
    }

    private fun openContactForAction(recipient: String, body: String, action: String) {
        data class Match(val name: String, val number: String, val score: Int)
        val matches = mutableListOf<Match>()
        try {
            val cols = arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER)
            contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, cols, null, null, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC")?.use { cur ->
                val ni = cur.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME); val pi = cur.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cur.moveToNext()) {
                    val name = cur.getString(ni).orEmpty(); val number = cur.getString(pi).orEmpty()
                    val n = normalize(name).replace(Regex("\\s+"), ""); val t = normalize(recipient).replace(Regex("\\s+"), "")
                    val score = when { n == t -> 100; n.startsWith(t) || t.startsWith(n) -> 80; n.contains(t) || t.contains(n) -> 60; else -> 0 }
                    if (score > 0 && number.isNotBlank()) matches.add(Match(name, number, score))
                }
            }
        } catch (e: Exception) { reply("خواندن مخاطبین ممکن نشد: ${e.message ?: "خطای دسترسی"}"); return }
        val best = matches.sortedByDescending { it.score }.distinctBy { it.number }
        if (best.isEmpty()) { reply("مخاطبی با نام «$recipient» پیدا نکردم."); return }
        if (best.size > 1 && best[0].score <= best[1].score) {
            AlertDialog.Builder(this).setTitle("کدام مخاطب؟").setItems(best.take(8).map { it.name + " • " + it.number }.toTypedArray()) { _, which -> executeContactAction(best[which].number, body, action, best[which].name) }.setNegativeButton("لغو", null).show(); return
        }
        executeContactAction(best[0].number, body, action, best[0].name)
    }

    private fun executeContactAction(number: String, body: String, action: String, name: String) {
        val permission = if (action == "call") Manifest.permission.CALL_PHONE else Manifest.permission.SEND_SMS
        val dialNumber = android.telephony.PhoneNumberUtils.stripSeparators(number)
        if (dialNumber.isBlank()) { reply("شماره مخاطب معتبر نیست؛ پیام ارسال نشد."); return }
        pendingSmsRecipient = name; pendingSmsNumber = dialNumber; pendingSmsBody = body; pendingContactAction = action
        if (ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(permission), requestContactAction)
            reply(if (action == "call") "برای تماس مستقیم، مجوز تماس را تأیید کن." else "برای ارسال خودکار پیامک، اجازه ارسال پیامک را یک‌بار فعال کن.")
            return
        }
        try {
            if (action == "call") { startActivity(Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(dialNumber)))); showResultNotification("در حال تماس با $name") }
            else {
                val manager = getSystemService(android.telephony.SmsManager::class.java)
                    ?: android.telephony.SmsManager.getDefault()
                val parts = manager.divideMessage(body)
                val batchId = System.currentTimeMillis()
                val callbacks = ArrayList<android.app.PendingIntent>()
                for (index in parts.indices) {
                    val callbackIntent = Intent(this, SmsSentReceiver::class.java)
                        .setAction(SmsSentReceiver.ACTION_SMS_SENT)
                        .putExtra(SmsSentReceiver.EXTRA_BATCH_ID, batchId)
                        .putExtra(SmsSentReceiver.EXTRA_RECIPIENT, name)
                        .putExtra(SmsSentReceiver.EXTRA_PART_COUNT, parts.size)
                        .putExtra(SmsSentReceiver.EXTRA_PART_INDEX, index)
                    callbacks.add(android.app.PendingIntent.getBroadcast(
                        this, (batchId + index).toInt(), callbackIntent,
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE
                    ))
                }
                if (parts.size <= 1) {
                    manager.sendTextMessage(dialNumber, null, body, callbacks.first(), null)
                } else {
                    manager.sendMultipartTextMessage(dialNumber, null, parts, callbacks, null)
                }
                reply("درخواست ارسال پیامک به $name ثبت شد؛ نتیجه واقعی ارسال را در اعلان جارویس می‌بینی.")
            }
        } catch (e: Exception) {
            if (action == "sms") openSmsComposer(dialNumber, body, name)
            else showResultNotification("انجام عملیات برای $name ناموفق بود: ${e.message ?: "خطای سیستم"}")
        }
    }

    private fun openSmsComposer(number: String, body: String, name: String) {
        try {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(number))).apply {
                putExtra("sms_body", body)
            }
            startActivity(intent)
            showResultNotification("ارسال خودکار پیامک مجاز نشد؛ پنجره پیام برای $name باز شد تا ارسال را تأیید کنی.")
        } catch (e: Exception) {
            showResultNotification("ارسال پیامک برای $name ممکن نشد: ${e.message ?: "برنامه پیامک در دسترس نیست"}")
        }
    }

    private fun showResultNotification(message: String) {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager; val id = "jarvis_action_results"
            if (android.os.Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(id) == null) nm.createNotificationChannel(android.app.NotificationChannel(id, "گزارش عملیات JARVIS", android.app.NotificationManager.IMPORTANCE_HIGH))
            val open = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val pi = android.app.PendingIntent.getActivity(this, 701, open, android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
            val b = if (android.os.Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(this, id) else android.app.Notification.Builder(this)
            val n = b.setSmallIcon(android.R.drawable.sym_action_email).setContentTitle("گزارش جارویس").setContentText(message).setStyle(android.app.Notification.BigTextStyle().bigText(message)).setContentIntent(pi).setAutoCancel(true).setCategory(android.app.Notification.CATEGORY_MESSAGE).setPriority(android.app.Notification.PRIORITY_HIGH).build()
            if (android.os.Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) nm.notify(702, n)
        } catch (_: Exception) { }
    }
    private fun extractAppLaunchTarget(command: String): String? {
        var q = command.trim()
            .replace(Regex("^(لطفا|لطفاً|خواهشا|خواهشاً|جارویس|jarvis)[،, ]+"), "")
            .replace(Regex("\\s+"), " ")
        val openVerbs = listOf("باز کن", "بازکن", "اجرا کن", "اجراکن", "راه اندازی کن", "راه‌اندازی کن", "راه بنداز", "بازش کن", "open", "launch", "start", "run")
        for (verb in openVerbs) {
            if (q.startsWith(verb + " ")) return q.removePrefix(verb).trim()
            if (q == verb) return ""
        }
        val endings = listOf(" را برام باز کن", " رو برام باز کن", " را باز کن", " رو باز کن",
            " را اجرا کن", " رو اجرا کن", " باز کن", " بازکن", " اجرا کن", " راه بنداز", " رو بازش کن", " را بازش کن")
        for (ending in endings) if (q.endsWith(ending)) return q.removeSuffix(ending).trim()
        return null
    }

    private fun appAliases(packageName: String): List<String> {
        val aliases = mapOf(
            "com.instagram.android" to listOf("instagram", "insta", "اینستاگرام", "اینستا", "اینستا گرام", "اینستا‌گرام"),
            "com.whatsapp" to listOf("whatsapp", "واتساپ", "واتس اپ", "واتسآپ"),
            "org.telegram.messenger" to listOf("telegram", "تلگرام"),
            "com.google.android.youtube" to listOf("youtube", "you tube", "یوتیوب", "یو تیوب"),
            "com.android.chrome" to listOf("chrome", "google chrome", "کروم", "گوگل کروم"),
            "com.google.android.gm" to listOf("gmail", "جیمیل", "جی میل"),
            "com.google.android.apps.maps" to listOf("google maps", "maps", "نقشه", "گوگل مپ", "مپس"),
            "com.google.android.apps.photos" to listOf("google photos", "photos", "گوگل فوتوز", "عکس ها"),
            "com.spotify.music" to listOf("spotify", "اسپاتیفای", "اسپاتی فای"),
            "com.google.android.apps.messaging" to listOf("messages", "google messages", "پیامک", "پیام ها"),
            "com.google.android.dialer" to listOf("phone", "dialer", "تلفن", "تماس", "شماره گیر"),
            "com.google.android.contacts" to listOf("contacts", "مخاطبین", "دفترچه تلفن"),
            "com.facebook.katana" to listOf("facebook", "فیسبوک", "فیس بوک"),
            "com.zhiliaoapp.musically" to listOf("tiktok", "تیک تاک", "تیکتاک"),
            "com.snapchat.android" to listOf("snapchat", "اسنپ چت", "اسنپ‌چت"),
            "com.netflix.mediaclient" to listOf("netflix", "نتفلیکس"),
            "com.google.android.googlequicksearchbox" to listOf("google", "گوگل", "دستیار گوگل")
        )
        return aliases[packageName].orEmpty()
    }

    private fun launchAppByName(name: String) {
        val target = normalize(name).trim().replace(Regex("\\s+"), " ")
        if (target.isBlank()) { reply("نام برنامه را هم بگو"); return }
        val launcher = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val candidates = packageManager.queryIntentActivities(launcher, 0)
        data class AppMatch(val info: android.content.pm.ResolveInfo, val score: Int)
        val matches = candidates.mapNotNull { info ->
            val label = normalize(info.loadLabel(packageManager).toString()).trim()
            val packageName = info.activityInfo.packageName.lowercase(Locale.ROOT)
            val packageWords = packageName.substringAfterLast('.').replace(Regex("[._-]"), " ")
            val allNames = (listOf(label, packageName, packageWords) + appAliases(packageName)).map { normalize(it).trim() }.filter { it.isNotBlank() }.distinct()
            val score = when {
                allNames.any { it == target } -> 100
                allNames.any { it.replace(" ", "") == target.replace(" ", "") } -> 95
                allNames.any { it.startsWith(target) || target.startsWith(it) } -> 80
                allNames.any { it.contains(target) || target.contains(it) } -> 60
                else -> 0
            }
            if (score > 0) AppMatch(info, score) else null
        }.sortedByDescending { it.score }
        val match = matches.firstOrNull()
        if (match == null) {
            reply("برنامه «$name» را در برنامه‌های نصب‌شده پیدا نکردم. نام فارسی یا انگلیسی آن را امتحان کن.")
            return
        }
        val label = match.info.loadLabel(packageManager).toString()
        val launch = packageManager.getLaunchIntentForPackage(match.info.activityInfo.packageName)
        if (launch != null) {
            reply("$label را باز می‌کنم")
            try { startActivity(launch) } catch (_: Exception) { reply("باز کردن $label ممکن نشد") }
        } else reply("برای $label میانبر اجرای مستقیم پیدا نکردم")
    }

    private fun openWifi() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) startActivity(Intent("android.settings.panel.action.WIFI"))
            else startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
        } catch (_: Exception) { openSettings(Settings.ACTION_SETTINGS) }
    }

    private fun openSettings(action: String) {
        try { startActivity(Intent(action)) } catch (_: Exception) { reply("این صفحه تنظیمات در نسخه اندروید گوشی در دسترس نیست") }
    }

    private fun showApps() {
        val intent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(intent, 0).sortedBy { it.loadLabel(packageManager).toString() }
        if (apps.isEmpty()) { reply("برنامه‌ای برای اجرا پیدا نکردم."); return }
        val names = apps.map { it.loadLabel(packageManager).toString() }.toTypedArray()
        AlertDialog.Builder(this).setTitle("برنامه‌های گوشی · ${names.size}")
            .setItems(names) { _, which ->
                val info = apps[which]
                val launch = packageManager.getLaunchIntentForPackage(info.activityInfo.packageName)
                if (launch != null) { reply("${names[which]} را باز می‌کنم."); try { startActivity(launch) } catch (_: Exception) { reply("بازکردن برنامه ممکن نشد.") } }
                else reply("این برنامه قابلیت اجرا از فهرست برنامه‌ها را ندارد.")
            }.setNegativeButton("بستن", null).show()
    }

    private fun extractGoogleSearchQuery(raw: String): String? {
        var q = normalize(raw).trim().removePrefix("جارویس").trim()
        val starts = listOf("در گوگل بگرد", "توی گوگل بگرد", "تو گوگل بگرد", "در گوگل جستجو کن", "توی گوگل جستجو کن", "گوگل سرچ کن", "در گوگل سرچ کن", "توی گوگل سرچ کن", "در گوگل پیدا کن", "search google for", "google search")
        for (prefix in starts) if (q.startsWith(prefix)) { q = q.removePrefix(prefix).trim(); break }
        val endings = listOf(" را در گوگل جستجو کن", " رو در گوگل جستجو کن", " در گوگل جستجو کن", " را گوگل کن", " رو گوگل کن", " سرچ کن", " جستجو کن", " بگرد")
        for (suffix in endings) if (q.endsWith(suffix)) { q = q.removeSuffix(suffix).trim(); break }
        return q.takeIf { it.length >= 2 && (raw.contains("گوگل") || raw.contains("google", true)) }
    }

    private fun openGoogleSearch(query: String) {
        try {
            val encoded = java.net.URLEncoder.encode(query, "UTF-8")
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=$encoded")).addCategory(Intent.CATEGORY_BROWSABLE)
            reply("در گوگل برای «$query» جستجو می‌کنم.")
            startActivity(intent)
        } catch (_: Exception) { reply("بازکردن جستجوی گوگل ممکن نشد؛ مرورگر را بررسی کن.") }
    }

    private fun volumeDialog() {
        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val seek = SeekBar(this).apply { this.max = max; progress = current }
        AlertDialog.Builder(this).setTitle("تنظیم صدای رسانه").setView(seek)
            .setPositiveButton("ذخیره") { _, _ -> audio.setStreamVolume(AudioManager.STREAM_MUSIC, seek.progress, 0); reply("صدای رسانه تنظیم شد") }
            .setNegativeButton("بستن", null).show()
    }

    private fun setVolume(percent: Int) {
        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, (max * percent / 100f).roundToInt().coerceIn(0, max), 0)
        reply("صدای رسانه روی $percent درصد تنظیم شد")
    }

    private fun brightnessDialog() {
        val seek = SeekBar(this).apply { max = 100; progress = 60 }
        AlertDialog.Builder(this).setTitle("روشنایی صفحه").setMessage("برای تغییر روشنایی کلی ممکن است لازم باشد مجوز تغییر تنظیمات سیستم را فعال کنی.")
            .setView(seek).setPositiveButton("اعمال") { _, _ -> setBrightness(seek.progress.coerceAtLeast(1)) }
            .setNeutralButton("دادن مجوز") { _, _ -> requestWriteSettings() }.setNegativeButton("بستن", null).show()
    }

    private fun setBrightness(percent: Int) {
        val value = (255 * percent / 100f).roundToInt().coerceIn(1, 255)
        if (Settings.System.canWrite(this)) {
            try { Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, value); reply("روشنایی کلی صفحه روی $percent درصد تنظیم شد") }
            catch (_: Exception) { reply("تغییر روشنایی انجام نشد") }
        } else {
            val lp = window.attributes; lp.screenBrightness = percent / 100f; window.attributes = lp
            reply("روشنایی پنجره برنامه روی $percent درصد تنظیم شد. برای تغییر کل گوشی، مجوز تغییر تنظیمات را فعال کن.")
        }
    }

    private fun requestWriteSettings() {
        try { startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))) }
        catch (_: Exception) { reply("صفحه مجوز تغییر تنظیمات باز نشد") }
    }

    private fun toggleTorch() = setTorch(!torchOn)
    private fun setTorch(enabled: Boolean) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), requestCorePermissions)
            reply("برای کنترل چراغ‌قوه، مجوز دوربین لازم است؛ اجازه رسمی اندروید را تأیید کن.")
            return
        }
        try {
            val manager = getSystemService(CAMERA_SERVICE) as CameraManager
            val cameraId = manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
            if (cameraId == null) { reply("چراغ‌قوه در این گوشی پیدا نشد"); return }
            manager.setTorchMode(cameraId, enabled); torchOn = enabled
            reply(if (enabled) "چراغ‌قوه روشن شد" else "چراغ‌قوه خاموش شد")
        } catch (_: Exception) { reply("کنترل چراغ‌قوه ممکن نشد؛ ممکن است دوربین در حال استفاده باشد") }
    }

    private fun openDnd() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
        if (android.os.Build.VERSION.SDK_INT >= 23 && !nm.isNotificationPolicyAccessGranted) {
            reply("برای کنترل حالت مزاحم نشو، دسترسی ویژه لازم است؛ صفحه مجوز را باز می‌کنم")
            try { startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) } catch (_: Exception) { openSettings(Settings.ACTION_SETTINGS) }
        } else if (android.os.Build.VERSION.SDK_INT >= 23) {
            try {
                dndOn = nm.currentInterruptionFilter != android.app.NotificationManager.INTERRUPTION_FILTER_ALL
                nm.setInterruptionFilter(if (dndOn) android.app.NotificationManager.INTERRUPTION_FILTER_ALL else android.app.NotificationManager.INTERRUPTION_FILTER_NONE)
                dndOn = !dndOn
                reply(if (dndOn) "حالت مزاحم نشو فعال شد" else "حالت مزاحم نشو غیرفعال شد")
            } catch (_: Exception) { openSettings(Settings.ACTION_SOUND_SETTINGS) }
        } else openSettings(Settings.ACTION_SOUND_SETTINGS)
    }

    private fun restoreConversation() {
        try {
            val saved = prefs.getString("conversation", "[]") ?: "[]"
            val parsed = JSONArray(saved)
            val start = (parsed.length() - maxHistoryMessages).coerceAtLeast(0)
            for (i in start until parsed.length()) conversation.put(parsed.getJSONObject(i))
        } catch (_: Exception) { /* Ignore an invalid old history safely. */ }
    }

    private fun saveConversation() {
        prefs.edit().putString("conversation", conversation.toString()).apply()
    }

    private fun addConversationMessage(role: String, content: String) {
        conversation.put(JSONObject().put("role", role).put("content", content))
        while (conversation.length() > maxHistoryMessages) conversation.remove(0)
        saveConversation()
    }

    private fun clearConversation() {
        AlertDialog.Builder(this).setTitle("پاک‌کردن گفتگو")
            .setMessage("تاریخچه گفت‌وگوی هوش مصنوعی از حافظه همین برنامه پاک شود؟")
            .setPositiveButton("پاک کن") { _, _ ->
                while (conversation.length() > 0) conversation.remove(0)
                prefs.edit().remove("conversation").apply()
                log.text = "گفتگو پاک شد. من JARVIS هستم؛ چه کمکی از من برمی‌آید؟"
                reply("تاریخچه گفتگو پاک شد")
            }.setNegativeButton("لغو", null).show()
    }

    private fun registerModelDownloadReceiver() {
        if (modelReceiverRegistered) return
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(modelDownloadReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(modelDownloadReceiver, filter)
        }
        modelReceiverRegistered = true
    }

    private fun promptRecommendedModelDownload() {
        if (isRecommendedModelDownloadActive()) {
            status.text = "دانلود مدل JARVIS در پس‌زمینه ادامه دارد؛ اعلان دانلود را بررسی کن."
            return
        }
        if (localModelFile.exists() && isValidGguf(localModelFile, 1_000_000_000L)) {
            if (!localAi.isLoaded()) loadLocalModel(localModelFile)
            else reply("مغز هوشمند JARVIS از قبل فعال است.")
            return
        }
        showModelDownloadDialog(
            title = "دریافت مغز هوشمند JARVIS",
            description = "مدل Qwen3-1.7B با حجم حدود ۱٫۲۸ گیگابایت است. لینک مستقیم فایل رسمی Hugging Face باز می‌شود. برای دانلود کامل فضای خالی کافی داشته باش و نام فایل را تغییر نده. پس از دانلود، فایل را از گزینه انتخاب فایل مدل وارد کن.",
            url = MODEL_URL,
            fileName = MODEL_FILENAME,
            isWhisper = false
        )
    }

    private fun shareRecommendedModelLink() {
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "دانلود مدل هوش مصنوعی JARVIS")
                putExtra(Intent.EXTRA_TEXT, MODEL_URL)
            }
            startActivity(Intent.createChooser(send, "ارسال لینک دانلود با ADM یا برنامه دیگر"))
        } catch (_: Exception) {
            copyRecommendedModelLink()
        }
    }

    private fun copyRecommendedModelLink() {
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("JARVIS GGUF model", MODEL_URL))
            reply("لینک مستقیم مدل کپی شد. آن را در ADM وارد کن؛ پس از دانلود، از گزینه انتخاب فایل مدل استفاده کن.")
        } catch (_: Exception) {
            reply("کپی لینک ممکن نشد.")
        }
    }

    private fun isRecommendedModelDownloadActive(): Boolean {
        val id = prefs.getLong(KEY_MODEL_DOWNLOAD_ID, -1L)
        if (id < 0L) return false
        return try {
            val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            manager.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
                if (!cursor.moveToFirst()) return false
                val index = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                if (index < 0) return false
                when (cursor.getInt(index)) {
                    DownloadManager.STATUS_PENDING, DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PAUSED -> true
                    else -> false
                }
            } ?: false
        } catch (_: Exception) { false }
    }

    private fun enqueueRecommendedModelDownload() {
        try {
            if (localModelFile.exists()) localModelFile.delete()
            localModelFile.parentFile?.mkdirs()
            val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val request = DownloadManager.Request(Uri.parse(MODEL_URL))
                .setTitle("دانلود مغز هوشمند JARVIS")
                .setDescription("دریافت مدل Qwen3-1.7B؛ حدود ۱.۲۸ گیگابایت")
                .setMimeType("application/octet-stream")
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(false)
                .setAllowedNetworkTypes(DownloadManager.Request.NETWORK_WIFI or DownloadManager.Request.NETWORK_MOBILE)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, MODEL_FILENAME)
            val id = manager.enqueue(request)
            prefs.edit().putLong(KEY_MODEL_DOWNLOAD_ID, id).putBoolean("local_ai_enabled", true).apply()
            status.text = "دانلود مدل آغاز شد؛ از اعلان‌های گوشی می‌توانی پیشرفت را ببینی."
            reply("دانلود مغز JARVIS آغاز شد. پس از پایان دانلود، مدل به‌صورت خودکار فعال می‌شود.")
        } catch (e: Exception) {
            reply("شروع دانلود مدل ممکن نشد: ${e.message ?: "خطای ناشناخته"}")
        }
    }

    private fun handleModelDownloadComplete(downloadId: Long) {
        if (downloadId != prefs.getLong(KEY_MODEL_DOWNLOAD_ID, -1L)) return
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val cursor: Cursor? = manager.query(DownloadManager.Query().setFilterById(downloadId))
        var successful = false
        var reason = "دانلود کامل نشد."
        cursor?.use {
            if (it.moveToFirst()) {
                val statusIndex = it.getColumnIndex(DownloadManager.COLUMN_STATUS)
                val reasonIndex = it.getColumnIndex(DownloadManager.COLUMN_REASON)
                successful = statusIndex >= 0 && it.getInt(statusIndex) == DownloadManager.STATUS_SUCCESSFUL
                if (!successful && reasonIndex >= 0) reason = "دانلود با خطا متوقف شد (کد ${it.getInt(reasonIndex)})."
            }
        }
        if (successful && isValidGguf(localModelFile, 1_000_000_000L)) {
            prefs.edit().putString("local_model_path", localModelFile.absolutePath).putBoolean("local_ai_enabled", true).remove(KEY_MODEL_DOWNLOAD_ID).apply()
            reply("دانلود مدل کامل شد. در حال بارگذاری مغز هوشمند روی گوشی…")
            loadLocalModel(localModelFile)
        } else {
            localModelFile.delete()
            prefs.edit().remove(KEY_MODEL_DOWNLOAD_ID).apply()
            reply(if (successful) "فایل دانلودشده معتبر نیست یا کامل دریافت نشده است؛ دوباره تلاش کن." else reason)
        }
    }

    private fun isValidGguf(file: java.io.File, minimumBytes: Long = 100L * 1024L * 1024L): Boolean {
        if (!file.isFile || file.length() < minimumBytes) return false
        return try {
            file.inputStream().use { stream ->
                val magic = ByteArray(4)
                stream.read(magic) == 4 && String(magic, Charsets.US_ASCII) == "GGUF"
            }
        } catch (_: Exception) { false }
    }

    private fun loadLocalModel(file: java.io.File) {
        if (localModelLoading || localAi.isLoaded()) return
        localModelLoading = true
        status.text = "در حال بارگذاری مدل محلی روی گوشی…"
        try {
            executor.execute {
                try {
                    require(file.length() <= 1_800_000_000L) { "این مدل برای حافظه گوشی سنگین است؛ مدل Qwen3-1.7B را انتخاب کن." }
                    localAi.load(file.absolutePath, 2, 1024)
                    prefs.edit().putString("local_model_path", file.absolutePath).putBoolean("local_ai_enabled", true).apply()
                    runOnUiThread {
                        if (!isFinishing) {
                            status.text = "مغز هوشمند JARVIS فعال است؛ پردازش کاملاً محلی"
                            addLog("JARVIS", "مدل Qwen روی گوشی بارگذاری و آماده شد.")
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread { if (!isFinishing) reply("بارگذاری مدل ناموفق بود: ${e.message ?: "حافظه کافی نیست یا فایل سازگار نیست."}") }
                } finally { localModelLoading = false }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            localModelLoading = false
            status.text = "صف پردازش مدل در دسترس نیست؛ برنامه را دوباره باز کن."
        }
    }

    private fun autoLoadLocalModel() {
        if (!prefs.getBoolean("local_ai_enabled", true)) {
            status.text = "هوش مصنوعی محلی خاموش است"
            return
        }
        if (isRecommendedModelDownloadActive()) {
            status.text = "دانلود مغز هوشمند JARVIS در پس‌زمینه ادامه دارد."
            return
        }
        val savedPath = prefs.getString("local_model_path", "") ?: ""
        val savedFile = if (savedPath.isNotBlank()) java.io.File(savedPath) else null
        val savedModelIsSafe = savedFile != null && savedFile.isFile && savedFile.length() <= 1_800_000_000L && isValidGguf(savedFile)
        val file = when {
            isValidGguf(localModelFile, 1_000_000_000L) -> localModelFile
            savedModelIsSafe == true -> savedFile!!
            else -> localModelFile
        }
        if (isValidGguf(file)) {
            loadLocalModel(file)
        } else {
            status.text = "برای راه‌اندازی اولیه، مدل هوش مصنوعی باید دریافت شود."
            window.decorView.post { promptRecommendedModelDownload() }
        }
    }

    private fun selectLocalModel() {
        AlertDialog.Builder(this)
            .setTitle("انتخاب مدل هوش مصنوعی محلی")
            .setMessage("یک فایل GGUF سازگار انتخاب کن. مدل اصلی پیشنهادی JARVIS، Qwen3-1.7B با کوانت Q4_K_M است. مدل‌های دیگر هم در صورت سازگاری با llama.cpp قابل آزمایش‌اند.")
            .setPositiveButton("انتخاب فایل مدل") { _, _ ->
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/octet-stream"
                }
                startActivityForResult(intent, requestLocalModel)
            }
            .setNegativeButton("بعداً", null).show()
    }

    private fun copyAndLoadLocalModel(uri: Uri) {
        status.text = "در حال کپی و اعتبارسنجی مدل به حافظه برنامه…"
        executor.execute {
            val temporaryFile = java.io.File(localModelFile.parentFile, "model.importing")
            val backupFile = java.io.File(localModelFile.parentFile, localModelFile.name + ".backup")
            var oldMoved = false
            try {
                localModelFile.parentFile?.mkdirs()
                val inputStream = requireNotNull(contentResolver.openInputStream(uri)) { "فایل انتخاب‌شده قابل خواندن نیست." }
                inputStream.use { source ->
                    temporaryFile.outputStream().buffered(1024 * 1024).use { target -> source.copyTo(target, 1024 * 1024) }
                }
                require(temporaryFile.length() in (100L * 1024L * 1024L)..1_800_000_000L) { "مدل GGUF باید بین ۱۰۰ مگابایت تا ۱٫۸ گیگابایت باشد." }
                temporaryFile.inputStream().use { stream ->
                    val magic = ByteArray(4)
                    require(stream.read(magic) == 4 && String(magic, Charsets.US_ASCII) == "GGUF") { "فایل انتخاب‌شده فرمت GGUF ندارد." }
                }
                check(LocalAiEngine.isNativeAvailable()) { "کتابخانه موتور llama.cpp در APK وجود ندارد." }
                if (backupFile.exists()) backupFile.delete()
                if (localModelFile.exists()) {
                    check(localModelFile.renameTo(backupFile)) { "پشتیبان‌گیری از مدل قبلی ناموفق بود؛ مدل قبلی حفظ شد." }
                    oldMoved = true
                }
                check(temporaryFile.renameTo(localModelFile)) { "ذخیره نهایی مدل جدید ناموفق بود." }
                try {
                    localAi.load(localModelFile.absolutePath, 2, 1024)
                } catch (loadError: Exception) {
                    localModelFile.delete()
                    if (oldMoved && backupFile.renameTo(localModelFile)) {
                        try { localAi.load(localModelFile.absolutePath, 2, 1024) } catch (_: Exception) {}
                        oldMoved = false
                    }
                    throw loadError
                }
                prefs.edit().putString("local_model_path", localModelFile.absolutePath).putBoolean("local_ai_enabled", true).apply()
                if (backupFile.exists()) backupFile.delete()
                runOnUiThread { reply("مدل GGUF جدید با موفقیت بارگذاری شد؛ مدل قبلی فقط پس از تأیید بارگذاری مدل جدید کنار گذاشته شد.") }
            } catch (e: Exception) {
                try { temporaryFile.delete() } catch (_: Exception) {}
                if (oldMoved && !localModelFile.exists()) {
                    try { backupFile.renameTo(localModelFile) } catch (_: Exception) {}
                }
                runOnUiThread { reply("بارگذاری مدل ناموفق بود: " + (e.message ?: "خطای ناشناخته") + "؛ مدل قبلی تا حد امکان حفظ شد.") }
            }
        }
    }

    private fun unloadLocalModel() {
        prefs.edit().putBoolean("local_ai_enabled", false).apply()
        executor.execute {
            try { localAi.unload() } catch (_: Exception) { }
            runOnUiThread { reply("مدل از حافظه خارج شد و منابع آزاد شدند. برای فعال‌سازی دوباره، گزینه هوش مصنوعی را روشن کن.") }
        }
    }

    private fun toggleLocalAi() {
        val enabled = !prefs.getBoolean("local_ai_enabled", true)
        prefs.edit().putBoolean("local_ai_enabled", enabled).apply()
        if (enabled) {
            val savedPath = prefs.getString("local_model_path", "") ?: ""
            val savedFile = if (savedPath.isNotBlank()) java.io.File(savedPath) else null
            val modelFile = if (savedFile != null && savedFile.isFile && savedFile.length() <= 1_800_000_000L && isValidGguf(savedFile)) savedFile else localModelFile
            if (modelFile.isFile && isValidGguf(modelFile) && !localAi.isLoaded()) {
                loadLocalModel(modelFile)
            } else if (localAi.isLoaded()) reply("هوش مصنوعی محلی فعال است.") else promptRecommendedModelDownload()
        } else {
            unloadLocalModel()
        }
    }

    private fun showOnlineAiSettings() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val endpoint = EditText(this).apply {
            hint = "آدرس API"
            setText(agentCore.endpoint())
            textSize = 13f
            setSingleLine(false)
        }
        val key = EditText(this).apply {
            hint = "کلید API (اختیاری برای سرویس‌های بدون کلید)"
            setText(agentCore.apiKey())
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            textSize = 13f
        }
        val model = EditText(this).apply {
            hint = "مدل رایگان Groq"
            setText(agentCore.model())
            textSize = 13f
        }
        panel.addView(TextView(this).apply {
            text = "پیشنهاد رایگان: GroqCloud\\nآدرس و مدل از قبل تنظیم شده‌اند. فقط کلید API شخصی‌ات را وارد کن. کلید فقط روی همین گوشی ذخیره می‌شود و داخل APK قرار نمی‌گیرد."
            setTextColor(Color.LTGRAY); textSize = 13f
        })
        panel.addView(TextView(this).apply {
            text = "دریافت کلید رایگان Groq: console.groq.com/keys"
            setTextColor(Color.CYAN); textSize = 13f
            setPadding(0, dp(8), 0, dp(8))
            setOnClickListener {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://console.groq.com/keys"))) }
                catch (_: Exception) { reply("برای دریافت کلید، آدرس console.groq.com/keys را باز کن.") }
            }
        })
        panel.addView(endpoint); panel.addView(key); panel.addView(model)
        AlertDialog.Builder(this).setTitle("موتور آنلاین JARVIS")
            .setView(panel)
            .setPositiveButton("ذخیره") { _, _ ->
                agentCore.saveConfig(endpoint.text.toString().trim(), key.text.toString(), model.text.toString().trim())
                reply(if (agentCore.isOnlineConfigured()) "تنظیمات موتور آنلاین ذخیره شد؛ ابتدا آنلاین و در صورت خطا محلی پاسخ می‌دهم." else "اتصال آنلاین غیرفعال شد؛ JARVIS از موتور محلی استفاده می‌کند.")
            }
            .setNeutralButton("پاک‌کردن اتصال") { _, _ ->
                agentCore.saveConfig("", "", "")
                reply("اطلاعات اتصال آنلاین پاک شد؛ حالت محلی فعال است.")
            }
            .setNegativeButton("بستن", null).show()
    }

    private fun askLocal(prompt: String) {
        val onlineConfigured = agentCore.isOnlineConfigured() && prefs.getBoolean("online_ai_enabled", true)
        val localEnabled = prefs.getBoolean("local_ai_enabled", true)
        if (!onlineConfigured && (!localEnabled || !localAi.isLoaded())) {
            val message = if (localModelLoading) "مدل محلی هنوز در حال بارگذاری است؛ برای جلوگیری از انتظار طولانی، درخواست را در صف نگه نداشتم. چند لحظه دیگر دوباره بگو."
                else "برای پاسخ سریع، اتصال هوش آنلاین را تنظیم کن یا صبر کن مدل محلی کامل بارگذاری شود."
            reply(message)
            return
        }
        if (!aiRequestActive.compareAndSet(false, true)) {
            if (prompt.isNotBlank() && pendingAiPrompts.size < 5 && pendingAiPrompts.offer(prompt.take(2500))) {
                persistPendingAiPrompts()
                val queued = pendingAiPrompts.size
                status.text = "درخواستت در صف قرار گرفت؛ نوبت $queued"
                addLog("JARVIS", "درخواستت در صف قرار گرفت؛ بعد از کار فعلی انجامش می‌دم.")
            } else {
                status.text = "صف فرمان‌ها پر است؛ بعد از پایان کار فعلی دوباره بگو."
                addLog("JARVIS", "صف فرمان‌ها پر است؛ این درخواست ذخیره نشد.")
            }
            return
        }
        val requestId = aiRequestGeneration.incrementAndGet()
        val historyText = buildString {
            val first = (conversation.length() - 8).coerceAtLeast(0)
            for (i in first until conversation.length()) {
                val item = conversation.optJSONObject(i) ?: continue
                val role = item.optString("role", "user")
                val content = item.optString("content", "").takeLast(700)
                append(if (role == "assistant") "JARVIS: " else "کاربر: ")
                append(content).append("\\n")
            }
        }
        status.text = if (onlineConfigured) "در حال دریافت پاسخ آنلاین…" else "در حال پردازش روی گوشی…"
        setJarvisMode(JarvisOrbView.Mode.THINKING)
        try {
            aiExecutor.execute {
                try {
                    val answer = if (onlineConfigured) {
                        try {
                            agentCore.askOnline(
                                "تاریخچه کوتاه گفتگو:\\n$historyText\\nپیام جدید کاربر:\\n${prompt.take(2500)}",
                                maxTokens = if (voiceSessionActive) 128 else 160
                            ).trim()
                        } catch (onlineError: Exception) {
                            if (!localEnabled) throw onlineError
                            runOnUiThread { if (!isFinishing && requestId == aiRequestGeneration.get()) status.text = "پاسخ آنلاین نرسید؛ انتقال به هوش محلی…" }
                            if (!localAi.isLoaded()) {
                                val savedPath = prefs.getString("local_model_path", "") ?: ""
                                val savedFile = if (savedPath.isNotBlank()) java.io.File(savedPath) else localModelFile
                                check(savedFile.isFile && isValidGguf(savedFile, 100000000L)) {
                                    "مدل محلی نصب یا آماده بارگذاری نیست؛ فایل GGUF را بررسی کن."
                                }
                                val deadline = System.currentTimeMillis() + 30000L
                                while (localModelLoading && !localAi.isLoaded() && System.currentTimeMillis() < deadline) Thread.sleep(250L)
                                if (!localAi.isLoaded()) localAi.load(savedFile.absolutePath, 2, 1024)
                            }
                            check(localAi.isLoaded()) { "موتور هوش محلی بارگذاری نشد." }
                            val localPrompt = agentCore.buildLocalPrompt(prompt, conversation)
                            localAi.generate(localPrompt, 128).trim()
                        }
                    } else {
                        val localPrompt = agentCore.buildLocalPrompt(prompt, conversation)
                        localAi.generate(localPrompt, 96).trim()
                    }
                    val cleaned = normalizePersianOutput(answer.replace(Regex("<think>[\\s\\S]*?</think>"), "").trim())
                    if (cleaned.isBlank()) throw IllegalStateException("پاسخ دستیار خالی بود.")
                    runOnUiThread {
                        if (isFinishing || requestId != aiRequestGeneration.get()) return@runOnUiThread
                        val action = parseAiAction(cleaned)
                        if (action != null) {
                            val command = action.optString("command", "").trim()
                            if (isAllowedAiCommand(command)) {
                                val message = "برای اجرای این فرمان تأیید تو لازم است: $command"
                                addLog("JARVIS", message)
                                addConversationMessage("assistant", message)
                                confirmAiAction(command)
                            } else {
                                val message = "این فرمان در فهرست عملیات امن و پشتیبانی‌شده نیست؛ اجرا نشد."
                                addLog("JARVIS", message)
                                addConversationMessage("assistant", message)
                                speak(message)
                            }
                        } else {
                            addLog("JARVIS", cleaned)
                            addConversationMessage("assistant", cleaned)
                            status.text = if (onlineConfigured) "پاسخ آنلاین آماده شد" else "پاسخ محلی آماده شد"
                            speak(cleaned)
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (!isFinishing && requestId == aiRequestGeneration.get())
                            reply("پاسخ‌گویی ناموفق بود: ${e.message ?: "خطای شبکه یا مدل"}")
                    }
                } finally {
                    aiRequestActive.set(false)
                    val nextPrompt = pendingAiPrompts.poll()
                    persistPendingAiPrompts()
                    if (!nextPrompt.isNullOrBlank()) {
                        runOnUiThread {
                            if (!isFinishing) {
                                status.text = "در حال اجرای درخواست بعدی از صف…"
                                speechWatchdog.postDelayed({ if (!isFinishing) askLocal(nextPrompt) }, 350L)
                            }
                        }
                    }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            aiRequestActive.set(false)
            reply("پردازشگر پاسخ‌گویی بسته شده؛ برنامه را دوباره باز کن.")
        }
    }

    private fun parseAiAction(raw: String): JSONObject? {
        return try {
            val cleaned = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            val start = cleaned.indexOf('{')
            val end = cleaned.lastIndexOf('}')
            if (start < 0 || end <= start) null else JSONObject(cleaned.substring(start, end + 1)).takeIf { it.optString("type") == "action" }
        } catch (_: Exception) { null }
    }

    // Strict allowlist: the model may suggest only commands already implemented locally.
    private fun isAllowedAiCommand(command: String): Boolean {
        val q = normalize(command)
        if (q.isBlank() || q.length > 100) return false
        val hasPercent = Regex("\\d{1,3}").containsMatchIn(q)
        return when {
            q.contains("وای فای") || q.contains("wifi") || q.contains("بلوتوث") -> true
            q.contains("چراغ قوه") || q.contains("چراغ") || q.contains("فلش") -> q.contains("روشن") || q.contains("خاموش")
            q.contains("روشنایی") || q.contains("نور صفحه") || q.contains("صدا") || q.contains("ولوم") -> hasPercent
            q.contains("مزاحم نشو") || q.contains("عدم مزاحمت") -> true
            q.contains("تنظیمات باتری") || q == "باتری" || q == "تنظیمات" -> true
            q.contains("فهرست برنامه") || q.contains("برنامه ها") -> true
            q.endsWith("را باز کن") || q.endsWith("رو باز کن") || q.startsWith("باز کن ") || q.startsWith("بازکن ") -> true
            else -> false
        }
    }

    private fun confirmAiAction(command: String) {
        AlertDialog.Builder(this)
            .setTitle("تأیید اجرای فرمان")
            .setMessage("هوش مصنوعی پیشنهاد داده این فرمان اجرا شود:\n\n$command\n\nفقط در صورت تأیید تو اجرا می‌شود.")
            .setPositiveButton("تأیید و اجرا") { _, _ -> handleCommand(command) }
            .setNegativeButton("لغو") { _, _ -> reply("اجرای فرمان لغو شد") }
            .show()
    }

    private fun persistPendingAiPrompts() {
        try {
            val saved = JSONArray()
            pendingAiPrompts.forEach { saved.put(it) }
            prefs.edit().putString("pending_ai_prompts", saved.toString()).apply()
        } catch (_: Exception) {}
    }

    private fun normalizePersianOutput(raw: String): String {
        var value = raw.trim()
        value = value.replace(Regex("(?i)^\\s*(?:sure|okay|ok|of course|certainly|hello|hi)[!,. :—-]+"), "").trim()
        val replacements = listOf(
            "چه کاری می‌توانم برای شما انجام دهم؟" to "چیکار می‌تونم برات انجام بدم؟",
            "هدف شما چیست؟" to "واسه چی می‌خوای؟",
            "متوجه درخواست شما نشدم." to "نفهمیدم چی گفتی؛ یه بار دیگه بگو.",
            "آیا مایل به ادامه هستید؟" to "ادامه بدم؟",
            "درخواست شما انجام شد." to "انجام شد، دیگه چی؟",
            "لطفاً منتظر بمانید." to "یه لحظه صبر کن."
        )
        replacements.forEach { (formal, casual) -> value = value.replace(formal, casual) }
        return value
    }

    private fun interruptSpeechAndListen() {
        try { if (::tts.isInitialized) tts.stop() } catch (_: Exception) {}
        try { cloudPlayer?.stop(); cloudPlayer?.release() } catch (_: Exception) {}
        cloudPlayer = null
        cloudSpeechPending = false
        pendingSpeech = null
        speechWatchdogTask?.let { speechWatchdog.removeCallbacks(it) }
        speechWatchdogTask = null
        setJarvisMode(JarvisOrbView.Mode.IDLE)
        status.text = "صحبت قطع شد؛ گوش می‌دم."
        if (!voiceSessionActive) toggleVoiceConversation()
        else speechWatchdog.postDelayed({
            if (voiceSessionActive && activityVisible && !isFinishing) beginListening()
        }, 250L)
    }

    private fun reply(message: String) {
        val natural = normalizePersianOutput(message)
        status.text = natural
        addLog("JARVIS", natural)
        speak(natural)
    }
    private fun isJarvisSpeaking(): Boolean {
        return cloudSpeechPending || try { (::tts.isInitialized && tts.isSpeaking) || (cloudPlayer?.isPlaying == true) } catch (_: Exception) { false }
    }

    // After each completed user utterance, execute the command first and then reopen
    // recognition automatically. If JARVIS is speaking, wait until speech is finished.
    private fun resumeVoiceAfterCommand() {
        if (!voiceSessionActive || !activityVisible || isFinishing) return
        speechWatchdog.postDelayed({
            if (!voiceSessionActive || !activityVisible || isFinishing) return@postDelayed
            if (isJarvisSpeaking() || pendingSpeech != null) {
                resumeVoiceAfterCommand()
            } else if (!androidRecognitionActive && !voiceCaptureActive.get()) {
                beginListening()
            }
        }, 900L)
    }

    private fun armSpeechWatchdog() {
        speechWatchdogTask?.let { speechWatchdog.removeCallbacks(it) }
        val task = Runnable {
            try { if (::tts.isInitialized && tts.isSpeaking) tts.stop() } catch (_: Exception) {}
            try { cloudPlayer?.stop() } catch (_: Exception) {}
            finishSpeechTurn()
        }
        speechWatchdogTask = task
        speechWatchdog.postDelayed(task, 35000L)
    }

    // Remove accidental English conversational fillers before speech playback.
    private fun normalizeJarvisSpeech(raw: String): String {
        var value = raw.trim()
        val opening = Regex("(?i)^(?:sure|okay|ok|hello|hi there|hi|certainly|of course|well|so)[!,.،:؛\\s-]+")
        repeat(2) {
            val cleaned = opening.replaceFirst(value, "").trimStart()
            if (cleaned != value) value = cleaned
        }
        return value
    }

    private fun speak(message: String) {
        val spokenMessage = normalizeJarvisSpeech(message)
        if (spokenMessage.isBlank()) return
        if (selectedTtsMode() == "api") {
            if (cloudTts.isConfigured()) speakCloud(spokenMessage)
            else {
                if (::status.isInitialized) status.text = "موتور API انتخاب شده، اما کلید API تنظیم نیست."
                finishSpeechTurn()
            }
            return
        }
        if (selectedTtsMode() == "avacore" && findAvaCoreTtsPackage().isNullOrBlank()) {
            if (::status.isInitialized) status.text = "موتور آواکور در دسترس نیست؛ هیچ موتور دیگری خودکار جایگزین نشد."
            finishSpeechTurn()
            return
        }
        if (!::tts.isInitialized) { pendingSpeech = spokenMessage; return }
        if (!ttsReady) {
            pendingSpeech = spokenMessage
            if (::status.isInitialized) status.text = if (selectedTtsMode() == "avacore")
                "موتور آواکور هنوز آماده نشده یا صدای فارسی آن در دسترس نیست."
            else "صدای فارسی موتور گوشی آماده نیست؛ موتور خروجی را از تنظیمات بررسی کن."
            finishSpeechTurn()
            return
        }
        if (::orbView.isInitialized) setJarvisMode(JarvisOrbView.Mode.SPEAKING)
        armSpeechWatchdog()
        // Re-assert Persian immediately before every utterance. Some OEM TTS engines
        // silently switch back to their default (often English) after an earlier request.
        val faResult = try {
            if (selectedTtsMode() == "avacore") {
                val avaVoice = tts.voices?.firstOrNull { it.name == "fa-ir-ava-goftari" }
                if (avaVoice != null) tts.setVoice(avaVoice) else TextToSpeech.LANG_NOT_SUPPORTED
            } else {
                val exact = tts.setLanguage(Locale.forLanguageTag("fa-IR"))
                if (exact < TextToSpeech.LANG_AVAILABLE) tts.setLanguage(Locale("fa")) else exact
            }
        } catch (_: Exception) { TextToSpeech.LANG_NOT_SUPPORTED }
        if (faResult < TextToSpeech.LANG_AVAILABLE) {
            pendingSpeech = null
            if (selectedTtsMode() == "avacore") {
                status.text = "صدای فارسی آواکور در دسترس نیست؛ انتخاب آواکور حفظ شد و موتور دیگری جایگزین نشد."
            } else if (cloudTts.isConfigured()) {
                speakCloud(spokenMessage)
            } else {
                status.text = "صدای فارسی گوشی در دسترس نیست؛ بسته گفتار فارسی را نصب کن."
                finishSpeechTurn()
            }
            if (selectedTtsMode() == "avacore") finishSpeechTurn()
            return
        }
        val result = try {
            tts.setAudioAttributes(android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                .build())
            tts.speak(spokenMessage, TextToSpeech.QUEUE_FLUSH, android.os.Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
                putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
            }, "jarvis_${System.nanoTime()}")
        } catch (_: Exception) { TextToSpeech.ERROR }
        if (result == TextToSpeech.ERROR) {
            if (::orbView.isInitialized) setJarvisMode(JarvisOrbView.Mode.IDLE)
            status.text = "پخش صدا با موتور انتخاب‌شده ناموفق بود؛ موتور دیگری خودکار جایگزین نشد."
            finishSpeechTurn()
        }
    }

    private fun speakCloud(message: String) {
        val spokenMessage = normalizeJarvisSpeech(message)
        if (!cloudTts.isConfigured()) { pendingSpeech = message; status.text = "برای صدای فارسی آنلاین، کلید سرویس را وارد کن."; return }
        setJarvisMode(JarvisOrbView.Mode.SPEAKING)
        status.text = "در حال ساخت صدای فارسی JARVIS…"
        armSpeechWatchdog()
        cloudSpeechPending = true
        speechExecutor.execute {
            try {
                val audioFile = cloudTts.synthesize(spokenMessage)
                runOnUiThread {
                    try {
                        cloudPlayer?.release()
                        cloudPlayer = android.media.MediaPlayer().apply {
                            setDataSource(audioFile.absolutePath)
                            setOnPreparedListener { player -> status.text = "JARVIS در حال صحبت است…"; player.start() }
                            setOnCompletionListener { player ->
                                player.release(); cloudPlayer = null
                                cloudSpeechPending = false
                                finishSpeechTurn()
                                try { audioFile.delete() } catch (_: Exception) {}
                            }
                            setOnErrorListener { player, _, _ ->
                                player.release(); cloudPlayer = null
                                cloudSpeechPending = false
                                status.text = "پخش صدای فارسی ناموفق بود."
                                finishSpeechTurn()
                                try { audioFile.delete() } catch (_: Exception) {}
                                true
                            }
                            prepareAsync()
                        }
                    } catch (e: Exception) {
                        cloudPlayer?.release(); cloudPlayer = null
                        cloudSpeechPending = false
                        status.text = "پخش صدای فارسی ناموفق بود: ${e.message ?: "خطا"}"
                        finishSpeechTurn()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    cloudSpeechPending = false
                    status.text = "ساخت صدای فارسی از API ناموفق بود: " + (e.message ?: "خطای شبکه")
                    finishSpeechTurn()
                }
            }
        }
    }

    private fun finishSpeechTurn() {
        cloudSpeechPending = false
        speechWatchdogTask?.let { speechWatchdog.removeCallbacks(it) }
        speechWatchdogTask = null
        if (::orbView.isInitialized) { orbView.setAudioLevel(0f); setJarvisMode(JarvisOrbView.Mode.IDLE) }
        if (voiceSessionActive && activityVisible && !isFinishing) {
            android.os.Handler(mainLooper).postDelayed({
                if (voiceSessionActive && activityVisible && !isFinishing && !isJarvisSpeaking()) beginListening()
            }, 500)
            return
        }
        if (wakePromptPending && activityVisible && !isFinishing) {
            wakePromptPending = false
            wakeCommandInProgress = true
            beginListening()
        } else if (wakeMode && activityVisible && !isFinishing) {
            wakeCommandInProgress = false
            startWakeServiceNow()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == requestMic && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            if (voiceSessionActive) beginListening() else toggleVoiceConversation()
        }
        else if (requestCode == requestMic) reply("برای فرمان صوتی باید مجوز میکروفون را بدهی")
        if (requestCode == 104) {
            if (android.os.Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) startWakeServiceNow()
            else reply("مجوز اعلان داده نشد؛ برای نمایش اعلان دائمی باید آن را از تنظیمات مجاز کنی")
        }
        if (requestCode == requestSmsContacts) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) openContactForAction(pendingSmsRecipient, pendingSmsBody, pendingContactAction)
            else reply("بدون اجازه مخاطبین نمی‌توانم نام مخاطب را پیدا کنم.")
            return
        }
        if (requestCode == requestContactAction) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                openContactForAction(pendingSmsRecipient, pendingSmsBody, pendingContactAction)
            } else if (pendingContactAction == "sms" && pendingSmsNumber.isNotBlank()) {
                openSmsComposer(pendingSmsNumber, pendingSmsBody, pendingSmsRecipient)
            } else reply("مجوز تماس داده نشد؛ عملیات انجام نشد.")
            return
        }
        if (requestCode == requestCorePermissions) {
            updatePermissionStatus()
            val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val cameraGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            reply("نتیجه مجوزها بررسی شد. مجوزهای ویژه را می‌توانی از مرکز مجوزها فعال کنی.")
            finishFirstLaunchPermissionFlow()
        }
    }

    private fun tryFallbackTtsEngine(): Boolean {
        if (selectedTtsMode() != "device" || ttsFallbackAttempted || selectedTtsEnginePackage == "com.google.android.tts") return false
        val googleAvailable = try {
            packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
                .any { it.serviceInfo.packageName == "com.google.android.tts" }
        } catch (_: Exception) { false }
        if (!googleAvailable) return false
        return try {
            ttsFallbackAttempted = true
            try { tts.stop(); tts.shutdown() } catch (_: Exception) {}
            selectedTtsEnginePackage = "com.google.android.tts"
            tts = TextToSpeech(this, this, "com.google.android.tts")
            true
        } catch (_: Exception) { false }
    }

    override fun onInit(code: Int) {
        if (code == TextToSpeech.SUCCESS) {
            try {
                tts.setAudioAttributes(android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build())
                tts.setSpeechRate(0.92f)
                tts.setPitch(1.0f)
            } catch (_: Exception) { }
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    runOnUiThread { if (::orbView.isInitialized) { setJarvisMode(JarvisOrbView.Mode.SPEAKING); orbView.setAudioLevel(0.15f) } }
                }
                override fun onDone(utteranceId: String?) { runOnUiThread { finishSpeechTurn() } }
                override fun onError(utteranceId: String?) {
                    runOnUiThread {
                        status.text = "موتور گفتار نتوانست صدا را پخش کند؛ صدای فارسی گوشی را بررسی کن."
                        finishSpeechTurn()
                    }
                }
                override fun onError(utteranceId: String?, errorCode: Int) {
                    onError(utteranceId)
                }
                override fun onAudioAvailable(utteranceId: String?, audio: ByteArray?) {
                    if (audio == null || audio.size < 2) return
                    var sum = 0.0; var count = 0; var i = 0
                    while (i + 1 < audio.size) {
                        val sample = ((audio[i + 1].toInt() shl 8) or (audio[i].toInt() and 255)).toShort().toInt()
                        sum += sample.toDouble() * sample.toDouble(); count++; i += 2
                    }
                    val level = if (count == 0) 0f else (kotlin.math.sqrt(sum / count) / 12000.0).toFloat().coerceIn(0f, 1f)
                    runOnUiThread { if (::orbView.isInitialized) orbView.setAudioLevel(level) }
                }
            })
            var result = tts.setLanguage(Locale.forLanguageTag("fa-IR"))
            if (result < TextToSpeech.LANG_AVAILABLE) result = tts.setLanguage(Locale("fa"))
            val persianVoices = try { tts.voices?.filter { it.locale.language == "fa" }.orEmpty() } catch (_: Exception) { emptyList() }
            val savedVoice = prefs.getString("tts_voice", "").orEmpty()
            val selectedPersianVoice = if (selectedTtsMode() == "avacore") {
                persianVoices.firstOrNull { it.name == "fa-ir-ava-goftari" }
            } else {
                persianVoices.firstOrNull { it.name == savedVoice } ?: persianVoices.maxByOrNull { it.quality }
            }
            if (selectedPersianVoice != null) {
                val voiceResult = try { tts.setVoice(selectedPersianVoice) } catch (_: Exception) { TextToSpeech.ERROR }
                if (voiceResult == TextToSpeech.SUCCESS) result = TextToSpeech.LANG_AVAILABLE
            }
            if (selectedTtsMode() == "avacore" && selectedPersianVoice == null) result = TextToSpeech.LANG_NOT_SUPPORTED
            // Do not require an explicitly enumerated Persian Voice: some Android TTS engines
            // support fa-IR through setLanguage while exposing an empty voices list.
            ttsReady = result >= TextToSpeech.LANG_AVAILABLE
            if (!ttsReady && selectedTtsMode() == "device" && tryFallbackTtsEngine()) return
            if (!ttsReady) {
                status.text = when (selectedTtsMode()) {
                    "avacore" -> "موتور آواکور انتخاب شده، اما صدای فارسی آن آماده نیست؛ موتور دیگری خودکار جایگزین نمی‌شود."
                    "api" -> if (cloudTts.isConfigured()) "صدای فارسی API آماده استفاده است." else "کلید API صدای فارسی تنظیم نشده است."
                    else -> "صدای فارسی موتور گوشی آماده نیست؛ تنظیمات موتور گفتار را بررسی کن."
                }
            } else {
                val engineLabel = when {
                    selectedTtsEnginePackage.contains("xiaomi", true) ||
                        selectedTtsEnginePackage.contains("miui", true) ||
                        selectedTtsEnginePackage.contains("mibrain", true) -> "شیائومی"
                    selectedTtsEnginePackage == "com.google.android.tts" -> "Google"
                    selectedTtsMode() == "avacore" -> "AvaCore آفلاین"
                    else -> "موتور پیش‌فرض گوشی"
                }
                status.text = "صدای فارسی JARVIS آماده است · $engineLabel"
            }
            if (ttsReady || (selectedTtsMode() == "api" && cloudTts.isConfigured())) pendingSpeech?.let { queued -> pendingSpeech = null; speak(queued) }
        } else {
            if (selectedTtsMode() == "device" && tryFallbackTtsEngine()) return
            ttsReady = false
            status.text = when (selectedTtsMode()) {
                "avacore" -> "راه‌اندازی موتور آواکور ناموفق بود؛ انتخاب حفظ شد و جایگزینی خودکار انجام نشد."
                "api" -> if (cloudTts.isConfigured()) "صدای فارسی API آماده استفاده است." else "کلید API صدای فارسی تنظیم نشده است."
                else -> "موتور تبدیل متن به گفتار گوشی راه‌اندازی نشد؛ تنظیمات گفتار را بررسی کن."
            }
            if (selectedTtsMode() == "api" && cloudTts.isConfigured()) pendingSpeech?.let { queued -> pendingSpeech = null; speak(queued) }
        }
    }

    override fun onDestroy() {
        if (modelReceiverRegistered) {
            try { unregisterReceiver(modelDownloadReceiver) } catch (_: Exception) { }
            modelReceiverRegistered = false
        }
        if (wakeReceiverRegistered) {
            try { unregisterReceiver(wakeDetectedReceiver) } catch (_: Exception) {}
            wakeReceiverRegistered = false
        }
        androidRecognitionActive = false
        destroySpeechRecognizer()
        if (::tts.isInitialized) { tts.stop(); tts.shutdown() }
        try { cloudPlayer?.stop() } catch (_: Exception) {}
        try { cloudPlayer?.release() } catch (_: Exception) {}
        cloudPlayer = null
        speechExecutor.shutdownNow()
        speechWatchdogTask?.let { speechWatchdog.removeCallbacks(it) }
        aiRequestGeneration.incrementAndGet()
        aiExecutor.shutdownNow()
        // Queue native cleanup behind any active inference to avoid freeing the model mid-generation.
        try {
            executor.execute { try { localAi.unload() } catch (_: Exception) { } }
            executor.shutdown()
            voiceExecutor.shutdownNow()
        } catch (_: Exception) {
            executor.shutdownNow()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_WAKE_DETECTED = "com.chtai.assistant.EXTRA_WAKE_DETECTED"
        private const val WHISPER_MODEL_FILENAME = "ggml-base.bin"
        private const val WHISPER_MODEL_URL = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base.bin"
        private const val KEY_WHISPER_DOWNLOAD_ID = "jarvis_whisper_download_id"
        private const val MODEL_FILENAME = "Qwen_Qwen3-1.7B-Q4_K_M.gguf"
        private const val MODEL_URL = "https://huggingface.co/bartowski/Qwen_Qwen3-1.7B-GGUF/resolve/main/Qwen_Qwen3-1.7B-Q4_K_M.gguf"
        private const val KEY_MODEL_DOWNLOAD_ID = "jarvis_model_download_id_17b"
    }

}