package com.example

import android.Manifest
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
import android.text.TextUtils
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

    companion object {
        private const val WAKE_RESTART_DELAY_MS = 600L
        private const val FATAL_RESTART_DELAY_MS = 1600L
        private const val STREAM_UNMUTE_FAILSAFE_MS = 450L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val autonomousAgent = JarvisAutonomousAgent()
    private val audioManager: AudioManager? by lazy {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }

    private var speechRecognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null
    @Volatile private var isTtsReady: Boolean = false
    @Volatile private var isTtsSpeaking: Boolean = false
    @Volatile private var pendingSpeechResumeCont: (() -> Unit)? = null

    private var listenMode: ListenMode = ListenMode.IDLE
    private var isRecognizerListening: Boolean = false
    private var wakeHandledInCurrentPass: Boolean = false
    private var isExternalMicBusy: Boolean = false
    private var isReleased: Boolean = false
    private var pendingWakeRestartRunnable: Runnable? = null
    private var bannerAutoDismissRunnable: Runnable? = null
    private var unmuteFailsafeRunnable: Runnable? = null

    private var mutedNotificationStream: Boolean = false
    private var mutedSystemStream: Boolean = false

    private var bottomBannerView: View? = null
    private var bottomBannerText: TextView? = null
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
                                    scheduleWakeWordRestart(WAKE_RESTART_DELAY_MS)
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
                                    scheduleWakeWordRestart(WAKE_RESTART_DELAY_MS)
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
            dismissBanner()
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
            scheduleWakeWordRestart(WAKE_RESTART_DELAY_MS)
        }
    }

    fun syncWakeWordState() {
        if (isReleased) return
        val enabled = JarvisPrefs.isWakeWordEnabled(prefs)
        if (!enabled || !hasRecordAudioPermission() || bridge.isShieldHiddenNow() || isExternalMicBusy) {
            if (listenMode == ListenMode.WAKE_WORD) {
                destroySpeechRecognizerInternal()
                listenMode = ListenMode.IDLE
            }
            return
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) return

        // Passive wake-word runs silently with ZERO persistent floating icon on screen
        if (listenMode == ListenMode.IDLE &&
            !isRecognizerListening &&
            !isTtsSpeaking &&
            !autonomousAgent.isRunning()
        ) {
            startSpeechRecognition(ListenMode.WAKE_WORD)
        }
    }

    fun activateInteractiveCommand() {
        if (isReleased || bridge.isShieldHiddenNow()) return
        if (!hasRecordAudioPermission()) {
            showBanner(
                "Grant Microphone permission in Settings for Jarvis Voice.",
                durationMs = 3600L,
                isError = true
            )
            val intent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(MainActivity.EXTRA_REQUEST_MIC_FOR_JARVIS, true)
            }
            runCatching { context.startActivity(intent) }
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            showBanner(
                "Speech recognition service is not available on this device.",
                durationMs = 3200L,
                isError = true
            )
            return
        }
        FloatingAudioRecorder.let {
            if (it.state == FloatingAudioRecorder.RecorderState.RECORDING && it.isMicEnabled) {
                it.togglePauseResume()
            }
        }
        cancelPendingWakeRestart()
        val cancelledActiveWake = (listenMode == ListenMode.WAKE_WORD && isRecognizerListening)
        if (cancelledActiveWake) {
            runCatching { speechRecognizer?.cancel() }
            isRecognizerListening = false
            listenMode = ListenMode.IDLE
        }
        showBanner("🎙 Listening... (EN / HI)", durationMs = 6000L, isError = false)
        if (cancelledActiveWake) {
            mainHandler.postDelayed({ startSpeechRecognition(ListenMode.COMMAND_ACTIVE) }, 120L)
        } else {
            startSpeechRecognition(ListenMode.COMMAND_ACTIVE)
        }
    }

    private fun pauseWakeWordListening() {
        cancelPendingWakeRestart()
        restoreRecognizerStreams()
        if (listenMode == ListenMode.WAKE_WORD) {
            destroySpeechRecognizerInternal()
            listenMode = ListenMode.IDLE
        }
    }

    private fun stopActiveCommandOrAgent() {
        cancelPendingWakeRestart()
        restoreRecognizerStreams()
        destroySpeechRecognizerInternal()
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

    private fun ensureSpeechRecognizer(): SpeechRecognizer? {
        speechRecognizer?.let { return it }
        val created = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        if (created != null) {
            created.setRecognitionListener(sharedRecognitionListener)
            speechRecognizer = created
        }
        return created
    }

    private fun destroySpeechRecognizerInternal() {
        isRecognizerListening = false
        wakeHandledInCurrentPass = false
        restoreRecognizerStreams()
        runCatching {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        }
        speechRecognizer = null
    }

    private fun muteRecognizerStreams() {
        unmuteFailsafeRunnable?.let { mainHandler.removeCallbacks(it) }
        val am = audioManager ?: return
        runCatching {
            if (!mutedNotificationStream && !isStreamCurrentlyMuted(am, AudioManager.STREAM_NOTIFICATION)) {
                am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_MUTE, 0)
                mutedNotificationStream = true
            }
        }
        runCatching {
            if (!mutedSystemStream && !isStreamCurrentlyMuted(am, AudioManager.STREAM_SYSTEM)) {
                am.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_MUTE, 0)
                mutedSystemStream = true
            }
        }
        val failsafe = Runnable { restoreRecognizerStreams() }
        unmuteFailsafeRunnable = failsafe
        mainHandler.postDelayed(failsafe, STREAM_UNMUTE_FAILSAFE_MS)
    }

    private fun restoreRecognizerStreams() {
        unmuteFailsafeRunnable?.let { mainHandler.removeCallbacks(it) }
        unmuteFailsafeRunnable = null
        val am = audioManager ?: return
        if (mutedNotificationStream) {
            runCatching { am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_UNMUTE, 0) }
            mutedNotificationStream = false
        }
        if (mutedSystemStream) {
            runCatching { am.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_UNMUTE, 0) }
            mutedSystemStream = false
        }
    }

    private fun isStreamCurrentlyMuted(am: AudioManager, stream: Int): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { am.isStreamMute(stream) }.getOrDefault(false)
        } else {
            false
        }
    }

    private fun startSpeechRecognition(mode: ListenMode) {
        if (isReleased || bridge.isShieldHiddenNow()) return
        if (!SpeechRecognizer.isRecognitionAvailable(context)) return

        mainHandler.post {
            if (isReleased || bridge.isShieldHiddenNow()) return@post
            if (isRecognizerListening && listenMode == mode) return@post

            val recognizer = ensureSpeechRecognizer()
            if (recognizer == null) {
                listenMode = ListenMode.IDLE
                restoreRecognizerStreams()
                return@post
            }

            listenMode = mode
            wakeHandledInCurrentPass = false
            isRecognizerListening = true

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
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 2200L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                } else {
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1600L)
                }
            }

            muteRecognizerStreams()
            runCatching { recognizer.startListening(intent) }.onFailure { err ->
                Log.w("JarvisVoice", "SpeechRecognizer start failed", err)
                isRecognizerListening = false
                listenMode = ListenMode.IDLE
                restoreRecognizerStreams()
                destroySpeechRecognizerInternal()
                if (mode == ListenMode.WAKE_WORD) {
                    scheduleWakeWordRestart(FATAL_RESTART_DELAY_MS)
                }
            }
        }
    }

    private val sharedRecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            restoreRecognizerStreams()
        }

        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}

        override fun onPartialResults(partialResults: Bundle?) {
            if (listenMode != ListenMode.WAKE_WORD || wakeHandledInCurrentPass) return
            val partials = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            for (candidate in partials) {
                val wakeMatch = JarvisPrefs.detectWakeWordAndExtractCommand(candidate)
                if (wakeMatch.detected && wakeMatch.trailingCommand.isEmpty()) {
                    wakeHandledInCurrentPass = true
                    isRecognizerListening = false
                    listenMode = ListenMode.IDLE
                    runCatching { speechRecognizer?.cancel() }
                    mainHandler.post { activateInteractiveCommand() }
                    return
                }
            }
        }

        override fun onResults(results: Bundle?) {
            val modeAtResult = listenMode
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val bestText = matches.firstOrNull()?.trim().orEmpty()
            isRecognizerListening = false
            listenMode = ListenMode.IDLE
            restoreRecognizerStreams()

            if (modeAtResult == ListenMode.WAKE_WORD) {
                if (wakeHandledInCurrentPass) return
                val wakeMatch = matches
                    .map { JarvisPrefs.detectWakeWordAndExtractCommand(it) }
                    .firstOrNull { it.detected }
                if (wakeMatch != null) {
                    if (wakeMatch.trailingCommand.isNotBlank()) {
                        handleSpokenCommand(wakeMatch.trailingCommand)
                    } else {
                        activateInteractiveCommand()
                    }
                } else {
                    // Reuse the exact same SpeechRecognizer instance cleanly without destroy/create blinking
                    scheduleWakeWordRestart(WAKE_RESTART_DELAY_MS)
                }
            } else if (modeAtResult == ListenMode.COMMAND_ACTIVE) {
                if (bestText.isNotEmpty()) {
                    handleSpokenCommand(bestText)
                } else {
                    dismissBanner()
                    scheduleWakeWordRestart(WAKE_RESTART_DELAY_MS)
                }
            }
        }

        override fun onError(error: Int) {
            val modeAtError = listenMode
            isRecognizerListening = false
            listenMode = ListenMode.IDLE
            restoreRecognizerStreams()

            val isBenignTimeout = error == SpeechRecognizer.ERROR_NO_MATCH ||
                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT

            if (modeAtError == ListenMode.WAKE_WORD) {
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    destroySpeechRecognizerInternal()
                    return
                }
                if (isBenignTimeout) {
                    // Keep the existing recognizer alive and pause 600ms between passive scans
                    scheduleWakeWordRestart(WAKE_RESTART_DELAY_MS)
                } else {
                    destroySpeechRecognizerInternal()
                    scheduleWakeWordRestart(FATAL_RESTART_DELAY_MS)
                }
            } else if (modeAtError == ListenMode.COMMAND_ACTIVE) {
                if (isBenignTimeout) {
                    showBanner("Didn't catch that. Try again.", durationMs = 2200L, isError = false)
                } else {
                    destroySpeechRecognizerInternal()
                    showBanner("Mic error ($error). Try again.", durationMs = 2600L, isError = true)
                }
                scheduleWakeWordRestart(WAKE_RESTART_DELAY_MS)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun handleSpokenCommand(commandText: String) {
        val parsed = JarvisOfflineCommandEngine.parseCommand(commandText)
        when (parsed) {
            is JarvisParsedCommand.SystemNavigation -> {
                val ok = SmartDotAccessibilityService.instance?.performGlobalActionFromAgent(parsed.globalAction) == true
                val statusMsg = if (ok) parsed.spokenReply else "Enable Accessibility Service"
                finishInstantCommand(commandText, statusMsg, isError = !ok)
            }
            is JarvisParsedCommand.SystemControl -> {
                executeSystemControl(parsed.controlType)
                finishInstantCommand(commandText, parsed.spokenReply, isError = false)
            }
            is JarvisParsedCommand.FloatingShortcut -> {
                bridge.executeFloatingShortcut(parsed.actionId)
                finishInstantCommand(commandText, parsed.spokenReply, isError = false)
            }
            is JarvisParsedCommand.OpenApp -> {
                val launched = SmartDotAccessibilityService.launchAppByName(context, parsed.appQuery)
                val msg = if (launched != null) {
                    if (JarvisPrefs.containsDevanagari(commandText)) {
                        "${launched.label} खोल रहा हूँ"
                    } else {
                        "Opening ${launched.label}"
                    }
                } else if (JarvisPrefs.containsDevanagari(commandText)) {
                    "${parsed.appQuery} ऐप नहीं मिला"
                } else {
                    "App not found: ${parsed.appQuery}"
                }
                finishInstantCommand(commandText, msg, isError = launched == null)
            }
            is JarvisParsedCommand.ScrollDirection -> {
                val ok = SmartDotAccessibilityService.instance?.performDirectionalScroll(parsed.direction) == true
                val statusMsg = if (ok) parsed.spokenReply else "Enable Accessibility Service"
                finishInstantCommand(commandText, statusMsg, isError = !ok)
            }
            is JarvisParsedCommand.ClickUiNode -> {
                val ok = SmartDotAccessibilityService.instance?.clickNodeByText(parsed.targetQuery) == true
                val msg = if (ok) parsed.spokenReply else "Button not found: ${parsed.targetQuery}"
                finishInstantCommand(commandText, msg, isError = !ok)
            }
            is JarvisParsedCommand.RequiresAutonomousAgent -> {
                val apiKey = AiAssistantHelper.getSavedApiKey(context)
                showBanner("🧠 \"${parsed.goal.take(40)}\" — Thinking...", durationMs = 15000L, isError = false)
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
                        scheduleWakeWordRestart(WAKE_RESTART_DELAY_MS)
                    }
                }
            }
        }
    }

    private fun finishInstantCommand(recognizedText: String, replyText: String, isError: Boolean) {
        serviceScope.launch(Dispatchers.Main) {
            showBanner("🎙 \"${recognizedText.take(36)}\" → $replyText", durationMs = 3000L, isError = isError)
            speakAndAwaitIfEnabled(replyText, forceQuestionTts = false)
            scheduleWakeWordRestart(WAKE_RESTART_DELAY_MS)
        }
    }

    private fun executeSystemControl(type: JarvisSystemControlType) {
        val am = audioManager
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
            JarvisSystemControlType.MEDIA_PLAY_PAUSE -> dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            JarvisSystemControlType.MEDIA_NEXT -> dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_NEXT)
            JarvisSystemControlType.MEDIA_PREVIOUS -> dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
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

    private suspend fun speakAndAwaitIfEnabled(text: String, forceQuestionTts: Boolean) {
        val shouldSpeak = JarvisPrefs.isTtsFeedbackEnabled(prefs) || forceQuestionTts
        if (text.isBlank() || !shouldSpeak || !isTtsReady) return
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
                if (statusLabel.isNotBlank()) {
                    showBanner("🧠 Jarvis: $statusLabel", durationMs = 12000L, isError = false)
                }
                showStopPill()
            } else {
                hideStopPill()
            }
        }
    }

    override fun showBanner(text: String, durationMs: Long, isError: Boolean) {
        if (isReleased || bridge.isShieldHiddenNow() || text.isBlank()) return
        mainHandler.post {
            if (isReleased || bridge.isShieldHiddenNow()) return@post
            bannerAutoDismissRunnable?.let { mainHandler.removeCallbacks(it) }

            val accent = if (isError) Color.parseColor("#EF4444") else bridge.getAccentColorNow()
            val textColor = if (isError) Color.parseColor("#FECACA") else Color.parseColor("#F8FAFC")

            val existingView = bottomBannerView
            val existingText = bottomBannerText
            if (existingView != null && existingView.isAttachedToWindow && existingText != null) {
                existingText.text = text
                existingText.setTextColor(textColor)
                (existingView.background as? GradientDrawable)?.setStroke(dp(1f), accent)
                existingView.visibility = View.VISIBLE
            } else {
                val tv = TextView(context).apply {
                    tag = "jarvis_bottom_banner_text"
                    this.text = text
                    textSize = 12.5f
                    maxLines = 4
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(textColor)
                    setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
                }
                val container = LinearLayout(context).apply {
                    tag = "jarvis_bottom_banner"
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(18f).toFloat()
                        setColor(Color.parseColor("#EB0F172A"))
                        setStroke(dp(1f), accent)
                    }
                    addView(tv)
                    setOnClickListener { dismissBanner() }
                }
                val maxBannerWidth = (context.resources.displayMetrics.widthPixels * 0.88f).toInt()
                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    overlayType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    y = dp(64f)
                }
                tv.maxWidth = maxBannerWidth
                runCatching {
                    container.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                    windowManager.addView(container, lp)
                    bottomBannerView = container
                    bottomBannerText = tv
                }
            }

            if (durationMs > 0L) {
                val dismissTask = Runnable { dismissBanner() }
                bannerAutoDismissRunnable = dismissTask
                mainHandler.postDelayed(dismissTask, durationMs)
            }
        }
    }

    override suspend fun speakForAgent(text: String, forceQuestionTts: Boolean) {
        speakAndAwaitIfEnabled(text, forceQuestionTts = forceQuestionTts)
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

    override fun openAppByName(appName: String): Boolean {
        return SmartDotAccessibilityService.launchAppByName(context, appName) != null
    }

    override fun openFloatingBrowserUrl(url: String) {
        bridge.openFloatingBrowserUrlFromJarvis(url)
    }

    override fun getActiveFloatingWebView(): WebView? {
        return bridge.getActiveFloatingWebViewForJarvis()
    }

    // ---- Floating Overlay Banners & Safety Confirmation ----

    private fun overlayType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun dp(value: Float): Int = (value * context.resources.displayMetrics.density).toInt()

    private fun dismissBanner() {
        bannerAutoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        bannerAutoDismissRunnable = null
        mainHandler.post {
            bottomBannerView?.let { v ->
                if (v.isAttachedToWindow) runCatching { windowManager.removeView(v) }
            }
            bottomBannerView = null
            bottomBannerText = null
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
                    showBanner("Jarvis stopped", durationMs = 2000L, isError = false)
                    scheduleWakeWordRestart(WAKE_RESTART_DELAY_MS)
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
                y = dp(118f)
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
        dismissBanner()
        restoreRecognizerStreams()
        runCatching { textToSpeech?.stop() }
        runCatching { textToSpeech?.shutdown() }
        textToSpeech = null
        isTtsReady = false
    }
}
