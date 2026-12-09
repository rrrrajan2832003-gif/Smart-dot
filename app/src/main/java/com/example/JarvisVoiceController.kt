package com.example

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.coroutines.resume

interface JarvisServiceBridge {
    fun isShieldHiddenNow(): Boolean
    fun getAccentColorNow(): Int
    fun executeFloatingShortcut(actionId: String)
    fun toggleOrSetTorch(mode: Boolean?)
    fun takeScreenshotFromJarvis()
    fun lockScreenFromJarvis()
    fun openVolumePanelFromJarvis()
    fun openFloatingBrowserUrlFromJarvis(url: String)
    fun getActiveFloatingWebViewForJarvis(): WebView?
    fun getFloatingWindowContainerView(): View? = null
}

class JarvisVoiceController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val prefs: SharedPreferences,
    private val serviceScope: CoroutineScope,
    private val bridge: JarvisServiceBridge
) : JarvisAgentHost {

    private enum class ListenMode {
        IDLE,
        WAKE_WORD,
        COMMAND_ACTIVE
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val autonomousAgent = JarvisAutonomousAgent()

    private var speechRecognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null
    @Volatile private var isTtsReady: Boolean = false
    @Volatile private var isTtsSpeaking: Boolean = false
    @Volatile private var pendingSpeechResumeCont: (() -> Unit)? = null

    private var listenMode: ListenMode = ListenMode.IDLE
    private var isExternalMicBusy: Boolean = false
    private var isReleased: Boolean = false
    private var pendingWakeRestartRunnable: Runnable? = null

    private var statusPillView: View? = null
    private var statusPillText: TextView? = null
    private var stopPillView: View? = null
    private var safetyDialogView: View? = null

    private var activeGoalJob: Job? = null

    fun initialize() {
        isReleased = false
        initTextToSpeech()
        syncWakeWordState()
    }

    private fun initTextToSpeech() {
        if (textToSpeech != null) return
        runCatching {
            textToSpeech = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    isTtsReady = true
                    textToSpeech?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            isTtsSpeaking = true
                        }

                        override fun onDone(utteranceId: String?) {
                            mainHandler.post {
                                isTtsSpeaking = false
                                pendingSpeechResumeCont?.invoke()
                                pendingSpeechResumeCont = null
                                if (listenMode == ListenMode.IDLE) {
                                    scheduleWakeWordRestart(350L)
                                }
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            mainHandler.post {
                                isTtsSpeaking = false
                                pendingSpeechResumeCont?.invoke()
                                pendingSpeechResumeCont = null
                                if (listenMode == ListenMode.IDLE) {
                                    scheduleWakeWordRestart(500L)
                                }
                            }
                        }
                    })
                }
            }
        }
    }

    fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun onScreenPowerChanged(screenOn: Boolean) {
        if (isReleased) return
        if (!screenOn) {
            pauseWakeWordListening()
        } else {
            syncWakeWordState()
        }
    }

    fun onBankingShieldChanged(hidden: Boolean) {
        if (hidden) {
            pauseWakeWordListening()
            stopActiveCommandOrAgent()
            hideStatusPill()
            hideStopPill()
            dismissSafetyDialog()
        } else {
            syncWakeWordState()
        }
    }

    fun onExternalMicRequested(busy: Boolean) {
        isExternalMicBusy = busy
        if (busy) {
            pauseWakeWordListening()
        } else {
            scheduleWakeWordRestart(600L)
        }
    }

    fun syncWakeWordState() {
        if (isReleased) return
        val enabled = JarvisPrefs.isWakeWordEnabled(prefs)
        if (!enabled || !hasRecordAudioPermission() || bridge.isShieldHiddenNow() || isExternalMicBusy) {
            if (listenMode == ListenMode.WAKE_WORD) {
                stopSpeechRecognizerInternal()
                listenMode = ListenMode.IDLE
            }
            if (!enabled || bridge.isShieldHiddenNow()) {
                hideStatusPill()
            }
            return
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) return

        if (listenMode == ListenMode.IDLE && !isTtsSpeaking && !autonomousAgent.isRunning()) {
            startSpeechRecognition(ListenMode.WAKE_WORD)
        }
    }

    fun activateInteractiveCommand() {
        if (isReleased || bridge.isShieldHiddenNow()) return
        if (!hasRecordAudioPermission()) {
            Toast.makeText(
                context,
                "Grant Microphone permission to use Jarvis Voice Assistant.",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(MainActivity.EXTRA_REQUEST_MIC_FOR_JARVIS, true)
            }
            runCatching { context.startActivity(intent) }
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            Toast.makeText(context, "Speech recognition service is not available on this device.", Toast.LENGTH_SHORT).show()
            return
        }
        FloatingAudioRecorder.let {
            if (it.state == FloatingAudioRecorder.RecorderState.RECORDING && it.isMicEnabled) {
                it.togglePauseResume()
            }
        }
        cancelPendingWakeRestart()
        stopSpeechRecognizerInternal()
        showStatusPill("🎙 Listening... (EN/HI)")
        startSpeechRecognition(ListenMode.COMMAND_ACTIVE)
    }

    private fun pauseWakeWordListening() {
        cancelPendingWakeRestart()
        if (listenMode == ListenMode.WAKE_WORD) {
            stopSpeechRecognizerInternal()
            listenMode = ListenMode.IDLE
        }
        if (!autonomousAgent.isRunning()) {
            hideStatusPill()
        }
    }

    private fun stopActiveCommandOrAgent() {
        cancelPendingWakeRestart()
        stopSpeechRecognizerInternal()
        listenMode = ListenMode.IDLE
        autonomousAgent.cancel()
        activeGoalJob?.cancel()
        activeGoalJob = null
        hideStopPill()
        dismissSafetyDialog()
    }

    private fun cancelPendingWakeRestart() {
        pendingWakeRestartRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingWakeRestartRunnable = null
    }

    private fun scheduleWakeWordRestart(delayMs: Long) {
        cancelPendingWakeRestart()
        if (isReleased || !JarvisPrefs.isWakeWordEnabled(prefs) ||
            !hasRecordAudioPermission() || bridge.isShieldHiddenNow() ||
            isExternalMicBusy || autonomousAgent.isRunning()
        ) {
            return
        }
        val runnable = Runnable {
            pendingWakeRestartRunnable = null
            syncWakeWordState()
        }
        pendingWakeRestartRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun stopSpeechRecognizerInternal() {
        runCatching {
            speechRecognizer?.stopListening()
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        }
        speechRecognizer = null
    }

    private fun startSpeechRecognition(mode: ListenMode) {
        if (isReleased || bridge.isShieldHiddenNow()) return
        if (!SpeechRecognizer.isRecognitionAvailable(context)) return

        mainHandler.post {
            if (isReleased || bridge.isShieldHiddenNow()) return@post
            stopSpeechRecognizerInternal()
            listenMode = mode

            if (mode == ListenMode.WAKE_WORD) {
                showStatusPill("🎙 Hey Jarvis")
            } else {
                showStatusPill("🎙 Listening...")
            }

            val recognizer = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
            if (recognizer == null) {
                listenMode = ListenMode.IDLE
                hideStatusPill()
                return@post
            }
            speechRecognizer = recognizer
            recognizer.setRecognitionListener(createRecognitionListener(mode))

            val langPref = JarvisPrefs.getVoiceLanguage(prefs)
            val localeTag = JarvisPrefs.resolveSpeechLocaleTag(langPref)
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, localeTag)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                if (mode == ListenMode.WAKE_WORD) {
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1500L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
                }
            }
            runCatching { recognizer.startListening(intent) }.onFailure { err ->
                Log.w("JarvisVoice", "SpeechRecognizer start failed", err)
                listenMode = ListenMode.IDLE
                if (mode == ListenMode.WAKE_WORD) scheduleWakeWordRestart(2500L) else hideStatusPill()
            }
        }
    }

    private fun createRecognitionListener(mode: ListenMode): RecognitionListener {
        var wakeHandledOnPartial = false
        return object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}

            override fun onPartialResults(partialResults: Bundle?) {
                if (mode != ListenMode.WAKE_WORD || wakeHandledOnPartial) return
                val partials = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                for (candidate in partials) {
                    val wakeMatch = JarvisPrefs.detectWakeWordAndExtractCommand(candidate)
                    if (wakeMatch.detected && wakeMatch.trailingCommand.isEmpty()) {
                        wakeHandledOnPartial = true
                        stopSpeechRecognizerInternal()
                        listenMode = ListenMode.IDLE
                        serviceScope.launch(Dispatchers.Main) {
                            speakAndAwaitIfEnabled("Yes?")
                            activateInteractiveCommand()
                        }
                        return
                    }
                }
            }

            override fun onResults(results: Bundle?) {
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val bestText = matches.firstOrNull()?.trim().orEmpty()
                stopSpeechRecognizerInternal()
                listenMode = ListenMode.IDLE

                if (mode == ListenMode.WAKE_WORD) {
                    if (wakeHandledOnPartial) return
                    val wakeMatch = matches
                        .map { JarvisPrefs.detectWakeWordAndExtractCommand(it) }
                        .firstOrNull { it.detected }
                    if (wakeMatch != null) {
                        if (wakeMatch.trailingCommand.isNotBlank()) {
                            handleSpokenCommand(wakeMatch.trailingCommand)
                        } else {
                            serviceScope.launch(Dispatchers.Main) {
                                speakAndAwaitIfEnabled("Yes?")
                                activateInteractiveCommand()
                            }
                        }
                    } else {
                        scheduleWakeWordRestart(450L)
                    }
                } else {
                    if (bestText.isNotEmpty()) {
                        handleSpokenCommand(bestText)
                    } else {
                        hideStatusPill()
                        scheduleWakeWordRestart(600L)
                    }
                }
            }

            override fun onError(error: Int) {
                stopSpeechRecognizerInternal()
                listenMode = ListenMode.IDLE
                if (mode == ListenMode.WAKE_WORD) {
                    val delayMs = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 450L
                        else -> 2200L
                    }
                    scheduleWakeWordRestart(delayMs)
                } else {
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        Toast.makeText(context, "Didn't catch that. Try again.", Toast.LENGTH_SHORT).show()
                    }
                    hideStatusPill()
                    scheduleWakeWordRestart(700L)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        }
    }

    private fun handleSpokenCommand(commandText: String) {
        val parsed = JarvisOfflineCommandEngine.parseCommand(commandText)
        when (parsed) {
            is JarvisParsedCommand.SystemNavigation -> {
                val ok = SmartDotAccessibilityService.instance?.performGlobalActionFromAgent(parsed.globalAction) == true
                if (!ok) Toast.makeText(context, "Enable SmartDot Accessibility Service.", Toast.LENGTH_SHORT).show()
                finishInstantCommand(parsed.spokenReply)
            }
            is JarvisParsedCommand.SystemControl -> {
                executeSystemControl(parsed.controlType)
                finishInstantCommand(parsed.spokenReply)
            }
            is JarvisParsedCommand.FloatingShortcut -> {
                bridge.executeFloatingShortcut(parsed.actionId)
                finishInstantCommand(parsed.spokenReply)
            }
            is JarvisParsedCommand.OpenApp -> {
                val launched = JarvisOfflineCommandEngine.launchInstalledApp(context, parsed.appQuery)
                val msg = if (launched != null) {
                    parsed.spokenReply
                } else if (JarvisPrefs.containsDevanagari(commandText)) {
                    "${parsed.appQuery} ऐप नहीं मिला"
                } else {
                    "Couldn't find ${parsed.appQuery}"
                }
                finishInstantCommand(msg)
            }
            is JarvisParsedCommand.ScrollDirection -> {
                val ok = SmartDotAccessibilityService.instance?.performDirectionalScroll(parsed.direction) == true
                if (!ok) Toast.makeText(context, "Enable SmartDot Accessibility Service.", Toast.LENGTH_SHORT).show()
                finishInstantCommand(parsed.spokenReply)
            }
            is JarvisParsedCommand.ClickUiNode -> {
                val ok = SmartDotAccessibilityService.instance?.clickNodeByText(parsed.targetQuery) == true
                val msg = if (ok) parsed.spokenReply else "Couldn't find button ${parsed.targetQuery}"
                finishInstantCommand(msg)
            }
            is JarvisParsedCommand.RequiresAutonomousAgent -> {
                val apiKey = prefs.getString(AiAssistantHelper.PREF_GEMINI_API_KEY, "")?.trim().orEmpty()
                showStatusPill("🧠 Jarvis: ${parsed.goal.take(26)}")
                showStopPill()
                activeGoalJob?.cancel()
                activeGoalJob = serviceScope.launch {
                    autonomousAgent.runGoal(
                        goal = parsed.goal,
                        apiKey = apiKey,
                        context = context,
                        host = this@JarvisVoiceController
                    )
                    withContext(Dispatchers.Main) {
                        hideStopPill()
                        hideStatusPill()
                        scheduleWakeWordRestart(650L)
                    }
                }
            }
        }
    }

    private fun finishInstantCommand(replySpeech: String) {
        serviceScope.launch(Dispatchers.Main) {
            speakAndAwaitIfEnabled(replySpeech)
            hideStatusPill()
            scheduleWakeWordRestart(550L)
        }
    }

    private fun executeSystemControl(type: JarvisSystemControlType) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        when (type) {
            JarvisSystemControlType.TAKE_SCREENSHOT -> bridge.takeScreenshotFromJarvis()
            JarvisSystemControlType.LOCK_SCREEN -> bridge.lockScreenFromJarvis()
            JarvisSystemControlType.TORCH_ON -> bridge.toggleOrSetTorch(true)
            JarvisSystemControlType.TORCH_OFF -> bridge.toggleOrSetTorch(false)
            JarvisSystemControlType.TORCH_TOGGLE -> bridge.toggleOrSetTorch(null)
            JarvisSystemControlType.VOLUME_UP -> {
                am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            }
            JarvisSystemControlType.VOLUME_DOWN -> {
                am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            }
            JarvisSystemControlType.VOLUME_MUTE -> {
                am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
            }
            JarvisSystemControlType.VOLUME_PANEL -> bridge.openVolumePanelFromJarvis()
            JarvisSystemControlType.MEDIA_PLAY_PAUSE -> {
                dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            }
            JarvisSystemControlType.MEDIA_NEXT -> {
                dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_NEXT)
            }
            JarvisSystemControlType.MEDIA_PREVIOUS -> {
                dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            }
        }
    }

    private fun dispatchMediaKey(am: AudioManager?, keyCode: Int) {
        if (am == null) return
        val down = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
        val up = KeyEvent(KeyEvent.ACTION_UP, keyCode)
        runCatching {
            am.dispatchMediaKeyEvent(down)
            am.dispatchMediaKeyEvent(up)
        }
    }

    private suspend fun speakAndAwaitIfEnabled(text: String) {
        if (text.isBlank() || !JarvisPrefs.isTtsFeedbackEnabled(prefs) || !isTtsReady) return
        val tts = textToSpeech ?: return
        pauseWakeWordListening()
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Unit> { cont ->
                val langPref = JarvisPrefs.getVoiceLanguage(prefs)
                val useHindi = langPref == JarvisPrefs.LANG_HI_IN || JarvisPrefs.containsDevanagari(text)
                val targetLocale = Locale.forLanguageTag(if (useHindi) "hi-IN" else "en-IN")
                val res = tts.setLanguage(targetLocale)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.language = Locale.US
                }
                val utteranceId = "jarvis_${System.currentTimeMillis()}"
                pendingSpeechResumeCont = {
                    if (cont.isActive) cont.resume(Unit)
                }
                isTtsSpeaking = true
                val status = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
                if (status != TextToSpeech.SUCCESS) {
                    isTtsSpeaking = false
                    pendingSpeechResumeCont = null
                    if (cont.isActive) cont.resume(Unit)
                }
            }
        }
    }

    // ---- JarvisAgentHost callbacks ----

    override fun onAgentStatusChanged(active: Boolean, statusLabel: String) {
        mainHandler.post {
            if (active && !bridge.isShieldHiddenNow()) {
                showStatusPill("🧠 Jarvis: $statusLabel")
                showStopPill()
            } else {
                hideStopPill()
                if (!JarvisPrefs.isWakeWordEnabled(prefs)) {
                    hideStatusPill()
                }
            }
        }
    }

    override suspend fun speakForAgent(text: String) {
        speakAndAwaitIfEnabled(text)
    }

    override suspend fun requestManualSafetyConfirmation(reason: String): Boolean {
        return withContext(Dispatchers.Main) {
            val deferred = CompletableDeferred<Boolean>()
            showSafetyConfirmationOverlay(reason) { confirmed ->
                if (!deferred.isCompleted) deferred.complete(confirmed)
            }
            deferred.await()
        }
    }

    override fun openFloatingBrowserUrl(url: String) {
        bridge.openFloatingBrowserUrlFromJarvis(url)
    }

    override fun getActiveFloatingWebView(): WebView? {
        return bridge.getActiveFloatingWebViewForJarvis()
    }

    // ---- Floating Overlay Pills & Safety Confirmation ----

    private fun overlayType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun dp(value: Float): Int = (value * context.resources.displayMetrics.density).toInt()

    private fun showStatusPill(label: String) {
        if (isReleased || bridge.isShieldHiddenNow()) return
        mainHandler.post {
            if (isReleased || bridge.isShieldHiddenNow()) return@post
            val existingText = statusPillText
            val existingView = statusPillView
            if (existingView != null && existingView.isAttachedToWindow && existingText != null) {
                existingText.text = label
                existingView.visibility = View.VISIBLE
                return@post
            }
            val accent = bridge.getAccentColorNow()
            val tv = TextView(context).apply {
                tag = "jarvis_status_pill_text"
                text = label
                textSize = 11.5f
                setTextColor(Color.WHITE)
                setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            }
            val container = LinearLayout(context).apply {
                tag = "jarvis_status_pill"
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(18f).toFloat()
                    setColor(Color.parseColor("#E60F172A"))
                    setStroke(dp(1f), accent)
                }
                addView(tv)
                setOnClickListener {
                    if (!autonomousAgent.isRunning()) {
                        activateInteractiveCommand()
                    }
                }
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dp(42f)
            }
            runCatching {
                container.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                windowManager.addView(container, lp)
                statusPillView = container
                statusPillText = tv
            }
        }
    }

    private fun hideStatusPill() {
        mainHandler.post {
            statusPillView?.let { v ->
                if (v.isAttachedToWindow) runCatching { windowManager.removeView(v) }
            }
            statusPillView = null
            statusPillText = null
        }
    }

    private fun showStopPill() {
        if (isReleased || bridge.isShieldHiddenNow()) return
        mainHandler.post {
            val existing = stopPillView
            if (existing != null && existing.isAttachedToWindow) {
                existing.visibility = View.VISIBLE
                return@post
            }
            val pill = TextView(context).apply {
                tag = "jarvis_stop_pill"
                text = "■ Stop Jarvis"
                textSize = 12f
                setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
                setTextColor(Color.WHITE)
                setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(20f).toFloat()
                    setColor(Color.parseColor("#DC2626"))
                    setStroke(dp(1f), Color.parseColor("#FCA5A5"))
                }
                setOnClickListener {
                    stopActiveCommandOrAgent()
                    Toast.makeText(context, "Jarvis stopped", Toast.LENGTH_SHORT).show()
                    scheduleWakeWordRestart(600L)
                }
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = dp(76f)
            }
            runCatching {
                pill.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                windowManager.addView(pill, lp)
                stopPillView = pill
            }
        }
    }

    private fun hideStopPill() {
        mainHandler.post {
            stopPillView?.let { v ->
                if (v.isAttachedToWindow) runCatching { windowManager.removeView(v) }
            }
            stopPillView = null
        }
    }

    private fun showSafetyConfirmationOverlay(reason: String, onDecision: (Boolean) -> Unit) {
        dismissSafetyDialog()
        val card = LinearLayout(context).apply {
            tag = "jarvis_safety_dialog"
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(16f), dp(18f), dp(16f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18f).toFloat()
                setColor(Color.parseColor("#161822"))
                setStroke(dp(1.5f), Color.parseColor("#F59E0B"))
            }
        }
        card.addView(TextView(context).apply {
            text = "Manual Confirmation Required"
            textSize = 15.5f
            setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor("#FBBF24"))
        })
        card.addView(TextView(context).apply {
            text = "Jarvis paused before acting on a protected screen:\n$reason"
            textSize = 13f
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, dp(8f), 0, dp(14f))
        })
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val btnCancel = TextView(context).apply {
            tag = "jarvis_safety_cancel"
            text = "Cancel"
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(dp(16f), dp(10f), dp(16f), dp(10f))
            setOnClickListener {
                dismissSafetyDialog()
                onDecision(false)
            }
        }
        val btnProceed = TextView(context).apply {
            tag = "jarvis_safety_proceed"
            text = "Proceed"
            textSize = 13f
            setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
            setTextColor(Color.BLACK)
            setPadding(dp(18f), dp(10f), dp(18f), dp(10f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12f).toFloat()
                setColor(Color.parseColor("#F59E0B"))
            }
            setOnClickListener {
                dismissSafetyDialog()
                onDecision(true)
            }
        }
        btnRow.addView(btnCancel)
        btnRow.addView(btnProceed)
        card.addView(btnRow)

        val lp = WindowManager.LayoutParams(
            dp(300f),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }
        runCatching {
            card.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            windowManager.addView(card, lp)
            safetyDialogView = card
        }.onFailure {
            onDecision(false)
        }
    }

    private fun dismissSafetyDialog() {
        safetyDialogView?.let { v ->
            if (v.isAttachedToWindow) runCatching { windowManager.removeView(v) }
        }
        safetyDialogView = null
    }

    fun release() {
        isReleased = true
        stopActiveCommandOrAgent()
        hideStatusPill()
        runCatching { textToSpeech?.stop() }
        runCatching { textToSpeech?.shutdown() }
        textToSpeech = null
        isTtsReady = false
    }
}
