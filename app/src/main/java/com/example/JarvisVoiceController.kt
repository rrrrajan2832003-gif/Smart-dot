package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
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
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.sin
import kotlin.math.sqrt

interface JarvisServiceBridge {
    fun isShieldHiddenNow(): Boolean
    fun getAccentColorNow(): Int
    fun executeFloatingShortcut(actionId: String)
    fun toggleOrSetTorch(mode: Boolean?)
    fun takeScreenshotFromJarvis()
    fun lockScreenFromJarvis()
    fun openVolumePanelFromJarvis()
    fun adjustBrightnessFromJarvis(delta: Int): Int?
    fun openWifiPanelFromJarvis()
    fun openBluetoothPanelFromJarvis()
    fun openFloatingBrowserUrlFromJarvis(url: String): Boolean
    fun getActiveFloatingWebViewForJarvis(): WebView?
    fun getFloatingWindowContainerView(): View? = null
}

/**
 * Animated cyan/blue glassmorphism audio waveform view rendered inside the Jarvis Bottom HUD.
 */
private class JarvisWaveformView(context: Context) : View(context) {
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barRect = RectF()
    private var phase = 0f
    private var energy = 0.25f
    private var barColors = intArrayOf(
        Color.parseColor("#38BDF8"),
        Color.parseColor("#00E5FF"),
        Color.parseColor("#60A5FA"),
        Color.parseColor("#00E5FF"),
        Color.parseColor("#38BDF8")
    )
    private var animating = false
    private val animRunnable = object : Runnable {
        override fun run() {
            if (!animating || !isAttachedToWindow) return
            phase += 0.34f
            energy *= 0.90f
            if (energy < 0.22f) energy = 0.22f
            invalidate()
            postDelayed(this, 45L)
        }
    }

    fun setAccentColor(accentColor: Int) {
        barColors = intArrayOf(
            Color.parseColor("#38BDF8"),
            accentColor,
            Color.parseColor("#60A5FA"),
            accentColor,
            Color.parseColor("#38BDF8")
        )
        invalidate()
    }

    fun updateRmsDb(rmsdB: Float) {
        // Map SpeechRecognizer dB (~ -2 to +12) cleanly into normalized bar energy [0.22f, 1.0f]
        val normalized = ((rmsdB + 2f) / 14f).coerceIn(0.22f, 1.0f)
        energy = (energy * 0.45f) + (normalized * 0.55f)
        invalidate()
    }

    fun setAnimating(active: Boolean) {
        if (animating == active) return
        animating = active
        removeCallbacks(animRunnable)
        if (active && isAttachedToWindow) {
            post(animRunnable)
        } else {
            energy = 0.22f
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (animating) {
            removeCallbacks(animRunnable)
            post(animRunnable)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(animRunnable)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val barCount = 5
        val gap = w * 0.08f
        val barWidth = (w - gap * (barCount - 1)) / barCount
        val centerY = h * 0.5f

        for (i in 0 until barCount) {
            val wave = if (animating) {
                0.38f + 0.62f * ((sin(phase + i * 0.9f) + 1f) * 0.5f) * energy
            } else {
                0.28f
            }
            val barH = (h * 0.22f).coerceAtLeast(h * 0.85f * wave)
            val left = i * (barWidth + gap)
            barRect.set(left, centerY - barH * 0.5f, left + barWidth, centerY + barH * 0.5f)
            barPaint.color = barColors[i % barColors.size]
            canvas.drawRoundRect(barRect, barWidth * 0.5f, barWidth * 0.5f, barPaint)
        }
    }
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
        const val MIN_RECOGNIZER_COOLDOWN_MS = 1500L
        const val HUD_AUTO_DISMISS_MS = 2500L
        const val VOICE_RMS_THRESHOLD = 450.0
        private const val SAMPLE_RATE_HZ = 16000
        private const val VAD_FRAME_SHORTS = 640 // 40ms @ 16kHz
        private const val STREAM_UNMUTE_FAILSAFE_MS = 450L

        fun computePcm16Rms(samples: ShortArray, count: Int): Double {
            val n = count.coerceIn(0, samples.size)
            if (n == 0) return 0.0
            var sumSq = 0.0
            for (i in 0 until n) {
                val s = samples[i].toDouble()
                sumSq += s * s
            }
            return sqrt(sumSq / n)
        }

        fun shouldIgnoreBackgroundSpeechError(errorCode: Int): Boolean {
            return errorCode == SpeechRecognizer.ERROR_NO_MATCH ||
                errorCode == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                errorCode == SpeechRecognizer.ERROR_CLIENT
        }

        fun remainingCooldownMs(
            lastSessionEndElapsedMs: Long,
            nowElapsedMs: Long,
            cooldownMs: Long = MIN_RECOGNIZER_COOLDOWN_MS
        ): Long {
            if (lastSessionEndElapsedMs <= 0L) return 0L
            val elapsed = nowElapsedMs - lastSessionEndElapsedMs
            return if (elapsed >= cooldownMs) 0L else (cooldownMs - elapsed)
        }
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
    private var lastSpeechSessionEndElapsedMs: Long = 0L

    private var pendingWakeGateRunnable: Runnable? = null
    private var hudAutoDismissRunnable: Runnable? = null
    private var unmuteFailsafeRunnable: Runnable? = null

    @Volatile private var isAudioGateRunning: Boolean = false
    private var audioGateThread: Thread? = null
    @Volatile private var activeAudioRecord: AudioRecord? = null

    private var mutedNotificationStream: Boolean = false
    private var mutedSystemStream: Boolean = false

    // Futuristic Bottom HUD overlay views (no permanent floating Jarvis button)
    private var hudContainerView: View? = null
    private var hudWaveformView: JarvisWaveformView? = null
    private var hudLine1Text: TextView? = null
    private var hudLine2Text: TextView? = null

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
                    textToSpeech?.apply {
                        setSpeechRate(0.95f)
                        setPitch(1.0f)
                        setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {
                                isTtsSpeaking = true
                            }

                            override fun onDone(utteranceId: String?) {
                                mainHandler.post {
                                    isTtsSpeaking = false
                                    pendingSpeechResumeCont?.invoke()
                                    pendingSpeechResumeCont = null
                                    if (listenMode == ListenMode.IDLE) {
                                        scheduleWakeGateAfterCooldown()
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
                                        scheduleWakeGateAfterCooldown()
                                    }
                                }
                            }
                        })
                    }
                    isTtsReady = true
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
            dismissHudImmediate()
        } else {
            syncWakeWordState()
        }
    }

    fun onExternalMicRequested(busy: Boolean) {
        isExternalMicBusy = busy
        if (busy) {
            pauseWakeWordListening()
        } else {
            scheduleWakeGateAfterCooldown()
        }
    }

    fun syncWakeWordState() {
        if (isReleased) return
        val enabled = JarvisPrefs.isWakeWordEnabled(prefs)
        if (!enabled || !hasRecordAudioPermission() || bridge.isShieldHiddenNow() || isExternalMicBusy) {
            cancelPendingWakeGate()
            stopAudioGateInternal()
            if (listenMode == ListenMode.WAKE_WORD) {
                destroySpeechRecognizerOnMain()
                listenMode = ListenMode.IDLE
            }
            return
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) {
            stopAudioGateInternal()
            return
        }

        if (listenMode == ListenMode.IDLE &&
            !isRecognizerListening &&
            !isTtsSpeaking &&
            !autonomousAgent.isRunning()
        ) {
            scheduleWakeGateAfterCooldown()
        }
    }

    fun activateInteractiveCommand() {
        if (isReleased || bridge.isShieldHiddenNow()) return
        if (!hasRecordAudioPermission()) {
            updateHud(
                recognizedText = "Microphone Required",
                statusText = "Grant Microphone permission in Settings for Jarvis Pro.",
                isCompleted = true,
                isError = true,
                autoDismissDelayMs = HUD_AUTO_DISMISS_MS
            )
            val intent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(MainActivity.EXTRA_REQUEST_MIC_FOR_JARVIS, true)
            }
            runCatching { context.startActivity(intent) }
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            updateHud(
                recognizedText = "Speech Unavailable",
                statusText = "No speech recognition service found on device.",
                isCompleted = true,
                isError = true,
                autoDismissDelayMs = HUD_AUTO_DISMISS_MS
            )
            return
        }
        FloatingAudioRecorder.let {
            if (it.state == FloatingAudioRecorder.RecorderState.RECORDING && it.isMicEnabled) {
                it.togglePauseResume()
            }
        }
        cancelPendingWakeGate()
        stopAudioGateInternal()

        mainHandler.post {
            if (isReleased || bridge.isShieldHiddenNow()) return@post
            destroySpeechRecognizerOnMain()
            updateHud(
                recognizedText = "🎙 Listening...",
                statusText = "Speak in English or Hindi...",
                isCompleted = false
            )
            startSpeechRecognitionOnMain(ListenMode.COMMAND_ACTIVE)
        }
    }

    private fun pauseWakeWordListening() {
        cancelPendingWakeGate()
        stopAudioGateInternal()
        restoreRecognizerStreams()
        if (listenMode == ListenMode.WAKE_WORD) {
            mainHandler.post {
                destroySpeechRecognizerOnMain()
                listenMode = ListenMode.IDLE
            }
        }
    }

    private fun stopActiveCommandOrAgent() {
        cancelPendingWakeGate()
        stopAudioGateInternal()
        restoreRecognizerStreams()
        mainHandler.post {
            destroySpeechRecognizerOnMain()
            listenMode = ListenMode.IDLE
        }
        autonomousAgent.cancel()
        activeGoalJob?.cancel()
        activeGoalJob = null
        runCatching { textToSpeech?.stop() }
        isTtsSpeaking = false
        pendingSpeechResumeCont?.invoke()
        pendingSpeechResumeCont = null
    }

    private fun cancelPendingWakeGate() {
        pendingWakeGateRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingWakeGateRunnable = null
    }

    private fun scheduleWakeGateAfterCooldown() {
        cancelPendingWakeGate()
        if (!canRunBackgroundWakeGate()) return

        val waitMs = remainingCooldownMs(
            lastSessionEndElapsedMs = lastSpeechSessionEndElapsedMs,
            nowElapsedMs = SystemClock.elapsedRealtime()
        ).coerceAtLeast(150L)

        val runnable = Runnable {
            pendingWakeGateRunnable = null
            if (canRunBackgroundWakeGate()) {
                startAudioGateThread()
            }
        }
        pendingWakeGateRunnable = runnable
        mainHandler.postDelayed(runnable, waitMs)
    }

    private fun canRunBackgroundWakeGate(): Boolean {
        if (isReleased ||
            !JarvisPrefs.isWakeWordEnabled(prefs) ||
            !hasRecordAudioPermission() ||
            bridge.isShieldHiddenNow() ||
            isExternalMicBusy ||
            isTtsSpeaking ||
            autonomousAgent.isRunning() ||
            listenMode != ListenMode.IDLE ||
            isRecognizerListening
        ) {
            return false
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return pm == null || pm.isInteractive
    }

    @SuppressLint("MissingPermission")
    private fun startAudioGateThread() {
        if (isAudioGateRunning || !canRunBackgroundWakeGate()) return
        isAudioGateRunning = true

        val thread = Thread({
            var recorder: AudioRecord? = null
            try {
                val minBufBytes = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(VAD_FRAME_SHORTS * 2)

                recorder = createGateAudioRecord(minBufBytes * 2)
                if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
                    runCatching { recorder?.release() }
                    isAudioGateRunning = false
                    return@Thread
                }
                activeAudioRecord = recorder
                recorder.startRecording()

                val buffer = ShortArray(VAD_FRAME_SHORTS)
                var consecutiveVoiceFrames = 0

                while (isAudioGateRunning && !Thread.currentThread().isInterrupted && canRunBackgroundWakeGate()) {
                    val readCount = recorder.read(buffer, 0, buffer.size)
                    if (readCount <= 0) {
                        Thread.sleep(25L)
                        continue
                    }
                    val rms = computePcm16Rms(buffer, readCount)
                    if (rms >= VOICE_RMS_THRESHOLD) {
                        consecutiveVoiceFrames++
                        if (consecutiveVoiceFrames >= 2 &&
                            remainingCooldownMs(lastSpeechSessionEndElapsedMs, SystemClock.elapsedRealtime()) == 0L
                        ) {
                            break
                        }
                    } else {
                        consecutiveVoiceFrames = 0
                    }
                }
            } catch (_: InterruptedException) {
                // Gate stopped cleanly
            } catch (t: Throwable) {
                Log.w("JarvisVAD", "AudioRecord VAD gate stopped", t)
            } finally {
                val shouldLaunchSpeech = isAudioGateRunning && canRunBackgroundWakeGate()
                runCatching {
                    if (recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder.stop()
                    }
                }
                runCatching { recorder?.release() }
                if (activeAudioRecord === recorder) activeAudioRecord = null
                isAudioGateRunning = false
                audioGateThread = null

                if (shouldLaunchSpeech) {
                    mainHandler.post {
                        if (canRunBackgroundWakeGate()) {
                            startSpeechRecognitionOnMain(ListenMode.WAKE_WORD)
                        }
                    }
                }
            }
        }, "JarvisAudioGate").apply {
            isDaemon = true
        }
        audioGateThread = thread
        thread.start()
    }

    @SuppressLint("MissingPermission")
    private fun createGateAudioRecord(bufferSizeBytes: Int): AudioRecord? {
        val sources = listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        for (src in sources) {
            val candidate = runCatching {
                AudioRecord(
                    src,
                    SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSizeBytes
                )
            }.getOrNull()
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                return candidate
            }
            runCatching { candidate?.release() }
        }
        return null
    }

    private fun stopAudioGateInternal() {
        isAudioGateRunning = false
        runCatching {
            val rec = activeAudioRecord
            if (rec != null && rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                rec.stop()
            }
        }
        runCatching { activeAudioRecord?.release() }
        activeAudioRecord = null
        audioGateThread?.interrupt()
        audioGateThread = null
    }

    private fun destroySpeechRecognizerOnMain() {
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

    private fun startSpeechRecognitionOnMain(mode: ListenMode) {
        if (isReleased || bridge.isShieldHiddenNow()) return
        if (!SpeechRecognizer.isRecognitionAvailable(context)) return

        // Always destroy the previous SpeechRecognizer on Main thread before creating a new one
        destroySpeechRecognizerOnMain()

        val created = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        if (created == null) {
            listenMode = ListenMode.IDLE
            if (mode == ListenMode.WAKE_WORD) scheduleWakeGateAfterCooldown()
            return
        }

        speechRecognizer = created
        listenMode = mode
        wakeHandledInCurrentPass = false
        isRecognizerListening = true
        created.setRecognitionListener(sharedRecognitionListener)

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
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1800L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            } else {
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1600L)
            }
        }

        muteRecognizerStreams()
        runCatching { created.startListening(intent) }.onFailure { err ->
            Log.w("JarvisVoice", "SpeechRecognizer start failed", err)
            lastSpeechSessionEndElapsedMs = SystemClock.elapsedRealtime()
            destroySpeechRecognizerOnMain()
            listenMode = ListenMode.IDLE
            if (mode == ListenMode.WAKE_WORD) {
                scheduleWakeGateAfterCooldown()
            } else {
                updateHud(
                    recognizedText = "Mic Unavailable",
                    statusText = "Could not start voice listener.",
                    isCompleted = true,
                    isError = true,
                    autoDismissDelayMs = HUD_AUTO_DISMISS_MS
                )
            }
        }
    }

    private val sharedRecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            restoreRecognizerStreams()
        }

        override fun onBeginningOfSpeech() {}

        override fun onRmsChanged(rmsdB: Float) {
            if (listenMode == ListenMode.COMMAND_ACTIVE) {
                hudWaveformView?.updateRmsDb(rmsdB)
            }
        }

        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}

        override fun onPartialResults(partialResults: Bundle?) {
            val partials = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val bestPartial = partials.firstOrNull()?.trim().orEmpty()
            if (listenMode == ListenMode.COMMAND_ACTIVE && bestPartial.isNotEmpty()) {
                updateHud(
                    recognizedText = "\"$bestPartial\"",
                    statusText = "Listening...",
                    isCompleted = false
                )
                return
            }
            if (listenMode == ListenMode.WAKE_WORD && !wakeHandledInCurrentPass) {
                for (candidate in partials) {
                    val wakeMatch = JarvisPrefs.detectWakeWordAndExtractCommand(candidate)
                    if (wakeMatch.detected && wakeMatch.trailingCommand.isEmpty()) {
                        wakeHandledInCurrentPass = true
                        lastSpeechSessionEndElapsedMs = SystemClock.elapsedRealtime()
                        destroySpeechRecognizerOnMain()
                        listenMode = ListenMode.IDLE
                        transitionWakeToInteractiveHud()
                        return
                    }
                }
            }
        }

        override fun onResults(results: Bundle?) {
            val modeAtResult = listenMode
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val bestText = matches.firstOrNull()?.trim().orEmpty()
            lastSpeechSessionEndElapsedMs = SystemClock.elapsedRealtime()
            destroySpeechRecognizerOnMain()
            listenMode = ListenMode.IDLE

            if (modeAtResult == ListenMode.WAKE_WORD) {
                if (wakeHandledInCurrentPass) return
                val wakeMatch = matches
                    .map { JarvisPrefs.detectWakeWordAndExtractCommand(it) }
                    .firstOrNull { it.detected }
                if (wakeMatch != null) {
                    if (wakeMatch.trailingCommand.isNotBlank()) {
                        handleSpokenCommand(wakeMatch.trailingCommand)
                    } else {
                        transitionWakeToInteractiveHud()
                    }
                } else {
                    scheduleWakeGateAfterCooldown()
                }
            } else if (modeAtResult == ListenMode.COMMAND_ACTIVE) {
                if (bestText.isNotEmpty()) {
                    handleSpokenCommand(bestText)
                } else {
                    updateHud(
                        recognizedText = "No speech detected",
                        statusText = "Try speaking again",
                        isCompleted = true,
                        autoDismissDelayMs = HUD_AUTO_DISMISS_MS
                    )
                    scheduleWakeGateAfterCooldown()
                }
            }
        }

        override fun onError(error: Int) {
            val modeAtError = listenMode
            lastSpeechSessionEndElapsedMs = SystemClock.elapsedRealtime()
            destroySpeechRecognizerOnMain()
            listenMode = ListenMode.IDLE

            if (modeAtError == ListenMode.WAKE_WORD) {
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    return
                }
                // Silently ignore Error 5 (CLIENT), Error 6 (SPEECH_TIMEOUT), and Error 7 (NO_MATCH) in background mode
                if (shouldIgnoreBackgroundSpeechError(error)) {
                    scheduleWakeGateAfterCooldown()
                } else {
                    scheduleWakeGateAfterCooldown()
                }
            } else if (modeAtError == ListenMode.COMMAND_ACTIVE) {
                val friendlyMsg = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't catch that. Try again."
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Check internet for cloud speech."
                    else -> "Listener reset — tap gesture to retry."
                }
                updateHud(
                    recognizedText = "Jarvis",
                    statusText = friendlyMsg,
                    isCompleted = true,
                    isError = false,
                    autoDismissDelayMs = HUD_AUTO_DISMISS_MS
                )
                scheduleWakeGateAfterCooldown()
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun transitionWakeToInteractiveHud() {
        updateHud(
            recognizedText = "\"Hey Jarvis\"",
            statusText = "Ready — speak command...",
            isCompleted = false
        )
        val cooldownWait = remainingCooldownMs(
            lastSessionEndElapsedMs = lastSpeechSessionEndElapsedMs,
            nowElapsedMs = SystemClock.elapsedRealtime()
        ).coerceAtLeast(300L)
        mainHandler.postDelayed({
            if (!isReleased && !bridge.isShieldHiddenNow()) {
                startSpeechRecognitionOnMain(ListenMode.COMMAND_ACTIVE)
            }
        }, cooldownWait)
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
                val statusOverride = executeSystemControl(parsed.controlType)
                finishInstantCommand(commandText, statusOverride ?: parsed.spokenReply, isError = false)
            }
            is JarvisParsedCommand.FloatingShortcut -> {
                bridge.executeFloatingShortcut(parsed.actionId)
                finishInstantCommand(commandText, parsed.spokenReply, isError = false)
            }
            is JarvisParsedCommand.CallContact -> {
                val (ok, msg) = SmartDotAccessibilityService.launchCallOrDial(context, parsed.contactQuery)
                finishInstantCommand(commandText, msg, isError = !ok)
            }
            is JarvisParsedCommand.OpenApp -> {
                val launched = SmartDotAccessibilityService.launchAppByName(context, parsed.appQuery)
                val msg = if (launched != null) {
                    if (JarvisPrefs.containsDevanagari(commandText)) {
                        "${launched.label} खोल रहा हूँ..."
                    } else {
                        "Opening ${launched.label}..."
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
                updateHud(
                    recognizedText = "\"${parsed.goal}\"",
                    statusText = "Thinking with Gemini...",
                    isCompleted = false
                )
                activeGoalJob?.cancel()
                activeGoalJob = serviceScope.launch {
                    autonomousAgent.runGoal(
                        goal = parsed.goal,
                        apiKey = apiKey,
                        context = context,
                        host = this@JarvisVoiceController
                    )
                    withContext(Dispatchers.Main) {
                        scheduleWakeGateAfterCooldown()
                    }
                }
            }
        }
    }

    private fun finishInstantCommand(recognizedText: String, replyText: String, isError: Boolean) {
        serviceScope.launch(Dispatchers.Main) {
            updateHud(
                recognizedText = "\"$recognizedText\"",
                statusText = replyText,
                isCompleted = true,
                isError = isError,
                autoDismissDelayMs = HUD_AUTO_DISMISS_MS
            )
            speakAndAwaitIfEnabled(replyText)
            scheduleWakeGateAfterCooldown()
        }
    }

    private fun executeSystemControl(type: JarvisSystemControlType): String? {
        val am = audioManager
        return when (type) {
            JarvisSystemControlType.TAKE_SCREENSHOT -> {
                bridge.takeScreenshotFromJarvis()
                null
            }
            JarvisSystemControlType.LOCK_SCREEN -> {
                bridge.lockScreenFromJarvis()
                null
            }
            JarvisSystemControlType.TORCH_ON -> {
                bridge.toggleOrSetTorch(true)
                null
            }
            JarvisSystemControlType.TORCH_OFF -> {
                bridge.toggleOrSetTorch(false)
                null
            }
            JarvisSystemControlType.TORCH_TOGGLE -> {
                bridge.toggleOrSetTorch(null)
                null
            }
            JarvisSystemControlType.VOLUME_UP -> {
                am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                null
            }
            JarvisSystemControlType.VOLUME_DOWN -> {
                am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                null
            }
            JarvisSystemControlType.VOLUME_MAX -> {
                am?.let {
                    val maxVol = it.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    runCatching { it.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol, AudioManager.FLAG_SHOW_UI) }
                }
                null
            }
            JarvisSystemControlType.VOLUME_MUTE -> {
                am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                null
            }
            JarvisSystemControlType.VOLUME_PANEL -> {
                bridge.openVolumePanelFromJarvis()
                null
            }
            JarvisSystemControlType.BRIGHTNESS_UP -> {
                val stepped = bridge.adjustBrightnessFromJarvis(+38)
                stepped?.let { "Brightness ${(it * 100 / 255)}%" }
            }
            JarvisSystemControlType.BRIGHTNESS_DOWN -> {
                val stepped = bridge.adjustBrightnessFromJarvis(-38)
                stepped?.let { "Brightness ${(it * 100 / 255)}%" }
            }
            JarvisSystemControlType.WIFI_PANEL -> {
                bridge.openWifiPanelFromJarvis()
                null
            }
            JarvisSystemControlType.BLUETOOTH_PANEL -> {
                bridge.openBluetoothPanelFromJarvis()
                null
            }
            JarvisSystemControlType.MEDIA_PLAY_PAUSE -> {
                dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                null
            }
            JarvisSystemControlType.MEDIA_NEXT -> {
                dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_NEXT)
                null
            }
            JarvisSystemControlType.MEDIA_PREVIOUS -> {
                dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                null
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
                tts.setSpeechRate(0.95f)
                tts.setPitch(1.0f)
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
                hudWaveformView?.setAnimating(true)
            }
        }
    }

    override fun updateHud(
        recognizedText: String,
        statusText: String,
        isCompleted: Boolean,
        isError: Boolean,
        autoDismissDelayMs: Long
    ) {
        if (isReleased || bridge.isShieldHiddenNow()) return
        mainHandler.post {
            if (isReleased || bridge.isShieldHiddenNow()) return@post
            hudAutoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
            hudAutoDismissRunnable = null

            val accent = if (isError) Color.parseColor("#EF4444") else bridge.getAccentColorNow()
            val statusColor = if (isError) Color.parseColor("#FCA5A5") else Color.parseColor("#38BDF8")

            val container = hudContainerView
            val line1 = hudLine1Text
            val line2 = hudLine2Text
            val waveform = hudWaveformView

            if (container != null && container.isAttachedToWindow && line1 != null && line2 != null) {
                line1.text = recognizedText
                line2.text = statusText
                line2.setTextColor(statusColor)
                waveform?.setAccentColor(accent)
                waveform?.setAnimating(!isCompleted)
                (container.background as? GradientDrawable)?.setStroke(dp(1.2f), accent)
                container.animate().cancel()
                container.alpha = 1f
                container.visibility = View.VISIBLE
            } else {
                createAndAttachHudLocked(
                    recognizedText = recognizedText,
                    statusText = statusText,
                    accentColor = accent,
                    statusColor = statusColor,
                    isAnimating = !isCompleted
                )
            }

            if (isCompleted) {
                val delayMs = autoDismissDelayMs.coerceAtLeast(1500L)
                val dismissTask = Runnable { dismissHudSmoothly() }
                hudAutoDismissRunnable = dismissTask
                mainHandler.postDelayed(dismissTask, delayMs)
            }
        }
    }

    override suspend fun speakForAgent(text: String) {
        speakAndAwaitIfEnabled(text)
    }

    override fun openAppByName(appName: String): Boolean {
        return SmartDotAccessibilityService.launchAppByName(context, appName) != null
    }

    override fun openFloatingBrowserUrl(url: String): Boolean {
        val openedFloating = bridge.openFloatingBrowserUrlFromJarvis(url)
        if (openedFloating) return true
        return runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            true
        }.getOrDefault(false)
    }

    override fun getActiveFloatingWebView(): WebView? {
        return bridge.getActiveFloatingWebViewForJarvis()
    }

    // ---- Futuristic Bottom HUD Window Creation & Dismissal ----

    private fun createAndAttachHudLocked(
        recognizedText: String,
        statusText: String,
        accentColor: Int,
        statusColor: Int,
        isAnimating: Boolean
    ) {
        val screenW = context.resources.displayMetrics.widthPixels
        val hudWidth = (screenW * 0.92f).toInt().coerceAtLeast(dp(260f))

        val waveform = JarvisWaveformView(context).apply {
            tag = "jarvis_hud_waveform"
            setAccentColor(accentColor)
            setAnimating(isAnimating)
        }
        val line1 = TextView(context).apply {
            tag = "jarvis_hud_recognized_text"
            text = recognizedText
            textSize = 13.5f
            setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val line2 = TextView(context).apply {
            tag = "jarvis_hud_status_text"
            text = statusText
            textSize = 12f
            setTextColor(statusColor)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2f), 0, 0)
        }

        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(line1)
            addView(line2)
        }

        val stopButton = TextView(context).apply {
            tag = "jarvis_hud_stop_btn"
            text = "✕"
            textSize = 15f
            setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#F8FAFC"))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#334155"))
                setStroke(dp(1f), Color.parseColor("#64748B"))
            }
            contentDescription = "Stop Jarvis"
            setOnClickListener {
                stopActiveCommandOrAgent()
                dismissHudImmediate()
                scheduleWakeGateAfterCooldown()
            }
        }

        val container = LinearLayout(context).apply {
            tag = "jarvis_bottom_hud"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), dp(10f), dp(10f), dp(10f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20f).toFloat()
                setColor(Color.parseColor("#EA0B1220"))
                setStroke(dp(1.2f), accentColor)
            }
            alpha = 0f
            addView(waveform, LinearLayout.LayoutParams(dp(36f), dp(28f)).apply {
                marginEnd = dp(12f)
            })
            addView(textColumn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10f)
            })
            addView(stopButton, LinearLayout.LayoutParams(dp(48f), dp(48f)))
        }

        val lp = WindowManager.LayoutParams(
            hudWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(40f)
        }

        runCatching {
            container.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            windowManager.addView(container, lp)
            hudContainerView = container
            hudWaveformView = waveform
            hudLine1Text = line1
            hudLine2Text = line2
            container.animate().alpha(1f).setDuration(160L).start()
        }
    }

    private fun dismissHudSmoothly() {
        hudAutoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        hudAutoDismissRunnable = null
        mainHandler.post {
            val view = hudContainerView ?: return@post
            hudWaveformView?.setAnimating(false)
            if (!view.isAttachedToWindow) {
                clearHudRefs()
                return@post
            }
            view.animate()
                .alpha(0f)
                .setDuration(200L)
                .withEndAction {
                    runCatching {
                        if (view.isAttachedToWindow) windowManager.removeView(view)
                    }
                    clearHudRefs()
                }
                .start()
        }
    }

    private fun dismissHudImmediate() {
        hudAutoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        hudAutoDismissRunnable = null
        mainHandler.post {
            hudWaveformView?.setAnimating(false)
            hudContainerView?.let { view ->
                view.animate().cancel()
                if (view.isAttachedToWindow) runCatching { windowManager.removeView(view) }
            }
            clearHudRefs()
        }
    }

    private fun clearHudRefs() {
        hudContainerView = null
        hudWaveformView = null
        hudLine1Text = null
        hudLine2Text = null
    }

    private fun overlayType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun dp(value: Float): Int = (value * context.resources.displayMetrics.density).toInt()

    fun release() {
        isReleased = true
        stopActiveCommandOrAgent()
        dismissHudImmediate()
        restoreRecognizerStreams()
        runCatching { textToSpeech?.stop() }
        runCatching { textToSpeech?.shutdown() }
        textToSpeech = null
        isTtsReady = false
    }
}
