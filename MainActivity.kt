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
import android.telephony.SmsManager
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
    private lateinit var liveOrbView: JarvisOrbView
    private lateinit var liveRoot: LinearLayout
    private lateinit var liveStatus: TextView
    private lateinit var liveTranscriptView: TextView
    private lateinit var dynamicIsland: TextView
    private val voiceCaptureActive = java.util.concurrent.atomic.AtomicBoolean(false)
    private val whisperLoadActive = java.util.concurrent.atomic.AtomicBoolean(false)
    private lateinit var log: TextView
    private lateinit var chatScroll: ScrollView
    private lateinit var homeRoot: View
    private lateinit var fullChatRoot: LinearLayout
    private lateinit var fullChatLog: TextView
    private lateinit var homeChatList: LinearLayout
    private val fullChatList by lazy { LinearLayout(this).apply { orientation = LinearLayout.VERTICAL } }
    private lateinit var fullChatScroll: ScrollView
    private lateinit var fullChatInput: EditText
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
    private val executor = Executors.newSingleThreadExecutor()
    private val automationExecutor = Executors.newFixedThreadPool(3)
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
    private val agentCore by lazy { JarvisAgentCore(this) }
    private val whisper = WhisperEngine()
    private val requestWhisperModel = 106
    private val requestDownloadFolder = 108
    private val requestSmsContacts = 109
    private val requestMusicPermission = 110
    private val requestSmsSendPermission = 111
    private var pendingSmsRecipient = ""
    private var pendingSmsBody = ""
    private var autoSmsToggleButton: Button? = null
    private var autoReplyToggleButton: Button? = null
    private var directCallToggleButton: Button? = null
    private var conditionalToggleButton: Button? = null
    private var pendingCallRecipient = ""
    private val requestAutoReplyPermissions = 112
    private val requestCallPermission = 113
    private val requestCallContacts = 114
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
                val cmd = intent.getStringExtra(WakeWordService.EXTRA_WAKE_COMMAND).orEmpty()
                if (cmd.isNotBlank()) handleWakeCommand(cmd) else handleWakeDetected()
            }
        }
    }

    private fun handleWakeDetected() {
        wakeMode = prefs.getBoolean("wake_mode_enabled", wakeMode)
        if (!wakeMode || !activityVisible || isFinishing) return
        wakePromptPending = true
        reply("در خدمتم، بگو چه کاری انجام بدهم")
    }

    // The service already recognised the spoken command offline: run it directly (no second wake prompt).
    private fun handleWakeCommand(command: String) {
        val cmd = command.trim()
        if (cmd.isBlank() || isFinishing) return
        wakePromptPending = false
        wakeCommandInProgress = true
        addLog("شما", cmd)
        addConversationMessage("user", cmd)
        handleCommand(cmd)
    }

    private fun consumeWakeIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(WakeWordService.EXTRA_WAKE_DETECTED, false) == true) {
            val cmd = intent.getStringExtra(WakeWordService.EXTRA_WAKE_COMMAND).orEmpty()
            intent.removeExtra(WakeWordService.EXTRA_WAKE_DETECTED)
            intent.removeExtra(WakeWordService.EXTRA_WAKE_COMMAND)
            if (cmd.isNotBlank()) { wakeMode = prefs.getBoolean("wake_mode_enabled", wakeMode); handleWakeCommand(cmd) }
            else handleWakeDetected()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) setIntent(intent)
        // If this Activity is being brought forward from the background, defer handling
        // until onResume so the UI and microphone permission state are ready.
        if (activityVisible) consumeWakeIntent(intent)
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
        wakeMode = prefs.getBoolean("wake_mode_enabled", false)
        if (android.os.Build.VERSION.SDK_INT >= 27 && intent?.hasExtra(WakeWordService.EXTRA_WAKE_COMMAND) == true) {
            setShowWhenLocked(true); setTurnScreenOn(true)
        }
        // Clear a stale playback lock left by a process death or interrupted TTS engine.
        setTtsPlaybackActive(false)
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
        val orbStage = FrameLayout(this).apply { clipChildren = false; clipToPadding = false; visibility = View.GONE }
        orbView = JarvisOrbView(this)
        orbView.setOnClickListener { toggleLiveMode() }
        orbStage.addView(orbView, FrameLayout.LayoutParams(-1, -1))
        root.addView(orbStage, LinearLayout.LayoutParams(-1, 0, 0f))
        status = TextView(this).apply {
            text = "برای صحبت، روی گوی نورانی بزن"; textSize = 13f; gravity = Gravity.CENTER
            setTextColor(Color.rgb(177, 183, 215)); setPadding(dp(8), dp(2), dp(8), dp(12))
        }
        status.visibility = View.GONE
        root.addView(status)
        lateinit var composer: LinearLayout
        lateinit var chatToggle: Button
        val chatShell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glass(Color.argb(225, 10, 8, 25), Color.rgb(90, 56, 160), 22)
            setPadding(dp(13), dp(10), dp(13), dp(10)); visibility = View.VISIBLE
        }
        val chatHeader = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        chatHeader.addView(TextView(this).apply {
            text = "گفتگوی JARVIS"; textSize = 12f; setTextColor(Color.rgb(203, 194, 235)); typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, -2, 1f))
        chatHeader.addView(actionButton("تمام‌صفحه", "باز کردن گفتگوی مستقل تمام‌صفحه") { showFullScreenChat() }, LinearLayout.LayoutParams(dp(84), dp(36)))
        chatShell.addView(chatHeader)
        val divider = View(this).apply { setBackgroundColor(Color.rgb(47, 37, 78)) }
        chatShell.addView(divider, LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(7); bottomMargin = dp(5) })
        log = TextView(this).apply {
            text = "سلام، من JARVIS هستم.\nبرای شروع، صحبت کن یا پیامت را بنویس."
            textSize = 14f; setLineSpacing(dp(4).toFloat(), 1.02f); setTextColor(Color.rgb(235, 234, 250))
            setPadding(dp(3), dp(4), dp(3), dp(6)); gravity = Gravity.TOP or Gravity.START
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL
        }
        homeChatList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(log) }
        chatScroll = ScrollView(this).apply {
            isFillViewport = true; overScrollMode = View.OVER_SCROLL_NEVER; isVerticalScrollBarEnabled = true
            addView(homeChatList); setBackgroundColor(Color.TRANSPARENT)
        }
        chatShell.addView(chatScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(chatShell, LinearLayout.LayoutParams(-1, 0, 1f).apply { bottomMargin = dp(7) })
        composer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = glass(Color.rgb(10, 8, 24), Color.rgb(108, 66, 185), 24)
            setPadding(dp(8), dp(5), dp(7), dp(5)); visibility = View.VISIBLE
        }
        input = EditText(this).apply {
            hint = "پیامت را برای JARVIS بنویس…"; setHintTextColor(Color.rgb(130, 128, 160))
            setTextColor(Color.WHITE); textSize = 14f; setSingleLine(true); setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(Color.TRANSPARENT); imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL
        }
        configureChatInput(input)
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
        bottomControls.addView(actionButton("🎙", "شروع یا توقف گفتگوی زنده") { toggleLiveMode() }, LinearLayout.LayoutParams(-1, dp(52)))
        setContentView(root)
        homeRoot = root
        buildFullScreenChat()
        buildLiveScreen()
    }

    private fun buildFullScreenChat() {
        fullChatRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(10))
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(2, 2, 10), Color.rgb(8, 5, 22), Color.rgb(1, 3, 12))
            )
        }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = glass(Color.argb(232, 12, 10, 31), Color.rgb(74, 72, 145), 18)
            setPadding(dp(7), dp(6), dp(7), dp(6))
        }
        header.addView(actionButton("‹", "بازگشت به صفحه اصلی") { showHomeScreen() }, LinearLayout.LayoutParams(dp(46), dp(46)))
        header.addView(TextView(this).apply {
            text = "گفتگوی JARVIS"; textSize = 17f; typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER; setTextColor(Color.rgb(248, 247, 255))
        }, LinearLayout.LayoutParams(0, -1, 1f))
        header.addView(actionButton("⌂", "صفحه اصلی") { showHomeScreen() }, LinearLayout.LayoutParams(dp(46), dp(46)))
        fullChatRoot.addView(header, LinearLayout.LayoutParams(-1, dp(58)))
        fullChatLog = TextView(this).apply {
            text = log.text; textSize = 15f; setLineSpacing(dp(4).toFloat(), 1.02f)
            setTextColor(Color.rgb(239, 237, 250)); setPadding(dp(8), dp(8), dp(8), dp(8))
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL
        }
        fullChatScroll = ScrollView(this).apply {
            isFillViewport = true; overScrollMode = View.OVER_SCROLL_NEVER; isVerticalScrollBarEnabled = true
            addView(fullChatList.also { it.addView(fullChatLog) }); background = glass(Color.argb(225, 10, 8, 25), Color.rgb(90, 56, 160), 20)
            setPadding(dp(10), dp(12), dp(10), dp(12))
        }
        fullChatRoot.addView(fullChatScroll, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(10); bottomMargin = dp(10) })
        val composer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM
            background = glass(Color.rgb(10, 8, 24), Color.rgb(108, 66, 185), 22); setPadding(dp(8), dp(5), dp(7), dp(5))
        }
        fullChatInput = EditText(this).apply {
            hint = "پیامت را برای JARVIS بنویس…"; setHintTextColor(Color.rgb(130, 128, 160))
            setTextColor(Color.WHITE); textSize = 14f; setSingleLine(true); setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(Color.TRANSPARENT); imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL
        }
        configureChatInput(fullChatInput)
        composer.addView(fullChatInput, LinearLayout.LayoutParams(0, -2, 1f))
        composer.addView(actionButton("➤", "ارسال پیام") { sendFullChatMessage() }, LinearLayout.LayoutParams(dp(50), dp(48)))
        fullChatRoot.addView(composer, LinearLayout.LayoutParams(-1, -2))
        fullChatInput.setOnEditorActionListener { _, actionId, event ->
            val send = actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND ||
                (event?.keyCode == android.view.KeyEvent.KEYCODE_ENTER && event.action == android.view.KeyEvent.ACTION_DOWN)
            if (send) { sendFullChatMessage(); true } else false
        }
    }

    private fun buildLiveScreen() {
        liveRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(2, 2, 10), Color.rgb(8, 5, 22), Color.rgb(1, 3, 12))
            )
        }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = glass(Color.argb(232, 12, 10, 31), Color.rgb(74, 72, 145), 20)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        header.addView(actionButton("‹", "بازگشت و توقف گفتگوی زنده") { stopLiveMode() },
            LinearLayout.LayoutParams(dp(48), dp(48)))
        header.addView(TextView(this).apply {
            text = "JARVIS  ·  LIVE"; textSize = 17f; letterSpacing = 0.12f
            gravity = Gravity.CENTER; setTextColor(Color.rgb(248, 247, 255))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, -1, 1f))
        header.addView(actionButton("■", "توقف گفتگوی زنده") { stopLiveMode() },
            LinearLayout.LayoutParams(dp(48), dp(48)))
        liveRoot.addView(header, LinearLayout.LayoutParams(-1, dp(60)))
        liveOrbView = JarvisOrbView(this)
        liveOrbView.setOnClickListener { stopLiveMode() }
        liveRoot.addView(liveOrbView, LinearLayout.LayoutParams(-1, 0, 1f))
        liveTranscriptView = TextView(this).apply {
            text = "متن گفتار تو هنگام صحبت اینجا نمایش داده می‌شود…"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(226, 225, 248))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minHeight = dp(52)
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL
            background = glass(Color.argb(190, 10, 8, 25), Color.rgb(74, 72, 145), 16)
        }
        liveRoot.addView(liveTranscriptView, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(8)
            bottomMargin = dp(6)
        })
        liveStatus = TextView(this).apply {
            text = "برای صحبت آماده‌ام…"
            textSize = 14f; gravity = Gravity.CENTER
            setTextColor(Color.rgb(190, 195, 230))
            setPadding(dp(8), dp(12), dp(8), dp(18))
        }
        liveRoot.addView(liveStatus, LinearLayout.LayoutParams(-1, -2))
        liveRoot.addView(actionButton("توقف گفتگوی زنده", "پایان مکالمه زنده") { stopLiveMode() },
            LinearLayout.LayoutParams(-1, dp(54)))
    }

    private fun showFullScreenChat() {
        setContentView(fullChatRoot)
        fullChatInput.requestFocus()
        fullChatInput.post {
            fullChatScroll.fullScroll(View.FOCUS_DOWN)
            (getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                ?.showSoftInput(fullChatInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun showHomeScreen() {
        if (liveModeActive) stopLiveMode()
        (getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
            ?.hideSoftInputFromWindow(fullChatInput.windowToken, 0)
        fullChatInput.clearFocus()
        setContentView(homeRoot)
    }

    private fun sendFullChatMessage() {
        val message = fullChatInput.text?.toString()?.trim().orEmpty()
        if (message.isBlank()) return
        fullChatInput.setText("")
        addLog("شما", message)
        addConversationMessage("user", message)
        handleCommand(message)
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


    private fun toggleDynamicIsland() {
        val enabled = prefs.getBoolean("dynamic_island_enabled", false)
        if (enabled) {
            stopService(Intent(this, DynamicIslandService::class.java))
            prefs.edit().putBoolean("dynamic_island_enabled", false).apply()
            reply("نمایشگر شناور JARVIS خاموش شد.")
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            AlertDialog.Builder(this).setTitle("اجازه نمایش روی برنامه‌ها")
                .setMessage("برای نمایش داینامیک آیلند روی برنامه‌های دیگر، مجوز «نمایش روی سایر برنامه‌ها» را فعال کن.")
                .setPositiveButton("رفتن به تنظیمات") { _, _ ->
                    try { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + packageName))) }
                    catch (_: Exception) { openSettings(Settings.ACTION_SETTINGS) }
                }.setNegativeButton("فعلاً نه", null).show()
            return
        }
        try {
            val service = Intent(this, DynamicIslandService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(service) else startService(service)
            prefs.edit().putBoolean("dynamic_island_enabled", true).apply()
            reply("نمایشگر شناور JARVIS فعال شد.")
        } catch (e: Exception) { reply("فعال‌سازی نمایشگر شناور ناموفق بود: " + (e.message ?: "خطای ناشناخته")) }
    }

    private fun showDynamicIslandCustomization() {
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(8)) }
        val names = arrayOf("بنفش", "آبی", "فیروزه‌ای", "سبز", "قرمز")
        val colors = intArrayOf(Color.rgb(115,91,225), Color.rgb(50,130,245), Color.rgb(30,200,210), Color.rgb(50,190,120), Color.rgb(225,70,95))
        val islandPrefs = getSharedPreferences("cht_ai", Context.MODE_PRIVATE)
        val picker = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, names); setSelection(colors.indexOf(islandPrefs.getInt("island_color", colors[0])).coerceAtLeast(0)) }
        content.addView(TextView(this).apply { text = "رنگ"; setTextColor(Color.WHITE) }); content.addView(picker)
        fun slider(label: String, key: String, min: Int, max: Int, default: Int) {
            content.addView(TextView(this).apply { text = label; setTextColor(Color.WHITE); setPadding(0, dp(8), 0, 0) })
            content.addView(SeekBar(this).apply { this.max = max-min; progress = (islandPrefs.getInt(key, default)-min).coerceIn(0,max-min); tag = key })
        }
        slider("اندازه", "island_scale", 70, 160, 100); slider("شفافیت", "island_opacity", 30, 100, 95)
        slider("موقعیت افقی", "island_x", -500, 500, 0); slider("موقعیت عمودی", "island_y", 0, 1200, dp(12))
        AlertDialog.Builder(this).setTitle("شخصی‌سازی داینامیک آیلند").setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("ذخیره") { _, _ ->
                val editor = islandPrefs.edit().putInt("island_color", colors[picker.selectedItemPosition])
                for (i in 0 until content.childCount) { val v = content.getChildAt(i); if (v is SeekBar) {
                    val key = v.tag as String; val min = when (key) { "island_scale" -> 70; "island_opacity" -> 30; "island_x" -> -500; else -> 0 }
                    editor.putInt(key, v.progress + min)
                } }
                editor.apply(); sendBroadcast(Intent(DynamicIslandService.ACTION_STYLE).setPackage(packageName)); reply("تنظیمات داینامیک آیلند ذخیره شد.")
            }.setNegativeButton("لغو", null).show()
    }

    private fun openNotificationAccessSettings() {
        try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); reply("دسترسی اعلان‌های JARVIS را در تنظیمات اندروید فعال کن.") }
        catch (e: Exception) { reply("باز کردن تنظیمات اعلان ناموفق بود: " + (e.message ?: "خطای ناشناخته")) }
    }

    private fun setOrbAudioLevel(level: Float) {
        if (::orbView.isInitialized) orbView.setAudioLevel(level)
        if (::liveOrbView.isInitialized) liveOrbView.setAudioLevel(level)
    }

    private fun setJarvisMode(mode: JarvisOrbView.Mode) {
        if (::orbView.isInitialized) orbView.setMode(mode)
        if (::liveOrbView.isInitialized) liveOrbView.setMode(mode)
        if (!::dynamicIsland.isInitialized) return
        val label = when (mode) {
            JarvisOrbView.Mode.IDLE -> "●  JARVIS  ·  آماده‌باش"
            JarvisOrbView.Mode.LISTENING -> "◉  در حال گوش‌دادن به صدای تو…"
            JarvisOrbView.Mode.THINKING -> "✧  در حال پردازش فرمان…"
            JarvisOrbView.Mode.SPEAKING -> "♫  JARVIS در حال صحبت…"
        }
        dynamicIsland.text = label
        if (::liveStatus.isInitialized) liveStatus.text = label
        try {
            sendBroadcast(Intent(DynamicIslandService.ACTION_MODE).setPackage(packageName)
                .putExtra(DynamicIslandService.EXTRA_LABEL, label)
                .putExtra(DynamicIslandService.EXTRA_COLOR, when (mode) {
                    JarvisOrbView.Mode.LISTENING -> Color.rgb(45, 190, 235)
                    JarvisOrbView.Mode.THINKING -> Color.rgb(150, 91, 245)
                    JarvisOrbView.Mode.SPEAKING -> Color.rgb(70, 205, 190)
                    JarvisOrbView.Mode.IDLE -> Color.rgb(105, 75, 190)
                }))
        } catch (_: Exception) { }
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
                setTtsPlaybackActive(false)
                // A failed TTS start must not leave the standby detector muted forever.
                setTtsPlaybackActive(false)
                lastTtsError = "موتور گفتار تا ۸ ثانیه شروع پخش را گزارش نکرد."
                pendingSpeech = requestedText
                fallbackToDefaultTts("موتور انتخاب‌شده صدا را شروع نکرد؛ در حال بررسی موتورهای گفتار نصب‌شده…")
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
            "هوش مصنوعی و مدل‌ها" to arrayOf("دانلود / فعال‌سازی مدل محلی Qwen", "انتخاب فایل مدل GGUF", "تخلیه مدل از حافظه", "تنظیم موتور هوش آنلاین", "اتصال GitHub"),
            "صدا و گفتار" to arrayOf("مدیریت چندموتوره و انتخاب موتور اصلی", "انتخاب صدای خروجی JARVIS", "دانلود / فعال‌سازی تشخیص گفتار Whisper", "راهنمای نصب صدای فارسی گوشی", "عبارت بیدارباش"),
            "گوشی و دسترسی‌ها" to arrayOf("مدیریت مجوزهای گوشی", "دسترسی به آهنگ‌های گوشی", "برنامه‌های نصب‌شده", "تنظیمات وای‌فای", "تنظیمات بلوتوث", "صدا و روشنایی", "تنظیمات باتری"),
            "پشتیبان‌گیری و اطلاعات" to arrayOf("ساخت فایل پشتیبان JARVIS", "بازیابی فایل پشتیبان", "پاک‌کردن تاریخچه گفتگو", "درباره JARVIS"),
            "سلامت و گزارش اشکال" to arrayOf("گزارش کامل وضعیت JARVIS", "ارسال گزارش اشکال", "آزمون صدای فارسی"),
            "هوش اجرایی و ارتباطات" to arrayOf("تنظیم شهر پیش‌بینی هوا", "محدودیت مکالمه خودکار در اندروید"),
            "نمایشگر و اعلان‌ها" to arrayOf("شخصی‌سازی Dynamic Island", "فعال‌سازی دسترسی اعلان‌های گوشی")
        )
        val actions = arrayOf(
            arrayOf<() -> Unit>({ promptRecommendedModelDownload() }, { selectLocalModel() }, { unloadLocalModel() }, { showOnlineAiSettings() }, { if (prefs.getBoolean("github_integration_enabled", true)) JarvisGitHubSettings(this).show() else reply("اتصال GitHub خاموش است؛ آن را از کلیدهای تنظیمات روشن کن.") }),
            arrayOf<() -> Unit>({ showTtsEnginePicker() }, { showVoicePicker() }, { promptWhisperModelDownload() }, { showTtsHelp() }, { showWakePhraseDialog() }),
            arrayOf<() -> Unit>({ showPermissionCenter() }, { requestMusicLibraryPermission() }, { showApps() }, { openWifi() }, { openSettings(Settings.ACTION_BLUETOOTH_SETTINGS) }, { volumeDialog() }, { openSettings(Settings.ACTION_BATTERY_SAVER_SETTINGS) }),
            arrayOf<() -> Unit>({ createJarvisBackup() }, { restoreJarvisBackup() }, { clearConversation() }, { showAboutJarvis() }),
            arrayOf<() -> Unit>({ showJarvisDiagnostics(false) }, { showJarvisDiagnostics(true) }, { testPersianSpeech() }),
            arrayOf<() -> Unit>({ showWeatherCitySettings() }, { showCallCapabilityInfo() }),
            arrayOf<() -> Unit>({ showDynamicIslandCustomization() }, { openNotificationAccessSettings() })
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
        val toggleCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glass(Color.rgb(13, 11, 31), Color.rgb(77, 65, 139), 20)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        toggleCard.addView(TextView(this).apply {
            text = "کلیدهای روشن / خاموش"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.rgb(190, 174, 255))
            setPadding(dp(5), dp(2), dp(5), dp(8))
        })
        fun addFeatureToggle(label: String, isEnabled: () -> Boolean, toggle: () -> Unit) {
            val control = Button(this)
            fun refresh() {
                val active = isEnabled()
                control.text = "$label   •   " + if (active) "ON" else "OFF"
                control.background = android.graphics.drawable.GradientDrawable(
                    android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                    if (active) intArrayOf(Color.rgb(18, 125, 74), Color.rgb(20, 92, 63))
                    else intArrayOf(Color.rgb(164, 43, 53), Color.rgb(111, 32, 49))
                ).apply {
                    cornerRadius = dp(13).toFloat()
                    setStroke(dp(1), if (active) Color.rgb(75, 210, 135) else Color.rgb(235, 105, 115))
                }
            }
            control.apply {
                textSize = 13f
                isAllCaps = false
                setTextColor(Color.WHITE)
                minHeight = dp(44)
                minimumHeight = dp(44)
                stateListAnimator = null
                setOnClickListener {
                    toggle()
                    refresh()
                }
            }
            refresh()
            when (label) {
                "ارسال خودکار پیامک" -> autoSmsToggleButton = control
                "پاسخ خودکار پیامک دریافتی" -> autoReplyToggleButton = control
                "تماس مستقیم با مخاطب" -> directCallToggleButton = control
                "فرمان‌های شرطی هواشناسی" -> conditionalToggleButton = control
            }
            toggleCard.addView(control, LinearLayout.LayoutParams(-1, dp(44)).apply {
                topMargin = dp(3)
                bottomMargin = dp(3)
            })
        }
        addFeatureToggle("هوش مصنوعی محلی", { prefs.getBoolean("local_ai_enabled", true) }, { toggleLocalAi() })
        addFeatureToggle("گفتگوی زنده", { liveModeActive }, { toggleLiveMode() })
        addFeatureToggle("گوش‌به‌زنگ", { prefs.getBoolean("wake_mode_enabled", false) }, { toggleWakeMode() })
        addFeatureToggle("ارسال خودکار پیامک", { prefs.getBoolean("auto_sms_enabled", false) }, { toggleAutoSms() })
        addFeatureToggle("پاسخ خودکار پیامک دریافتی", { prefs.getBoolean("auto_reply_enabled", false) }, { toggleAutoReply() })
        addFeatureToggle("تماس مستقیم با مخاطب", { prefs.getBoolean("call_direct_enabled", false) }, { toggleDirectCall() })
        addFeatureToggle("فرمان‌های شرطی هواشناسی", { prefs.getBoolean("conditional_commands_enabled", false) }, { toggleConditionalCommands() })
        addFeatureToggle("هوش آنلاین", { prefs.getBoolean("online_ai_enabled", true) }, { toggleOnlineAi() })
        addFeatureToggle("جست‌وجوی هواشناسی", { prefs.getBoolean("weather_lookup_enabled", true) }, { toggleWeatherLookup() })
        addFeatureToggle("جست‌وجوی وب", { prefs.getBoolean("web_search_enabled", true) }, { toggleWebSearch() })
        addFeatureToggle("پخش و کنترل موسیقی", { prefs.getBoolean("music_playback_enabled", true) }, { toggleMusicPlayback() })
        addFeatureToggle("Dynamic Island شناور", { prefs.getBoolean("dynamic_island_enabled", false) }, { toggleDynamicIsland() })
        addFeatureToggle("اتصال GitHub", { prefs.getBoolean("github_integration_enabled", true) }, { toggleGitHubIntegration() })
        addFeatureToggle("جلوگیری از شنیدن صدای خود JARVIS", { prefs.getBoolean("echo_guard_enabled", true) }, { flipPref("echo_guard_enabled", true) })
        addFeatureToggle("اصلاح خودکار گفتار و املا", { prefs.getBoolean("speech_correction_enabled", true) }, { flipPref("speech_correction_enabled", true) })
        addFeatureToggle("فرمان‌های چندمرحله‌ای", { prefs.getBoolean("multi_step_enabled", true) }, { flipPref("multi_step_enabled", true) })
        addFeatureToggle("حافظه و یادگیری ترجیحات", { prefs.getBoolean("memory_enabled", true) }, { flipPref("memory_enabled", true) })
        addFeatureToggle("پخش خودکار پاسخ‌ها با صدا", { prefs.getBoolean("auto_speak_enabled", true) }, { flipPref("auto_speak_enabled", true) })
        panel.addView(toggleCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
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

    @Suppress("DEPRECATION")
    private fun isServiceRunning(cls: Class<*>): Boolean = try {
        (getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager)
            .getRunningServices(Int.MAX_VALUE).any { it.service.className == cls.name }
    } catch (_: Exception) { false }

    private fun showJarvisDiagnostics(share: Boolean) {
        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val audioPermission = if (android.os.Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        val music = ContextCompat.checkSelfPermission(this, audioPermission) == PackageManager.PERMISSION_GRANTED || hasAllFilesAccess()
        val whisperState = if (whisper.isLoaded()) "بارگذاری‌شده" else if (whisperModelFile.isFile) "فایل موجود، بارگذاری نشده" else "دانلود نشده"
        val localState = if (localAi.isLoaded()) "فعال و بارگذاری‌شده" else if (localModelFile.isFile) "فایل موجود، بارگذاری نشده" else "مدل دانلود نشده"
        val ttsState = if (!::tts.isInitialized) "ساخت‌نشده" else if (ttsReady) "آماده" else "آماده نیست"
        val wake = if (prefs.getBoolean("wake_mode_enabled", false)) "فعال (سرویس نیازمند بررسی)" else "خاموش"
        val report = "گزارش سلامت JARVIS 1.8.7\nدستگاه: " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL +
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
            "\nآخرین پایان پخش: " + (if (lastTtsDoneAt > 0L) java.text.DateFormat.getTimeInstance().format(java.util.Date(lastTtsDoneAt)) else "ثبت نشده") +
            "\nسرویس گوش‌به‌زنگ (وضعیت واقعی): " + (if (isServiceRunning(WakeWordService::class.java)) "در حال اجرا" else "اجرا نمی‌شود") +
            "\nعبارت بیدارباش: جارویس / بیدار شو" + prefs.getString("wake_phrase", "").orEmpty().let { if (it.isBlank()) "" else " / $it" } +
            "\nجلوگیری از شنیدن صدای خود: " + (if (prefs.getBoolean("echo_guard_enabled", true)) "روشن" else "خاموش") +
            "\nاصلاح خودکار گفتار: " + (if (prefs.getBoolean("speech_correction_enabled", true)) "روشن" else "خاموش") +
            "\nفرمان چندمرحله‌ای: " + (if (prefs.getBoolean("multi_step_enabled", true)) "روشن" else "خاموش") + " | صف: " + stepQueue.size + " مرحله باقی‌مانده" +
            "\nاعلان‌ها: " + (if (android.os.Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) "مجاز" else "غیرمجاز") +
            "\nمخاطبین: " + (if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) "مجاز" else "غیرمجاز") +
            "\nتماس: " + (if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED) "مجاز" else "غیرمجاز") +
            "\nپیامک: " + (if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED) "مجاز" else "غیرمجاز") +
            "\nنمایش روی برنامه‌های دیگر (Dynamic Island): " + (if (Settings.canDrawOverlays(this)) "مجاز" else "غیرمجاز") +
            "\nبهینه‌سازی باتری: " + ((getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isIgnoringBatteryOptimizations(packageName)?.let { if (it) "معاف‌شده (مناسب پس‌زمینه)" else "فعال؛ ممکن است شنود پس‌زمینه متوقف شود" } ?: "نامشخص") +
            "\nاتصال GitHub: " + (if (prefs.getBoolean("github_integration_enabled", true)) "فعال (مخزن hamed1386H/JARVIS-UL، شاخه main)" else "خاموش")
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

    private fun makeBubble(who: String, message: String): LinearLayout {
        val isJarvis = who == "JARVIS"
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(6))
            background = glass(if (isJarvis) Color.rgb(20, 16, 46) else Color.rgb(30, 22, 64),
                if (isJarvis) Color.rgb(77, 65, 139) else Color.rgb(120, 84, 210), 16)
            val body = TextView(this@MainActivity).apply {
                text = "$who: $message"; textSize = 14.5f; setLineSpacing(dp(3).toFloat(), 1.02f)
                setTextColor(Color.rgb(239, 237, 250)); setTextIsSelectable(true)
                textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL
            }
            addView(body)
            if (isJarvis) addView(TextView(this@MainActivity).apply {
                text = "🔊"; textSize = 17f; gravity = Gravity.CENTER
                contentDescription = "پخش صوتی این پیام"
                setPadding(dp(12), dp(4), dp(12), dp(2))
                setOnClickListener { speakOnDemand(body.text.toString().removePrefix("$who: ")) }
            }, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.START })
            tag = body
        }
    }

    // Plays one chat message on demand (speaker button); stops any current speech first.
    private fun speakOnDemand(message: String) {
        if (!::tts.isInitialized || !ttsReady) { retryTtsInitialization(); return }
        try { tts.stop() } catch (_: Exception) {}
        speak(message)
    }

    private fun addLog(who: String, message: String) {
        val wasNearBottom = if (::chatScroll.isInitialized) {
            val child = chatScroll.getChildAt(0)
            child == null || child.height - (chatScroll.scrollY + chatScroll.height) <= dp(48)
        } else true
        if (::homeChatList.isInitialized) {
            homeChatList.addView(makeBubble(who, message), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
            while (homeChatList.childCount > 120) homeChatList.removeViewAt(1)
        } else log.append("\n\n$who: $message")
        if (::fullChatLog.isInitialized) {
            val fullChild = if (::fullChatScroll.isInitialized) fullChatScroll.getChildAt(0) else null
            val fullWasNearBottom = fullChild == null ||
                fullChild.height - (fullChatScroll.scrollY + fullChatScroll.height) <= dp(48)
            fullChatList.addView(makeBubble(who, message), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
            while (fullChatList.childCount > 120) fullChatList.removeViewAt(1)
            // Keep the user's reading position when they are reviewing older messages.
            if (::fullChatScroll.isInitialized && fullWasNearBottom) {
                fullChatScroll.post { fullChatScroll.fullScroll(View.FOCUS_DOWN) }
            }
        }
        // Keep the newest message in view unless the user is deliberately reading older messages.
        if (::chatScroll.isInitialized && wasNearBottom) chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun showWakePhraseDialog() {
        val field = EditText(this).apply {
            setText(prefs.getString("wake_phrase", "").orEmpty()); hint = "مثلاً: جارویس یا بیدار شو"
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL
        }
        AlertDialog.Builder(this).setTitle("عبارت بیدارباش")
            .setMessage("عبارت‌های پیش‌فرض «جارویس» و «بیدار شو» همیشه فعال می‌مانند. یک عبارت دلخواه هم می‌توانی اضافه کنی (خالی = فقط پیش‌فرض).")
            .setView(field)
            .setPositiveButton("ذخیره") { _, _ ->
                prefs.edit().putString("wake_phrase", field.text.toString().trim()).apply()
                addLog("JARVIS", "عبارت بیدارباش ذخیره شد؛ برای اعمال، گوش‌به‌زنگ را یک‌بار خاموش و روشن کن.")
            }.setNegativeButton("لغو", null).show()
    }

    private fun flipPref(key: String, default: Boolean) {
        val now = !prefs.getBoolean(key, default)
        prefs.edit().putBoolean(key, now).apply()
        addLog("JARVIS", "تنظیم تغییر کرد و ذخیره شد: " + if (now) "روشن" else "خاموش")
    }

    private val insetBase = HashMap<View, IntArray>()
    override fun setContentView(view: View) {
        applyImeInsets(view)
        super.setContentView(view)
    }

    private fun applyImeInsets(v: View) {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        val base = insetBase.getOrPut(v) { intArrayOf(v.paddingLeft, v.paddingTop, v.paddingRight, v.paddingBottom) }
        val edgeToEdge = android.os.Build.VERSION.SDK_INT >= 35
        v.setOnApplyWindowInsetsListener { view, insets ->
            val sys = insets.getInsets(android.view.WindowInsets.Type.systemBars())
            val ime = insets.getInsets(android.view.WindowInsets.Type.ime())
            val bottom = if (edgeToEdge) maxOf(sys.bottom, ime.bottom) else ime.bottom.let { if (it > 0) it - sys.bottom.coerceAtLeast(0) else 0 }.coerceAtLeast(0)
            view.setPadding(base[0] + if (edgeToEdge) sys.left else 0, base[1] + if (edgeToEdge) sys.top else 0,
                base[2] + if (edgeToEdge) sys.right else 0, base[3] + bottom)
            if (ime.bottom > 0) {
                if (::fullChatScroll.isInitialized) fullChatScroll.post { fullChatScroll.fullScroll(View.FOCUS_DOWN) }
                if (::chatScroll.isInitialized) chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
            }
            insets
        }
        v.requestApplyInsets()
    }

    private fun configureChatInput(et: EditText) {
        et.apply {
            isEnabled = true
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            isLongClickable = true
            isCursorVisible = true
            showSoftInputOnFocus = true
            setSingleLine(false)
            minLines = 1
            maxLines = 4
            // Explicit multiline text input keeps Persian/third-party IMEs attached to
            // the EditText instead of leaving a visible keyboard that cannot enter text.
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
            setTextIsSelectable(false)
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND or
                android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN
            // Wait until the view has focus and is attached before asking Android to show the IME.
            setOnClickListener {
                if (!hasFocus()) requestFocus()
                post {
                    (context.getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                        ?.showSoftInput(this, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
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
        prefs.edit().putBoolean("activity_visible", true).apply()
        updatePermissionStatus()
        refreshAutoSmsToggle()
        scanGrantedDownloadFolder()
        if (!wakeReceiverRegistered) {
            ContextCompat.registerReceiver(this, wakeDetectedReceiver,
                IntentFilter(WakeWordService.ACTION_WAKE_DETECTED), ContextCompat.RECEIVER_NOT_EXPORTED)
            wakeReceiverRegistered = true
        }
        consumeWakeIntent(intent)
        // Restore only a wake service that the user previously enabled. This runs while
        // the Activity is visible, satisfying Android's microphone foreground-service rules.
        if (wakeMode && !wakePromptPending && !wakeCommandInProgress &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
            (android.os.Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)) {
            startWakeServiceNow()
        }
        // Push-to-talk remains manual unless the user explicitly enabled wake mode.
    }

    override fun onPause() {
        activityVisible = false
        prefs.edit().putBoolean("activity_visible", false).apply()
        liveModeActive = false
        stopBargeInMonitor()
        setLiveAudioCommunicationMode(false)
        applyTtsAudioRoute()
        cancelLiveRestart()
        if (wakeReceiverRegistered) {
            try { unregisterReceiver(wakeDetectedReceiver) } catch (_: Exception) {}
            wakeReceiverRegistered = false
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

    private fun ttsStreamNow(): Int = if (liveModeActive) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC

    private fun applyTtsAudioRoute() {
        if (!::tts.isInitialized) return
        try {
            tts.setAudioAttributes(android.media.AudioAttributes.Builder()
                .setUsage(if (liveModeActive) android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION else android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                .build())
        } catch (_: Exception) { }
        if (liveModeActive) try {
            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            if (am.getStreamVolume(AudioManager.STREAM_VOICE_CALL) < (max * 0.75).toInt())
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, (max * 0.8).toInt().coerceAtLeast(1), 0)
        } catch (_: Exception) { }
    }

    // ---------- Barge-in: mic stays open in Live mode; user speech instantly silences JARVIS ----------
    @Volatile private var bargeRun = false
    private var bargeThread: Thread? = null

    private fun startBargeInMonitor() {
        if (bargeRun || !liveModeActive) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        bargeRun = true
        bargeThread = Thread({
            while (bargeRun && liveModeActive) {
                val busy = prefs.getBoolean("tts_playback_active", false) || aiPending
                if (!busy || androidRecognitionActive) { try { Thread.sleep(80) } catch (_: Exception) { return@Thread }; continue }
                // Open the mic ONLY while JARVIS is busy; otherwise the speech recognizer owns it.
                var rec: AudioRecord? = null
                var aec: android.media.audiofx.AcousticEchoCanceler? = null
                var ns: android.media.audiofx.NoiseSuppressor? = null
                try {
                    val rate = 16000
                    val min = AudioRecord.getMinBufferSize(rate, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT)
                    rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
                        android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate / 2))
                    if (rec.state != AudioRecord.STATE_INITIALIZED) { Thread.sleep(500); continue }
                    try { if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) aec = android.media.audiofx.AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } } catch (_: Exception) { }
                    try { if (android.media.audiofx.NoiseSuppressor.isAvailable()) ns = android.media.audiofx.NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } } catch (_: Exception) { }
                    rec.startRecording()
                    val buf = ShortArray(rate / 20)   // 50 ms frames
                    var baseline = 0.0; var baseN = 0; var loud = 0
                    while (bargeRun && liveModeActive && (prefs.getBoolean("tts_playback_active", false) || aiPending) && !androidRecognitionActive) {
                        val n = rec.read(buf, 0, buf.size)
                        if (n <= 0) { Thread.sleep(20); continue }
                        var sum = 0.0
                        for (k in 0 until n) { val v = buf[k].toDouble(); sum += v * v }
                        val rms = Math.sqrt(sum / n)
                        if (baseN < 8) { baseline = (baseline * baseN + rms) / (baseN + 1); baseN++; continue }   // learn echo residual first
                        val threshold = maxOf(baseline * 2.4, 1600.0)
                        if (rms > threshold) loud++ else loud = maxOf(0, loud - 1)
                        if (loud >= 6) {   // ~300 ms of sustained user speech
                            bargeRun = false
                            runOnUiThread { performBargeIn() }
                            break
                        }
                    }
                } catch (_: Exception) {
                    try { Thread.sleep(300) } catch (_: Exception) { return@Thread }
                } finally {
                    try { rec?.stop() } catch (_: Exception) { }
                    try { aec?.release() } catch (_: Exception) { }
                    try { ns?.release() } catch (_: Exception) { }
                    try { rec?.release() } catch (_: Exception) { }
                }
            }
            bargeRun = false
        }, "Jarvis-BargeIn").also { it.isDaemon = true; it.start() }
    }

    private fun stopBargeInMonitor() { bargeRun = false }

    private fun performBargeIn() {
        if (!liveModeActive || isFinishing) return
        bargeEpoch++                       // invalidates any answer that is still being generated
        streamActive = false; streamBatch.setLength(0); streamOutstanding.set(0)
        aiPending = false
        try { if (::tts.isInitialized) tts.stop() } catch (_: Exception) { }
        setTtsPlaybackActive(false)
        cancelTtsPlaybackWatchdog()
        setOrbAudioLevel(0f)
        setJarvisMode(JarvisOrbView.Mode.LISTENING)
        if (::liveStatus.isInitialized) liveStatus.text = "می‌شنوم…"
        androidRecognitionActive = false
        destroySpeechRecognizer()
        interruptionCommandHandled = false
        startAndroidSpeechRecognition()    // bypass beginListening's "JARVIS is speaking" guard on purpose
        // keep the monitor alive for the next turn
        bargeRun = false
        liveRestartHandler.postDelayed({ startBargeInMonitor() }, 300L)
    }

    private fun toggleLiveMode() {
        if (liveModeActive) {
            stopLiveMode()
            return
        }
        liveModeActive = true
        setLiveAudioCommunicationMode(true)
        applyTtsAudioRoute()
        startBargeInMonitor()
        setContentView(liveRoot)
        liveStatus.text = "گفتگوی زنده فعال شد؛ حذف پژواک صدا فعال است…"
        if (::liveTranscriptView.isInitialized) liveTranscriptView.text = "متن گفتار تو هنگام صحبت اینجا نمایش داده می‌شود…"
        setJarvisMode(JarvisOrbView.Mode.LISTENING)
        beginListening()
    }

    private fun stopLiveMode() {
        liveModeActive = false
        stopBargeInMonitor()
        setLiveAudioCommunicationMode(false)
        applyTtsAudioRoute()
        cancelLiveRestart()
        if (androidRecognitionActive) {
            androidRecognitionActive = false
            destroySpeechRecognizer()
        }
        setJarvisMode(JarvisOrbView.Mode.IDLE)
        if (::liveStatus.isInitialized) liveStatus.text = "گفتگوی زنده متوقف شد"
        if (::homeRoot.isInitialized) setContentView(homeRoot)
    }

    private fun cancelLiveRestart() {
        liveRestartRunnable?.let { liveRestartHandler.removeCallbacks(it) }
        liveRestartRunnable = null
    }

    // Echo guard: the flag AND the end-timestamp are shared with WakeWordService so audio recorded
    // during (or just after) JARVIS speech is never treated as a user command.
    private fun setTtsPlaybackActive(active: Boolean) {
        val e = prefs.edit().putBoolean("tts_playback_active", active)
        if (!active) e.putLong("tts_last_end_ms", System.currentTimeMillis())
        else e.putLong("tts_last_start_ms", System.currentTimeMillis())
        e.apply()
    }
    private fun isWithinTtsEchoTail(): Boolean =
        prefs.getBoolean("echo_guard_enabled", true) && System.currentTimeMillis() - prefs.getLong("tts_last_end_ms", 0L) < (if (liveModeActive) 350L else 900L)

    private fun looksLikeOwnSpeech(heard: String): Boolean {
        fun norm(t: String) = t.lowercase().replace("ي","ی").replace("ك","ک")
            .filter { it.isLetterOrDigit() }
        if (!prefs.getBoolean("echo_guard_enabled", true)) return false
        val a = norm(heard); val b = norm(lastSpeechText)
        if (a.length < 6 || b.length < 6) return false
        return b.contains(a) || a.contains(b) ||
            (a.length >= 10 && a.windowed(8, 4).count { b.contains(it) } * 2 >= a.windowed(8, 4).size)
    }

    private fun scheduleLiveRestart() {
        if (!liveModeActive || !activityVisible || isFinishing ||
            (::tts.isInitialized && tts.isSpeaking) || prefs.getBoolean("tts_playback_active", false)) return
        cancelLiveRestart()
        liveRestartRunnable = Runnable {
            if (liveModeActive && activityVisible && !isFinishing && !androidRecognitionActive && !voiceCaptureActive.get() &&
                (!::tts.isInitialized || !tts.isSpeaking) && !prefs.getBoolean("tts_playback_active", false)) {
                beginListening()
            }
        }
        liveRestartHandler.postDelayed(liveRestartRunnable!!, if (liveModeActive) 250L else 900L)
    }

    private fun beginListening() {
        // Never feed JARVIS speaker output back into its own recognizer.
        if ((::tts.isInitialized && tts.isSpeaking) || prefs.getBoolean("tts_playback_active", false)) return
        if (isWithinTtsEchoTail()) { liveRestartHandler.postDelayed({ if (!isFinishing) beginListening() }, 400L); return }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), requestMic)
            return
        }
        if (androidRecognitionActive || voiceCaptureActive.get()) {
            status.text = "در حال شنیدن یا تبدیل گفتار هستم؛ کمی صبر کن…"
            return
        }
        // Use the phone's online Persian speech recognition provider; do not silently
        // downgrade the user's speech to the less accurate offline Whisper engine.
        if (SpeechRecognizer.isRecognitionAvailable(this)) startAndroidSpeechRecognition()
        else startWhisperFallback()
    }

    private fun startAndroidSpeechRecognition() {
        try {
            speechRecognizer?.destroy()
            // Respect the active Android online recognition provider selected on the phone.
            // Do not force Xiaomi's vendor-specific recognition service.
            val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer = recognizer
            androidRecognitionActive = true
            interruptionCommandHandled = false
            setJarvisMode(JarvisOrbView.Mode.LISTENING)
            status.text = "در حال گوش‌دادن؛ فارسی صحبت کن…"
            if (::liveTranscriptView.isInitialized && liveModeActive) liveTranscriptView.text = "گوش می‌دهم… شروع به صحبت کن."
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    runOnUiThread { if (androidRecognitionActive) status.text = "JARVIS گوش می‌دهد؛ صحبت کن…" }
                }
                override fun onBeginningOfSpeech() {
                    runOnUiThread { if (androidRecognitionActive) status.text = "صدایت دریافت شد…" }
                }
                override fun onRmsChanged(rmsdB: Float) {
                    val level = ((rmsdB + 2f) / 14f).coerceIn(0f, 1f)
                    runOnUiThread { if (androidRecognitionActive && ::orbView.isInitialized) setOrbAudioLevel(level) }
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
                        destroySpeechRecognizer()
                        if (error == SpeechRecognizer.ERROR_AUDIO ||
                            error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                            reply(speechRecognitionErrorMessage(error))
                        } else {
                            status.text = "تشخیص آنلاین ناموفق بود؛ دارم موتور گفتار آفلاین را امتحان می‌کنم…"
                            startWhisperFallback()
                        }
                    }
                }
                override fun onResults(results: Bundle?) {
                    runOnUiThread {
                        if (!androidRecognitionActive || isFinishing || interruptionCommandHandled) return@runOnUiThread
                        cancelAndroidRecognitionTimeout()
                        val alternatives = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val confidence = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                        val bestIndex = if (confidence != null && confidence.size == alternatives.size)
                            confidence.indices.maxByOrNull { confidence[it] } ?: 0 else 0
                        val bestConfidence = confidence?.getOrNull(bestIndex) ?: -1f
                        val text = alternatives.getOrNull(bestIndex)?.trim().orEmpty()
                        if (liveModeActive && ::liveTranscriptView.isInitialized && text.isNotBlank()) {
                            liveTranscriptView.text = "شما: $text"
                        }
                        androidRecognitionActive = false
                        destroySpeechRecognizer()
                        if (bestConfidence in 0f..0.34f) {
                            status.text = "متن آنلاین نامطمئن بود؛ دارم گفتار را آفلاین بررسی می‌کنم…"
                            startWhisperFallback()
                            return@runOnUiThread
                        }
                        if (text.length >= 2 && looksLikeOwnSpeech(text) &&
                            System.currentTimeMillis() - prefs.getLong("tts_last_end_ms", 0L) < 6000L) {
                            // Recognizer picked up JARVIS's own voice: discard and keep listening.
                            status.text = "صدای خود JARVIS نادیده گرفته شد."
                            if (liveModeActive) scheduleLiveRestart()
                            return@runOnUiThread
                        }
                        if (text.length >= 2) {
                            if (::orbView.isInitialized) setOrbAudioLevel(0f)
                            addLog("شما", text)
                            addConversationMessage("user", text)
                            handleCommand(text)
                        } else {
                            status.text = "متن آنلاین دریافت نشد؛ دارم گفتار را آفلاین بررسی می‌کنم…"
                            startWhisperFallback()
                        }
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                    if (partial.isNotBlank()) {
                        runOnUiThread {
                            if (!androidRecognitionActive || isFinishing) return@runOnUiThread
                            status.text = "در حال شنیدن: $partial"
                            if (liveModeActive && ::liveTranscriptView.isInitialized) {
                                liveTranscriptView.text = "شما: $partial"
                            }
                        }
                    }
                    if (liveModeActive && ::tts.isInitialized && tts.isSpeaking && !interruptionCommandHandled &&
                        isLikelyUserInterruption(partial) && !looksLikeOwnSpeech(partial)) {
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
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                // Shorten the recognizer's end-of-utterance wait in Live mode so replies start sooner.
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 250L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 550L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 850L)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            }
            recognizer.startListening(intent)
            cancelAndroidRecognitionTimeout()
            recognitionTimeoutRunnable = Runnable {
                if (androidRecognitionActive && !isFinishing) {
                    androidRecognitionActive = false
                    destroySpeechRecognizer()
                    status.text = "سرویس آنلاین پاسخ نداد؛ تلاش با موتور گفتار آفلاین…"
                    startWhisperFallback()
                }
            }
            recognitionTimeoutHandler.postDelayed(recognitionTimeoutRunnable!!, 25000L)
        } catch (e: Exception) {
            cancelAndroidRecognitionTimeout()
            androidRecognitionActive = false
            destroySpeechRecognizer()
            status.text = "راه‌اندازی تشخیص آنلاین ناموفق بود؛ تلاش آفلاین…"
            startWhisperFallback()
        }
    }

    private fun speechRecognitionErrorMessage(error: Int): String {
        return when (error) {
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ارتباط اینترنت با سرویس تشخیص گفتار برقرار نشد."
            SpeechRecognizer.ERROR_NO_MATCH -> "گفتارت به متن قابل‌اعتماد تبدیل نشد؛ جمله را کامل‌تر بگو."
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "صدایی دریافت نشد؛ دوباره صحبت کن."
            SpeechRecognizer.ERROR_AUDIO -> "میکروفون یا ورودی صدا دچار خطا شد."
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "مجوز میکروفون داده نشده است."
            SpeechRecognizer.ERROR_SERVER -> "سرور تشخیص گفتار پاسخ نامعتبر داد."
            else -> "سرویس تشخیص گفتار خطا داد (کد $error)."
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
        if (::orbView.isInitialized) setOrbAudioLevel(0f)
    }

    private fun startWhisperFallback() {
        if ((::tts.isInitialized && tts.isSpeaking) || prefs.getBoolean("tts_playback_active", false)) return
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
        status.text = "JARVIS گوش می‌دهد؛ واضح و نزدیک صحبت کن."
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
                    while (elapsedMs < 12000 && (!started || silenceMs < 720)) {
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
                        runOnUiThread { if (::orbView.isInitialized) setOrbAudioLevel(level) }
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
                            setOrbAudioLevel(0f)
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
                        if (::orbView.isInitialized) {
                            setOrbAudioLevel(0f)
                            if (!::tts.isInitialized || !tts.isSpeaking) {
                                setJarvisMode(JarvisOrbView.Mode.IDLE)
                            }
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
        .replace("۰", "0").replace("۱", "1").replace("۲", "2").replace("۳", "3").replace("۴", "4").replace("۵", "5").replace("۶", "6").replace("۷", "7").replace("۸", "8").replace("۹", "9")
        .replace("٠", "0").replace("١", "1").replace("٢", "2").replace("٣", "3").replace("٤", "4").replace("٥", "5").replace("٦", "6").replace("٧", "7").replace("٨", "8").replace("٩", "9")
        .replace("جارويس", "جارویس").replace("جاریس", "جارویس").replace("جارویث", "جارویس")
        .replace("اینستا گرام", "اینستاگرام").replace("واتس اپ", "واتساپ")
        .replace("اهنگ", "آهنگ").replace("هوا شناسی", "هواشناسی")
        .replace(Regex("[\\u064B-\\u065F\\u0670]"), "")
        .replace(Regex("[،؛؟.!؟,:;]+"), " ")
        .replace(Regex("[\\t\\r\\n ]+"), " ").trim()
        .let { fixCommonSpeechErrors(it) }

    // Common speech-to-text / typing mistakes in Persian commands, mapped to canonical forms.
    private fun fixCommonSpeechErrors(t: String): String {
        if (!prefs.getBoolean("speech_correction_enabled", true)) return t
        var x = " $t "
        val map = listOf(
            Regex("\\s(جارو[سز]|چارویس|جارویز|جاریز|جاروی[سش]|ژارویس|جارویش|جارویسس|جارویس)\\s") to " جارویس ",
            Regex("\\sجی ?پی ?تی\\s") to " چت جی پی تی ",
            Regex("\\s(وای ?فای|وایفای|وای فی|وایفی|wi ?fi)\\s") to " وای فای ",
            Regex("\\s(بلو ?تو[ثسز]|بلوتوس|بلو توس|bluetooth)\\s") to " بلوتوث ",
            Regex("\\s(تلگرم|تلگراام|تلگرام)\\s") to " تلگرام ",
            Regex("\\s(واتس ?اپ|واتس ?آپ|واتساپ|whatsapp)\\s") to " واتساپ ",
            Regex("\\s(اینستا ?گرام|اینستا|instagram)\\s") to " اینستاگرام ",
            Regex("\\s(کروم|chrome|کرم)\\s") to " کروم ",
            Regex("\\s(زنگ ?بزن|تماس ?بگیر|شماره ?بگیر|تلفن ?بزن|تلفن ?کن)\\s") to " زنگ بزن ",
            Regex("\\s(باز ?کن|بازکن|اجرا ?کن|باز بکن|باز کنید)\\s") to " باز کن ",
            Regex("\\s(خاموش ?کن|خاموش بکن|قطع ?کن)\\s(?=وای|بلو|چراغ|فلش)") to " خاموش کن ",
            Regex("\\s(روشن ?کن|روشن بکن)\\s") to " روشن کن ",
            Regex("\\s(اس ?ام ?اس|اس ام اس|اسمس|sms|پیامک)\\s") to " پیامک ",
            Regex("\\s(هوا ?شناسی|وضع هوا|آب ?و ?هوا|اب و هوا)\\s") to " هوا ",
            Regex("\\s(سپس|بعدش|بعد ?از ?(اون|آن|ان)|بعد ?ش|و بعدش|آنگاه|انگاه|بعد اون)\\s") to " بعد ",
            Regex("\\s(خیلی|لطفا|لطفاً|ممنون|خواهشا|خواهشاً|یه ?لحظه)\\s") to " ",
            Regex("\\s(می ?خوام|میخوام|می ?خواهم|میخواهم|بتونی|می ?تونی|میتونی) ") to " ",
        )
        for ((re, rep) in map) x = re.replace(x, rep)
        return x.replace(Regex("\\s+"), " ").trim()
    }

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

    // ---------- Multi-step command queue (no artificial step limit) ----------
    private val stepQueue = java.util.ArrayDeque<String>()
    private var stepTotal = 0
    private var stepDone = 0
    @Volatile private var stepQueueRunning = false
    @Volatile private var stepQueuePaused = false
    private var stepDispatching = false
    private val stepHandler = Handler(Looper.getMainLooper())
    private val stepConnectors = Regex("\\s*(?:،|,|؛|;)?\\s*(?:و\\s+)?(?:بعد(?:ش)?|سپس|آنگاه|بعد از آن|بعد از اون|و بعد|پس از آن|پس از اون)\\s+")

    private fun splitIntoSteps(raw: String): List<String> {
        val text = raw.trim()
        // Never split inside a message body: everything after "بنویس/متن" belongs to the SMS text.
        val protectFrom = listOf("بنویس", "متن پیام", "با متن").map { text.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: text.length
        val head = text.substring(0, protectFrom)
        val tail = text.substring(protectFrom)
        val parts = stepConnectors.split(normalizeKeepCase(head)).map { it.trim() }.filter { it.length >= 2 }.toMutableList()
        if (parts.isEmpty()) return listOf(text)
        parts[parts.lastIndex] = (parts.last() + " " + tail).trim()
        return parts
    }
    private fun normalizeKeepCase(t: String) = t.replace("ي", "ی").replace("ك", "ک")

    private fun tryStartStepQueue(raw: String): Boolean {
        if (stepDispatching || !prefs.getBoolean("multi_step_enabled", true)) return false
        val q = normalize(raw)
        when {
            q.contains("توقف مراحل") || q.contains("لغو مراحل") || q.contains("لغو صف") || q == "بی خیال" -> {
                stepQueue.clear(); stepQueueRunning = false; stepQueuePaused = false
                stepHandler.removeCallbacksAndMessages(null)
                reply("اجرای مراحل متوقف و صف پاک شد."); return true
            }
            q.contains("مکث مراحل") || q.contains("مکث صف") -> { stepQueuePaused = true; reply("اجرای مراحل مکث شد؛ برای ادامه بگو ادامه مراحل."); return true }
            q.contains("ادامه مراحل") || q.contains("ادامه صف") -> {
                stepQueuePaused = false
                if (stepQueue.isNotEmpty() && !stepQueueRunning) { stepQueueRunning = true; runNextStep() }
                else reply("مرحله‌ای برای ادامه وجود ندارد.")
                return true
            }
        }
        val steps = splitIntoSteps(raw)
        if (steps.size < 2) return false
        if (stepQueueRunning) { steps.forEach { stepQueue.add(it) }; stepTotal += steps.size
            addLog("JARVIS", "${steps.size} مرحله به صف اضافه شد."); return true }
        stepQueue.clear(); steps.forEach { stepQueue.add(it) }
        stepTotal = steps.size; stepDone = 0; stepQueueRunning = true; stepQueuePaused = false
        addLog("JARVIS", "فرمان به ${steps.size} مرحله تقسیم شد:\n" + steps.mapIndexed { i, st -> "${i + 1}. $st" }.joinToString("\n"))
        runNextStep()
        return true
    }

    private fun isAssistantBusy(): Boolean =
        (::tts.isInitialized && tts.isSpeaking) || prefs.getBoolean("tts_playback_active", false) ||
        androidRecognitionActive || voiceCaptureActive.get()

    private fun runNextStep(waitedMs: Long = 0L) {
        if (!stepQueueRunning) return
        if (stepQueuePaused) { stepHandler.postDelayed({ runNextStep(0L) }, 700L); return }
        if (isAssistantBusy() && waitedMs < 15000L) { stepHandler.postDelayed({ runNextStep(waitedMs + 400L) }, 400L); return }
        val step = stepQueue.pollFirst()
        if (step == null) {
            stepQueueRunning = false
            addLog("JARVIS", "همه ${stepTotal} مرحله اجرا شد.")
            return
        }
        stepDone++
        addLog("JARVIS", "مرحله $stepDone از $stepTotal: $step")
        try {
            stepDispatching = true
            handleCommand(step)
        } catch (e: Exception) {
            addLog("JARVIS", "مرحله $stepDone با خطا روبه‌رو شد (${e.message ?: "نامشخص"}) و به مرحله بعد می‌روم.")
        } finally { stepDispatching = false }
        // Give the step time to start (dialogs/intents/TTS), then continue with the next one.
        stepHandler.postDelayed({ runNextStep(0L) }, 1800L)
    }

    private fun handleCommand(raw: String) {
        val q = normalize(raw).trim()
        if (q.matches(Regex("^(سلام( خوبی| چطوری| حالت چطوره)?|خوبی|چطوری|صبح بخیر|عصر بخیر|شب بخیر|درود)$"))) {
            reply("سلام! ممنون، خوبم. تو چطوری؟")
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
        // Evaluate compound weather-to-SMS commands before the generic weather handler,
        // otherwise the weather lookup consumes the request and the SMS action never runs.
        if (handleConditionalWeatherSms(raw)) return
        if (tryStartStepQueue(raw)) return
        if (handleDirectWeatherQuery(raw)) return
        if (handleBackgroundWebSearch(raw)) return
        val callRequest = parseCallRequest(raw)
        if (callRequest != null) { beginCallFlow(callRequest); return }
        val smsRequest = parseSmsRequest(raw)
        if (smsRequest != null) { beginSmsFlow(smsRequest.first, smsRequest.second); return }
        if (q.contains("پیام بده") || q.contains("پیامک بده") || q.contains("اس ام اس بده")) {
            reply("برای پیام‌دادن بگو: به نام مخاطب پیام بده، بنویس متن پیام"); return
        }
        if (q.contains("دسترسی") && (q.contains("همه فایل") || q.contains("تمام فایل"))) {
            requestAllFilesAccess()
            return
        }
        if (isMusicControlRequest(q)) {
            if (!prefs.getBoolean("music_playback_enabled", true)) {
                reply("پخش و کنترل موسیقی خاموش است؛ آن را از تنظیمات روشن کن.")
                return
            }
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
            if (!prefs.getBoolean("music_playback_enabled", true)) {
                reply("پخش موسیقی خاموش است؛ آن را از تنظیمات روشن کن.")
                return
            }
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


    private fun handleDirectWeatherQuery(raw: String): Boolean {
        val q = normalize(raw).replace(Regex("\\s+"), " ").trim()
        if (!listOf("هواشناسی", "آب و هوا", "اب و هوا", "وضعیت هوا").any { q.contains(it) }) return false
        if (!prefs.getBoolean("weather_lookup_enabled", true)) {
            reply("جست‌وجوی هواشناسی خاموش است؛ آن را از تنظیمات روشن کن.")
            return true
        }
        val city = Regex("""(?:برای|در)\s+(.+?)(?:\s+(?:رو|را))?(?:\s+(?:چک|بررسی|ببین))?$""").find(q)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() } ?: prefs.getString("weather_city", "").orEmpty().trim()
        if (city.isBlank()) { reply("نام شهر را بگو؛ مثلاً: هواشناسی ورای را چک کن."); return true }
        reply("در حال بررسی آب‌وهوای $city…")
        automationExecutor.execute {
            try {
                val lookupCity = if (normalize(city).contains("ورای")) "Varavi" else city
                val encoded = java.net.URLEncoder.encode(lookupCity, "UTF-8")
                val geo = fetchJson("https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=5&language=fa&format=json")
                val results = geo.optJSONArray("results") ?: throw IllegalStateException("شهر پیدا نشد")
                val place = (0 until results.length()).mapNotNull { results.optJSONObject(it) }.firstOrNull { normalize(it.optString("name")).contains(normalize(city)) } ?: results.optJSONObject(0) ?: throw IllegalStateException("شهر پیدا نشد")
                val lat = place.optDouble("latitude", Double.NaN); val lon = place.optDouble("longitude", Double.NaN)
                if (!lat.isFinite() || !lon.isFinite()) throw IllegalStateException("مختصات شهر نامعتبر است")
                val forecast = fetchJson("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,precipitation_sum&forecast_days=2&timezone=auto")
                val daily = forecast.optJSONObject("daily") ?: throw IllegalStateException("پیش‌بینی موجود نیست")
                val i = if (q.contains("فردا")) 1 else 0
                val low = daily.optJSONArray("temperature_2m_min")?.optDouble(i, Double.NaN) ?: Double.NaN
                val high = daily.optJSONArray("temperature_2m_max")?.optDouble(i, Double.NaN) ?: Double.NaN
                val chance = daily.optJSONArray("precipitation_probability_max")?.optInt(i, 0) ?: 0
                val amount = daily.optJSONArray("precipitation_sum")?.optDouble(i, 0.0) ?: 0.0
                val code = daily.optJSONArray("weather_code")?.optInt(i, -1) ?: -1
                val condition = when (code) { 0 -> "صاف"; 1,2 -> "کمی ابری"; 3 -> "ابری"; 45,48 -> "مه‌آلود"; 51,53,55,56,57 -> "نم‌نم باران"; 61,63,65,66,67,80,81,82 -> "بارانی"; 71,73,75,77,85,86 -> "برفی"; 95,96,99 -> "احتمال رعدوبرق"; else -> "متغیر" }
                val name = place.optString("name", city)
                val result = "$name، ${if (i == 1) "فردا" else "امروز"}: $condition؛ دما ${if (low.isFinite()) low.toInt() else "—"} تا ${if (high.isFinite()) high.toInt() else "—"} درجه، احتمال بارش $chance٪، مقدار بارش $amount میلی‌متر."
                runOnUiThread { reply(result) }
            } catch (e: Exception) { runOnUiThread { reply("هواشناسی $city دریافت نشد؛ ${e.message ?: "خطای ارتباط"}") } }
        }
        return true
    }

    private fun handleBackgroundWebSearch(raw: String): Boolean {
        val q = normalize(raw).replace(Regex("\\s+"), " ").trim()
        val intent = q.contains("گوگل") || q.contains("سرچ کن") || q.contains("جستجو کن") || q.contains("جست‌وجو کن") || q.startsWith("بگرد دنبال")
        if (!intent) return false
        if (!prefs.getBoolean("web_search_enabled", true)) {
            reply("جست‌وجوی وب خاموش است؛ آن را از تنظیمات روشن کن.")
            return true
        }
        val query = q.replace(Regex("""^(?:لطفا|لطفاً)?\s*(?:برو\s+)?(?:(?:تو|در|به)\s+)?گوگل\s*"""), "")
            .replace(Regex("""^(?:لطفا|لطفاً)?\s*(?:جستجو|جست‌وجو|سرچ)\s*(?:کن|بکن)?\s*"""), "")
            .replace(Regex("""\s+(?:جستجو|جست‌وجو|سرچ)\s*(?:کن|بکن)?$"""), "")
            .replace(Regex("""\s+(?:در|تو)\s+گوگل$"""), "").trim()
        if (query.isBlank()) { reply("موضوع جست‌وجو را هم بگو."); return true }
        reply("در حال جست‌وجوی «$query»؛ نتیجه را همین‌جا می‌نویسم.")
        automationExecutor.execute {
            try {
                val encoded = java.net.URLEncoder.encode(query, "UTF-8")
                val connection = (java.net.URL("https://html.duckduckgo.com/html/?q=$encoded").openConnection() as java.net.HttpURLConnection).apply { connectTimeout = 5000; readTimeout = 9000; setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/130 Mobile Safari/537.36") }
                val html = try { connection.inputStream.bufferedReader().use { it.readText() } } finally { connection.disconnect() }
                val results = Regex("""(?is)<a[^>]*class="result__a"[^>]*href="([^"]+)"[^>]*>(.*?)</a>""").findAll(html).take(5).map { m ->
                    val url = decodeHtml(m.groupValues[1]); val title = decodeHtml(m.groupValues[2].replace(Regex("<[^>]+>"), "")).trim()
                    val tail = html.substring(m.range.last + 1, (m.range.last + 1800).coerceAtMost(html.length))
                    val snippet = Regex("""(?is)<a[^>]*class="result__snippet"[^>]*>(.*?)</a>""").find(tail)?.groupValues?.get(1)?.replace(Regex("<[^>]+>"), "")?.let { decodeHtml(it).trim() }.orEmpty()
                    if (title.isBlank()) null else "• $title${if (snippet.isNotBlank()) "\\n$snippet" else ""}\\n$url"
                }.filterNotNull().toList()
                val answer = if (results.isEmpty()) "نتیجه قابل‌نمایشی پیدا نشد؛ عبارت دقیق‌تری امتحان کن." else "نتایج جست‌وجوی «$query»:\\n\\n" + results.joinToString("\\n\\n")
                runOnUiThread { reply(answer) }
            } catch (e: Exception) { runOnUiThread { reply("جست‌وجوی وب ناموفق بود؛ ${e.message ?: "خطای ارتباط"}") } }
        }
        return true
    }

    private fun fetchJson(address: String): JSONObject {
        val connection = (java.net.URL(address).openConnection() as java.net.HttpURLConnection).apply { connectTimeout = 5000; readTimeout = 9000; setRequestProperty("Accept", "application/json") }
        return try { val code = connection.responseCode; val stream = if (code in 200..299) connection.inputStream else connection.errorStream; val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty(); if (code !in 200..299) throw IllegalStateException("HTTP $code"); JSONObject(body) } finally { connection.disconnect() }
    }

    private fun decodeHtml(value: String): String = value.replace("&amp;", "&").replace("&quot;", "\"").replace("&#x27;", "'").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").replace(Regex("&#(\\d+);")) { m -> m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: "" }
    // SMS sending is available only when the user explicitly enables the feature and grants Android permission.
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

    private fun refreshAutoSmsToggle() {
        val control = autoSmsToggleButton ?: return
        val active = prefs.getBoolean("auto_sms_enabled", false) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
        refreshFeatureToggle(control, "ارسال خودکار پیامک", active)
    }

    private fun refreshFeatureToggle(control: Button?, label: String, active: Boolean) {
        if (control == null) return
        control.text = "$label   •   " + if (active) "ON" else "OFF"
        control.background = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
            if (active) intArrayOf(Color.rgb(18, 125, 74), Color.rgb(20, 92, 63))
            else intArrayOf(Color.rgb(164, 43, 53), Color.rgb(111, 32, 49))
        ).apply {
            cornerRadius = dp(13).toFloat()
            setStroke(dp(1), if (active) Color.rgb(75, 210, 135) else Color.rgb(235, 105, 115))
        }
    }

    private fun toggleAutoReply() {
        if (prefs.getBoolean("auto_reply_enabled", false)) {
            prefs.edit().putBoolean("auto_reply_enabled", false).apply()
            reply("پاسخ خودکار پیامک دریافتی خاموش شد.")
            return
        }
        if (!prefs.getBoolean("auto_sms_enabled", false)) {
            reply("ابتدا ارسال خودکار پیامک را روشن کن.")
            return
        }
        val required = arrayOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.SEND_SMS)
        val missing = required.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            prefs.edit().putBoolean("auto_reply_enabled", true).apply()
            reply(if (agentCore.isOnlineConfigured()) "پاسخ خودکار پیامک روشن شد." else "پاسخ خودکار روشن شد؛ برای ساخت پاسخ هوشمند، اتصال هوش آنلاین را هم تنظیم کن.")
        } else ActivityCompat.requestPermissions(this, missing.toTypedArray(), requestAutoReplyPermissions)
    }

    private fun toggleDirectCall() {
        if (prefs.getBoolean("call_direct_enabled", false)) {
            prefs.edit().putBoolean("call_direct_enabled", false).apply()
            reply("تماس مستقیم خاموش شد.")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED) {
            prefs.edit().putBoolean("call_direct_enabled", true).apply()
            reply("تماس مستقیم روشن شد.")
        } else ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CALL_PHONE), requestCallPermission)
    }

    private fun toggleOnlineAi() {
        val enabled = !prefs.getBoolean("online_ai_enabled", true)
        prefs.edit().putBoolean("online_ai_enabled", enabled).apply()
        reply(if (enabled) "هوش آنلاین فعال شد." else "هوش آنلاین خاموش شد؛ در صورت آماده‌بودن مدل محلی از آن استفاده می‌کنم.")
    }

    private fun toggleWeatherLookup() {
        val enabled = !prefs.getBoolean("weather_lookup_enabled", true)
        prefs.edit().putBoolean("weather_lookup_enabled", enabled).apply()
        reply(if (enabled) "جست‌وجوی هواشناسی فعال شد." else "جست‌وجوی هواشناسی خاموش شد.")
    }

    private fun toggleWebSearch() {
        val enabled = !prefs.getBoolean("web_search_enabled", true)
        prefs.edit().putBoolean("web_search_enabled", enabled).apply()
        reply(if (enabled) "جست‌وجوی وب فعال شد." else "جست‌وجوی وب خاموش شد.")
    }

    private fun toggleMusicPlayback() {
        val enabled = !prefs.getBoolean("music_playback_enabled", true)
        prefs.edit().putBoolean("music_playback_enabled", enabled).apply()
        if (!enabled) sendMusicControl(MusicPlaybackService.ACTION_STOP)
        reply(if (enabled) "پخش موسیقی فعال شد." else "پخش موسیقی خاموش شد و در صورت اجرا متوقف شد.")
    }

    private fun toggleGitHubIntegration() {
        val enabled = !prefs.getBoolean("github_integration_enabled", true)
        prefs.edit().putBoolean("github_integration_enabled", enabled).apply()
        reply(if (enabled) "اتصال GitHub فعال شد." else "اتصال GitHub خاموش شد؛ توکن ذخیره‌شده حذف نمی‌شود.")
    }

    private fun toggleConditionalCommands() {
        val enabled = !prefs.getBoolean("conditional_commands_enabled", false)
        prefs.edit().putBoolean("conditional_commands_enabled", enabled).apply()
        reply(if (enabled) "فرمان‌های شرطی روشن شد. شهر هواشناسی را در تنظیمات مشخص کن." else "فرمان‌های شرطی خاموش شد.")
    }

    private fun toggleAutoSms() {
        val enabled = prefs.getBoolean("auto_sms_enabled", false)
        if (enabled) {
            prefs.edit().putBoolean("auto_sms_enabled", false).putBoolean("auto_reply_enabled", false).apply()
            refreshFeatureToggle(autoReplyToggleButton, "پاسخ خودکار پیامک دریافتی", false)
            reply("ارسال خودکار پیامک و پاسخ خودکار خاموش شد.")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED) {
            prefs.edit().putBoolean("auto_sms_enabled", true).apply()
            reply("ارسال خودکار پیامک روشن شد.")
            return
        }
        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.SEND_SMS), requestSmsSendPermission)
    }

    private fun showWeatherCitySettings() {
        val field = EditText(this).apply {
            setText(prefs.getString("weather_city", "").orEmpty())
            hint = "مثلاً ورای یا لامرد"
            setSingleLine(true)
        }
        AlertDialog.Builder(this).setTitle("شهر پیش‌بینی هوا")
            .setMessage("نام شهر را وارد کن تا فرمان‌های شرطی، پیش‌بینی فردا را از سرویس Open-Meteo بررسی کنند.")
            .setView(field)
            .setPositiveButton("ذخیره") { _, _ ->
                val city = field.text.toString().trim()
                if (city.length >= 2) {
                    prefs.edit().putString("weather_city", city).apply()
                    reply("شهر هواشناسی روی $city تنظیم شد.")
                } else reply("نام شهر معتبر نیست.")
            }.setNegativeButton("لغو", null).show()
    }

    private fun showCallCapabilityInfo() {
        AlertDialog.Builder(this).setTitle("محدودیت تماس در اندروید")
            .setMessage("JARVIS می‌تواند با مجوز تو شماره مخاطب را پیدا کند و تماس را آغاز کند. اندروید ۱۵ به برنامه‌های عادی اجازه تزریق مطمئن صدای TTS به مسیر مکالمه تلفنی یا شنیدن آزادانه صدای طرف مقابل را نمی‌دهد؛ بنابراین گفت‌وگوی دوطرفه خودکار تضمین‌پذیر نیست.")
            .setPositiveButton("متوجه شدم", null).show()
    }

    private fun parseCallRequest(raw: String): String? {
        val q = normalize(raw).replace(Regex("\\s+"), " ").trim()
        val match = Regex("""(?:به|با)\s+(.+?)\s+(?:زنگ\s*بزن|تماس\s*بگیر|تلفن\s*بزن)""").find(q) ?: return null
        return match.groupValues[1].trim().takeIf { it.isNotBlank() }
    }

    private fun beginCallFlow(recipient: String) {
        if (!prefs.getBoolean("call_direct_enabled", false)) {
            reply("تماس مستقیم خاموش است؛ ابتدا آن را در تنظیمات روشن کن.")
            return
        }
        pendingCallRecipient = recipient
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_CONTACTS), requestCallContacts)
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CALL_PHONE), requestCallPermission)
            return
        }
        performContactCall(recipient)
    }

    private fun performContactCall(recipient: String) {
        if (recipient.isBlank()) return
        data class Match(val name: String, val number: String, val score: Int)
        val target = normalize(recipient).replace(Regex("\\s+"), "")
        val matches = mutableListOf<Match>()
        try {
            val projection = arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER)
            contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, projection, null, null, null)?.use { cursor ->
                val nameCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numberCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol).orEmpty()
                    val number = cursor.getString(numberCol).orEmpty()
                    val normalized = normalize(name).replace(Regex("\\s+"), "")
                    val score = when { normalized == target -> 100; normalized.startsWith(target) || target.startsWith(normalized) -> 80; normalized.contains(target) -> 60; else -> 0 }
                    if (score > 0 && number.isNotBlank()) matches.add(Match(name, number, score))
                }
            }
        } catch (e: Exception) { reply("خواندن مخاطب ممکن نشد: ${e.message ?: "خطای دسترسی"}"); return }
        val best = matches.sortedByDescending { it.score }.distinctBy { it.number }
        if (best.isEmpty()) { reply("مخاطب «$recipient» پیدا نشد."); return }
        if (best.size > 1 && best[0].score == best[1].score) {
            AlertDialog.Builder(this).setTitle("کدام مخاطب؟")
                .setItems(best.take(8).map { "${it.name} • ${it.number}" }.toTypedArray()) { _, which -> placeDirectCall(best[which].number, best[which].name) }
                .setNegativeButton("لغو", null).show()
            return
        }
        placeDirectCall(best.first().number, best.first().name)
    }

    private fun placeDirectCall(number: String, name: String) {
        if (!prefs.getBoolean("call_direct_enabled", false) || ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            reply("قابلیت تماس یا مجوز تماس فعال نیست."); return
        }
        try {
            startActivity(Intent(Intent.ACTION_CALL, Uri.fromParts("tel", number, null)))
            reply("در حال تماس با $name. به‌دلیل محدودیت اندروید، متن دلخواه را باید خودت در تماس بگویی.")
        } catch (e: Exception) { reply("شروع تماس ممکن نشد: ${e.message ?: "خطای تماس"}") }
    }

    private fun handleConditionalWeatherSms(raw: String): Boolean {
        val q = normalize(raw).replace(Regex("\\s+"), " ").trim()
        val looksConditional = (q.contains("اگر") || q.contains("اگه")) && q.contains("فردا") &&
            (q.contains("بارون") || q.contains("باران") || q.contains("بارندگی")) && q.contains("پیام")
        if (!looksConditional) return false
        if (!prefs.getBoolean("weather_lookup_enabled", true)) { reply("جست‌وجوی هواشناسی خاموش است؛ فرمان شرطی اجرا نشد."); return true }
        if (!prefs.getBoolean("conditional_commands_enabled", false)) { reply("فرمان‌های شرطی خاموش است؛ آن را در تنظیمات روشن کن."); return true }
        if (!prefs.getBoolean("auto_sms_enabled", false)) { reply("برای اجرای این فرمان، ارسال خودکار پیامک باید روشن باشد."); return true }
        val cityFromCommand = Regex("""(?:هواشناسی|آب\s*و\s*هوا).*?(?:برای|در)\s+(.+?)\s+(?:رو|را)?\s*(?:چک|بررسی)""").find(q)?.groupValues?.get(1)?.trim()
        val city = cityFromCommand?.takeIf { it.isNotBlank() } ?: prefs.getString("weather_city", "").orEmpty().trim()
        if (city.isBlank()) { reply("ابتدا شهر پیش‌بینی هوا را در تنظیمات مشخص کن یا نام شهر را در فرمان بگو."); return true }
        val match = Regex("""(?:اگر|اگه).*?فردا.*?(?:بارون|باران|بارندگی).*?(?:به|برای)\s+(.+?)\s+(?:پیام\s*بده|پیامک\s*بده).*?(?:بنویس|متن(?:ش)?|بگو)\s*[:：،,-]*\s*(.+)$""").find(q)
        if (match == null) { reply("فرمان را کامل بگو؛ مثال: اگر فردا باران می‌آید به یعقوب پیام بده بنویس نمیام سر کار."); return true }
        val recipient = match.groupValues[1].trim()
        val body = match.groupValues[2].trim()
        status.text = "در حال بررسی پیش‌بینی فردا برای $city…"
        automationExecutor.execute {
            try {
                val encoded = java.net.URLEncoder.encode(city, "UTF-8")
                val geoUrl = java.net.URL("https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=1&language=fa&format=json")
                val geo = (geoUrl.openConnection() as java.net.HttpURLConnection).apply { connectTimeout = 5000; readTimeout = 8000 }.let { conn ->
                    try { conn.inputStream.bufferedReader().use { JSONObject(it.readText()) } } finally { conn.disconnect() }
                }
                val place = geo.optJSONArray("results")?.optJSONObject(0) ?: throw IllegalStateException("شهر در سرویس هواشناسی پیدا نشد.")
                val lat = place.optDouble("latitude", Double.NaN)
                val lon = place.optDouble("longitude", Double.NaN)
                if (!lat.isFinite() || !lon.isFinite()) throw IllegalStateException("مختصات شهر دریافت نشد.")
                val forecastUrl = java.net.URL("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&daily=precipitation_probability_max,precipitation_sum&forecast_days=2&timezone=auto")
                val forecast = (forecastUrl.openConnection() as java.net.HttpURLConnection).apply { connectTimeout = 5000; readTimeout = 8000 }.let { conn ->
                    try { conn.inputStream.bufferedReader().use { JSONObject(it.readText()) } } finally { conn.disconnect() }
                }
                val daily = forecast.optJSONObject("daily") ?: throw IllegalStateException("پیش‌بینی روزانه در دسترس نیست.")
                val probability = daily.optJSONArray("precipitation_probability_max")?.optInt(1, 0) ?: 0
                val amount = daily.optJSONArray("precipitation_sum")?.optDouble(1, 0.0) ?: 0.0
                val rain = probability >= 50 || amount >= 0.5
                runOnUiThread {
                    if (rain) {
                        reply("برای فردا در $city احتمال بارندگی $probability٪ و بارش پیش‌بینی‌شده ${amount} میلی‌متر است؛ پیام را ارسال می‌کنم.")
                        beginSmsFlow(recipient, body)
                    } else reply("برای فردا در $city بارندگی قابل‌توجهی پیش‌بینی نشده؛ پیامی ارسال نشد.")
                }
            } catch (e: Exception) {
                runOnUiThread { reply("بررسی شرط هواشناسی ناموفق بود؛ هیچ پیامی ارسال نشد. ${e.message ?: "خطای سرویس"}") }
            }
        }
        return true
    }

    private fun beginSmsFlow(recipient: String, body: String) {
        if (recipient.isBlank() || body.isBlank()) return
        if (!prefs.getBoolean("auto_sms_enabled", false)) {
            reply("ارسال خودکار پیامک خاموش است؛ آن را از تنظیمات روشن کن.")
            return
        }
        pendingSmsRecipient = recipient
        pendingSmsBody = body
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_CONTACTS), requestSmsContacts)
            reply("برای پیدا کردن مخاطب، اجازه دسترسی به مخاطبین را بده.")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.SEND_SMS), requestSmsSendPermission)
            reply("برای ارسال پیامک، مجوز ارسال پیامک لازم است.")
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
                .setItems(labels) { _, which -> sendSmsAutomatically(best[which].number, body, best[which].name) }
                .setNegativeButton("لغو", null).show()
            return
        }
        val chosen = best.first()
        sendSmsAutomatically(chosen.number, body, chosen.name)
    }

    private fun sendSmsAutomatically(number: String, body: String, contactName: String) {
        if (!prefs.getBoolean("auto_sms_enabled", false)) {
            reply("ارسال خودکار پیامک خاموش است؛ هیچ پیامی ارسال نشد.")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            reply("مجوز ارسال پیامک در دسترس نیست؛ هیچ پیامی ارسال نشد.")
            return
        }
        try {
            val manager = SmsManager.getDefault()
            val parts = manager.divideMessage(body)
            if (parts.size > 1) manager.sendMultipartTextMessage(number, null, parts, null, null)
            else manager.sendTextMessage(number, null, body, null, null)
            reply("درخواست ارسال پیامک به $contactName ثبت شد؛ تحویل نهایی به وضعیت شبکه و اپراتور بستگی دارد.")
        } catch (e: Exception) {
            reply("ارسال پیامک به $contactName ناموفق بود: " + (e.message ?: "خطای ارسال"))
        }
    }

    private fun extractAppLaunchTarget(command: String): String? {
        var q = command.trim()
            .replace(Regex("^(لطفا|لطفاً|خواهشا|خواهشاً|جارویس|jarvis)[،, ]+"), "")
            .replace(Regex("\\s+"), " ")
        val openVerbs = listOf("باز کن", "بازکن", "اجرا کن", "اجراکن", "راه اندازی کن", "راه‌اندازی کن", "راه بنداز", "بازش کن", "برو توی", "برو تو", "برو داخل", "برو به", "وارد شو به", "بیار بالا", "open", "launch", "start", "run")
        for (verb in openVerbs) {
            if (q.startsWith(verb + " ")) return q.removePrefix(verb).trim()
            if (q == verb) return ""
        }
        val endings = listOf(" را برام باز کن", " رو برام باز کن", " را باز کن", " رو باز کن",
            " را اجرا کن", " رو اجرا کن", " باز کن", " بازکن", " اجرا کن", " راه بنداز", " رو بازش کن", " را بازش کن",
            " رو بیار بالا", " را بیار بالا", " رو اجراش کن", " را اجراش کن")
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

    private fun levenshteinDistance(a: String, b: String): Int {
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var previous = IntArray(b.length + 1) { it }
        for (i in a.indices) {
            val current = IntArray(b.length + 1)
            current[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                current[j + 1] = minOf(current[j] + 1, previous[j + 1] + 1, previous[j] + cost)
            }
            previous = current
        }
        return previous[b.length]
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
            val compactTarget = target.replace(" ", "")
            val score = when {
                allNames.any { it == target } -> 100
                allNames.any { it.replace(" ", "") == compactTarget } -> 95
                allNames.any { it.startsWith(target) || target.startsWith(it) } -> 80
                allNames.any { it.contains(target) || target.contains(it) } -> 60
                else -> allNames.map { candidate ->
                    val left = candidate.replace(" ", "")
                    if (left.isBlank() || compactTarget.isBlank() || kotlin.math.abs(left.length - compactTarget.length) > 2) 0
                    else {
                        val distance = levenshteinDistance(left, compactTarget)
                        val similarity = 1f - distance.toFloat() / maxOf(left.length, compactTarget.length)
                        if (similarity >= 0.78f) (similarity * 70).toInt() else 0
                    }
                }.maxOrNull() ?: 0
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
        if (!prefs.getBoolean("memory_enabled", true)) return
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
                if (::homeChatList.isInitialized) { homeChatList.removeAllViews(); homeChatList.addView(log) }
                if (::fullChatLog.isInitialized) { fullChatList.removeAllViews(); fullChatList.addView(fullChatLog) }
                log.text = "گفتگو پاک شد. من JARVIS هستم؛ چه کمکی از من برمی‌آید؟"
                fullChatLog.text = log.text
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
        status.text = "در حال بارگذاری مدل محلی روی گوشی…"
        executor.execute {
            try {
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
        val onlineConfigured = prefs.getBoolean("online_ai_enabled", true) && agentCore.isOnlineConfigured()
        val localEnabled = prefs.getBoolean("local_ai_enabled", true)
        if (!onlineConfigured && (!localEnabled || !localAi.isLoaded())) {
            reply("برای گفت‌وگو باید اتصال هوش آنلاین را در تنظیمات وارد کنی یا مدل محلی را دانلود و فعال کنی.")
            return
        }
        status.text = if (onlineConfigured) "در حال اتصال امن به دستیار آنلاین…" else "در حال فکر کردن روی گوشی…"
        setJarvisMode(JarvisOrbView.Mode.THINKING)
        val historySnapshot = try { JSONArray(conversation.toString()) } catch (_: Exception) { JSONArray() }
        val myEpoch = bargeEpoch
        aiPending = true
        executor.execute {
            try {
                val answer = if (onlineConfigured) {
                    try {
                        runOnUiThread { beginStreamUi() }
                        agentCore.askOnline(
                            prompt.take(2400),
                            maxOutputChars = 4500,
                            history = historySnapshot,
                            onDelta = { piece -> onStreamDelta(piece) }
                        ).trim()
                    } catch (onlineError: Exception) {
                        runOnUiThread {
                            streamActive = false
                            (liveBubbleHome?.parent as? View)?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
                            (liveBubbleFull?.parent as? View)?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
                            liveBubbleHome = null; liveBubbleFull = null
                        }
                        if (!localEnabled || !localAi.isLoaded()) throw onlineError
                        runOnUiThread { status.text = "اتصال آنلاین ناموفق؛ تلاش با مدل محلی…" }
                        val localPrompt = agentCore.buildLocalPrompt(prompt, historySnapshot)
                        localAi.generate(localPrompt, 180).trim()
                    }
                } else {
                    val localPrompt = agentCore.buildLocalPrompt(prompt, conversation)
                    localAi.generate(localPrompt, 180).trim()
                }
                val cleaned = answer.replace(Regex("<think>[\\s\\S]*?</think>"), "").trim()
                if (cleaned.isBlank()) throw IllegalStateException("پاسخ دستیار خالی بود.")
                runOnUiThread {
                    aiPending = false
                    if (myEpoch != bargeEpoch) return@runOnUiThread   // user interrupted: drop this stale answer
                    val action = parseAiAction(cleaned)
                    if (action != null) {
                        if (liveBubbleFull != null) finishStreamUi(cleaned)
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
                    } else if (onlineConfigured && streamQueued >= 0 && liveBubbleFull != null) {
                        // Already shown live while streaming; just finish speech and record history.
                        addConversationMessage("assistant", cleaned)
                        status.text = "پاسخ دستیار آنلاین آماده شد"
                        finishStreamUi(cleaned)
                    } else {
                        addLog("JARVIS", cleaned)
                        addConversationMessage("assistant", cleaned)
                        status.text = if (onlineConfigured) "پاسخ دستیار آنلاین آماده شد" else "پاسخ محلی آماده شد"
                        speak(cleaned)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { aiPending = false; if (myEpoch == bargeEpoch) reply("پاسخ‌گویی ناموفق بود: ${e.message ?: "خطای ناشناخته"}") }
            }
        }
    }

    // ---------- Streaming reply: live text + sentence-by-sentence speech ----------
    private var liveBubbleHome: TextView? = null
    private var liveBubbleFull: TextView? = null
    private val streamText = StringBuilder()
    private var streamSpoken = 0
    private var streamPending: String? = null
    private val streamBatch = StringBuilder()
    private val streamOutstanding = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var bargeEpoch = 0
    @Volatile private var aiPending = false
    private var streamQueued = 0
    private var streamIsAction = false
    private var streamActive = false
    private var streamRenderPosted = false

    private fun beginStreamUi() {
        streamText.setLength(0); streamBatch.setLength(0); streamSpoken = 0; streamPending = null; streamQueued = 0; streamOutstanding.set(0)
        streamIsAction = false; streamActive = true; streamRenderPosted = false
        val h = makeBubble("JARVIS", "…")
        val f = makeBubble("JARVIS", "…")
        if (::homeChatList.isInitialized) homeChatList.addView(h, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
        fullChatList.addView(f, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
        liveBubbleHome = h.tag as? TextView; liveBubbleFull = f.tag as? TextView
        if (::orbView.isInitialized) setJarvisMode(JarvisOrbView.Mode.THINKING)
    }

    private fun renderStream() {
        val shown = "JARVIS: " + streamText.toString()
        liveBubbleHome?.text = shown; liveBubbleFull?.text = shown
        if (liveModeActive && ::liveStatus.isInitialized) liveStatus.text = streamText.toString()
        if (::chatScroll.isInitialized) chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
        if (::fullChatScroll.isInitialized) fullChatScroll.post { fullChatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun onStreamDelta(piece: String) {
        runOnUiThread {
            if (!streamActive) return@runOnUiThread
            streamText.append(piece)
            val head = streamText.trimStart()
            if (head.startsWith("{") || head.startsWith("`")) { streamIsAction = true; return@runOnUiThread }
            if (!streamRenderPosted) {
                streamRenderPosted = true
                Handler(Looper.getMainLooper()).postDelayed({ streamRenderPosted = false; if (streamActive && !streamIsAction) renderStream() }, 60L)
            }
            // speak completed sentences while the rest is still being generated
            val ready = streamText.substring(streamSpoken)
            // In Live mode, a natural comma-sized phrase is enough to start speaking;
            // do not wait for the model to finish a long sentence.
            val cut = ready.indexOfLast { it in ".!?؟…،,\n" }
            val firstChunkMinimum = if (liveModeActive && streamQueued == 0) 24 else 12
            if (cut >= 0 && ready.substring(0, cut + 1).trim().length >= firstChunkMinimum) {
                val sentence = ready.substring(0, cut + 1).trim()
                streamSpoken += cut + 1
                if (streamQueued == 0 && streamBatch.isEmpty()) queueStreamSpeech(sentence, last = false)   // first sentence: start talking now
                else {
                    streamBatch.append(' ').append(sentence)
                    if (streamBatch.length >= 160) { queueStreamSpeech(streamBatch.toString(), last = false); streamBatch.setLength(0) }
                }
            }
        }
    }

    private fun queueStreamSpeech(rawText: String, last: Boolean) {
        val text = cleanForSpeech(rawText)
        if (!::tts.isInitialized || !ttsReady || text.isBlank() || !prefs.getBoolean("auto_speak_enabled", true)) return
        if (streamQueued == 0) { lastSpeechText = ""; setTtsPlaybackActive(true); lastTtsEvent = "درخواست پخش ارسال شد" }
        lastSpeechText = (lastSpeechText + " " + text).trim()
        val id = "jarvis_stream_${if (last) "t" else "p"}$streamQueued"
        val r = try {
            tts.speak(text, if (streamQueued == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, android.os.Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
                putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, ttsStreamNow())
            }, id)
        } catch (_: Exception) { TextToSpeech.ERROR }
        if (r == TextToSpeech.ERROR) setTtsPlaybackActive(false) else { streamQueued++; streamOutstanding.incrementAndGet() }
        if (streamQueued == 1) scheduleTtsPlaybackWatchdog()
    }

    // Returns the final cleaned answer after the stream ends; speaks the held-back tail as the final utterance.
    private fun finishStreamUi(finalAnswer: String) {
        streamActive = false
        if (streamIsAction) {
            // JSON action: remove the placeholder bubbles; the normal action path will handle it.
            (liveBubbleHome?.parent as? View)?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
            (liveBubbleFull?.parent as? View)?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
            return
        }
        val shown = "JARVIS: $finalAnswer"
        liveBubbleHome?.text = shown; liveBubbleFull?.text = shown
        var tail = (streamBatch.toString() + " " + streamText.substring(streamSpoken.coerceAtMost(streamText.length))).trim()
        streamBatch.setLength(0)
        // Server did not stream (single JSON reply): speak the whole answer now.
        if (streamText.isBlank()) tail = finalAnswer.trim()
        if (tail.isNotBlank()) queueStreamSpeech(tail, last = true)
        else if (streamQueued > 0 && streamOutstanding.get() <= 0) {
            // everything already finished playing before the stream ended
            setTtsPlaybackActive(false)
            if (liveModeActive) scheduleLiveRestart()
        }
        if (streamQueued == 0) { setJarvisMode(JarvisOrbView.Mode.IDLE) }
        liveBubbleHome = null; liveBubbleFull = null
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
            q.contains("هواشناسی") || q.contains("آب و هوا") || q.contains("وضعیت هوا") -> true
            q.contains("گوگل") || q.contains("جستجو کن") || q.contains("جست‌وجو کن") || q.contains("سرچ کن") -> true
            isMusicControlRequest(q) || isMusicPlayRequest(q) -> true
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

    private fun reply(message: String) { status.text = message; if (::liveStatus.isInitialized) liveStatus.text = message; addLog("JARVIS", message); if (prefs.getBoolean("auto_speak_enabled", true)) speak(message) }
    private fun cleanForSpeech(t: String): String = t
        .replace(Regex("https?://\\S+"), " لینک ")
        .replace(Regex("[*_#`>~|\\[\\]{}()<>«»\"'“”‘’\\\\/]"), " ")
        .replace(Regex("[\\p{So}\\p{Cs}\\p{Sk}\\u200d\\ufe0f]"), " ")
        .replace(Regex("[.!?؟…،,;؛:\\-–—]+"), " ")
        .replace(Regex("\\s+"), " ").trim()

    private fun splitForFastSpeech(text: String): List<String> {
        val sentences = text.split(Regex("(?<=[.!?؟…\\n])\\s*")).map { it.trim() }.filter { it.isNotEmpty() }
        if (sentences.isEmpty()) return listOf(cleanForSpeech(text))
        val out = mutableListOf<String>()
        // First chunk = first sentence only (fast start); everything else in few long chunks (no gaps).
        out.add(cleanForSpeech(sentences.first()))
        var cur = StringBuilder()
        for (sent in sentences.drop(1)) {
            if (cur.isNotEmpty() && cur.length + sent.length > 700) { out.add(cleanForSpeech(cur.toString())); cur = StringBuilder() }
            if (cur.isNotEmpty()) cur.append(' ')
            cur.append(sent)
        }
        if (cur.isNotEmpty()) out.add(cleanForSpeech(cur.toString()))
        return out.filter { it.isNotBlank() }.flatMap { c -> if (c.length <= 3900) listOf(c) else c.chunked(3000) }
    }

    private fun speak(message: String) {
        if (::liveStatus.isInitialized) liveStatus.text = message
        if (!::tts.isInitialized) {
            pendingSpeech = message
            status.text = "پاسخ متنی آماده است؛ موتور صدای فارسی در حال راه‌اندازی است."
            setJarvisMode(JarvisOrbView.Mode.IDLE)
            return
        }
        if (!ttsReady) {
            pendingSpeech = message
            status.text = "پاسخ متنی آماده است؛ صدای فارسی هنوز آماده نیست."
            setJarvisMode(JarvisOrbView.Mode.IDLE)
            return
        }
        lastSpeechText = message.trim()
        setTtsPlaybackActive(true)
        lastTtsEvent = "درخواست پخش ارسال شد"
        lastTtsError = "ندارد"
        lastTtsAudioPeak = 0f
        if (::orbView.isInitialized) setJarvisMode(JarvisOrbView.Mode.THINKING)
        val result = try {
            val chunks = splitForFastSpeech(message.trim())
            val baseId = "jarvis_${System.nanoTime()}"
            var firstResult = TextToSpeech.ERROR
            chunks.forEachIndexed { idx, chunk ->
                val id = if (idx == chunks.lastIndex) baseId + "_last" else baseId + "_p$idx"
                val r = tts.speak(chunk, if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, android.os.Bundle().apply {
                    putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
                    putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, ttsStreamNow())
                }, id)
                if (idx == 0) firstResult = r
            }
            firstResult
        } catch (_: Exception) { TextToSpeech.ERROR }
        if (result == TextToSpeech.ERROR) {
            setTtsPlaybackActive(false)
            cancelTtsPlaybackWatchdog()
            lastTtsEvent = "ارسال درخواست پخش ناموفق بود"
            lastTtsError = "TextToSpeech.speak returned ERROR"
            if (::orbView.isInitialized) setJarvisMode(JarvisOrbView.Mode.IDLE)
            pendingSpeech = lastSpeechText
            fallbackToDefaultTts("موتور گفتار هنگام پخش خطا داد؛ در حال بررسی موتورهای گفتار نصب‌شده…")
        } else {
            scheduleTtsPlaybackWatchdog()
            // Live listening is restarted only from the TTS onDone callback.
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == requestMic && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) beginListening()
        else if (requestCode == requestMic) reply("برای فرمان صوتی باید مجوز میکروفون را بدهی")
        if (requestCode == 104) {
            if (android.os.Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) startWakeServiceNow()
            else reply("مجوز اعلان داده نشد؛ برای نمایش اعلان دائمی باید آن را از تنظیمات مجاز کنی")
        }
        if (requestCode == requestAutoReplyPermissions) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
            prefs.edit().putBoolean("auto_reply_enabled", granted).apply()
            refreshFeatureToggle(autoReplyToggleButton, "پاسخ خودکار پیامک دریافتی", granted && prefs.getBoolean("auto_sms_enabled", false))
            reply(if (granted) "پاسخ خودکار پیامک دریافتی روشن شد؛ برای تولید پاسخ به اتصال هوش آنلاین نیاز دارد." else "مجوزهای لازم داده نشدند؛ پاسخ خودکار خاموش ماند.")
            return
        }
        if (requestCode == requestCallPermission) {
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            prefs.edit().putBoolean("call_direct_enabled", granted).apply()
            refreshFeatureToggle(directCallToggleButton, "تماس مستقیم با مخاطب", granted)
            if (granted && pendingCallRecipient.isNotBlank()) {
                val recipient = pendingCallRecipient
                pendingCallRecipient = ""
                beginCallFlow(recipient)
            } else reply(if (granted) "تماس مستقیم فعال شد." else "مجوز تماس داده نشد؛ قابلیت خاموش ماند.")
            return
        }
        if (requestCode == requestCallContacts) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) performContactCall(pendingCallRecipient)
            else reply("برای پیدا کردن مخاطب، مجوز مخاطبین لازم است.")
            return
        }
        if (requestCode == requestSmsContacts) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED) openSmsForContact(pendingSmsRecipient, pendingSmsBody)
                else ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.SEND_SMS), requestSmsSendPermission)
            } else reply("بدون اجازه مخاطبین نمی‌توانم نام مخاطب را پیدا کنم.")
            return
        }
        if (requestCode == requestSmsSendPermission) {
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            prefs.edit().putBoolean("auto_sms_enabled", granted).apply()
            refreshAutoSmsToggle()
            refreshFeatureToggle(autoReplyToggleButton, "پاسخ خودکار پیامک دریافتی", granted && prefs.getBoolean("auto_reply_enabled", false))
            if (granted) {
                reply("مجوز ارسال پیامک داده شد و ارسال خودکار روشن شد.")
                if (pendingSmsRecipient.isNotBlank() && pendingSmsBody.isNotBlank()) openSmsForContact(pendingSmsRecipient, pendingSmsBody)
            } else reply("مجوز ارسال پیامک داده نشد؛ ارسال خودکار خاموش ماند.")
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
        setTtsPlaybackActive(false)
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
                    setTtsPlaybackActive(true)
                    cancelTtsPlaybackWatchdog()
                    lastTtsEvent = "پخش گفتار شروع شد"
                    lastTtsStartAt = System.currentTimeMillis()
                    runOnUiThread { if (::orbView.isInitialized) { setJarvisMode(JarvisOrbView.Mode.SPEAKING); setOrbAudioLevel(0.15f) } }
                }
                override fun onDone(utteranceId: String?) {
                    if (utteranceId != null && utteranceId.startsWith("jarvis_stream")) {
                        if (streamOutstanding.decrementAndGet() > 0 || streamActive) return
                        streamOutstanding.set(0)
                    } else if (utteranceId != null && utteranceId.startsWith("jarvis_") && !utteranceId.endsWith("_last")) return
                    setTtsPlaybackActive(false)
                    cancelTtsPlaybackWatchdog()
                    lastTtsEvent = "پخش گفتار کامل شد"
                    lastTtsDoneAt = System.currentTimeMillis()
                    runOnUiThread {
                        if (::orbView.isInitialized) { setOrbAudioLevel(0f); setJarvisMode(JarvisOrbView.Mode.IDLE) }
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
                    streamOutstanding.set(0)
                    setTtsPlaybackActive(false)
                    cancelTtsPlaybackWatchdog()
                    lastTtsEvent = "خطا هنگام پخش گفتار"
                    lastTtsError = "TTS engine reported playback error"
                    runOnUiThread {
                        if (::orbView.isInitialized) { setOrbAudioLevel(0f); setJarvisMode(JarvisOrbView.Mode.IDLE) }
                        pendingSpeech = lastSpeechText
                        fallbackToDefaultTts("موتور گفتار هنگام پخش خطا داد؛ در حال بررسی موتورهای دیگر…")
                        if (wakePromptPending && activityVisible && !isFinishing) {
                            wakePromptPending = false
                            wakeCommandInProgress = true
                            beginListening()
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
                    runOnUiThread { if (::orbView.isInitialized) setOrbAudioLevel(level) }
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
            executor.execute { try { localAi.unload() } catch (_: Exception) { } }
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
    }

}
