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
import android.os.Handler
import android.os.Looper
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
import android.provider.MediaStore
import android.content.ContentUris
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : Activity(), TextToSpeech.OnInitListener {
    private lateinit var status: TextView
    private lateinit var orbView: JarvisOrbView
    private lateinit var dynamicIsland: TextView
    private val voiceCaptureActive = java.util.concurrent.atomic.AtomicBoolean(false)
    private val whisperLoadActive = java.util.concurrent.atomic.AtomicBoolean(false)
    private lateinit var log: TextView
    private lateinit var chatScroll: ScrollView
    private lateinit var input: EditText
    private lateinit var tts: TextToSpeech
    private var speechRecognizer: SpeechRecognizer? = null
    @Volatile private var androidRecognitionActive = false
    @Volatile private var interruptionCommandHandled = false
    @Volatile private var liveModeActive = false
    private val liveRestartHandler = Handler(Looper.getMainLooper())
    private var liveRestartRunnable: Runnable? = null
    private val recognitionTimeoutHandler = Handler(Looper.getMainLooper())
    private var recognitionTimeoutRunnable: Runnable? = null
    private var ttsReady = false
    private var selectedTtsEnginePackage = ""
    private var ttsFallbackAttempted = false
    private val ttsTriedEnginePackages = mutableSetOf<String>()
    private val ttsInitTimeoutHandler = Handler(Looper.getMainLooper())
    private var ttsInitTimeoutRunnable: Runnable? = null
    private val ttsPlaybackWatchdogHandler = Handler(Looper.getMainLooper())
    private var ttsPlaybackWatchdogRunnable: Runnable? = null
    @Volatile private var pendingSpeech: String? = null
    @Volatile private var lastSpeechText: String = ""
    @Volatile private var lastTtsEvent: String = "هنوز صدایی پخش نشده"
    @Volatile private var lastTtsError: String = "ندارد"
    @Volatile private var lastTtsStartAt: Long = 0L
    @Volatile private var lastTtsDoneAt: Long = 0L
    @Volatile private var lastTtsAudioPeak: Float = 0f
    private var wakeMode = false
    private var pendingWakeMicPermission = false
    private var pendingLiveMicPermission = false
    private val executor = Executors.newSingleThreadExecutor()
    // Keep continuous microphone capture/transcription off the AI/model worker queue.
    private val voiceExecutor = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("cht_ai", Context.MODE_PRIVATE) }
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
    private val memoryStore by lazy { JarvisMemoryStore(this) }
    private val featureToggleStore by lazy { FeatureToggleStore(this) }
    private val providerRouter by lazy { JarvisProviderRouter(this) }
    private val taskPlanner by lazy { JarvisTaskPlanner(this) }
    private val liteRtLm by lazy { JarvisLiteRtLmEngine(this) }
    private val liteRtModelFile by lazy {
        java.io.File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir, LITERT_MODEL_FILENAME)
    }
    private val agentCore by lazy { JarvisAgentCore(this) }
    private val selfRepair by lazy { SelfRepairEngine(this) }
    private val updateManager by lazy { JarvisUpdateManager(this) }
    private val selfBuildUpdateHandler = Handler(Looper.getMainLooper())
    private var selfBuildUpdatePoll: Runnable? = null
    private var selfBuildUpdatePollCount = 0
    @Volatile private var pendingSelfRepairPatch: SelfRepairEngine.ProposedPatch? = null
    private val whisper = WhisperEngine()
    private val requestWhisperModel = 106
    private val requestDownloadFolder = 108
    private val requestSmsContacts = 109
    private val requestMusicPermission = 110
    private var pendingSmsRecipient = ""
    private var pendingSmsBody = ""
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
    @Volatile private var wakePromptPending = false
    @Volatile private var wakeCommandInProgress = false
    private val wakeDetectedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == WakeWordService.ACTION_WAKE_DETECTED && activityVisible) {
                handleWakeDetected()
            }
        }
    }

    private fun handleWakeDetected() {
        wakeMode = prefs.getBoolean("wake_mode_enabled", wakeMode)
        if (!wakeMode || !activityVisible || isFinishing) return
        wakePromptPending = true
        reply("در خدمتم، بگو چه کاری انجام بدهم")
    }

    private fun consumeWakeIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(WakeWordService.EXTRA_WAKE_DETECTED, false) == true) {
            intent.removeExtra(WakeWordService.EXTRA_WAKE_DETECTED)
            handleWakeDetected()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) setIntent(intent)
        if (intent != null) consumeSharedContent(intent)
        if (activityVisible && intent?.getBooleanExtra("open_feature_center", false) == true) {
            intent.removeExtra("open_feature_center")
            showFeatureToggleCenter()
        }
        if (activityVisible) consumeRoutineIntent(intent)
        // If this Activity is being brought forward from the background, defer handling
        // until onResume so the UI and microphone permission state are ready.
        if (activityVisible) consumeWakeIntent(intent)
    }
    private val modelDownloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == DownloadManager.ACTION_DOWNLOAD_COMPLETE) {
                val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
                when (id) {
                    prefs.getLong(KEY_WHISPER_DOWNLOAD_ID, -2L) -> handleWhisperDownloadComplete(id)
                    prefs.getLong(KEY_LITERT_DOWNLOAD_ID, -3L) -> handleLiteRtDownloadComplete(id)
                    else -> handleModelDownloadComplete(id)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wakeMode = prefs.getBoolean("wake_mode_enabled", false)
        // Honor the saved engine, and discover AvaCore using both its package ID and service label.
        val ttsServices = try {
            packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), PackageManager.MATCH_ALL)
        } catch (_: Exception) { emptyList() }
        fun engineText(info: android.content.pm.ServiceInfo): String =
            (info.packageName + " " + info.loadLabel(packageManager).toString()).lowercase(Locale.ROOT)
        val savedEngine = prefs.getString("tts_engine_package", "").orEmpty()
        val preferredService = ttsServices.firstOrNull { it.serviceInfo.packageName == savedEngine }
            ?: ttsServices.firstOrNull { engineText(it.serviceInfo).contains("avacore") || engineText(it.serviceInfo).contains("ava core") || engineText(it.serviceInfo).contains("آوا کور") }
            ?: ttsServices.firstOrNull { engineText(it.serviceInfo).contains("xiaomi") || engineText(it.serviceInfo).contains("miui") || engineText(it.serviceInfo).contains("mibrain") }
            ?: ttsServices.firstOrNull { it.serviceInfo.packageName == "com.google.android.tts" }
            ?: ttsServices.firstOrNull()
        val preferredTtsEngine = preferredService?.serviceInfo?.packageName
        selectedTtsEnginePackage = preferredTtsEngine.orEmpty()
        if (selectedTtsEnginePackage.isNotBlank()) {
            prefs.edit().putString("tts_engine_package", selectedTtsEnginePackage).apply()
            ttsTriedEnginePackages.add(selectedTtsEnginePackage)
        }
        tts = if (preferredTtsEngine.isNullOrBlank()) TextToSpeech(this, this)
            else TextToSpeech(this, this, preferredTtsEngine)
        scheduleTtsInitTimeout()
        restoreConversation()
        buildUi()
        consumeSharedContent(intent)
        registerModelDownloadReceiver()
        autoLoadLocalModel()
        autoLoadWhisperModel()
        window.decorView.postDelayed({ checkForJarvisUpdate(silent = true) }, 10000L)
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
            setPadding(dp(16), dp(14), dp(16), dp(12))
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(2, 2, 10), Color.rgb(8, 5, 22), Color.rgb(1, 3, 12))
            )
        }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = glass(Color.argb(232, 12, 10, 31), Color.rgb(74, 72, 145), 20)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            elevation = dp(7).toFloat()
        }
        header.addView(actionButton("☰", "منوی JARVIS") { showJarvisMenu() }, LinearLayout.LayoutParams(dp(44), dp(44)))
        val brandBlock = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        brandBlock.addView(TextView(this).apply {
            text = "🤖"; textSize = 25f; gravity = Gravity.CENTER; setPadding(0, 0, dp(8), 0)
        }, LinearLayout.LayoutParams(-2, -2))
        val brandText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        brandText.addView(TextView(this).apply {
            text = "JARVIS"; textSize = 19f; letterSpacing = 0.16f; gravity = Gravity.CENTER
            setTextColor(Color.rgb(248, 247, 255)); typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        brandText.addView(TextView(this).apply {
            text = "دستیار هوشمند شخصی"; textSize = 9f; gravity = Gravity.CENTER
            setTextColor(Color.rgb(159, 170, 212)); letterSpacing = 0.04f
        })
        brandBlock.addView(brandText)
        header.addView(brandBlock, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(actionButton("⚙", "تنظیمات JARVIS") { showJarvisSettings() }, LinearLayout.LayoutParams(dp(44), dp(44)))
        root.addView(header, LinearLayout.LayoutParams(-1, dp(58)))
        dynamicIsland = TextView(this).apply {
            text = "●  JARVIS  ·  آماده‌باش"; textSize = 11f; letterSpacing = 0.04f; gravity = Gravity.CENTER
            setTextColor(Color.rgb(220, 208, 255)); setPadding(dp(22), dp(10), dp(22), dp(10))
            background = glass(Color.rgb(7, 6, 18), Color.rgb(116, 65, 205), 30); elevation = dp(10).toFloat()
        }
        root.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(4))
            addView(dynamicIsland, LinearLayout.LayoutParams(-2, -2))
        })
        val orbStage = FrameLayout(this).apply { clipChildren = false; clipToPadding = false }
        orbView = JarvisOrbView(this)
        orbView.setOnClickListener { toggleLiveMode() }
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
        }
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
            isFillViewport = false
            isSmoothScrollingEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            // The history view must never take keyboard focus away from the message editor.
            descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
            isFocusable = false
            isFocusableInTouchMode = false
            addView(log, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ))
            // Keep vertical swipe gestures owned by the chat history.
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN,
                    android.view.MotionEvent.ACTION_MOVE -> view.parent?.requestDisallowInterceptTouchEvent(true)
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL -> view.parent?.requestDisallowInterceptTouchEvent(false)
                }
                false
            }
            setBackgroundColor(Color.TRANSPARENT)
        }
        chatShell.addView(chatScroll, LinearLayout.LayoutParams(-1, dp(190)))
        root.addView(chatShell, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
        composer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = glass(Color.rgb(10, 8, 24), Color.rgb(108, 66, 185), 24)
            setPadding(dp(8), dp(5), dp(7), dp(5)); visibility = View.GONE
        }
        input = EditText(this).apply {
            hint = "پیامت را برای JARVIS بنویس…"
            setHintTextColor(Color.rgb(130, 128, 160))
            setTextColor(Color.WHITE)
            textSize = 16f
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                android.text.InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
            setSingleLine(true)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setBackgroundColor(Color.TRANSPARENT)
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL
            isFocusable = true
            isFocusableInTouchMode = true
            isEnabled = true
            isClickable = true
            isCursorVisible = true
            showSoftInputOnFocus = true
            minHeight = dp(44)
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
        // Keep EditText's native touch/cursor handling; do not override its click pipeline.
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
                // Wait until the composer is attached and laid out, then give focus only to EditText.
                input.post {
                    chatScroll.fullScroll(View.FOCUS_DOWN)
                    input.requestFocus()
                    input.setSelection(input.text?.length ?: 0)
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
        bottomControls.addView(actionButton("🎙", "شروع یا توقف گفتگوی زنده") { toggleLiveMode() }, LinearLayout.LayoutParams(0, dp(52), 1f))
        root.addView(bottomControls)
        setContentView(root)
    }

    private fun showJarvisMenu() {
        val items = arrayOf("خانه و دستیار صوتی", "گفتگوی متنی", "تنظیمات", "برنامه‌های گوشی", "درباره JARVIS")
        AlertDialog.Builder(this).setTitle("منوی JARVIS").setItems(items) { _, which ->
            when (which) {
                0 -> { setJarvisMode(JarvisOrbView.Mode.IDLE); status.text = "برای صحبت، روی گوی نورانی بزن" }
                1 -> status.text = "برای باز کردن گفتگوی متنی، دکمه «چت» پایین صفحه را بزن"
                2 -> showJarvisSettings()
                3 -> showApps()
                4 -> AlertDialog.Builder(this).setTitle("درباره JARVIS")
                    .setMessage("دستیار هوشمند صوتی و متنی فارسی\nبا پشتیبانی از مدل محلی و موتور آنلاین اختیاری.")
                    .setPositiveButton("باشه", null).show()
            }
        }.setNegativeButton("بستن", null).show()
    }

    private fun setJarvisMode(mode: JarvisOrbView.Mode) {
        if (::orbView.isInitialized) orbView.setMode(mode)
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

    private fun scheduleTtsInitTimeout() {
        ttsInitTimeoutRunnable?.let { ttsInitTimeoutHandler.removeCallbacks(it) }
        ttsInitTimeoutRunnable = Runnable {
            if (!ttsReady && !isFinishing) fallbackToDefaultTts("موتور صدای انتخاب‌شده پاسخ نداد؛ در حال امتحان موتور پیش‌فرض گوشی…")
        }
        ttsInitTimeoutHandler.postDelayed(ttsInitTimeoutRunnable!!, 15000L)
    }

    private fun cancelTtsInitTimeout() {
        ttsInitTimeoutRunnable?.let { ttsInitTimeoutHandler.removeCallbacks(it) }
        ttsInitTimeoutRunnable = null
    }

    private fun cancelTtsPlaybackWatchdog() {
        ttsPlaybackWatchdogRunnable?.let { ttsPlaybackWatchdogHandler.removeCallbacks(it) }
        ttsPlaybackWatchdogRunnable = null
    }

    private fun scheduleTtsPlaybackWatchdog() {
        cancelTtsPlaybackWatchdog()
        val requestedText = lastSpeechText
        ttsPlaybackWatchdogRunnable = Runnable {
            if (lastSpeechText == requestedText && lastTtsEvent == "درخواست پخش ارسال شد") {
                lastTtsError = "موتور گفتار تا ۸ ثانیه شروع پخش را گزارش نکرد."
                pendingSpeech = requestedText
                fallbackToDefaultTts("موتور انتخاب‌شده صدا را شروع نکرد؛ در حال بررسی موتورهای گفتار نصب‌شده…")
                continueListeningAfterSpeech()
            }
        }
        ttsPlaybackWatchdogHandler.postDelayed(ttsPlaybackWatchdogRunnable!!, 8000L)
    }

    private fun retryTtsInitialization() {
        ttsReady = false
        ttsFallbackAttempted = false
        ttsTriedEnginePackages.clear()
        if (selectedTtsEnginePackage.isNotBlank()) ttsTriedEnginePackages.add(selectedTtsEnginePackage)
        pendingSpeech = "سلام. صدای فارسی JARVIS آماده شد."
        cancelTtsInitTimeout()
        cancelTtsPlaybackWatchdog()
        try {
            if (::tts.isInitialized) { tts.stop(); tts.shutdown() }
            selectedTtsEnginePackage = prefs.getString("tts_engine_package", "").orEmpty()
            tts = if (selectedTtsEnginePackage.isBlank()) TextToSpeech(this, this)
                else TextToSpeech(this, this, selectedTtsEnginePackage)
            status.text = "در حال راه‌اندازی دوباره موتور صدای فارسی…"
            setJarvisMode(JarvisOrbView.Mode.THINKING)
            scheduleTtsInitTimeout()
        } catch (e: Exception) {
            status.text = "راه‌اندازی دوباره صدا ناموفق بود: " + (e.message ?: "خطای ناشناخته")
            setJarvisMode(JarvisOrbView.Mode.IDLE)
        }
    }

    private fun showJarvisSettings() {
        val groups = arrayOf(
            "هوش مصنوعی و مدل‌ها" to arrayOf("دانلود / فعال‌سازی مدل محلی Qwen", "انتخاب فایل مدل GGUF", "تخلیه مدل از حافظه", "روشن / خاموش کردن هوش محلی", "تنظیم موتور هوش آنلاین", "مدیریت ۱۳ ارائه‌دهنده و تعویض خودکار"),
            "صدا و گفتار" to arrayOf("مدیریت چندموتوره و انتخاب موتور اصلی", "انتخاب صدای خروجی JARVIS", "دانلود / فعال‌سازی تشخیص گفتار Whisper", "راهنمای نصب صدای فارسی گوشی"),
            "گوشی و دسترسی‌ها" to arrayOf("مدیریت مجوزهای گوشی", "دسترسی به آهنگ‌های گوشی", "برنامه‌های نصب‌شده", "تنظیمات وای‌فای", "تنظیمات بلوتوث", "صدا و روشنایی", "تنظیمات باتری"),
            "پشتیبان‌گیری و اطلاعات" to arrayOf("ساخت فایل پشتیبان JARVIS", "بازیابی فایل پشتیبان", "فعال / غیرفعال کردن گوش‌به‌زنگ", "پاک‌کردن تاریخچه گفتگو", "درباره JARVIS"),
            "سلامت و گزارش اشکال" to arrayOf("گزارش کامل وضعیت JARVIS", "ارسال گزارش اشکال", "آزمون صدای فارسی"),
            "کنترل قابلیت‌ها" to arrayOf("مرکز کنترل ON/OFF"),
            "نمایشگر شناور" to arrayOf("تنظیمات کامل Dynamic Island"),
            "خودساز و خودارتقایی" to arrayOf("ورود به مرکز برنامه‌نویسی و خودترمیم JARVIS"),
            "حافظه JARVIS" to arrayOf("مدیریت حافظه چهارلایه و اطلاعات ذخیره‌شده"),
            "بینایی و درک صفحه" to arrayOf("فعال‌سازی دسترسی خواندن صفحه", "خواندن محتوای صفحه فعلی"),
            "هوش محلی LiteRT-LM" to arrayOf("دانلود مدل آفلاین Qwen3-0.6B (حدود ۵۸۶ مگابایت)", "بارگذاری یا تخلیه مدل LiteRT-LM")
        )
        val actions = arrayOf(
            arrayOf<() -> Unit>({ promptRecommendedModelDownload() }, { selectLocalModel() }, { unloadLocalModel() }, { toggleLocalAi() }, { showOnlineAiSettings() }, { showProviderRouterSettings() }),
            arrayOf<() -> Unit>({ showTtsEnginePicker() }, { showVoicePicker() }, { promptWhisperModelDownload() }, { showTtsHelp() }),
            arrayOf<() -> Unit>({ showPermissionCenter() }, { requestMusicLibraryPermission() }, { showApps() }, { openWifi() }, { openSettings(Settings.ACTION_BLUETOOTH_SETTINGS) }, { volumeDialog() }, { openSettings(Settings.ACTION_BATTERY_SAVER_SETTINGS) }),
            arrayOf<() -> Unit>({ createJarvisBackup() }, { restoreJarvisBackup() }, { toggleWakeMode() }, { clearConversation() }, { showAboutJarvis() }),
            arrayOf<() -> Unit>({ showJarvisDiagnostics(false) }, { showJarvisDiagnostics(true) }, { testPersianSpeech() }),
            arrayOf<() -> Unit>({ showFeatureToggleCenter() }),
            arrayOf<() -> Unit>({ startActivity(Intent(this, DynamicIslandSettingsActivity::class.java)) }),
            arrayOf<() -> Unit>({ showSelfRepairConsole() }),
            arrayOf<() -> Unit>({ showMemoryCenter() }),
            arrayOf<() -> Unit>({ openSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS) }, { readCurrentScreen() }),
            arrayOf<() -> Unit>({ promptLiteRtModelDownload() }, { toggleLiteRtLm() })
        )
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }
        lateinit var dialog: AlertDialog
        for (g in groups.indices) {
            val heading = TextView(this).apply {
                text = groups[g].first
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(Color.rgb(190, 174, 255))
                setPadding(dp(8), dp(13), dp(8), dp(7))
            }
            panel.addView(heading)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = glass(Color.rgb(13, 11, 31), Color.rgb(77, 65, 139), 20)
                setPadding(dp(9), dp(7), dp(9), dp(7))
            }
            for (i in groups[g].second.indices) {
                val item = groups[g].second[i]
                val row = Button(this).apply {
                    text = item
                    textSize = 13f
                    isAllCaps = false
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    setTextColor(Color.rgb(238, 237, 255))
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    minHeight = dp(46)
                    minimumHeight = dp(46)
                    stateListAnimator = null
                    background = android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                        intArrayOf(Color.rgb(32, 29, 66), Color.rgb(20, 25, 55))
                    ).apply {
                        cornerRadius = dp(13).toFloat()
                        setStroke(dp(1), Color.rgb(64, 65, 119))
                    }
                    setPadding(dp(14), dp(5), dp(12), dp(5))
                    setOnClickListener {
                        dialog.dismiss()
                        actions[g][i].invoke()
                    }
                }
                card.addView(row, LinearLayout.LayoutParams(-1, dp(46)).apply {
                    topMargin = dp(3)
                    bottomMargin = dp(3)
                })
            }
            panel.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        }
        scroll.addView(panel)
        dialog = AlertDialog.Builder(this)
            .setTitle("تنظیمات حرفه‌ای JARVIS")
            .setView(scroll)
            .setPositiveButton("بستن", null)
            .create()
        dialog.show()
    }


    /** A single control center for features that already have real runtime handlers. */
    private fun showFeatureToggleCenter() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(8))
        }
        val rows = mutableListOf<() -> Unit>()
        fun addToggle(label: String, isEnabled: () -> Boolean, toggle: () -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(6), dp(8), dp(6))
                background = glass(Color.rgb(13, 11, 31), Color.rgb(77, 65, 139), 14)
            }
            row.addView(TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(Color.WHITE)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            lateinit var button: Button
            val refresh: () -> Unit = {
                val enabled = isEnabled()
                button.text = if (enabled) "ON" else "OFF"
                button.setTextColor(Color.WHITE)
                button.background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(13).toFloat()
                    setColor(if (enabled) Color.rgb(22, 145, 78) else Color.rgb(174, 42, 48))
                    setStroke(dp(1), Color.argb(90, 220, 230, 255))
                }
            }
            button = Button(this).apply {
                isAllCaps = false
                textSize = 12f
                setOnClickListener {
                    toggle()
                    postDelayed({ refresh() }, 650L)
                }
            }
            row.addView(button, LinearLayout.LayoutParams(dp(78), dp(42)))
            panel.addView(row, LinearLayout.LayoutParams(-1, dp(58)).apply { bottomMargin = dp(7) })
            rows.add(refresh)
            refresh()
        }

        addToggle("هوش مصنوعی محلی", { prefs.getBoolean("local_ai_enabled", true) }, { toggleLocalAi() })
        addToggle("ورودی صوتی", { featureToggleStore.isEnabled(FeatureToggleStore.Feature.VOICE_INPUT) }, {
            val next = !featureToggleStore.isEnabled(FeatureToggleStore.Feature.VOICE_INPUT)
            featureToggleStore.setEnabled(FeatureToggleStore.Feature.VOICE_INPUT, next)
            if (!next) {
                liveModeActive = false
                wakeMode = false
                wakePromptPending = false
                wakeCommandInProgress = false
                pendingWakeMicPermission = false
                pendingLiveMicPermission = false
                voiceCaptureActive.set(false)
                prefs.edit().putBoolean("wake_mode_enabled", false).apply()
                cancelLiveRestart()
                setLiveAudioCommunicationMode(false)
                androidRecognitionActive = false
                destroySpeechRecognizer()
                stopService(Intent(this, WakeWordService::class.java))
                updateIslandMicStatus("ورودی صوتی JARVIS خاموش شد", false)
            }
        })
        addToggle("کلمه بیدارباش / گوش‌به‌زنگ", {
            prefs.getBoolean("wake_mode_enabled", false) || isWakeServiceRunning()
        }, { toggleWakeMode() })
        val wakePhraseButton = Button(this).apply {
            text = "تنظیم عبارت اختصاصی بیدارباش"
            isAllCaps = false
            setOnClickListener {
                val field = EditText(this@MainActivity).apply {
                    hint = "مثلاً: دستیار بیدار شو"
                    setText(prefs.getString("wake_phrase_custom", "").orEmpty())
                    setSingleLine(true)
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("عبارت اختصاصی بیدارباش")
                    .setMessage("عبارت کوتاه انتخاب کن. عبارت‌های پیش‌فرض «جارویس» و «بیدار شو» هم فعال می‌مانند.")
                    .setView(field)
                    .setNegativeButton("انصراف", null)
                    .setNeutralButton("پاک‌کردن") { _, _ ->
                        prefs.edit().remove("wake_phrase_custom").apply()
                        reply("عبارت اختصاصی پاک شد.")
                    }
                    .setPositiveButton("ذخیره") { _, _ ->
                        val phrase = field.text.toString().trim()
                        if (phrase.length !in 3..32) {
                            reply("عبارت باید بین ۳ تا ۳۲ نویسه باشد.")
                        } else {
                            prefs.edit().putString("wake_phrase_custom", phrase).apply()
                            reply("عبارت بیدارباش اختصاصی ذخیره شد. از این پس «$phrase» هم قابل استفاده است.")
                        }
                    }.show()
            }
        }
        panel.addView(wakePhraseButton, LinearLayout.LayoutParams(-1, dp(46)))
        addToggle("مکالمه زنده", { liveModeActive }, { toggleLiveMode() })
        addToggle("هوش آنلاین", { featureToggleStore.isEnabled(FeatureToggleStore.Feature.ONLINE_AI) }, {
            featureToggleStore.setEnabled(FeatureToggleStore.Feature.ONLINE_AI, !featureToggleStore.isEnabled(FeatureToggleStore.Feature.ONLINE_AI))
        })
        addToggle("تعویض خودکار بین ارائه‌دهندگان", { featureToggleStore.isEnabled(FeatureToggleStore.Feature.PROVIDER_FALLBACK) }, {
            featureToggleStore.setEnabled(FeatureToggleStore.Feature.PROVIDER_FALLBACK, !featureToggleStore.isEnabled(FeatureToggleStore.Feature.PROVIDER_FALLBACK))
        })
        addToggle("بینایی صفحه (مجوز Accessibility)", {
            featureToggleStore.isEnabled(FeatureToggleStore.Feature.SCREEN_VISION) &&
                JarvisScreenVisionService.isEnabled(this)
        }, {
            val featureEnabled = featureToggleStore.isEnabled(FeatureToggleStore.Feature.SCREEN_VISION)
            val serviceEnabled = JarvisScreenVisionService.isEnabled(this)
            if (featureEnabled) {
                featureToggleStore.setEnabled(FeatureToggleStore.Feature.SCREEN_VISION, false)
            } else {
                featureToggleStore.setEnabled(FeatureToggleStore.Feature.SCREEN_VISION, true)
                if (!serviceEnabled) {
                    reply("برای فعال‌شدن واقعی بینایی صفحه، دسترسی Accessibility را در صفحه بعد برای JARVIS روشن کن.")
                    try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    catch (_: Exception) { reply("تنظیمات دسترس‌پذیری باز نشد.") }
                }
            }
        })
        addToggle("مدل آفلاین LiteRT-LM", { featureToggleStore.isEnabled(FeatureToggleStore.Feature.LITERT_LM) && liteRtLm.isLoaded() }, {
            toggleLiteRtLm()
        })
        addToggle("سرور محلی Ollama", { providerRouter.isEnabled("ollama") }, {
            val next = !providerRouter.isEnabled("ollama")
            try {
                providerRouter.configure("ollama", next, providerRouter.endpoint("ollama"), providerRouter.model("ollama"), "")
                reply(if (next) "اتصال Ollama فعال شد؛ سرور باید روی localhost:11434 در حال اجرا باشد." else "اتصال Ollama غیرفعال شد.")
            } catch (e: Exception) { reply("تغییر وضعیت Ollama ناموفق بود: " + (e.message ?: "خطا")) }
        })
        addToggle("نمایش وضعیت دانلود در جزیره", { featureToggleStore.isEnabled(FeatureToggleStore.Feature.DOWNLOAD_STATUS) }, {
            featureToggleStore.setEnabled(FeatureToggleStore.Feature.DOWNLOAD_STATUS, !featureToggleStore.isEnabled(FeatureToggleStore.Feature.DOWNLOAD_STATUS))
        })
        addToggle("عامل اجرای چندمرحله‌ای", { featureToggleStore.isEnabled(FeatureToggleStore.Feature.MULTI_STEP_AGENT) }, {
            featureToggleStore.setEnabled(FeatureToggleStore.Feature.MULTI_STEP_AGENT, !featureToggleStore.isEnabled(FeatureToggleStore.Feature.MULTI_STEP_AGENT))
        })
        addToggle("اتصال و خودترمیم GitHub", { featureToggleStore.isEnabled(FeatureToggleStore.Feature.GITHUB_AGENT) }, {
            featureToggleStore.setEnabled(FeatureToggleStore.Feature.GITHUB_AGENT, !featureToggleStore.isEnabled(FeatureToggleStore.Feature.GITHUB_AGENT))
        })
        addToggle("کنترل موسیقی", { featureToggleStore.isEnabled(FeatureToggleStore.Feature.MUSIC_CONTROL) }, {
            featureToggleStore.setEnabled(FeatureToggleStore.Feature.MUSIC_CONTROL, !featureToggleStore.isEnabled(FeatureToggleStore.Feature.MUSIC_CONTROL))
        })
        addToggle("Read & Remember (دریافت متن از برنامه‌ها)", { featureToggleStore.isEnabled(FeatureToggleStore.Feature.READ_REMEMBER) }, {
            featureToggleStore.setEnabled(FeatureToggleStore.Feature.READ_REMEMBER, !featureToggleStore.isEnabled(FeatureToggleStore.Feature.READ_REMEMBER))
        })
        addToggle("حافظه موقت", { featureToggleStore.isEnabled(FeatureToggleStore.Feature.MEMORY_WORKING) }, {
            featureToggleStore.setEnabled(FeatureToggleStore.Feature.MEMORY_WORKING, !featureToggleStore.isEnabled(FeatureToggleStore.Feature.MEMORY_WORKING))
        })
        addToggle("حافظه بلندمدت", { featureToggleStore.isEnabled(FeatureToggleStore.Feature.MEMORY_LONG_TERM) }, {
            featureToggleStore.setEnabled(FeatureToggleStore.Feature.MEMORY_LONG_TERM, !featureToggleStore.isEnabled(FeatureToggleStore.Feature.MEMORY_LONG_TERM))
        })
        addToggle("یادگیری عادت‌ها", { featureToggleStore.isEnabled(FeatureToggleStore.Feature.MEMORY_HABITS) }, {
            featureToggleStore.setEnabled(FeatureToggleStore.Feature.MEMORY_HABITS, !featureToggleStore.isEnabled(FeatureToggleStore.Feature.MEMORY_HABITS))
        })
        addToggle("حافظه حساس رمزنگاری‌شده", { featureToggleStore.isEnabled(FeatureToggleStore.Feature.MEMORY_SENSITIVE) }, {
            featureToggleStore.setEnabled(FeatureToggleStore.Feature.MEMORY_SENSITIVE, !featureToggleStore.isEnabled(FeatureToggleStore.Feature.MEMORY_SENSITIVE))
        })
        addToggle("روتین‌های روزانه و یادآورها", { featureToggleStore.isEnabled(FeatureToggleStore.Feature.ROUTINE_AUTOMATION) }, {
            val next = !featureToggleStore.isEnabled(FeatureToggleStore.Feature.ROUTINE_AUTOMATION)
            featureToggleStore.setEnabled(FeatureToggleStore.Feature.ROUTINE_AUTOMATION, next)
            try {
                if (next) JarvisRoutineStore(this).rescheduleAll()
                else JarvisRoutineStore(this).cancelAllAlarms()
            } catch (e: Exception) {
                reply("به‌روزرسانی زمان‌بندی روتین‌ها ناموفق بود: " + (e.message ?: "خطای نامشخص"))
            }
        })
        val routineButton = Button(this).apply {
            text = "مدیریت روتین‌های روزانه"
            isAllCaps = false
            setOnClickListener { showRoutineCenter() }
        }
        panel.addView(routineButton, LinearLayout.LayoutParams(-1, dp(46)))

        addToggle("پخش پاسخ صوتی JARVIS", {
            prefs.getBoolean("voice_output_enabled", true)
        }, {
            val next = !prefs.getBoolean("voice_output_enabled", true)
            prefs.edit().putBoolean("voice_output_enabled", next).apply()
            status.text = if (next) "خروجی صوتی JARVIS فعال شد" else "خروجی صوتی JARVIS خاموش شد"
        })

        panel.addView(TextView(this).apply {
            text = "Dynamic Island تنظیمات مستقل ON/OFF و ظاهر خودش را دارد."
            textSize = 12f
            setTextColor(Color.LTGRAY)
            setPadding(dp(3), dp(6), dp(3), dp(5))
        })
        val islandButton = Button(this).apply {
            text = "بازکردن تنظیمات Dynamic Island"
            isAllCaps = false
            setOnClickListener {
                startActivity(Intent(this@MainActivity, DynamicIslandSettingsActivity::class.java))
            }
        }
        panel.addView(islandButton, LinearLayout.LayoutParams(-1, dp(48)))
        AlertDialog.Builder(this)
            .setTitle("مرکز کنترل قابلیت‌ها")
            .setView(panel)
            .setPositiveButton("بستن", null)
            .show()
        panel.postDelayed({ rows.forEach { it() } }, 100L)
    }


    private fun showRoutineCenter() {
        if (!featureToggleStore.isEnabled(FeatureToggleStore.Feature.ROUTINE_AUTOMATION)) {
            reply("روتین‌های روزانه خاموش هستند؛ ابتدا کلید آن را در مرکز کنترل روشن کن.")
            return
        }
        val routines = try { JarvisRoutineStore(this).all() } catch (e: Exception) {
            reply("خواندن روتین‌ها ناموفق بود: ${e.message ?: "خطای نامشخص"}")
            return
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        if (routines.isEmpty()) {
            panel.addView(TextView(this).apply {
                text = "هنوز روتین روزانه‌ای ثبت نشده است."
                setTextColor(Color.LTGRAY)
                textSize = 13f
                setPadding(0, 0, 0, dp(12))
            })
        }
        routines.forEach { routine ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(6), dp(8), dp(6))
                background = glass(Color.rgb(13, 11, 31), Color.rgb(77, 65, 139), 12)
            }
            val time = "%02d:%02d".format(Locale.ROOT, routine.hour, routine.minute)
            row.addView(TextView(this).apply {
                text = "$time  •  ${routine.command}"
                setTextColor(Color.WHITE)
                textSize = 12f
            }, LinearLayout.LayoutParams(0, -2, 1f))
            val remove = Button(this).apply {
                text = "حذف"
                isAllCaps = false
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("حذف روتین")
                        .setMessage("یادآور $time حذف شود؟")
                        .setNegativeButton("انصراف", null)
                        .setPositiveButton("حذف") { _, _ ->
                            try {
                                JarvisRoutineStore(this@MainActivity).remove(routine.id)
                                reply("روتین حذف شد.")
                                showRoutineCenter()
                            } catch (e: Exception) {
                                reply("حذف روتین ناموفق بود: ${e.message ?: "خطا"}")
                            }
                        }.show()
                }
            }
            row.addView(remove, LinearLayout.LayoutParams(dp(70), dp(42)))
            panel.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        }
        val scroll = ScrollView(this).apply { addView(panel) }
        val dialog = AlertDialog.Builder(this)
            .setTitle("روتین‌های روزانه JARVIS")
            .setView(scroll)
            .setNeutralButton("افزودن روتین", null)
            .setPositiveButton("بستن", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                dialog.dismiss()
                showAddDailyRoutineDialog()
            }
        }
        dialog.show()
    }

    private fun showAddDailyRoutineDialog() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 105)
            reply("برای نمایش یادآورهای روزانه، اجازه اعلان لازم است. پس از تأیید مجوز، دوباره مدیریت روتین‌ها را باز کن.")
            return
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
        }
        val timePicker = android.widget.TimePicker(this).apply {
            setIs24HourView(true)
        }
        val command = EditText(this).apply {
            hint = "فرمان یادآوری‌شونده؛ مثلاً: وضعیت آب‌وهوا را بررسی کن"
            minLines = 2
            maxLines = 3
            gravity = android.view.Gravity.TOP
        }
        content.addView(TextView(this).apply {
            text = "هر روز در این ساعت یادآوری شود:"
            setTextColor(Color.WHITE)
            textSize = 13f
        })
        content.addView(timePicker, LinearLayout.LayoutParams(-1, dp(170)))
        content.addView(command, LinearLayout.LayoutParams(-1, dp(90)))
        val dialog = AlertDialog.Builder(this)
            .setTitle("ساخت روتین روزانه")
            .setView(content)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("ذخیره", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text = command.text.toString().trim()
                if (text.isBlank() || text.length > 160) {
                    command.error = "فرمان باید بین ۱ تا ۱۶۰ نویسه باشد."
                    return@setOnClickListener
                }
                if (!featureToggleStore.isEnabled(FeatureToggleStore.Feature.ROUTINE_AUTOMATION)) {
                    reply("روتین‌ها خاموش شده‌اند.")
                    dialog.dismiss()
                    return@setOnClickListener
                }
                try {
                    JarvisRoutineStore(this).addDaily(timePicker.hour, timePicker.minute, text)
                    dialog.dismiss()
                    reply("روتین روزانه ذخیره شد. در زمان تعیین‌شده اعلان می‌آید و قبل از اجرا از تو تأیید می‌گیرم.")
                    showRoutineCenter()
                } catch (e: Exception) {
                    command.error = e.message ?: "ذخیره روتین ناموفق بود."
                }
            }
        }
        dialog.show()
    }

    private fun consumeRoutineIntent(source: Intent?) {
        val routineId = source?.getStringExtra(JarvisRoutineStore.EXTRA_ROUTINE_ID).orEmpty()
        if (routineId.isBlank()) return
        source?.removeExtra(JarvisRoutineStore.EXTRA_ROUTINE_ID)
        val command = try {
            JarvisRoutineStore(this).all().firstOrNull { it.id == routineId }?.command.orEmpty()
        } catch (_: Exception) { "" }
        if (command.isBlank()) {
            reply("روتین پیدا نشد یا داده رمزنگاری‌شده آن در دسترس نیست.")
            return
        }
        if (!featureToggleStore.isEnabled(FeatureToggleStore.Feature.ROUTINE_AUTOMATION)) {
            reply("روتین‌ها خاموش هستند؛ فرمان یادآوری‌شده اجرا نشد.")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("زمان روتین JARVIS")
            .setMessage("این فرمان برای زمان فعلی برنامه‌ریزی شده است:\n\n$command\n\nاجرا شود؟")
            .setNegativeButton("فعلاً نه", null)
            .setPositiveButton("تأیید و اجرا") { _, _ -> handleCommand(command) }
            .show()
    }

    private fun showSelfRepairConsole() {
        if (!featureToggleStore.isEnabled(FeatureToggleStore.Feature.GITHUB_AGENT)) {
            reply("اتصال و خودترمیم GitHub خاموش است؛ آن را از مرکز کنترل روشن کن.")
            return
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
        }
        val intro = TextView(this).apply {
            text = "مرکز خودساز JARVIS: تنظیم اتصال در این پنجره انجام می‌شود؛ مراحل بررسی GitHub و تحلیل اصلاحیه در چت نمایش داده می‌شوند."
            textSize = 13f
            setTextColor(Color.LTGRAY)
            setPadding(0, 0, 0, dp(10))
        }
        val repo = EditText(this).apply { hint = "owner/repository"; setSingleLine(true); setText(selfRepair.repository()) }
        val token = EditText(this).apply {
            hint = "GitHub token (Contents: Read/Write, Actions: Read/Write)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        val filePath = EditText(this).apply { hint = "اختیاری: مسیر فایل (خالی = تشخیص خودکار توسط JARVIS)"; setSingleLine(true) }
        val taskInput = EditText(this).apply { hint = "مشکل یا قابلیت موردنظر را توضیح بده…"; minLines = 2; maxLines = 4; gravity = android.view.Gravity.TOP }
        val statusText = TextView(this).apply {
            text = if (selfRepair.isConfigured()) "GitHub متصل است. برای تولید اصلاحیه، هوش آنلاین هم باید تنظیم شده باشد." else "ابتدا دسترسی GitHub را ذخیره کن."
            textSize = 12f
            setTextColor(Color.rgb(190, 174, 255))
            setPadding(0, dp(8), 0, dp(4))
        }
        val proposeButton = Button(this).apply { text = "تشخیص خودکار فایل و تولید اصلاحیه" }
        panel.addView(intro); panel.addView(repo); panel.addView(token); panel.addView(filePath)
        panel.addView(taskInput); panel.addView(proposeButton); panel.addView(statusText)
        val dialog = AlertDialog.Builder(this).setTitle("تنظیمات اتصال و خودساز").setView(panel)
            .setPositiveButton("ذخیره امن", null).setNeutralButton("بررسی سورس در چت", null)
            .setNegativeButton("بستن", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    selfRepair.saveConfiguration(repo.text.toString(), token.text.toString())
                    token.setText("")
                    statusText.text = "اتصال GitHub با Android Keystore رمزنگاری و ذخیره شد."
                } catch (e: Exception) { statusText.text = e.message ?: "ذخیره تنظیمات ناموفق بود." }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                try {
                    if (token.text.isNotBlank()) selfRepair.saveConfiguration(repo.text.toString(), token.text.toString())
                    else if (repo.text.toString().trim() != selfRepair.repository()) {
                        statusText.text = "ابتدا تنظیمات را ذخیره کن."
                        return@setOnClickListener
                    }
                    token.setText("")
                    if (!selfRepair.isConfigured()) { statusText.text = "ابتدا GitHub token را ذخیره کن."; return@setOnClickListener }
                    dialog.dismiss()
                    addSelfRepairChatStage("۱/۳ · اتصال GitHub برقرار شد؛ در حال دریافت ساختار مخزن و فهرست فایل‌ها…")
                    executor.execute {
                        try {
                            val snapshot = selfRepair.inspectSource()
                            val summary = "شاخه پایه: ${snapshot.branch}\nفایل‌های قابل بررسی: ${snapshot.files.size}\n\n" +
                                snapshot.files.take(24).joinToString("\n") { "• ${it.path}" }
                            runOnUiThread { if (!isFinishing) addSelfRepairChatStage("۲/۳ · بررسی سورس تمام شد.\n$summary") }
                        } catch (e: Exception) {
                            runOnUiThread { if (!isFinishing) addSelfRepairChatStage("بررسی GitHub ناموفق بود: ${e.message ?: "خطای ناشناخته"}") }
                        }
                    }
                } catch (e: Exception) { statusText.text = e.message ?: "خطا در تنظیم اتصال" }
            }
            proposeButton.setOnClickListener {
                try {
                    if (!selfRepair.isConfigured()) { statusText.text = "ابتدا GitHub token را ذخیره کن."; return@setOnClickListener }
                    if (!featureToggleStore.isEnabled(FeatureToggleStore.Feature.ONLINE_AI) ||
                        (!agentCore.isOnlineConfigured() && providerRouter.configuredRemoteCount() == 0)) {
                        statusText.text = "ابتدا هوش آنلاین را از تنظیمات فعال و پیکربندی کن."
                        return@setOnClickListener
                    }
                    val path = filePath.text.toString().trim()
                    val task = taskInput.text.toString().trim()
                    if (task.isBlank()) { statusText.text = "شرح تغییر یا مشکل را وارد کن؛ مسیر فایل اختیاری است."; return@setOnClickListener }
                    dialog.dismiss()
                    addSelfRepairChatStage(if (path.isBlank())
                        "۱/۴ · JARVIS خودش ساختار مخزن را بررسی و فایل مرتبط را انتخاب می‌کند…"
                    else "۱/۴ · در حال دریافت فایل $path از GitHub و تحلیل درخواست…")
                    executor.execute {
                        try {
                            val patch = if (path.isBlank()) selfRepair.proposeRepairAutomatically(task, agentCore)
                                else selfRepair.proposeRepair(path, task, agentCore)
                            runOnUiThread {
                                if (!isFinishing) {
                                    val preview = patch.content.take(1800)
                                    addSelfRepairChatStage("۲/۴ · پیش‌نویس اصلاحیه آماده شد.\nفایل: ${patch.path}\nتوضیح: ${patch.summary}\n\nپیش‌نمایش:\n$preview")
                                    pendingSelfRepairPatch = patch
                                    addSelfRepairChatStage("۳/۴ · پیش‌نویس آماده است و هنوز چیزی در GitHub تغییر نکرده. اگر اصلاحیه را قبول داری، همین‌جا بنویس «تأیید اصلاحیه». برای لغو بنویس «لغو اصلاحیه».")
                                }
                            }
                        } catch (e: Exception) {
                            runOnUiThread { if (!isFinishing) addSelfRepairChatStage("تحلیل یا تولید اصلاحیه ناموفق بود: ${e.message ?: "خطای ناشناخته"}") }
                        }
                    }
                } catch (e: Exception) { statusText.text = e.message ?: "خطا در آماده‌سازی اصلاحیه" }
            }
        }
        dialog.show()
    }
    private fun approvePendingSelfRepair() {
        val patch = pendingSelfRepairPatch
        if (patch == null) {
            reply("اصلاحیه تأییدنشده‌ای برای ثبت وجود ندارد.")
            return
        }
        pendingSelfRepairPatch = null
        addSelfRepairChatStage("تأیید دریافت شد؛ در حال ساخت شاخه تعمیر از نسخه 1.8.4 و ثبت اصلاحیه…")
        executor.execute {
            try {
                val repairBranch = selfRepair.newRepairBranch()
                selfRepair.writeApprovedFile(repairBranch, patch.path, patch.content, "JARVIS self-repair: ${patch.path}")
                val prUrl = selfRepair.createPullRequest(
                    repairBranch,
                    "JARVIS self-repair: ${patch.path}",
                    "Automated repair proposal based on JARVIS 1.8.4.\\n\\n${patch.summary}\\n\\nThis PR remains unmerged pending review."
                )
                runOnUiThread {
                    if (!isFinishing) addSelfRepairChatStage(
                        "اصلاحیه فقط روی شاخه تعمیر ثبت شد.\nشاخه: $repairBranch\nدرخواست بررسی: $prUrl\nهیچ APK ساخته یا منتشر نشد؛ ساخت تا تکمیل همه قابلیت‌ها و تأیید جداگانه کاربر قفل است."
                    )
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing) addSelfRepairChatStage("ثبت اصلاحیه یا آغاز ساخت ناموفق بود: ${e.message ?: "خطای ناشناخته"}")
                }
            }
        }
    }

    private fun beginSelfBuildUpdateWatch() {
        stopSelfBuildUpdateWatch()
        selfBuildUpdatePollCount = 0
        val poll = object : Runnable {
            override fun run() {
                if (isFinishing || selfBuildUpdatePollCount >= 90) {
                    stopSelfBuildUpdateWatch()
                    return
                }
                selfBuildUpdatePollCount++
                checkForJarvisUpdate(silent = true)
                selfBuildUpdateHandler.postDelayed(this, 60000L)
            }
        }
        selfBuildUpdatePoll = poll
        selfBuildUpdateHandler.postDelayed(poll, 60000L)
    }

    private fun stopSelfBuildUpdateWatch() {
        selfBuildUpdatePoll?.let { selfBuildUpdateHandler.removeCallbacks(it) }
        selfBuildUpdatePoll = null
    }
    private fun checkForJarvisUpdate(silent: Boolean) {
        updateManager.checkAndDownload(
            onStatus = { message -> runOnUiThread { if (!isFinishing && !silent) addSelfRepairChatStage(message) } },
            onReady = { runOnUiThread { if (!isFinishing) { stopSelfBuildUpdateWatch(); addSelfRepairChatStage("آپدیت جدید JARVIS دانلود و بررسی شد. برای نصب، در همین چت بنویس «نصب آپدیت».") } } },
            onNoUpdate = { runOnUiThread { if (!isFinishing && !silent) addSelfRepairChatStage("نسخه جدیدی پیدا نشد؛ JARVIS به‌روز است.") } },
            onError = { message -> runOnUiThread { if (!isFinishing && !silent) addSelfRepairChatStage("بررسی آپدیت انجام نشد: $message") } }
        )
    }

    private fun installDownloadedJarvisUpdate() {
        when (updateManager.installDownloaded(this)) {
            JarvisUpdateManager.InstallResult.LAUNCHED -> addSelfRepairChatStage("نصب‌کننده اندروید باز شد؛ نصب نسخه جدید را تأیید کن.")
            JarvisUpdateManager.InstallResult.PERMISSION_REQUIRED -> addSelfRepairChatStage("اندروید اجازه نصب از JARVIS را هنوز نداده است. در صفحه بازشده «Allow from this source» را فعال کن و سپس دوباره بنویس «نصب آپدیت».")
            JarvisUpdateManager.InstallResult.NO_FILE -> addSelfRepairChatStage("فایل آپدیت آماده نیست. ابتدا «بررسی آپدیت» را اجرا کن.")
            JarvisUpdateManager.InstallResult.FAILED -> addSelfRepairChatStage("بازکردن نصب‌کننده ناموفق بود. فایل یا مجوز نصب را بررسی کن.")
        }
    }
    private fun showJarvisDiagnostics(share: Boolean) {
        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val audioPermission = if (android.os.Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        val music = ContextCompat.checkSelfPermission(this, audioPermission) == PackageManager.PERMISSION_GRANTED || hasAllFilesAccess()
        val whisperState = if (whisper.isLoaded()) "بارگذاری‌شده" else if (whisperModelFile.isFile) "فایل موجود، بارگذاری نشده" else "دانلود نشده"
        val localState = if (localAi.isLoaded()) "فعال و بارگذاری‌شده" else if (localModelFile.isFile) "فایل موجود، بارگذاری نشده" else "مدل دانلود نشده"
        val ttsState = if (!::tts.isInitialized) "ساخت‌نشده" else if (ttsReady) "آماده" else "آماده نیست"
        val wake = if (prefs.getBoolean("wake_mode_enabled", false) && isWakeServiceRunning()) "فعال" else if (prefs.getBoolean("wake_mode_enabled", false)) "روشن در تنظیمات، اما سرویس در حال اجرا نیست" else "خاموش"
        val packageInfo = packageManager.getPackageInfo(packageName, 0)
        val installedVersion = packageInfo.versionName ?: "نامشخص"
        val installedVersionCode = if (android.os.Build.VERSION.SDK_INT >= 28) packageInfo.longVersionCode else packageInfo.versionCode.toLong()
        val report = "گزارش سلامت JARVIS $installedVersion (کد $installedVersionCode)\nدستگاه: " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL +
            "\nاندروید: " + android.os.Build.VERSION.RELEASE + " / API " + android.os.Build.VERSION.SDK_INT +
            "\nمیکروفون: " + (if (mic) "مجوز داده شده" else "مجوز داده نشده") +
            "\nدسترسی موسیقی: " + (if (music) "موجود" else "موجود نیست") +
            "\nموتور گفتار: " + ttsState + "\nموتور انتخاب‌شده: " + selectedTtsEnginePackage.ifBlank { "پیش‌فرض گوشی" } +
            "\nWhisper: " + whisperState + "\nهوش محلی: " + localState + "\nگوش‌به‌زنگ: " + wake +
            "\nگفتگوی زنده: " + (if (liveModeActive) "فعال" else "خاموش") +
            "\nتشخیص گفتار: " + (if (androidRecognitionActive || voiceCaptureActive.get()) "در حال اجرا" else "متوقف") +
            "\nآخرین وضعیت خروجی صدا: " + lastTtsEvent +
            "\nآخرین خطای موتور صدا: " + lastTtsError +
            "\nنمونه صوتی تولیدشده توسط موتور: " + (if (lastTtsAudioPeak > 0.01f) "بله" else "ثبت نشده") +
            "\nآخرین شروع پخش: " + (if (lastTtsStartAt > 0L) java.text.DateFormat.getTimeInstance().format(java.util.Date(lastTtsStartAt)) else "ثبت نشده") +
            "\nآخرین پایان پخش: " + (if (lastTtsDoneAt > 0L) java.text.DateFormat.getTimeInstance().format(java.util.Date(lastTtsDoneAt)) else "ثبت نشده")
        if (share) {
            val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, "گزارش اشکال JARVIS").putExtra(Intent.EXTRA_TEXT, report)
            startActivity(Intent.createChooser(intent, "ارسال گزارش اشکال"))
        } else {
            AlertDialog.Builder(this).setTitle("گزارش سلامت JARVIS").setMessage(report)
                .setPositiveButton("ارسال گزارش") { _, _ -> showJarvisDiagnostics(true) }
                .setNeutralButton("کپی") { _, _ ->
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("JARVIS diagnostics", report))
                    status.text = "گزارش کپی شد"
                }.setNegativeButton("بستن", null).show()
        }
    }

    private fun testPersianSpeech() {
        if (!::tts.isInitialized || !ttsReady) {
            retryTtsInitialization()
        } else {
            speak("سلام. صدای فارسی جارویس در حال آزمایش است.")
        }
    }

    private fun showAboutJarvis() {
        AlertDialog.Builder(this).setTitle("درباره JARVIS")
            .setMessage("دستیار هوشمند فارسی با گفتگوی متنی، ورودی و خروجی صوتی، هوش محلی و اتصال آنلاین اختیاری.")
            .setPositiveButton("باشه", null).show()
    }

    private fun showTtsHelp() {
        AlertDialog.Builder(this).setTitle("فعال‌سازی صدای فارسی")
            .setMessage("اگر JARVIS متن را می‌فهمد اما صدا پخش نمی‌کند، در تنظیمات گوشی وارد بخش تبدیل متن به گفتار (Text-to-speech output) شو، موتور گفتار را انتخاب کن و داده صوتی فارسی را نصب کن. سپس JARVIS را ببند و دوباره باز کن.")
            .setPositiveButton("باز کردن تنظیمات گفتار") { _, _ ->
                try { startActivity(Intent("com.android.settings.TTS_SETTINGS")) }
                catch (_: Exception) { openSettings(Settings.ACTION_SETTINGS) }
            }.setNegativeButton("بستن", null).show()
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

    private fun addSelfRepairChatStage(message: String) {
        if (::chatScroll.isInitialized) (chatScroll.parent as? View)?.visibility = View.VISIBLE
        if (::input.isInitialized) (input.parent as? View)?.visibility = View.VISIBLE
        addLog("JARVIS · خودساز", message)
        if (::chatScroll.isInitialized) chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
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

    private fun requestMusicLibraryPermission() {
        val permission = if (android.os.Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED || hasAllFilesAccess()) {
            reply("دسترسی خواندن فایل‌های صوتی گوشی فعال است.")
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            ActivityCompat.requestPermissions(this, arrayOf(permission), requestMusicPermission)
        } else {
            reply("این نسخه اندروید به درخواست مجوز جداگانه نیاز ندارد.")
        }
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
        val requested = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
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
        val choices = arrayOf("حذف محدودیت بهینه‌سازی باتری", "باز کردن تنظیمات شروع خودکار شیائومی", "صفحه اطلاعات برنامه")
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
        if (intent?.getBooleanExtra("open_feature_center", false) == true) {
            intent.removeExtra("open_feature_center")
            showFeatureToggleCenter()
        }
        consumeRoutineIntent(intent)
        updatePermissionStatus()
        scanGrantedDownloadFolder()
        if (!wakeReceiverRegistered) {
            ContextCompat.registerReceiver(this, wakeDetectedReceiver,
                IntentFilter(WakeWordService.ACTION_WAKE_DETECTED), ContextCompat.RECEIVER_NOT_EXPORTED)
            wakeReceiverRegistered = true
        }
        consumeWakeIntent(intent)
        // Restore only a wake service that the user previously enabled. This runs while
        // the Activity is visible, satisfying Android's microphone foreground-service rules.
        if (wakeMode && featureToggleStore.isEnabled(FeatureToggleStore.Feature.VOICE_INPUT) &&
            !wakePromptPending && !wakeCommandInProgress &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
            (android.os.Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)) {
            startWakeServiceNow()
        }
        // Push-to-talk remains manual unless the user explicitly enabled wake mode.
    }

    override fun onPause() {
        activityVisible = false
        val wasLiveModeActive = liveModeActive
        liveModeActive = false
        if (wasLiveModeActive) updateIslandMicStatus("مکالمه زنده با خروج از صفحه متوقف شد", false)
        setLiveAudioCommunicationMode(false)
        cancelLiveRestart()
        if (wakeReceiverRegistered) {
            try { unregisterReceiver(wakeDetectedReceiver) } catch (_: Exception) {}
            wakeReceiverRegistered = false
        }
        if (androidRecognitionActive || voiceCaptureActive.get()) {
            updateIslandMicStatus("ورودی صوتی با خروج از صفحه متوقف شد", false)
        }
        if (androidRecognitionActive) {
            androidRecognitionActive = false
            destroySpeechRecognizer()
        }
        super.onPause()
    }


    // Keep the audio stack in communication mode while live listening is active.
    // This lets Android's voice path apply its platform echo-cancellation reference
    // to the loudspeaker output instead of treating JARVIS playback as user speech.
    private fun setLiveAudioCommunicationMode(enabled: Boolean) {
        try {
            val audio = getSystemService(AUDIO_SERVICE) as AudioManager
            if (enabled) {
                audio.mode = AudioManager.MODE_IN_COMMUNICATION
                @Suppress("DEPRECATION")
                run { audio.isSpeakerphoneOn = true }
            } else {
                @Suppress("DEPRECATION")
                run { audio.isSpeakerphoneOn = false }
                audio.mode = AudioManager.MODE_NORMAL
            }
        } catch (_: Exception) { }
    }

    private fun toggleLiveMode() {
        if (!featureToggleStore.isEnabled(FeatureToggleStore.Feature.LIVE_MODE)) {
            reply("مکالمه زنده خاموش است؛ آن را از مرکز کنترل روشن کن.")
            return
        }
        if (liveModeActive) {
            pendingLiveMicPermission = false
            liveModeActive = false
            setLiveAudioCommunicationMode(false)
            cancelLiveRestart()
            androidRecognitionActive = false
            destroySpeechRecognizer()
            setJarvisMode(JarvisOrbView.Mode.IDLE)
            status.text = "گفتگوی زنده متوقف شد"
            updateIslandMicStatus("مکالمه زنده متوقف شد", false)
            return
        }
        if (!featureToggleStore.isEnabled(FeatureToggleStore.Feature.VOICE_INPUT)) {
            reply("ورودی صوتی خاموش است؛ ابتدا آن را در مرکز کنترل روشن کن.")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingLiveMicPermission = true
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), requestMic)
            reply("برای شروع مکالمه زنده، اجازه میکروفون را بده.")
            return
        }
        pendingLiveMicPermission = false
        liveModeActive = true
        setLiveAudioCommunicationMode(true)
        status.text = "گفتگوی زنده فعال شد؛ حذف پژواک بلندگو فعال شد؛ صحبت کن…"
        beginListening()
        updateIslandMicStatus("مکالمه زنده فعال شد", true)
    }

    private fun cancelLiveRestart() {
        liveRestartRunnable?.let { liveRestartHandler.removeCallbacks(it) }
        liveRestartRunnable = null
    }

    private fun scheduleLiveRestart() {
        if (!liveModeActive || !activityVisible || isFinishing) return
        cancelLiveRestart()
        liveRestartRunnable = Runnable {
            if (liveModeActive && activityVisible && !isFinishing && !androidRecognitionActive && !voiceCaptureActive.get()) {
                beginListening()
            }
        }
        liveRestartHandler.postDelayed(liveRestartRunnable!!, 450L)
    }

    private fun beginListening() {
        if (!featureToggleStore.isEnabled(FeatureToggleStore.Feature.VOICE_INPUT)) {
            reply("ورودی صوتی خاموش است؛ از مرکز کنترل آن را روشن کن.")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), requestMic)
            return
        }
        if (androidRecognitionActive || voiceCaptureActive.get()) {
            status.text = "در حال شنیدن یا تبدیل گفتار هستم؛ کمی صبر کن…"
            return
        }
        updateIslandMicStatus("در حال شنیدن فرمان", true)
        // Prefer Android's Persian speech service for a fast response. Whisper remains the offline fallback.
        if (SpeechRecognizer.isRecognitionAvailable(this)) {
            startAndroidSpeechRecognition()
        } else {
            startWhisperFallback()
        }
    }

    private fun startAndroidSpeechRecognition() {
        try {
            speechRecognizer?.destroy()
            // Use Xiaomi's standard Android recognition service when it is installed.
            // This binds directly to the service; it does not open Xiaomi settings or another app.
            val xiaomiRecognizer = if (android.os.Build.VERSION.SDK_INT >= 31) {
                try {
                    packageManager.queryIntentServices(
                        Intent(android.speech.RecognitionService.SERVICE_INTERFACE), PackageManager.MATCH_ALL
                    ).firstOrNull { service ->
                        val packageName = service.serviceInfo.packageName.lowercase(Locale.ROOT)
                        packageName.contains("xiaomi") || packageName.contains("miui") ||
                            packageName.contains("mibrain")
                    }?.serviceInfo?.let { android.content.ComponentName(it.packageName, it.name) }
                } catch (_: Exception) { null }
            } else null
            val recognizer = if (xiaomiRecognizer != null && SpeechRecognizer.isRecognitionAvailable(this)) {
                try { SpeechRecognizer.createSpeechRecognizer(this, xiaomiRecognizer) }
                catch (_: Exception) { SpeechRecognizer.createSpeechRecognizer(this) }
            } else SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer = recognizer
            androidRecognitionActive = true
            interruptionCommandHandled = false
            setJarvisMode(JarvisOrbView.Mode.LISTENING)
            status.text = "در حال گوش‌دادن؛ فارسی صحبت کن…"
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    runOnUiThread { if (androidRecognitionActive) status.text = "JARVIS گوش می‌دهد؛ صحبت کن…" }
                }
                override fun onBeginningOfSpeech() {
                    runOnUiThread { if (androidRecognitionActive) status.text = "صدایت دریافت شد…" }
                }
                override fun onRmsChanged(rmsdB: Float) {
                    val level = ((rmsdB + 2f) / 14f).coerceIn(0f, 1f)
                    runOnUiThread { if (androidRecognitionActive && ::orbView.isInitialized) orbView.setAudioLevel(level) }
                }
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    runOnUiThread {
                        if (androidRecognitionActive) {
                            setJarvisMode(JarvisOrbView.Mode.THINKING)
                            status.text = "در حال تبدیل گفتار فارسی به متن…"
                        }
                    }
                }
                override fun onError(error: Int) {
                    runOnUiThread {
                        if (!androidRecognitionActive || isFinishing) return@runOnUiThread
                        cancelAndroidRecognitionTimeout()
                        androidRecognitionActive = false
                        updateIslandMicStatus("تغییر به تشخیص آفلاین", false)
                        destroySpeechRecognizer()
                        status.text = "سرویس گفتار اندروید پاسخ نداد؛ تشخیص آفلاین را امتحان می‌کنم…"
                        startWhisperFallback()
                    }
                }
                override fun onResults(results: Bundle?) {
                    runOnUiThread {
                        if (!androidRecognitionActive || isFinishing || interruptionCommandHandled) return@runOnUiThread
                        cancelAndroidRecognitionTimeout()
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()?.trim().orEmpty()
                        androidRecognitionActive = false
                        updateIslandMicStatus("فرمان صوتی دریافت شد", false)
                        destroySpeechRecognizer()
                        if (text.length >= 2) {
                            if (::orbView.isInitialized) orbView.setAudioLevel(0f)
                            addLog("شما", text)
                            addConversationMessage("user", text)
                            handleCommand(text)
                        } else {
                            status.text = "متنی از گفتار دریافت نشد؛ تشخیص آفلاین را امتحان می‌کنم…"
                            startWhisperFallback()
                        }
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                    if (liveModeActive && ::tts.isInitialized && tts.isSpeaking && !interruptionCommandHandled &&
                        isLikelyUserInterruption(partial)) {
                        interruptionCommandHandled = true
                        runOnUiThread {
                            if (!liveModeActive || isFinishing) return@runOnUiThread
                            // Stop speech immediately, then route the new utterance through the normal command handler.
                            try { tts.stop() } catch (_: Exception) {}
                            androidRecognitionActive = false
                            destroySpeechRecognizer()
                            setJarvisMode(JarvisOrbView.Mode.THINKING)
                            status.text = "فرمان جدید دریافت شد؛ در حال اجرا…"
                            addLog("شما", partial)
                            addConversationMessage("user", partial)
                            handleCommand(partial)
                        }
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fa-IR")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "fa-IR")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            }
            recognizer.startListening(intent)
            cancelAndroidRecognitionTimeout()
            recognitionTimeoutRunnable = Runnable {
                if (androidRecognitionActive && !isFinishing) {
                    androidRecognitionActive = false
                    destroySpeechRecognizer()
                    status.text = "سرویس شنیدن آنلاین پاسخ نداد؛ به‌صورت خودکار به شنیدن آفلاین می‌روم…"
                    startWhisperFallback()
                }
            }
            recognitionTimeoutHandler.postDelayed(recognitionTimeoutRunnable!!, 25000L)
        } catch (e: Exception) {
            cancelAndroidRecognitionTimeout()
            androidRecognitionActive = false
            destroySpeechRecognizer()
            startWhisperFallback()
        }
    }

    private fun cancelAndroidRecognitionTimeout() {
        recognitionTimeoutRunnable?.let { recognitionTimeoutHandler.removeCallbacks(it) }
        recognitionTimeoutRunnable = null
    }

    private fun destroySpeechRecognizer() {
        cancelAndroidRecognitionTimeout()
        try { speechRecognizer?.cancel() } catch (_: Exception) {}
        try { speechRecognizer?.destroy() } catch (_: Exception) {}
        speechRecognizer = null
        if (::orbView.isInitialized) orbView.setAudioLevel(0f)
    }

    private fun startWhisperFallback() {
        if (voiceCaptureActive.get()) return
        if (!WhisperEngine.isAvailable()) {
            updateIslandMicStatus("موتور آفلاین گفتار در دسترس نیست", false)
            reply("سرویس گفتار اندروید در دسترس نیست و موتور آفلاین Whisper هم فعال نیست.")
            return
        }
        if (!whisper.isLoaded()) {
            if (whisperLoadActive.get()) {
                updateIslandMicStatus("مدل آفلاین در حال بارگذاری است", false)
                status.text = "مدل آفلاین فارسی هنوز در حال بارگذاری است…"
                return
            }
            if (whisperModelFile.isFile && whisperModelFile.length() > 15000000L) {
                updateIslandMicStatus("در حال آماده‌سازی مدل گفتار", false)
                loadWhisperModel(whisperModelFile)
                return
            }
            updateIslandMicStatus("مدل گفتار برای دانلود آماده است", false)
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
        status.text = "JARVIS گوش می‌دهد؛ واضح و نزدیک صحبت کن."
        updateIslandMicStatus("در حال شنیدن فرمان آفلاین", true)
        setJarvisMode(JarvisOrbView.Mode.LISTENING)
        try {
            voiceExecutor.execute {
                var recorder: AudioRecord? = null
                var echoCanceler: android.media.audiofx.AcousticEchoCanceler? = null
                var noiseSuppressor: android.media.audiofx.NoiseSuppressor? = null
                var recordingStarted = false
                try {
                    val rate = 16000
                    val minBuffer = AudioRecord.getMinBufferSize(
                        rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                    )
                    check(minBuffer > 0) { "ضبط صدای ۱۶ کیلوهرتز در دسترس نیست." }
                    recorder = AudioRecord(
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuffer * 2, 12800)
                    )
                    check(recorder.state == AudioRecord.STATE_INITIALIZED) { "میکروفون آماده نشد." }
                    // Apply hardware/platform echo cancellation where supported without closing the mic during TTS.
                    try {
                        if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
                            echoCanceler = android.media.audiofx.AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
                        }
                    } catch (_: Exception) { echoCanceler = null }
                    try {
                        if (android.media.audiofx.NoiseSuppressor.isAvailable()) {
                            noiseSuppressor = android.media.audiofx.NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
                        }
                    } catch (_: Exception) { noiseSuppressor = null }
                    val chunk = ShortArray(320)
                    val samples = ArrayList<Float>(rate * 10)
                    var started = false
                    var silenceMs = 0
                    var elapsedMs = 0
                    recorder.startRecording()
                    recordingStarted = true
                    while (elapsedMs < 12000 && (!started || silenceMs < 720) &&
                        voiceCaptureActive.get() && activityVisible &&
                        featureToggleStore.isEnabled(FeatureToggleStore.Feature.VOICE_INPUT)) {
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
                        if (rms > 430) {
                            started = true
                            silenceMs = 0
                        } else if (started) {
                            silenceMs += n * 1000 / rate
                        }
                        elapsedMs += n * 1000 / rate
                        val level = (rms / 5000f).coerceIn(0f, 1f)
                        runOnUiThread { if (::orbView.isInitialized) orbView.setAudioLevel(level) }
                    }
                    if (!voiceCaptureActive.get() || !activityVisible ||
                        !featureToggleStore.isEnabled(FeatureToggleStore.Feature.VOICE_INPUT)) return@execute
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
                        status.text = "در حال تبدیل صدای فارسی به متن…"
                    }
                    val words = whisper.transcribe(audio).trim()
                    runOnUiThread {
                        if (!activityVisible) return@runOnUiThread
                        if (words.isNotBlank() && words.length >= 2) {
                            addLog("شما", words)
                            handleCommand(words)
                        } else {
                            status.text = "گفتار واضحی تشخیص داده نشد؛ دوباره امتحان کن."
                            setJarvisMode(JarvisOrbView.Mode.IDLE)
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
                    try { echoCanceler?.release() } catch (_: Exception) { }
                    try { noiseSuppressor?.release() } catch (_: Exception) { }
                    try { recorder?.release() } catch (_: Exception) { }
                    voiceCaptureActive.set(false)
                    runOnUiThread {
                        updateIslandMicStatus("ضبط فرمان پایان یافت", false)
                        if (::orbView.isInitialized) {
                            orbView.setAudioLevel(0f)
                            if (!::tts.isInitialized || !tts.isSpeaking) {
                                setJarvisMode(JarvisOrbView.Mode.IDLE)
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            voiceCaptureActive.set(false)
            updateIslandMicStatus("شروع ضبط صدا ناموفق بود", false)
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
            updateIslandDownloadStatus("دانلود مدل گفتار آغاز شد", true)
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
            try {
                whisperModelFile.parentFile?.mkdirs()
                contentResolver.openInputStream(uri)!!.use { input ->
                    whisperModelFile.outputStream().buffered(1024 * 1024).use { output -> input.copyTo(output, 1024 * 1024) }
                }
                require(whisperModelFile.length() > 15000000L) { "فایل انتخاب‌شده اندازه مدل Whisper را ندارد." }
                whisper.load(whisperModelFile.absolutePath)
                runOnUiThread { reply("مدل فارسی Whisper بارگذاری شد؛ تشخیص صدا داخل JARVIS انجام می‌شود.") }
            } catch (e: Exception) { runOnUiThread { reply("وارد کردن مدل Whisper ناموفق بود: " + (e.message ?: "خطا")) }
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
        updateIslandDownloadStatus("دانلود مدل گفتار پایان یافت", false)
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
        if (prefs.getBoolean("wake_mode_enabled", false) || isWakeServiceRunning()) {
            pendingWakeMicPermission = false
            wakeMode = false
            prefs.edit().putBoolean("wake_mode_enabled", false).apply()
            stopService(Intent(this, WakeWordService::class.java))
            reply("گوش‌به‌زنگ خاموش شد")
            return
        }
        if (!featureToggleStore.isEnabled(FeatureToggleStore.Feature.VOICE_INPUT)) {
            reply("ورودی صوتی خاموش است؛ ابتدا آن را در مرکز کنترل روشن کن.")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingWakeMicPermission = true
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
        if (!featureToggleStore.isEnabled(FeatureToggleStore.Feature.VOICE_INPUT)) {
            wakeMode = false
            prefs.edit().putBoolean("wake_mode_enabled", false).apply()
            reply("ورودی صوتی خاموش است؛ ابتدا آن را در مرکز کنترل روشن کن.")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            wakeMode = false
            prefs.edit().putBoolean("wake_mode_enabled", false).apply()
            reply("برای گوش‌به‌زنگ، اجازه میکروفون لازم است")
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            wakeMode = false
            prefs.edit().putBoolean("wake_mode_enabled", false).apply()
            reply("برای نمایش وضعیت گوش‌به‌زنگ، اجازه اعلان لازم است")
            return
        }
        try {
            wakeMode = true
            prefs.edit().putBoolean("wake_mode_enabled", true).apply()
            ContextCompat.startForegroundService(this, Intent(this, WakeWordService::class.java))
            status.text = "گوش‌به‌زنگ فعال است؛ بگو جارویس"
        } catch (_: Exception) {
            wakeMode = false
            prefs.edit().putBoolean("wake_mode_enabled", false).apply()
            reply("فعال‌سازی سرویس ممکن نشد؛ مجوز میکروفون و تنظیم شروع خودکار شیائومی را بررسی کن")
        }
    }

    private fun isWakeServiceRunning(): Boolean {
        val manager = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
        return manager.getRunningServices(Int.MAX_VALUE).any { it.service.className == WakeWordService::class.java.name }
    }

    private fun showTtsEnginePicker() {
        val services = try {
            packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), PackageManager.MATCH_ALL)
        } catch (_: Exception) { emptyList() }
        if (services.isEmpty()) {
            reply("هیچ موتور تبدیل متن به گفتاری روی گوشی پیدا نشد")
            return
        }
        val engines = services.map { info ->
            val pkg = info.serviceInfo.packageName
            val label = info.serviceInfo.loadLabel(packageManager).toString()
            Triple(pkg, label, (pkg + " " + label).lowercase(Locale.ROOT))
        }.distinctBy { it.first }
        val labels = engines.map { (pkg, label, search) ->
            val marker = if (search.contains("avacore") || search.contains("ava core") || search.contains("آوا کور")) " • AvaCore" else ""
            "$label$marker\n$pkg"
        }.toTypedArray()
        val checked = engines.indexOfFirst { it.first == selectedTtsEnginePackage }.coerceAtLeast(0)
        AlertDialog.Builder(this).setTitle("مدیریت موتورهای گفتار JARVIS (${engines.size} موتور شناسایی‌شده)")
            .setMessage("موتور اصلی را انتخاب کن. در صورت خطا، JARVIS موتورهای نصب‌شده دیگر را به‌ترتیب امتحان می‌کند. برای افزودن موتور، ابتدا موتور TTS سازگار را از فروشگاه یا منبع معتبر نصب کن.")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val pkg = engines[which].first
                if (pkg == selectedTtsEnginePackage) {
                    dialog.dismiss()
                    return@setSingleChoiceItems
                }
                selectedTtsEnginePackage = pkg
                ttsFallbackAttempted = false
                ttsTriedEnginePackages.clear()
                ttsTriedEnginePackages.add(pkg)
                prefs.edit().putString("tts_engine_package", pkg).apply()
                ttsReady = false
                try { tts.stop(); tts.shutdown() } catch (_: Exception) { }
                tts = TextToSpeech(this, this, pkg)
                status.text = "در حال راه‌اندازی موتور صدای انتخاب‌شده…"
                scheduleTtsInitTimeout()
                dialog.dismiss()
            }.setNegativeButton("بستن", null).show()
    }

    private fun showVoicePicker() {
        if (!ttsReady) { reply("موتور صدای گوشی هنوز آماده نیست"); return }
        val voices = tts.voices?.filter { it.locale.language == "fa" || it.locale.language == "en" }?.sortedWith(compareBy({ it.locale.language }, { it.name })) ?: emptyList()
        if (voices.isEmpty()) { reply("صدای جایگزین نصب‌شده‌ای پیدا نکردم؛ از تنظیمات تبدیل متن به گفتار اندروید صدا نصب کن"); return }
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
        if (requestCode == requestWhisperModel && resultCode == RESULT_OK) {
            val uri = data?.data
            if (uri != null) importWhisperModel(uri) else reply("فایلی انتخاب نشد")
            return
        }
        if (requestCode == 113 && resultCode == RESULT_OK) {
            val uri = data?.data
            if (uri != null) importMemoryTextFile(uri) else reply("فایلی انتخاب نشد")
            return
        }
        if (requestCode == 111 && resultCode == RESULT_OK) data?.data?.let { writeJarvisBackup(it) }
        if (requestCode == 112 && resultCode == RESULT_OK) data?.data?.let { readJarvisBackup(it) }
    }

    private fun createJarvisBackup() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "JARVIS-backup.json")
        }
        startActivityForResult(intent, 111)
    }

    private fun restoreJarvisBackup() {
        AlertDialog.Builder(this).setTitle("بازیابی پشتیبان")
            .setMessage("تنظیمات و تاریخچه فعلی با فایل پشتیبان جایگزین می‌شوند. ادامه می‌دهی؟")
            .setPositiveButton("انتخاب فایل") { _, _ ->
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "application/json"
                }
                startActivityForResult(intent, 112)
            }.setNegativeButton("لغو", null).show()
    }

    private fun writeJarvisBackup(uri: Uri) {
        try {
            val values = JSONObject()
            for ((key, value) in prefs.all) {
                val entry = JSONObject()
                when (value) {
                    is String -> entry.put("type", "s").put("value", value)
                    is Boolean -> entry.put("type", "b").put("value", value)
                    is Int -> entry.put("type", "i").put("value", value)
                    is Long -> entry.put("type", "l").put("value", value.toString())
                    is Float -> entry.put("type", "f").put("value", value.toDouble())
                    is Set<*> -> entry.put("type", "set").put("value", JSONArray(value.filterIsInstance<String>()))
                    else -> continue
                }
                values.put(key, entry)
            }
            val root = JSONObject().put("format", "jarvis-backup").put("schema", 1)
                .put("preferences", values).put("conversation", conversation)
            contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(root.toString(2)) }
                ?: throw IllegalStateException("فایل قابل نوشتن نیست")
            reply("پشتیبان JARVIS ساخته شد")
        } catch (e: Exception) { reply("ساخت پشتیبان ناموفق بود: ${e.message ?: "خطای فایل"}") }
    }

    private fun readJarvisBackup(uri: Uri) {
        try {
            val raw = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?: throw IllegalStateException("فایل قابل خواندن نیست")
            val root = JSONObject(raw)
            require(root.optString("format") == "jarvis-backup" && root.optInt("schema") == 1) { "فایل پشتیبان معتبر نیست" }
            val values = root.getJSONObject("preferences")
            val editor = prefs.edit().clear()
            val keys = values.keys()
            while (keys.hasNext()) {
                val key = keys.next(); val entry = values.getJSONObject(key)
                when (entry.optString("type")) {
                    "s" -> editor.putString(key, entry.optString("value"))
                    "b" -> editor.putBoolean(key, entry.optBoolean("value"))
                    "i" -> editor.putInt(key, entry.optInt("value"))
                    "l" -> editor.putLong(key, entry.optString("value").toLong())
                    "f" -> editor.putFloat(key, entry.optDouble("value").toFloat())
                    "set" -> {
                        val a = entry.optJSONArray("value") ?: JSONArray()
                        editor.putStringSet(key, (0 until a.length()).map { a.getString(it) }.toSet())
                    }
                }
            }
            check(editor.commit()) { "ذخیره تنظیمات انجام نشد" }
            val history = root.optJSONArray("conversation") ?: JSONArray()
            while (conversation.length() > 0) conversation.remove(0)
            val first = (history.length() - maxHistoryMessages).coerceAtLeast(0)
            for (i in first until history.length()) conversation.put(history.getJSONObject(i))
            saveConversation()
            reply("پشتیبان بازیابی شد؛ برای اعمال کامل تنظیمات، JARVIS را دوباره اجرا کن")
        } catch (e: Exception) { reply("بازیابی ناموفق بود: ${e.message ?: "فایل نامعتبر"}") }
    }

    private fun normalize(s: String): String = s.lowercase(Locale("fa", "IR"))
        .replace("ي", "ی").replace("ى", "ی").replace("ك", "ک").replace("‌", " ")
        .replace("ؤ", "و").replace("ۀ", "ه").replace("ة", "ه").replace("أ", "ا").replace("إ", "ا").replace("ٱ", "ا")
        .replace("اهنگ", "آهنگ")
        .replace(Regex("[\\u064B-\\u065F\\u0670]"), "")
        .replace("۰", "0").replace("۱", "1").replace("۲", "2").replace("۳", "3").replace("۴", "4").replace("۵", "5").replace("۶", "6").replace("۷", "7").replace("۸", "8").replace("۹", "9")
        .replace(Regex("[،؛؟.!؟,:;]+"), " ")
        .replace(Regex("[\\t\\r\\n ]+"), " ").trim()

    // Ignore partial transcripts that are merely JARVIS echo; accept natural user interruptions.
    private fun isLikelyUserInterruption(raw: String): Boolean {
        val candidate = normalize(raw)
        if (candidate.length < 5) return false
        val spoken = normalize(lastSpeechText)
        if (spoken.isNotBlank() && (spoken == candidate || spoken.contains(candidate))) return false
        val candidateWords = candidate.split(' ').filter { it.length > 1 }
        if (candidateWords.isEmpty()) return false
        val spokenWords = spoken.split(' ').filter { it.length > 1 }.toSet()
        val contentWords = candidateWords.filterNot { it in setOf("من", "تو", "این", "اون", "یک", "یه", "رو", "را", "به", "از", "که", "و", "با") }
        val compareWords = if (contentWords.isNotEmpty()) contentWords else candidateWords
        val overlap = compareWords.count { it in spokenWords }.toFloat() / compareWords.size
        if (overlap >= 0.60f) return false
        val wakeWord = candidate.contains("جارویس")
        val commandWords = listOf("برو", "باز", "ببند", "اجرا", "بازکن", "بذار", "بزار", "پخش", "متوقف", "قطع", "بعدی", "قبلی", "روشن", "خاموش", "زنگ", "تماس", "پیام", "بگو", "بخون", "جستجو", "دانلود", "پخش", "آهنگ", "اهنگ", "موزیک")
        return wakeWord || (candidateWords.size >= 3 && (overlap < 0.35f || commandWords.any { candidate.contains(it) }))
    }

    private fun hasAllFilesAccess(): Boolean =
        android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R || android.os.Environment.isExternalStorageManager()

    private fun requestAllFilesAccess() {
        if (hasAllFilesAccess()) { reply("دسترسی همه فایل‌ها فعال است."); return }
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + packageName)))
            reply("در صفحه تنظیمات، اجازه «مدیریت همه فایل‌ها» را فعال کن؛ سپس به JARVIS برگرد و فرمان را دوباره بگو.")
        } catch (_: Exception) {
            try { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
            catch (_: Exception) { reply("بازکردن تنظیم دسترسی همه فایل‌ها ممکن نشد.") }
        }
    }

    private fun playRandomLocalMusic() {
        val audioPermission = if (android.os.Build.VERSION.SDK_INT >= 33)
            Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        if (ContextCompat.checkSelfPermission(this, audioPermission) != PackageManager.PERMISSION_GRANTED &&
            !hasAllFilesAccess()) {
            ActivityCompat.requestPermissions(this, arrayOf(audioPermission), requestMusicPermission)
            return
        }
        try {
            val intent = Intent(this, MusicPlaybackService::class.java).setAction(MusicPlaybackService.ACTION_PLAY_RANDOM)
            if (android.os.Build.VERSION.SDK_INT >= 26) ContextCompat.startForegroundService(this, intent) else startService(intent)
            status.text = "چشم، یه آهنگ برات پخش می‌کنم؛ بدون بازکردن برنامه موسیقی."
            addLog("JARVIS", status.text.toString())
            speak("چشم، بزن بریم!")
        } catch (e: Exception) {
            reply("شروع پخش موسیقی ممکن نشد: " + (e.message ?: "خطای ناشناخته"))
        }
    }

    private fun sendMusicControl(action: String) {
        try {
            val intent = Intent(this, MusicPlaybackService::class.java).setAction(action)
            if (android.os.Build.VERSION.SDK_INT >= 26) ContextCompat.startForegroundService(this, intent) else startService(intent)
        } catch (_: Exception) { reply("کنترل موسیقی ممکن نشد؛ اول یک آهنگ پخش کن.") }
    }

    private fun isMusicPlayRequest(q: String): Boolean {
        val hasMusic = listOf("آهنگ", "اهنگ", "موزیک", "موسیقی", "ترانه").any { q.contains(it) }
        val hasPlay = listOf("بذار", "بزار", "بذارم", "بزارم", "پخش", "پخش کن", "اجرا", "پلی", "play", "گوش بدیم", "گوش کنیم", "بزن", "شروع کن").any { q.contains(it) }
        val impliedMusic = (q.contains("حال کنیم") || q.contains("حال بده") || q.contains("حوصلم سر رفته") ||
            q.contains("خستم") || q.contains("خسته ام") || q.contains("خسته‌ام") ||
            q.contains("یه چیزی") || q.contains("یک چیزی") || q.contains("یه موزیک") || q.contains("یه آهنگ")) && hasPlay
        return (hasMusic || impliedMusic) && hasPlay &&
            !q.contains("بعدی") && !q.contains("قبلی") && !q.contains("متوقف") && !q.contains("قطع")
    }

    private fun isMusicControlRequest(q: String): Boolean {
        val musicContext = listOf("آهنگ", "اهنگ", "موزیک", "موسیقی", "پخش").any { q.contains(it) }
        return musicContext && (q.contains("بعدی") || q.contains("قبلی") ||
            q.contains("توقف") || q.contains("متوقف") || q.contains("قطع") ||
            q.contains("ادامه") || q.contains("مکث") || q.contains("pause") || q.contains("next"))
    }

    // Route self-build requests before generic settings/app commands. Long prompts often
    // contain the word "تنظیمات"; they must never fall through to ACTION_SETTINGS.
    private fun isSelfBuildRequest(q: String): Boolean {
        val markers = listOf(
            "خودساز", "خودسازی", "خودترمیم", "خود ترمیم", "خودت رو بساز",
            "خودت را بساز", "خودتو بساز", "خودت رو ارتقا", "خودت را ارتقا",
            "کدهای خودت", "سورس خودت", "برنامه نویسی خودت", "برنامه‌نویسی خودت",
            "خودت رو بررسی", "خودت را بررسی", "از صفر بساز", "از اول بساز",
            "بازسازی پروژه", "ساخت کامل پروژه", "self build", "self-build",
            "self repair", "self-repair"
        )
        return markers.any { q.contains(normalize(it)) }
    }


    /** Handles explicit user-directed memory commands before normal AI command routing. */
    private fun openMemoryTextFilePicker() {
        if (!featureToggleStore.isEnabled(FeatureToggleStore.Feature.READ_REMEMBER)) {
            reply("قابلیت Read & Remember خاموش است.")
            return
        }
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/plain", "text/markdown", "text/csv", "application/json"))
        }
        try { startActivityForResult(pick, 113) }
        catch (_: Exception) { reply("انتخاب فایل متنی در این گوشی در دسترس نیست.") }
    }

    private fun importMemoryTextFile(uri: android.net.Uri) {
        executor.execute {
            try {
                val name = try {
                    contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else "یادداشت متنی"
                    } ?: "یادداشت متنی"
                } catch (_: Exception) { "یادداشت متنی" }
                val content = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                    val result = StringBuilder()
                    val buffer = CharArray(1024)
                    while (result.length < 4000) {
                        val count = reader.read(buffer, 0, minOf(buffer.size, 4000 - result.length))
                        if (count <= 0) break
                        result.append(buffer, 0, count)
                    }
                    result.toString()
                }.orEmpty().trim()
                runOnUiThread {
                    if (content.isBlank()) {
                        reply("فایل خالی بود یا متن قابل‌خواندن نداشت.")
                    } else if (!featureToggleStore.isEnabled(FeatureToggleStore.Feature.READ_REMEMBER)) {
                        reply("Read & Remember هنگام خواندن فایل خاموش شد؛ چیزی ذخیره نشد.")
                    } else {
                        try {
                            memoryStore.remember("فایل متنی «$name»: $content", JarvisMemoryStore.Layer.EPISODIC)
                            reply("متن فایل «$name» خوانده و در حافظه رمزنگاری‌شده ذخیره شد.")
                        } catch (e: Exception) {
                            reply("متن فایل خوانده شد اما ذخیره امن آن ناموفق بود: " + (e.message ?: "خطای نامشخص"))
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { reply("خواندن فایل متنی ناموفق بود: " + (e.message ?: "خطای نامشخص")) }
            }
        }
    }

    private fun consumeSharedContent(source: Intent?) {
        if (source == null || !featureToggleStore.isEnabled(FeatureToggleStore.Feature.READ_REMEMBER)) return
        if (source.action != Intent.ACTION_SEND && source.action != Intent.ACTION_PROCESS_TEXT) return
        val shared = (source.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            ?: source.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            ?: source.getStringExtra(Intent.EXTRA_HTML_TEXT).orEmpty()).trim()
        if (shared.isBlank()) return
        val plain = if (shared.contains("<") && shared.contains(">")) {
            android.text.Html.fromHtml(shared, android.text.Html.FROM_HTML_MODE_COMPACT).toString()
        } else shared
        val clean = plain.replace(Regex("\\s+"), " ").trim().take(4000)
        if (clean.isBlank()) return
        try {
            memoryStore.remember("محتوای به‌اشتراک‌گذاشته‌شده: $clean", JarvisMemoryStore.Layer.EPISODIC)
            addLog("JARVIS", "متن به‌اشتراک‌گذاشته‌شده خوانده و در حافظه رمزنگاری‌شده دستگاه ذخیره شد.")
            addConversationMessage("assistant", "محتوای به‌اشتراک‌گذاشته‌شده ذخیره شد.")
            reply("متن را خواندم و برای مراجعه بعدی در حافظه محلی ذخیره کردم.")
        } catch (e: Exception) {
            reply("خواندن و ذخیره محتوا ناموفق بود: ${e.message ?: "خطای نامشخص"}")
        }
        source.removeExtra(Intent.EXTRA_TEXT)
        source.removeExtra(Intent.EXTRA_HTML_TEXT)
    }



    private fun handleTypeTextCommand(raw: String): Boolean {
        val first = Regex("""(?:متن|این متن)\s*[:：]?\s*(.+?)\s*(?:را|رو)\s*تایپ کن""").find(raw)
        val second = Regex("""(?:در صفحه|اینجا|در کادر)\s*بنویس\s*[:：]?\s*(.+)$""").find(raw)
        val textToType = (first?.groupValues?.get(1) ?: second?.groupValues?.get(1))?.trim()
        if (textToType.isNullOrBlank()) return false
        if (!featureToggleStore.isEnabled(FeatureToggleStore.Feature.SCREEN_VISION)) {
            reply("بینایی و کنترل متن صفحه خاموش است.")
            return true
        }
        if (!JarvisScreenVisionService.isEnabled(this)) {
            reply("برای تایپ در برنامه‌ها باید دسترسی Accessibility را برای JARVIS فعال کنی.")
            try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (_: Exception) { }
            return true
        }
        AlertDialog.Builder(this)
            .setTitle("تأیید تایپ متن")
            .setMessage("این متن فقط در فیلد فعال و غیررمز عبور وارد شود؟\n\n" + textToType.take(1000))
            .setPositiveButton("تأیید و تایپ") { _, _ ->
                status.text = "در حال بازگشت به برنامه قبلی برای تایپ…"
                moveTaskToBack(true)
                status.postDelayed({
                    val success = JarvisScreenVisionService.typeTextInFocusedField(textToType)
                    runOnUiThread {
                        reply(if (success) "متن در فیلد فعال برنامه قبلی وارد شد؛ ارسال یا ثبت آن را خودت انجام بده."
                            else "فیلد متنی فعال در برنامه قبلی پیدا نشد یا برنامه اجازه تایپ نداد.")
                    }
                }, 650L)
            }
            .setNegativeButton("لغو", null)
            .show()
        return true
    }

    private fun handleScreenReadCommand(raw: String): Boolean {
        val q = normalize(raw)
        val imageRequested = listOf("عکس صفحه", "تصویر صفحه", "اسکرین شات", "از صفحه عکس بگیر",
            "صفحه را تصویری تحلیل کن", "این صفحه را ببین").any { q.contains(normalize(it)) }
        if (imageRequested) {
            requestScreenImageAnalysis()
            return true
        }
        val requested = listOf("صفحه رو بخون", "صفحه را بخوان", "الان چی روی صفحه است",
            "محتوای صفحه", "صفحه فعلی را بخوان", "این صفحه چیه").any { q.contains(normalize(it)) }
        if (!requested) return false
        readCurrentScreen()
        return true
    }

    private fun requestScreenImageAnalysis() {
        if (!featureToggleStore.isEnabled(FeatureToggleStore.Feature.SCREEN_VISION)) {
            reply("بینایی صفحه خاموش است.")
            return
        }
        if (!JarvisScreenVisionService.isEnabled(this)) {
            reply("برای ثبت امن تصویر صفحه باید دسترسی خواندن صفحه را در تنظیمات Accessibility برای JARVIS فعال کنی.")
            try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (_: Exception) { }
            return
        }
        val cloudVisionEnabled = featureToggleStore.isEnabled(FeatureToggleStore.Feature.ONLINE_AI)
        if (providerRouter.configuredCount() == 0 ||
            (!cloudVisionEnabled && !providerRouter.isOllamaConfigured())) {
            reply("برای تحلیل تصویری باید یک سرویس بینایی مثل Gemini، Claude، OpenAI یا Ollama محلی را فعال کنی.")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("اجازه تحلیل تصویر صفحه")
            .setMessage("یک تصویر موقت از صفحه فعلی گرفته و برای سرویس هوش مصنوعی فعال ارسال می‌شود. ممکن است تصویر شامل اطلاعات خصوصی باشد. تصویر روی گوشی ذخیره نمی‌شود. ادامه می‌دهی؟")
            .setPositiveButton("اجازه می‌دهم") { _, _ ->
                status.text = "JARVIS به پس‌زمینه می‌رود تا برنامه قبلی ثبت شود…"
                moveTaskToBack(true)
                status.postDelayed({
                JarvisScreenVisionService.requestScreenshot { image, error ->
                    runOnUiThread {
                        if (image.isNullOrBlank()) {
                            reply(error ?: "ثبت تصویر صفحه ناموفق بود.")
                        } else {
                            status.text = "تصویر ثبت شد؛ در حال تحلیل…"
                            addLog("JARVIS", "تصویر موقت صفحه برای تحلیل درخواست شد.")
                            executor.execute {
                                try {
                                    val answer = providerRouter.analyzeImage(
                                        "این تصویر صفحه فعلی گوشی است. متن‌های قابل‌مشاهده، برنامه و وضعیت صفحه را خلاصه کن. اگر کاربر درخواست اقدام نکرده، فقط توضیح بده و هیچ اقدامی را ادعا نکن.",
                                        image,
                                        featureToggleStore.isEnabled(FeatureToggleStore.Feature.PROVIDER_FALLBACK)
                                    )
                                    runOnUiThread { reply(answer) }
                                } catch (e: Exception) {
                                    runOnUiThread { reply("تحلیل تصویر ناموفق بود: " + (e.message ?: "خطای نامشخص")) }
                                }
                            }
                        }
                    }
                }
                }, 650L)
            }
            .setNegativeButton("انصراف", null)
            .show()
    }

    private fun readCurrentScreen() {
        if (!featureToggleStore.isEnabled(FeatureToggleStore.Feature.SCREEN_VISION)) {
            reply("قابلیت خواندن صفحه خاموش است.")
            return
        }
        if (!JarvisScreenVisionService.isEnabled(this)) {
            reply("برای خواندن صفحه باید دسترسی Accessibility را خودت در تنظیمات اندروید برای JARVIS فعال کنی.")
            try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (_: Exception) { }
            return
        }
        val snapshot = JarvisScreenVisionService.latestSnapshot(this)
        reply(snapshot)
    }

    private fun handleMemoryCommand(raw: String): Boolean {
        val normalized = normalize(raw).trim()
        val rememberPhrases = listOf("یادت باشه", "به خاطر بسپار", "ذخیره کن", "این را به یاد داشته باش")
        val phrase = rememberPhrases.firstOrNull { normalized.startsWith(normalize(it)) }
        if (phrase != null) {
            val originalIndex = raw.indexOf(phrase)
            val content = if (originalIndex >= 0) raw.substring(originalIndex + phrase.length).trim(' ', ':', '،', '.', '؛') else ""
            if (content.isBlank()) {
                reply("متنی برای ذخیره نگفتی. بعد از «یادت باشه» جمله‌ات را بگو.")
                return true
            }
            val layer = when {
                normalized.contains("حساس") -> FeatureToggleStore.Feature.MEMORY_SENSITIVE
                normalized.contains("عادت") || normalized.contains("همیشه") -> FeatureToggleStore.Feature.MEMORY_HABITS
                normalized.contains("فقط برای این گفتگو") || normalized.contains("فعلا یادت") -> FeatureToggleStore.Feature.MEMORY_WORKING
                else -> FeatureToggleStore.Feature.MEMORY_LONG_TERM
            }
            if (!featureToggleStore.isEnabled(layer)) {
                reply("این لایه حافظه خاموش است. از مرکز کنترل قابلیت‌ها آن را روشن کن.")
                return true
            }
            try {
                val memoryLayer = when (layer) {
                    FeatureToggleStore.Feature.MEMORY_SENSITIVE -> JarvisMemoryStore.Layer.SENSITIVE
                    FeatureToggleStore.Feature.MEMORY_HABITS -> JarvisMemoryStore.Layer.HABITS
                    FeatureToggleStore.Feature.MEMORY_WORKING -> JarvisMemoryStore.Layer.WORKING
                    else -> if (normalized.contains("امروز") || normalized.contains("دیروز") || normalized.contains("اتفاق"))
                        JarvisMemoryStore.Layer.EPISODIC else JarvisMemoryStore.Layer.SEMANTIC
                }
                memoryStore.remember(content, memoryLayer)
                reply(if (memoryLayer == JarvisMemoryStore.Layer.SENSITIVE)
                    "اطلاعاتت در حافظه حساس و با کلید Android Keystore رمزنگاری شد."
                else "به خاطر سپردم: $content")
            } catch (e: Exception) {
                reply("ذخیره در حافظه انجام نشد: ${e.message ?: "خطای نامشخص"}")
            }
            return true
        }

        if (normalized.contains("چی یادت هست") || normalized.contains("حافظه ات را نشان بده") ||
            normalized.contains("چه چیزهایی ذخیره کردی") || normalized == normalize("حافظه من")) {
            showMemoryCenter()
            return true
        }
        if (normalized.contains("فراموش کن همه") || normalized.contains("پاک کن تمام حافظه") ||
            normalized.contains("همه حافظه را پاک کن")) {
            AlertDialog.Builder(this)
                .setTitle("پاک‌کردن حافظه JARVIS")
                .setMessage("تمام حافظه موقت، بلندمدت، عادت‌ها و اطلاعات حساس پاک شود؟ این کار قابل بازگشت نیست.")
                .setNegativeButton("انصراف", null)
                .setPositiveButton("پاک‌کردن") { _, _ ->
                    memoryStore.clearAll()
                    reply("تمام حافظه محلی JARVIS پاک شد.")
                }.show()
            return true
        }
        if (normalized.startsWith(normalize("فراموش کن "))) {
            val query = raw.substringAfter("فراموش کن", "").trim()
            val match = memoryStore.recall(query, 20).firstOrNull()
            if (match == null) reply("موردی با این عبارت در حافظه پیدا نکردم.")
            else {
                AlertDialog.Builder(this).setTitle("حذف از حافظه")
                    .setMessage("این مورد حذف شود؟\n\n${match.text}")
                    .setNegativeButton("نه", null)
                    .setPositiveButton("بله، فراموش کن") { _, _ ->
                        memoryStore.forget(match.id)
                        reply("این مورد را فراموش کردم.")
                    }.show()
            }
            return true
        }
        return false
    }

    private fun showMemoryCenter() {
        val scroll = ScrollView(this)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(12))
        }
        val entries = try { memoryStore.recall("", 100) } catch (e: Exception) {
            reply("خواندن حافظه امن ناموفق بود: ${e.message ?: "خطای نامشخص"}")
            emptyList()
        }
        val counts = try { memoryStore.counts() } catch (_: Exception) { emptyMap() }
        panel.addView(TextView(this).apply {
            text = JarvisMemoryStore.Layer.values().joinToString("\n") { layer ->
                "${layer.titleFa}: ${counts[layer] ?: 0}"
            }
            textSize = 13f
            setTextColor(Color.rgb(190, 210, 255))
            setPadding(0, 0, 0, dp(12))
        })
        val importText = Button(this).apply {
            text = "واردکردن فایل متنی به حافظه"
            isAllCaps = false
            setOnClickListener { openMemoryTextFilePicker() }
        }
        panel.addView(importText, LinearLayout.LayoutParams(-1, dp(46)).apply { bottomMargin = dp(8) })
        if (entries.isEmpty()) {
            panel.addView(TextView(this).apply {
                text = "هنوز موردی در حافظه ذخیره نشده است."
                setTextColor(Color.LTGRAY)
                textSize = 13f
            })
        } else {
            entries.forEach { entry ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = glass(Color.rgb(13, 11, 31), Color.rgb(77, 65, 139), 14)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                }
                row.addView(TextView(this).apply {
                    text = "${entry.layer.titleFa} • ${entry.text}"
                    textSize = 13f
                    setTextColor(Color.WHITE)
                })
                val delete = Button(this).apply {
                    text = "حذف این مورد"
                    isAllCaps = false
                    setOnClickListener {
                        memoryStore.forget(entry.id)
                        showMemoryCenter()
                    }
                }
                row.addView(delete, LinearLayout.LayoutParams(-1, dp(40)))
                panel.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            }
        }
        val clear = Button(this).apply {
            text = "پاک‌کردن همه حافظه"
            isAllCaps = false
            setOnClickListener {
                AlertDialog.Builder(this@MainActivity).setTitle("تأیید پاک‌سازی")
                    .setMessage("همه لایه‌های حافظه پاک شوند؟")
                    .setNegativeButton("انصراف", null)
                    .setPositiveButton("پاک‌کردن") { _, _ ->
                        memoryStore.clearAll()
                        showMemoryCenter()
                    }.show()
            }
        }
        panel.addView(clear, LinearLayout.LayoutParams(-1, dp(46)))
        scroll.addView(panel)
        AlertDialog.Builder(this).setTitle("حافظه چهارلایه JARVIS")
            .setView(scroll).setPositiveButton("بستن", null).show()
    }

    private fun handleCommand(raw: String) {
        if (handleMemoryCommand(raw)) return
        if (handleScreenReadCommand(raw)) return
        if (handleTypeTextCommand(raw)) return
        if (featureToggleStore.isEnabled(FeatureToggleStore.Feature.MULTI_STEP_AGENT) && handleTaskControlCommand(raw)) return
        val q = normalize(raw).trim()
        if (featureToggleStore.isEnabled(FeatureToggleStore.Feature.MEMORY_HABITS)) {
            val habitCategory = when {
                listOf("آهنگ", "موسیقی", "پخش کن", "بعدی", "قبلی").any { q.contains(normalize(it)) } -> "music"
                listOf("هوا", "باران", "بارون", "دما").any { q.contains(normalize(it)) } -> "weather"
                listOf("دانلود", "سرعت دانلود", "وضعیت دانلود").any { q.contains(normalize(it)) } -> "download"
                listOf("صفحه را بخوان", "صفحه رو بخون", "محتوای صفحه").any { q.contains(normalize(it)) } -> "screen_read"
                (q.contains("باز کن") || q.contains("اجرا کن")) && !q.contains("تنظیمات") -> "app_launch"
                else -> null
            }
            if (habitCategory != null) {
                try {
                    memoryStore.observeHabit(habitCategory)?.let {
                        addLog("حافظه", it.text + "؛ فقط دسته‌بندی فرمان ذخیره شد، نه متن خام آن.")
                    }
                } catch (_: Exception) { }
            }
        }
        if (q == normalize("تأیید اصلاحیه") || q == normalize("تایید اصلاحیه")) {
            approvePendingSelfRepair()
            return
        }
        if (q == normalize("نصب آپدیت") || q == normalize("نصب بروزرسانی") || q == normalize("نصب به‌روزرسانی")) {
            installDownloadedJarvisUpdate()
            return
        }
        if (q == normalize("بررسی آپدیت") || q == normalize("بررسی بروزرسانی")) {
            checkForJarvisUpdate(silent = false)
            return
        }
        if (q == normalize("لغو اصلاحیه")) {
            pendingSelfRepairPatch = null
            reply("اصلاحیه لغو شد؛ هیچ فایلی در GitHub تغییر نکرد.")
            return
        }
        if (isSelfBuildRequest(q)) {
            showSelfRepairConsole()
            return
        }
        if (q == "جارویس" || q == "هی جارویس" || q == "سلام جارویس" ||
            q == "جارویس بیدار شو" || q == "جارویس گوش کن") {
            reply("در خدمتم")
            return
        }
        if (q == "آماده کن" || q == "صدای فارسی را آماده کن" ||
            q == "موتور صدا را آماده کن" || q == "صدا را آماده کن") {
            addLog("JARVIS", "در حال راه‌اندازی مجدد موتور صدای فارسی…")
            retryTtsInitialization()
            return
        }
        val smsRequest = parseSmsRequest(raw)
        if (smsRequest != null) { beginSmsFlow(smsRequest.first, smsRequest.second); return }
        if (q.contains("پیام بده") || q.contains("پیامک بده") || q.contains("اس ام اس بده")) {
            reply("برای پیام‌دادن بگو: به نام مخاطب پیام بده، بنویس متن پیام"); return
        }
        if (q.contains("دسترسی") && (q.contains("همه فایل") || q.contains("تمام فایل"))) {
            requestAllFilesAccess()
            return
        }
        if (isMusicControlRequest(q) && !featureToggleStore.isEnabled(FeatureToggleStore.Feature.MUSIC_CONTROL)) {
            reply("کنترل موسیقی خاموش است؛ از مرکز کنترل قابلیت‌ها آن را روشن کن.")
            return
        }
        if (isMusicControlRequest(q)) {
            when {
                q.contains("بعدی") || q.contains("next") -> sendMusicControl(MusicPlaybackService.ACTION_NEXT)
                q.contains("قبلی") -> sendMusicControl(MusicPlaybackService.ACTION_PREVIOUS)
                q.contains("ادامه") -> sendMusicControl(MusicPlaybackService.ACTION_RESUME)
                q.contains("توقف") || q.contains("متوقف") || q.contains("قطع") -> sendMusicControl(MusicPlaybackService.ACTION_STOP)
                else -> sendMusicControl(MusicPlaybackService.ACTION_PAUSE)
            }
            return
        }
        if (isMusicPlayRequest(q)) {
            playRandomLocalMusic()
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
            else -> askLocal(raw)
        }
    }


    // SMS is deliberately handed to the system messaging app; JARVIS never sends silently.
    private fun parseSmsRequest(raw: String): Pair<String, String>? {
        val q = normalize(raw).replace(Regex("[،,؛;]+"), " ").replace(Regex("\\s+"), " ").trim()
        val recipientMatch = Regex("""به\s+(.+?)\s+(?:پیام\s*بده|پیامک\s*بده|اس\s*ام\s*اس\s*بده)""").find(q)
            ?: return null
        val recipient = recipientMatch.groupValues[1].trim().trim(',', '،', '.', '!')
        val bodyMatch = Regex("""(?:بنویس|متن(?:ش)?(?:\s+این)?(?:\s+باشه)?|بگو)\s*[:：،,-]*\s*(.+)$""").find(q)
        val body = bodyMatch?.groupValues?.get(1)?.trim().orEmpty()
        if (recipient.isBlank() || body.isBlank()) {
            reply("نام مخاطب یا متن پیام کامل نیست. مثال: به کوثر پیام بده، بنویس سلام")
            return Pair("", "")
        }
        return Pair(recipient, body)
    }

    private fun beginSmsFlow(recipient: String, body: String) {
        if (recipient.isBlank() || body.isBlank()) return
        pendingSmsRecipient = recipient
        pendingSmsBody = body
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_CONTACTS), requestSmsContacts)
            reply("برای پیدا کردن مخاطب، اجازه دسترسی به مخاطبین را تأیید کن.")
            return
        }
        openSmsForContact(recipient, body)
    }

    private fun openSmsForContact(recipient: String, body: String) {
        data class ContactMatch(val name: String, val number: String, val score: Int)
        val matches = mutableListOf<ContactMatch>()
        try {
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, projection, null, null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC")?.use { cursor ->
                val nameCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numberCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol).orEmpty()
                    val number = cursor.getString(numberCol).orEmpty()
                    val normalizedName = normalize(name).replace(Regex("\\s+"), "")
                    val target = normalize(recipient).replace(Regex("\\s+"), "")
                    val score = when {
                        normalizedName == target -> 100
                        normalizedName.startsWith(target) || target.startsWith(normalizedName) -> 80
                        normalizedName.contains(target) || target.contains(normalizedName) -> 60
                        else -> 0
                    }
                    if (score > 0 && number.isNotBlank()) matches.add(ContactMatch(name, number, score))
                }
            }
        } catch (e: Exception) {
            reply("خواندن مخاطبین ممکن نشد: " + (e.message ?: "خطای دسترسی"))
            return
        }
        val best = matches.sortedByDescending { it.score }.distinctBy { it.number }
        if (best.isEmpty()) {
            reply("مخاطبی با نام «" + recipient + "» پیدا نکردم. نام ذخیره‌شده را بررسی کن.")
            return
        }
        val secondScore = best.getOrNull(1)?.score ?: 0
        if (best.size > 1 && best[0].score <= secondScore) {
            val labels = best.take(8).map { it.name + "  •  " + it.number }.toTypedArray()
            AlertDialog.Builder(this).setTitle("کدام مخاطب؟")
                .setItems(labels) { _, which -> launchSmsComposer(best[which].number, body, best[which].name) }
                .setNegativeButton("لغو", null).show()
            return
        }
        val chosen = best.first()
        launchSmsComposer(chosen.number, body, chosen.name)
    }

    private fun launchSmsComposer(number: String, body: String, contactName: String) {
        try {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(number))).apply {
                putExtra("sms_body", body)
            }
            if (intent.resolveActivity(packageManager) == null) {
                reply("برنامه پیامک پیش‌فرض روی گوشی پیدا نشد.")
                return
            }
            startActivity(intent)
            reply("پیام برای " + contactName + " آماده شد. متن را بررسی کن و دکمه ارسال را خودت بزن.")
        } catch (e: Exception) {
            reply("بازکردن صفحه پیامک ممکن نشد: " + (e.message ?: "خطا"))
        }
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
        val names = apps.map { it.loadLabel(packageManager).toString() }
        addLog("JARVIS", if (names.isEmpty()) "برنامه‌ای پیدا نشد" else "برنامه‌های قابل اجرا:\n" + names.joinToString("\n"))
        reply("فهرست ${names.size} برنامه را نمایش دادم")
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
            updateIslandDownloadStatus("دانلود مدل هوش محلی آغاز شد", true)
            status.text = "دانلود مدل آغاز شد؛ از اعلان‌های گوشی می‌توانی پیشرفت را ببینی."
            reply("دانلود مغز JARVIS آغاز شد. پس از پایان دانلود، مدل به‌صورت خودکار فعال می‌شود.")
        } catch (e: Exception) {
            reply("شروع دانلود مدل ممکن نشد: ${e.message ?: "خطای ناشناخته"}")
        }
    }

    private fun handleModelDownloadComplete(downloadId: Long) {
        if (downloadId != prefs.getLong(KEY_MODEL_DOWNLOAD_ID, -1L)) return
        updateIslandDownloadStatus("دانلود مدل هوش محلی پایان یافت", false)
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
        status.text = "در حال بارگذاری مدل محلی روی گوشی…"
        executor.execute {
            try {
                try { liteRtLm.unload() } catch (_: Exception) { }
                featureToggleStore.setEnabled(FeatureToggleStore.Feature.LITERT_LM, false)
                require(file.length() <= 1_800_000_000L) { "این مدل برای حافظه گوشی سنگین است؛ مدل Qwen3-1.7B را انتخاب کن." }
                localAi.load(file.absolutePath, 2, 1024)
                prefs.edit().putString("local_model_path", file.absolutePath).putBoolean("local_ai_enabled", true).apply()
                runOnUiThread { status.text = "مغز هوشمند JARVIS فعال است؛ پردازش کاملاً محلی"; addLog("JARVIS", "مدل Qwen روی گوشی بارگذاری و آماده شد.") }
            } catch (e: Exception) {
                runOnUiThread { reply("بارگذاری مدل ناموفق بود: ${e.message ?: "حافظه کافی نیست یا فایل سازگار نیست."}") }
            }
        }
    }

    private fun autoLoadLocalModel() {
        if (featureToggleStore.isEnabled(FeatureToggleStore.Feature.LITERT_LM) &&
            liteRtModelFile.exists() && liteRtModelFile.length() >= 500_000_000L) {
            loadLiteRtLmModel()
            return
        }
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
        status.text = "در حال کپی مدل به حافظه برنامه…"
        executor.execute {
            try {
                localModelFile.parentFile?.mkdirs()
                val temporaryFile = java.io.File(localModelFile.parentFile, "model.importing")
                val inputStream = requireNotNull(contentResolver.openInputStream(uri)) { "فایل انتخاب‌شده قابل خواندن نیست." }
                inputStream.use { source ->
                    temporaryFile.outputStream().buffered(1024 * 1024).use { target ->
                        source.copyTo(target, 1024 * 1024)
                    }
                }
                require(temporaryFile.length() in (100L * 1024L * 1024L)..1_800_000_000L) { "برای جلوگیری از کمبود حافظه، مدل GGUF باید حداکثر ۱٫۸ گیگابایت باشد؛ مدل پیشنهادی JARVIS حدود ۱٫۲۸ گیگابایت است." }
                temporaryFile.inputStream().use { stream ->
                    val magic = ByteArray(4)
                    require(stream.read(magic) == 4 && String(magic, Charsets.US_ASCII) == "GGUF") { "فایل انتخاب‌شده فرمت GGUF ندارد." }
                }
                if (localModelFile.exists()) localModelFile.delete()
                check(temporaryFile.renameTo(localModelFile)) { "ذخیره نهایی فایل مدل ناموفق بود." }
                runOnUiThread { status.text = "فایل ذخیره شد؛ در حال بارگذاری موتور هوش مصنوعی…" }
                check(LocalAiEngine.isNativeAvailable()) { "کتابخانه موتور llama.cpp در APK وجود ندارد. پروژه باید با NDK کامپایل شود." }
                localAi.load(localModelFile.absolutePath, 2, 1024)
                prefs.edit().putString("local_model_path", localModelFile.absolutePath).putBoolean("local_ai_enabled", true).apply()
                runOnUiThread { reply("مدل محلی بارگذاری شد. اکنون می‌توانی بدون API با من گفتگو کنی.") }
            } catch (e: Exception) {
                runOnUiThread { reply("بارگذاری مدل ناموفق بود: ${e.message ?: "خطای ناشناخته"}") }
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
            if (featureToggleStore.isEnabled(FeatureToggleStore.Feature.LITERT_LM) &&
                liteRtModelFile.exists() && liteRtModelFile.length() >= 500_000_000L) {
                loadLiteRtLmModel()
                return
            }
            val savedPath = prefs.getString("local_model_path", "") ?: ""
            val savedFile = if (savedPath.isNotBlank()) java.io.File(savedPath) else null
            val modelFile = if (savedFile != null && savedFile.isFile && savedFile.length() <= 1_800_000_000L && isValidGguf(savedFile)) savedFile else localModelFile
            if (modelFile.isFile && isValidGguf(modelFile) && !localAi.isLoaded()) {
                loadLocalModel(modelFile)
            } else if (localAi.isLoaded()) reply("هوش مصنوعی محلی فعال است.") else promptRecommendedModelDownload()
        } else {
            unloadLocalModel()
            executor.execute { liteRtLm.unload() }
        }
    }


    private fun askConfiguredOnline(prompt: String): String {
        if (providerRouter.configuredRemoteCount() > 0) {
            return providerRouter.ask(prompt,
                featureToggleStore.isEnabled(FeatureToggleStore.Feature.PROVIDER_FALLBACK))
        }
        return agentCore.askOnline(prompt)
    }


    private fun promptLiteRtModelDownload() {
        if (liteRtModelFile.exists() && liteRtModelFile.length() >= 500_000_000L) {
            loadLiteRtLmModel()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("مدل آفلاین LiteRT-LM")
            .setMessage("مدل Qwen3-0.6B حدود ۵۸۶ مگابایت است و روی خود گوشی اجرا می‌شود. برای دانلود به اینترنت و فضای خالی کافی نیاز داری. مدل روی حافظه خصوصی برنامه ذخیره می‌شود.")
            .setPositiveButton("دانلود مدل") { _, _ -> downloadLiteRtModel() }
            .setNegativeButton("بعداً", null)
            .show()
    }

    private fun downloadLiteRtModel() {
        val existingId = prefs.getLong(KEY_LITERT_DOWNLOAD_ID, -1L)
        if (existingId > 0L) {
            try {
                val query = DownloadManager.Query().setFilterById(existingId)
                val cursor = (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).query(query)
                cursor.use {
                    if (it.moveToFirst() && it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) == DownloadManager.STATUS_RUNNING) {
                        reply("دانلود مدل LiteRT-LM از قبل در حال انجام است.")
                        return
                    }
                }
            } catch (_: Exception) { }
        }
        try {
            if (liteRtModelFile.exists()) liteRtModelFile.delete()
            val request = DownloadManager.Request(Uri.parse(LITERT_MODEL_URL))
                .setTitle("JARVIS • مدل آفلاین Qwen3-0.6B")
                .setDescription("دریافت مدل LiteRT-LM حدود ۵۸۶ مگابایت")
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(false)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, LITERT_MODEL_FILENAME)
            val id = (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            prefs.edit().putLong(KEY_LITERT_DOWNLOAD_ID, id).apply()
            updateIslandDownloadStatus("دانلود مدل آفلاین LiteRT-LM آغاز شد", true)
            reply("دانلود مدل آفلاین آغاز شد. حجم آن حدود ۵۸۶ مگابایت است؛ پس از پایان، JARVIS آن را بارگذاری می‌کند.")
        } catch (e: Exception) {
            reply("شروع دانلود مدل LiteRT-LM ناموفق بود: " + (e.message ?: "خطای نامشخص"))
        }
    }

    private fun handleLiteRtDownloadComplete(id: Long) {
        val manager = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
        var result = DownloadManager.STATUS_FAILED
        var reason = 0
        try {
            manager.query(DownloadManager.Query().setFilterById(id)).use { cursor ->
                if (cursor.moveToFirst()) {
                    result = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                }
            }
        } catch (_: Exception) { }
        updateIslandDownloadStatus("دانلود مدل آفلاین پایان یافت", false)
        if (result == DownloadManager.STATUS_SUCCESSFUL && liteRtModelFile.exists() &&
            liteRtModelFile.length() >= 500_000_000L) {
            loadLiteRtLmModel()
        } else {
            try { liteRtModelFile.delete() } catch (_: Exception) { }
            reply("دانلود مدل LiteRT-LM کامل نشد. کد خطا: " + reason)
        }
    }

    private fun loadLiteRtLmModel() {
        if (!liteRtModelFile.exists() || liteRtModelFile.length() < 500_000_000L) {
            promptLiteRtModelDownload()
            return
        }
        status.text = "در حال بارگذاری مدل آفلاین LiteRT-LM؛ ممکن است چند ثانیه طول بکشد…"
        executor.execute {
            try {
                if (localAi.isLoaded()) localAi.unload()
                liteRtLm.load(liteRtModelFile)
                featureToggleStore.setEnabled(FeatureToggleStore.Feature.LITERT_LM, true)
                runOnUiThread { reply("مدل آفلاین LiteRT-LM آماده است و بدون اینترنت پاسخ می‌دهد.") }
            } catch (e: Exception) {
                featureToggleStore.setEnabled(FeatureToggleStore.Feature.LITERT_LM, false)
                runOnUiThread { reply("بارگذاری LiteRT-LM ناموفق بود: " + (e.message ?: "خطای نامشخص")) }
            }
        }
    }

    private fun toggleLiteRtLm() {
        val active = featureToggleStore.isEnabled(FeatureToggleStore.Feature.LITERT_LM) && liteRtLm.isLoaded()
        if (active) {
            featureToggleStore.setEnabled(FeatureToggleStore.Feature.LITERT_LM, false)
            executor.execute {
                liteRtLm.unload()
                val savedPath = prefs.getString("local_model_path", "").orEmpty()
                val savedFile = if (savedPath.isNotBlank()) java.io.File(savedPath) else localModelFile
                if (savedFile.isFile && isValidGguf(savedFile) && !localAi.isLoaded()) {
                    try { localAi.load(savedFile.absolutePath, 2, 1024) } catch (_: Exception) { }
                }
                runOnUiThread { reply("LiteRT-LM خاموش شد؛ اگر مدل GGUF قبلی موجود باشد دوباره بارگذاری می‌شود.") }
            }
            return
        }
        if (liteRtModelFile.exists() && liteRtModelFile.length() >= 500_000_000L) {
            loadLiteRtLmModel()
        } else {
            promptLiteRtModelDownload()
        }
    }

    private fun showProviderRouterSettings() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(6))
        }
        val names = providerRouter.providers.map { it.title }
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, names)
        }
        val enabled = Switch(this).apply { text = "فعال‌بودن این ارائه‌دهنده"; isChecked = false }
        val endpoint = EditText(this).apply { hint = "Endpoint HTTPS"; setSingleLine(true) }
        val model = EditText(this).apply { hint = "نام مدل"; setSingleLine(true) }
        val key = EditText(this).apply {
            hint = "کلید API (رمزنگاری‌شده)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        val priority = EditText(this).apply {
            hint = "ترتیب اولویت (شناسه‌ها با کاما)"
            setText(providerRouter.priority().joinToString(","))
            setSingleLine(false)
        }
        val help = TextView(this).apply {
            text = "کلیدها با Android Keystore رمزنگاری می‌شوند. فقط سرویس‌هایی که خودت فعال و پیکربندی کنی فراخوانی می‌شوند. ترتیب فهرست، اولویت تلاش است؛ هنگام خطا سرویس‌های فعال بعدی نیز امتحان می‌شوند."
            textSize = 12f
            setTextColor(Color.LTGRAY)
        }
        fun loadSelected(index: Int) {
            val p = providerRouter.providers[index]
            endpoint.setText(providerRouter.endpoint(p.id))
            model.setText(providerRouter.model(p.id))
            enabled.isChecked = providerRouter.isEnabled(p.id)
            key.setText("")
            key.hint = if (providerRouter.apiKey(p.id).isNotBlank()) "کلید ذخیره شده است؛ برای جایگزینی کلید جدید وارد کن" else "کلید API"
        }
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                loadSelected(position)
            }
        }
        panel.addView(help); panel.addView(spinner); panel.addView(enabled)
        panel.addView(endpoint); panel.addView(model); panel.addView(key)
        panel.addView(TextView(this).apply {
            text = "شناسه‌های اولویت: openai, claude, gemini, groq, deepseek, mistral, openrouter, together, cohere, github_copilot, opencode_go, ollama, custom"
            textSize = 10f; setTextColor(Color.LTGRAY)
        })
        panel.addView(priority)
        AlertDialog.Builder(this).setTitle("مسیریاب ۱۳ ارائه‌دهنده AI")
            .setView(panel)
            .setPositiveButton("ذخیره") { _, _ ->
                val p = providerRouter.providers[spinner.selectedItemPosition]
                try {
                    val existingKey = providerRouter.apiKey(p.id)
                    providerRouter.configure(p.id, enabled.isChecked, endpoint.text.toString(),
                        model.text.toString(), key.text.toString().ifBlank { existingKey })
                    val order = priority.text.toString().split(",").map { it.trim() }.filter { it.isNotBlank() }
                    providerRouter.setPriority(order)
                    if (providerRouter.configuredRemoteCount() > 0) featureToggleStore.setEnabled(FeatureToggleStore.Feature.ONLINE_AI, true)
                    reply("تنظیمات " + p.title + " ذخیره شد. ارائه‌دهندگان فعال: " + providerRouter.configuredCount())
                } catch (e: Exception) {
                    reply("ذخیره تنظیمات انجام نشد: " + (e.message ?: "خطای نامشخص"))
                }
            }
            .setNeutralButton("غیرفعال‌سازی همه") { _, _ ->
                providerRouter.providers.forEach { p ->
                    try { providerRouter.configure(p.id, false, providerRouter.endpoint(p.id),
                        providerRouter.model(p.id), "") } catch (_: Exception) { }
                }
                featureToggleStore.setEnabled(FeatureToggleStore.Feature.ONLINE_AI, false)
                reply("تمام اتصال‌های ابری غیرفعال شدند؛ مدل محلی مستقل باقی می‌ماند.")
            }
            .setNegativeButton("بستن", null).show()
        loadSelected(0)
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
                featureToggleStore.setEnabled(FeatureToggleStore.Feature.ONLINE_AI, agentCore.isOnlineConfigured())
                reply(if (agentCore.isOnlineConfigured()) "تنظیمات موتور آنلاین ذخیره شد؛ ابتدا آنلاین و در صورت خطا محلی پاسخ می‌دهم." else "اتصال آنلاین غیرفعال شد؛ JARVIS از موتور محلی استفاده می‌کند.")
            }
            .setNeutralButton("پاک‌کردن اتصال") { _, _ ->
                agentCore.saveConfig("", "", "")
                featureToggleStore.setEnabled(FeatureToggleStore.Feature.ONLINE_AI, false)
                reply("اطلاعات اتصال آنلاین پاک شد؛ حالت محلی فعال است.")
            }
            .setNegativeButton("بستن", null).show()
    }

    private fun buildMemoryContext(): String {
        val allowed = mutableSetOf<JarvisMemoryStore.Layer>()
        if (featureToggleStore.isEnabled(FeatureToggleStore.Feature.MEMORY_LONG_TERM)) {
            allowed.add(JarvisMemoryStore.Layer.SEMANTIC)
            allowed.add(JarvisMemoryStore.Layer.EPISODIC)
        }
        if (featureToggleStore.isEnabled(FeatureToggleStore.Feature.MEMORY_HABITS)) {
            allowed.add(JarvisMemoryStore.Layer.HABITS)
        }
        return memoryStore.recall("", 20)
            .filter { it.layer in allowed && it.layer != JarvisMemoryStore.Layer.SENSITIVE }
            .joinToString("\\n") { "- ${it.text.take(500)}" }
            .take(5000)
    }

    private fun generateLocalResponse(prompt: String): String {
        if (providerRouter.isOllamaConfigured()) {
            try { return providerRouter.askOllama(prompt) } catch (_: Exception) { }
        }
        if (featureToggleStore.isEnabled(FeatureToggleStore.Feature.LITERT_LM) && liteRtLm.isLoaded()) {
            return liteRtLm.ask(prompt)
        }
        if (!localAi.isLoaded()) throw IllegalStateException("هیچ مدل محلی بارگذاری‌شده‌ای در دسترس نیست.")
        return localAi.generate(prompt, 220)
    }

    private fun askLocal(prompt: String) {
        val onlineEnabled = featureToggleStore.isEnabled(FeatureToggleStore.Feature.ONLINE_AI)
        val routedProvidersConfigured = providerRouter.configuredRemoteCount() > 0
        val onlineConfigured = onlineEnabled && (routedProvidersConfigured || agentCore.isOnlineConfigured())
        val localEnabled = prefs.getBoolean("local_ai_enabled", true)
        val liteRtReady = featureToggleStore.isEnabled(FeatureToggleStore.Feature.LITERT_LM) && liteRtLm.isLoaded()
        val localReady = localEnabled && (liteRtReady || localAi.isLoaded() || providerRouter.isOllamaConfigured())
        if (!onlineConfigured && !localReady) {
            reply("برای گفت‌وگو باید اتصال هوش آنلاین را در تنظیمات وارد کنی یا مدل محلی را دانلود و فعال کنی.")
            return
        }
        status.text = if (onlineConfigured) "در حال اتصال امن به دستیار آنلاین…" else "در حال فکر کردن روی گوشی…"
        setJarvisMode(JarvisOrbView.Mode.THINKING)
        executor.execute {
            try {
                val memoryContext = buildMemoryContext()
                val historyText = buildString {
                    if (memoryContext.isNotBlank()) append("حافظه مرتبط JARVIS (اطلاعات حساس در این بخش نیست):\\n").append(memoryContext).append("\\n")
                    val first = (conversation.length() - 8).coerceAtLeast(0)
                    for (i in first until conversation.length()) {
                        val item = conversation.optJSONObject(i) ?: continue
                        val role = item.optString("role", "user")
                        val content = item.optString("content", "").takeLast(900)
                        append(if (role == "assistant") "JARVIS: " else "کاربر: ")
                        append(content).append("\\n")
                    }
                }
                val answer = if (onlineConfigured) {
                    try {
                        askConfiguredOnline(
                            "تاریخچه کوتاه گفتگو:\\n$historyText\\nپیام جدید کاربر:\\n${prompt.take(4000)}"
                        ).trim()
                    } catch (onlineError: Exception) {
                        if (!localEnabled || (!liteRtReady && !localAi.isLoaded() && !providerRouter.isOllamaConfigured())) throw onlineError
                        runOnUiThread { status.text = "اتصال آنلاین ناموفق؛ تلاش با مدل محلی…" }
                        val localPrompt = agentCore.buildLocalPrompt(prompt, conversation) +
                            if (memoryContext.isNotBlank()) "\nحافظه مرتبط (غیرحساس):\n" + memoryContext else ""
                        generateLocalResponse(localPrompt).trim()
                    }
                } else {
                    val localPrompt = agentCore.buildLocalPrompt(prompt, conversation) +
                        if (memoryContext.isNotBlank()) "\nحافظه مرتبط (غیرحساس):\n" + memoryContext else ""
                    generateLocalResponse(localPrompt).trim()
                }
                val cleaned = answer.replace(Regex("<think>[\\s\\S]*?</think>"), "").trim()
                if (cleaned.isBlank()) throw IllegalStateException("پاسخ دستیار خالی بود.")
                runOnUiThread {
                    val plan = if (featureToggleStore.isEnabled(FeatureToggleStore.Feature.MULTI_STEP_AGENT)) JarvisTaskPlanner.parseModelPlan(cleaned) else null
                    if (plan != null) {
                        if (plan.all { isAllowedAiCommand(it) }) confirmAiPlan(plan)
                        else reply("برنامه پیشنهادی شامل مرحله‌ای خارج از فهرست امن JARVIS بود و اجرا نشد.")
                    } else {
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
                        status.text = if (onlineConfigured) "پاسخ دستیار آنلاین آماده شد" else "پاسخ محلی آماده شد"
                        speak(cleaned)
                    }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { reply("پاسخ‌گویی ناموفق بود: ${e.message ?: "خطای ناشناخته"}") }
            }
        }
    }


    private fun confirmAiPlan(commands: List<String>) {
        val message = commands.mapIndexed { index, command -> (index + 1).toString() + ". " + command }
            .joinToString("\n")
        AlertDialog.Builder(this)
            .setTitle("تأیید برنامه چندمرحله‌ای JARVIS")
            .setMessage("این برنامه اجرا خواهد شد:\n\n" + message +
                "\n\nهر مرحله جداگانه اجرا می‌شود. برای رفتن به مرحله بعد، بگو «ادامه برنامه».")
            .setPositiveButton("تأیید برنامه") { _, _ ->
                try {
                    taskPlanner.prepare(commands)
                    executeCurrentPlannedStep()
                } catch (e: Exception) {
                    reply("ساخت برنامه ناموفق بود: " + (e.message ?: "خطای نامشخص"))
                }
            }
            .setNegativeButton("لغو", null)
            .show()
    }

    private fun handleTaskControlCommand(raw: String): Boolean {
        val q = normalize(raw)
        if (q.contains("وضعیت برنامه") || q.contains("چند مرحله") || q.contains("مرحله فعلی")) {
            if (!taskPlanner.isActive()) {
                reply("برنامه چندمرحله‌ای فعالی در صف نیست.")
            } else {
                try {
                    val index = taskPlanner.currentIndex() + 1
                    val total = taskPlanner.totalSteps()
                    val state = if (taskPlanner.isPaused()) "متوقف" else "در انتظار فرمان مرحله بعد"
                    reply("وضعیت برنامه: مرحله $index از $total؛ $state. برای ادامه بگو «ادامه برنامه».")
                } catch (e: Exception) {
                    reply("خواندن برنامه رمزنگاری‌شده ناموفق بود؛ برای محافظت از داده‌ها آن را پاک نکردم. جزئیات: " + (e.message ?: "خطای نامشخص"))
                }
            }
            return true
        }
        if (q.contains("از این مرحله بگذر") || q.contains("این مرحله را رد کن") || q.contains("مرحله را رد کن")) {
            if (!taskPlanner.isActive()) {
                reply("برنامه‌ای برای ردکردن مرحله وجود ندارد.")
            } else {
                try {
                    if (taskPlanner.isPaused()) taskPlanner.resume()
                    taskPlanner.next()
                    executeCurrentPlannedStep()
                } catch (e: Exception) {
                    reply("ردکردن مرحله ناموفق بود؛ برنامه را پاک نکردم: " + (e.message ?: "خطای نامشخص"))
                }
            }
            return true
        }
        if (q.contains("توقف برنامه") || q.contains("مکث برنامه") || q.contains("فعلا متوقف کن")) {
            if (taskPlanner.isActive()) {
                taskPlanner.pause()
                reply("برنامه متوقف شد. هر زمان گفتی «ادامه برنامه»، از همین مرحله ادامه می‌دهم.")
            } else reply("برنامه فعالی برای توقف وجود ندارد.")
            return true
        }
        if (q.contains("لغو برنامه") || q.contains("کنسل برنامه")) {
            taskPlanner.cancel()
            reply("برنامه چندمرحله‌ای لغو شد.")
            return true
        }
        if (q.contains("ادامه برنامه") || q.contains("مرحله بعد")) {
            if (!taskPlanner.isActive()) {
                reply("برنامه در صف وجود ندارد.")
            } else {
                try {
                    if (taskPlanner.isPaused()) taskPlanner.resume() else taskPlanner.next()
                    executeCurrentPlannedStep()
                } catch (e: Exception) {
                    reply("ادامه برنامه ناموفق بود؛ اطلاعات رمزنگاری‌شده را حفظ کردم: " + (e.message ?: "خطای نامشخص"))
                }
            }
            return true
        }
        return false
    }

    private fun executeCurrentPlannedStep() {
        val step = try { taskPlanner.current() } catch (e: Exception) {
            reply("خواندن مرحله امن برنامه ناموفق بود؛ هیچ داده‌ای حذف نشد: " + (e.message ?: "خطای نامشخص"))
            return
        }
        if (step == null) {
            if (taskPlanner.isActive() && taskPlanner.isPaused()) {
                reply("برنامه متوقف است؛ برای ادامه بگو «ادامه برنامه».")
            } else if (taskPlanner.isActive()) {
                reply("مرحله فعلی در صف پیدا نشد. برنامه را حفظ کردم؛ وضعیت سلامت حافظه را بررسی کن.")
            } else reply("برنامه متوقف یا تمام شده است.")
            return
        }
        val index = taskPlanner.currentIndex() + 1
        val total = try { taskPlanner.totalSteps() } catch (e: Exception) {
            reply("خواندن تعداد مراحل ناموفق بود؛ برنامه حذف نشد: " + (e.message ?: "خطای نامشخص"))
            return
        }
        addLog("JARVIS", "اجرای مرحله " + index + " از " + total + ": " + step.command)
        status.text = "مرحله " + index + " از " + total + ": " + step.command
        updateIslandMessage("در حال اجرای مرحله " + index + " از " + total)
        handleCommand(step.command)
        if (taskPlanner.isActive()) {
            status.text = "مرحله " + index + " ارسال شد. برای مرحله بعد بگو «ادامه برنامه»؛ برای توقف بگو «توقف برنامه»."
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
            q.contains("تایپ کن") && q.length <= 160 -> true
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

    private fun updateIslandMessage(message: String) {
        val islandPrefs = getSharedPreferences(DynamicIslandService.PREFS, Context.MODE_PRIVATE)
        if (!islandPrefs.getBoolean(DynamicIslandService.KEY_ENABLED, false)) return
        try {
            val update = Intent(this, DynamicIslandService::class.java)
                .setAction(DynamicIslandService.ACTION_UPDATE)
                .putExtra(DynamicIslandService.EXTRA_MESSAGE, message.take(180))
                .putExtra(DynamicIslandService.EXTRA_AI_ACTIVE,
                    (prefs.getBoolean("local_ai_enabled", true) &&
                        (localAi.isLoaded() || liteRtLm.isLoaded() || providerRouter.isOllamaConfigured())) ||
                        (featureToggleStore.isEnabled(FeatureToggleStore.Feature.ONLINE_AI) &&
                            (providerRouter.configuredRemoteCount() > 0 || agentCore.isOnlineConfigured())))
                .putExtra(DynamicIslandService.EXTRA_MIC_ACTIVE, liveModeActive || isWakeServiceRunning())
            ContextCompat.startForegroundService(this, update)
        } catch (_: Exception) { }
    }

    private fun updateIslandMicStatus(message: String, active: Boolean) {
        val islandPrefs = getSharedPreferences(DynamicIslandService.PREFS, Context.MODE_PRIVATE)
        if (!islandPrefs.getBoolean(DynamicIslandService.KEY_ENABLED, false)) return
        try {
            val update = Intent(this, DynamicIslandService::class.java)
                .setAction(DynamicIslandService.ACTION_UPDATE)
                .putExtra(DynamicIslandService.EXTRA_MESSAGE, message)
                .putExtra(DynamicIslandService.EXTRA_MIC_ACTIVE, active)
            ContextCompat.startForegroundService(this, update)
        } catch (_: Exception) { }
    }

    private fun updateIslandDownloadStatus(message: String, active: Boolean) {
        if (!featureToggleStore.isEnabled(FeatureToggleStore.Feature.DOWNLOAD_STATUS)) return
        val islandPrefs = getSharedPreferences(DynamicIslandService.PREFS, Context.MODE_PRIVATE)
        if (!islandPrefs.getBoolean(DynamicIslandService.KEY_ENABLED, false)) return
        try {
            val update = Intent(this, DynamicIslandService::class.java)
                .setAction(DynamicIslandService.ACTION_UPDATE)
                .putExtra(DynamicIslandService.EXTRA_MESSAGE, message)
                .putExtra(DynamicIslandService.EXTRA_DOWNLOAD_ACTIVE, active)
                .putExtra(DynamicIslandService.EXTRA_DOWNLOAD_ID, when {
                    message.contains("گفتار") -> prefs.getLong(KEY_WHISPER_DOWNLOAD_ID, -1L)
                    message.contains("آفلاین") -> prefs.getLong(KEY_LITERT_DOWNLOAD_ID, -1L)
                    else -> prefs.getLong(KEY_MODEL_DOWNLOAD_ID, -1L)
                })
            ContextCompat.startForegroundService(this, update)
        } catch (_: Exception) { }
    }

    private fun reply(message: String) {
        status.text = message
        addLog("JARVIS", message)
        try {
            val islandPrefs = getSharedPreferences(DynamicIslandService.PREFS, Context.MODE_PRIVATE)
            if (islandPrefs.getBoolean(DynamicIslandService.KEY_ENABLED, false)) {
                val update = Intent(this, DynamicIslandService::class.java)
                    .setAction(DynamicIslandService.ACTION_UPDATE)
                    .putExtra(DynamicIslandService.EXTRA_MESSAGE, message)
                    .putExtra(DynamicIslandService.EXTRA_AI_ACTIVE,
                        (prefs.getBoolean("local_ai_enabled", true) && localAi.isLoaded()) ||
                            (featureToggleStore.isEnabled(FeatureToggleStore.Feature.ONLINE_AI) &&
                                (providerRouter.configuredCount() > 0 || agentCore.isOnlineConfigured())))
                    .putExtra(DynamicIslandService.EXTRA_MIC_ACTIVE, liveModeActive || isWakeServiceRunning())
                ContextCompat.startForegroundService(this, update)
            }
        } catch (_: Exception) { }
        speak(message)
    }
    private fun continueListeningAfterSpeech() {
        if (!activityVisible || isFinishing) return
        when {
            wakePromptPending -> {
                wakePromptPending = false
                wakeCommandInProgress = true
                beginListening()
            }
            liveModeActive -> scheduleLiveRestart()
            wakeMode -> {
                wakeCommandInProgress = false
                startWakeServiceNow()
            }
        }
    }

    private fun speak(message: String) {
        if (!prefs.getBoolean("voice_output_enabled", true)) {
            setJarvisMode(JarvisOrbView.Mode.IDLE)
            continueListeningAfterSpeech()
            return
        }
        if (!::tts.isInitialized) {
            pendingSpeech = message
            status.text = "پاسخ متنی آماده است؛ موتور صدای فارسی در حال راه‌اندازی است."
            setJarvisMode(JarvisOrbView.Mode.IDLE)
            continueListeningAfterSpeech()
            return
        }
        if (!ttsReady) {
            pendingSpeech = message
            status.text = "پاسخ متنی آماده است؛ صدای فارسی هنوز آماده نیست."
            setJarvisMode(JarvisOrbView.Mode.IDLE)
            continueListeningAfterSpeech()
            return
        }
        lastSpeechText = message.trim()
        lastTtsEvent = "درخواست پخش ارسال شد"
        lastTtsError = "ندارد"
        lastTtsAudioPeak = 0f
        if (::orbView.isInitialized) setJarvisMode(JarvisOrbView.Mode.SPEAKING)
        val result = try {
            // Keep initialized AudioAttributes; a minimal request is more compatible with third-party engines.
            tts.speak(message.trim(), TextToSpeech.QUEUE_FLUSH, null, "jarvis_" + System.nanoTime())
        } catch (_: Exception) { TextToSpeech.ERROR }
        if (result == TextToSpeech.ERROR) {
            lastTtsEvent = "ارسال درخواست پخش ناموفق بود"
            lastTtsError = "TextToSpeech.speak returned ERROR"
            if (::orbView.isInitialized) setJarvisMode(JarvisOrbView.Mode.IDLE)
            pendingSpeech = lastSpeechText
            fallbackToDefaultTts("موتور گفتار هنگام پخش خطا داد؛ در حال بررسی موتورهای گفتار نصب‌شده…")
            continueListeningAfterSpeech()
        } else {
            scheduleTtsPlaybackWatchdog()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == requestMic) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                when {
                    pendingWakeMicPermission -> {
                        pendingWakeMicPermission = false
                        startWakeServiceNow()
                    }
                    pendingLiveMicPermission -> {
                        pendingLiveMicPermission = false
                        liveModeActive = true
                        setLiveAudioCommunicationMode(true)
                        status.text = "گفتگوی زنده فعال شد؛ صحبت کن…"
                        beginListening()
                        updateIslandMicStatus("مکالمه زنده فعال شد", true)
                    }
                    else -> beginListening()
                }
            } else {
                pendingWakeMicPermission = false
                pendingLiveMicPermission = false
                liveModeActive = false
                reply("برای فرمان صوتی باید مجوز میکروفون را بدهی")
            }
        }
        if (requestCode == 104) {
            if (android.os.Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) startWakeServiceNow()
            else reply("مجوز اعلان داده نشد؛ برای نمایش اعلان دائمی باید آن را از تنظیمات مجاز کنی")
        }
        if (requestCode == requestSmsContacts) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) openSmsForContact(pendingSmsRecipient, pendingSmsBody)
            else reply("بدون اجازه مخاطبین نمی‌توانم نام مخاطب را پیدا کنم.")
            return
        }
        if (requestCode == requestMusicPermission) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) playRandomLocalMusic()
            else reply("برای خواندن آهنگ‌های گوشی، مجوز موسیقی را از اندروید فعال کن.")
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

    private fun fallbackToDefaultTts(reason: String) {
        cancelTtsPlaybackWatchdog()
        cancelTtsInitTimeout()
        val services = try {
            packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), PackageManager.MATCH_ALL)
        } catch (_: Exception) { emptyList() }
        fun engineText(info: android.content.pm.ServiceInfo): String =
            (info.packageName + " " + info.loadLabel(packageManager).toString()).lowercase(Locale.ROOT)
        val ordered = services.distinctBy { it.serviceInfo.packageName }.sortedBy { info ->
            val text = engineText(info.serviceInfo)
            when {
                text.contains("avacore") || text.contains("ava core") || text.contains("آوا کور") -> 0
                text.contains("xiaomi") || text.contains("miui") || text.contains("mibrain") -> 1
                info.serviceInfo.packageName == "com.google.android.tts" -> 2
                else -> 3
            }
        }
        val next = ordered.firstOrNull { it.serviceInfo.packageName !in ttsTriedEnginePackages }
        ttsReady = false
        if (next == null) {
            status.text = "$reason هیچ موتور گفتار نصب‌شدهٔ دیگری برای امتحان باقی نمانده؛ صدای فارسی را در تنظیمات موتور اندروید نصب یا فعال کن."
            setJarvisMode(JarvisOrbView.Mode.IDLE)
            return
        }
        val nextPackage = next.serviceInfo.packageName
        ttsTriedEnginePackages.add(nextPackage)
        ttsFallbackAttempted = true
        selectedTtsEnginePackage = nextPackage
        prefs.edit().putString("tts_engine_package", nextPackage).apply()
        status.text = "$reason در حال امتحان موتور بعدی: ${next.serviceInfo.loadLabel(packageManager)}…"
        try { tts.stop(); tts.shutdown() } catch (_: Exception) { }
        try {
            tts = TextToSpeech(this, this, nextPackage)
            scheduleTtsInitTimeout()
        } catch (e: Exception) {
            lastTtsError = "TTS engine $nextPackage: ${e.message ?: "initialization failed"}"
            fallbackToDefaultTts("راه‌اندازی موتور بعدی ناموفق بود؛")
        }
    }

    override fun onInit(code: Int) {
        if (code == TextToSpeech.SUCCESS) {
            cancelTtsInitTimeout()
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
                    cancelTtsPlaybackWatchdog()
                    lastTtsEvent = "پخش گفتار شروع شد"
                    lastTtsStartAt = System.currentTimeMillis()
                    runOnUiThread { if (::orbView.isInitialized) { setJarvisMode(JarvisOrbView.Mode.SPEAKING); orbView.setAudioLevel(0.15f) } }
                }
                override fun onDone(utteranceId: String?) {
                    cancelTtsPlaybackWatchdog()
                    lastTtsEvent = "پخش گفتار کامل شد"
                    lastTtsDoneAt = System.currentTimeMillis()
                    runOnUiThread {
                        if (::orbView.isInitialized) { orbView.setAudioLevel(0f); setJarvisMode(JarvisOrbView.Mode.IDLE) }
                        if (wakePromptPending && activityVisible && !isFinishing) {
                            wakePromptPending = false
                            wakeCommandInProgress = true
                            beginListening()
                        } else if (liveModeActive && activityVisible && !isFinishing) {
                            scheduleLiveRestart()
                        } else if (wakeMode && activityVisible && !isFinishing) {
                            wakeCommandInProgress = false
                            startWakeServiceNow()
                        }
                    }
                }
                override fun onError(utteranceId: String?) {
                    cancelTtsPlaybackWatchdog()
                    lastTtsEvent = "خطا هنگام پخش گفتار"
                    lastTtsError = "TTS engine reported playback error"
                    runOnUiThread {
                        if (::orbView.isInitialized) { orbView.setAudioLevel(0f); setJarvisMode(JarvisOrbView.Mode.IDLE) }
                        pendingSpeech = lastSpeechText
                        fallbackToDefaultTts("موتور گفتار هنگام پخش خطا داد؛ در حال بررسی موتورهای دیگر…")
                        if (wakePromptPending && activityVisible && !isFinishing) {
                            wakePromptPending = false
                            wakeCommandInProgress = true
                            beginListening()
                        } else if (liveModeActive && activityVisible && !isFinishing) {
                            scheduleLiveRestart()
                        } else if (wakeMode && activityVisible && !isFinishing) {
                            wakeCommandInProgress = false
                            startWakeServiceNow()
                        }
                    }
                }
                override fun onError(utteranceId: String?, errorCode: Int) {
                    onError(utteranceId)
                    lastTtsError = "TTS error code: $errorCode"
                }
                override fun onAudioAvailable(utteranceId: String?, audio: ByteArray?) {
                    if (audio == null || audio.size < 2) return
                    var sum = 0.0; var count = 0; var i = 0
                    while (i + 1 < audio.size) {
                        val sample = ((audio[i + 1].toInt() shl 8) or (audio[i].toInt() and 255)).toShort().toInt()
                        sum += sample.toDouble() * sample.toDouble(); count++; i += 2
                    }
                    val level = if (count == 0) 0f else (kotlin.math.sqrt(sum / count) / 12000.0).toFloat().coerceIn(0f, 1f)
                    lastTtsAudioPeak = maxOf(lastTtsAudioPeak, level)
                    runOnUiThread { if (::orbView.isInitialized) orbView.setAudioLevel(level) }
                }
            })
            var result = tts.setLanguage(Locale.forLanguageTag("fa-IR"))
            if (result < TextToSpeech.LANG_AVAILABLE) result = tts.setLanguage(Locale("fa"))
            val persianVoices = try { tts.voices?.filter { it.locale.language == "fa" }.orEmpty() } catch (_: Exception) { emptyList() }
            val savedVoice = prefs.getString("tts_voice", "")
            val selectedPersianVoice = persianVoices.firstOrNull { it.name == savedVoice }
                ?: persianVoices.maxByOrNull { it.quality }
            if (selectedPersianVoice != null) {
                val voiceResult = try { tts.setVoice(selectedPersianVoice) } catch (_: Exception) { TextToSpeech.ERROR }
                if (voiceResult == TextToSpeech.SUCCESS) result = TextToSpeech.LANG_AVAILABLE
            }
            // Do not require an explicitly enumerated Persian Voice: some Android TTS engines
            // support fa-IR through setLanguage while exposing an empty voices list.
            ttsReady = result >= TextToSpeech.LANG_AVAILABLE
            if (!ttsReady) {
                fallbackToDefaultTts("صدای فارسی روی موتور گفتار نصب یا پشتیبانی نمی‌شود؛ داده گفتار فارسی را نصب کن.")
                return
            } else {
                val engineLabel = when {
                    selectedTtsEnginePackage.contains("xiaomi", true) ||
                        selectedTtsEnginePackage.contains("miui", true) ||
                        selectedTtsEnginePackage.contains("mibrain", true) -> "شیائومی"
                    selectedTtsEnginePackage == "com.google.android.tts" -> "Google"
                    selectedTtsEnginePackage.contains("avacore", true) ||
                        selectedTtsEnginePackage.contains("ava.core", true) ||
                        selectedTtsEnginePackage.contains("آوا کور", true) -> "AvaCore"
                    selectedTtsEnginePackage.isBlank() -> "موتور پیش‌فرض گوشی"
                    else -> selectedTtsEnginePackage
                }
                status.text = "صدای فارسی JARVIS آماده است · $engineLabel"
                pendingSpeech?.let { queued -> pendingSpeech = null; speak(queued) }
            }
        } else {
            fallbackToDefaultTts("موتور تبدیل متن به گفتار گوشی راه‌اندازی نشد؛ موتور گفتار را در تنظیمات فعال کن.")
        }
    }

    override fun onDestroy() {
        stopSelfBuildUpdateWatch()
        cancelTtsInitTimeout()
        cancelTtsPlaybackWatchdog()
        if (modelReceiverRegistered) {
            try { unregisterReceiver(modelDownloadReceiver) } catch (_: Exception) { }
            modelReceiverRegistered = false
        }
        if (wakeReceiverRegistered) {
            try { unregisterReceiver(wakeDetectedReceiver) } catch (_: Exception) {}
            wakeReceiverRegistered = false
        }
        liveModeActive = false
        setLiveAudioCommunicationMode(false)
        cancelLiveRestart()
        androidRecognitionActive = false
        destroySpeechRecognizer()
        if (::tts.isInitialized) { tts.stop(); tts.shutdown() }
        // Queue native cleanup behind any active inference to avoid freeing the model mid-generation.
        try {
            executor.execute {
                try { localAi.unload() } catch (_: Exception) { }
                try { liteRtLm.unload() } catch (_: Exception) { }
            }
            executor.shutdown()
            voiceExecutor.shutdownNow()
        } catch (_: Exception) {
            executor.shutdownNow()
        }
        super.onDestroy()
    }

    companion object {
        private const val WHISPER_MODEL_FILENAME = "ggml-base.bin"
        private const val WHISPER_MODEL_URL = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base.bin"
        private const val KEY_WHISPER_DOWNLOAD_ID = "jarvis_whisper_download_id"
        private const val MODEL_FILENAME = "Qwen_Qwen3-1.7B-Q4_K_M.gguf"
        private const val MODEL_URL = "https://huggingface.co/bartowski/Qwen_Qwen3-1.7B-GGUF/resolve/main/Qwen_Qwen3-1.7B-Q4_K_M.gguf"
        private const val KEY_MODEL_DOWNLOAD_ID = "jarvis_model_download_id_17b"
        private const val LITERT_MODEL_FILENAME = "Qwen3-0.6B.litertlm"
        private const val LITERT_MODEL_URL = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm?download=true"
        private const val KEY_LITERT_DOWNLOAD_ID = "jarvis_litert_download_id"
    }

}