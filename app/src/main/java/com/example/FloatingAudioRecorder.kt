package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.MediaScannerConnection
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.MediaStore
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.max

/**
 * Movable Floating MP3 Audio Recorder window featuring:
 * - Independent System Sound (Internal Audio via AudioPlaybackCapture + 200% boost + soft-clipping) ON/OFF toggle
 * - Independent Microphone Sound ON/OFF toggle
 * - Start, Pause/Resume, and Save controls with live timer & status
 * - Direct pure-Kotlin MPEG-1 Layer III (.mp3) output saved to Music/SmartShortcuts
 */
object FloatingAudioRecorder {

    enum class RecorderState {
        IDLE,
        RECORDING,
        PAUSED
    }

    const val WINDOW_ID = "floating_audio_recorder"
    const val PURPOSE_AUDIO_CAPTURE = "audio_capture"
    const val PREF_REC_SYSTEM_SOUND = "mp3_rec_system_sound_enabled"
    const val PREF_REC_MIC_SOUND = "mp3_rec_mic_sound_enabled"
    const val PREFERRED_SAMPLE_RATE = 48000
    const val FALLBACK_SAMPLE_RATE = 44100
    const val BITRATE_KBPS = 192
    const val CHANNELS = 2
    const val CAPTURE_QUEUE_CAPACITY = 64
    private const val FRAME_SAMPLES = Mp3AudioEncoder.SAMPLES_PER_FRAME
    private const val FRAME_SHORTS_STEREO = FRAME_SAMPLES * CHANNELS

    @Volatile
    var activeSampleRate: Int = PREFERRED_SAMPLE_RATE
        private set

    @Volatile
    var state: RecorderState = RecorderState.IDLE
        private set

    @Volatile
    var isSystemSoundEnabled: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    @Volatile
    var isMicEnabled: Boolean = true

    @Volatile
    private var mediaProjection: MediaProjection? = null

    @Volatile
    private var pendingProjectionResultCode: Int = Activity.RESULT_CANCELED

    @Volatile
    private var pendingProjectionData: Intent? = null

    @Volatile
    private var isCaptureThreadRunning = false

    @Volatile
    private var encodedSamplesCount: Long = 0L

    @Volatile
    private var lastSavedMessage: String? = null

    private var captureThread: Thread? = null
    private var encodeThread: Thread? = null
    private var tempMp3File: File? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var uiRefreshCallback: (() -> Unit)? = null

    // Injectable callbacks provided by FloatingService
    internal var projectionPromptLauncher: ((Context, Boolean) -> Unit)? = null
    internal var foregroundUpgradeCallback: ((Context, Boolean, Boolean) -> Unit)? = null

    // Test hook for custom capture backend in unit/Robolectric tests
    internal var testModeNoHardwareCapture: Boolean = false

    private val tickerRunnable = object : Runnable {
        override fun run() {
            uiRefreshCallback?.invoke()
            if (state == RecorderState.RECORDING) {
                mainHandler.postDelayed(this, 250L)
            }
        }
    }

    private fun dp(context: Context, value: Float): Int =
        (value * context.resources.displayMetrics.density.coerceAtLeast(1f)).toInt()

    fun formatDurationSeconds(totalSeconds: Long): String {
        val secs = totalSeconds.coerceAtLeast(0L)
        val hours = secs / 3600L
        val mins = (secs % 3600L) / 60L
        val remSecs = secs % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, mins, remSecs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, remSecs)
        }
    }

    fun getElapsedMs(): Long = (encodedSamplesCount * 1000L) / activeSampleRate.coerceAtLeast(FALLBACK_SAMPLE_RATE)

    fun hasSystemSoundSupport(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    fun hasActiveProjection(): Boolean = mediaProjection != null ||
        (pendingProjectionResultCode == Activity.RESULT_OK && pendingProjectionData != null)

    fun loadPrefs(context: Context) {
        val prefs = context.getSharedPreferences(SelectionToolbarHelper.PREFS_NAME, Context.MODE_PRIVATE)
        val sysSupported = hasSystemSoundSupport()
        isSystemSoundEnabled = sysSupported && prefs.getBoolean(PREF_REC_SYSTEM_SOUND, sysSupported)
        isMicEnabled = prefs.getBoolean(PREF_REC_MIC_SOUND, true)
    }

    private fun saveTogglePrefs(context: Context) {
        val prefs = context.getSharedPreferences(SelectionToolbarHelper.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(PREF_REC_SYSTEM_SOUND, isSystemSoundEnabled)
            .putBoolean(PREF_REC_MIC_SOUND, isMicEnabled)
            .apply()
    }

    fun onMediaProjectionGranted(context: Context, resultCode: Int, data: Intent?) {
        if (resultCode == Activity.RESULT_OK && data != null) {
            pendingProjectionResultCode = resultCode
            pendingProjectionData = data
            val startTriggered = beginRecordingInternal(context.applicationContext ?: context)
            if (!startTriggered) {
                mainHandler.post { uiRefreshCallback?.invoke() }
            }
        } else {
            mainHandler.post {
                Toast.makeText(
                    context,
                    "System audio capture permission denied",
                    Toast.LENGTH_SHORT
                ).show()
                uiRefreshCallback?.invoke()
            }
        }
    }

    @SuppressLint("SetTextI18n")
    fun openWindow(
        context: Context,
        manager: FloatingWindowManager,
        accentColor: Int,
        onEnsureFgsForAudio: ((needsProjection: Boolean, needsMic: Boolean) -> Unit)? = null
    ): FloatingWindowManager.ManagedWindow? {
        loadPrefs(context)
        if (onEnsureFgsForAudio != null) {
            foregroundUpgradeCallback = { _, needsProj, needsMic ->
                onEnsureFgsForAudio(needsProj, needsMic)
            }
        }

        return manager.openOrFocusWindow(
            windowId = WINDOW_ID,
            title = "MP3 Audio Recorder",
            accentColor = accentColor,
            iconRes = android.R.drawable.ic_btn_speak_now,
            requiresTextInput = false
        ) { managed ->
            val container = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#161822"))
                setLayerType(View.LAYER_TYPE_HARDWARE, null)
                setPadding(dp(context, 12f), dp(context, 10f), dp(context, 12f), dp(context, 12f))
            }

            // Timer & Live Status Card
            val statusCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(context, 12f), dp(context, 12f), dp(context, 12f), dp(context, 12f))
                background = GradientDrawable().apply {
                    cornerRadius = dp(context, 12f).toFloat()
                    setColor(Color.parseColor("#1E293B"))
                    setStroke(dp(context, 1f), Color.argb(95, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor)))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(context, 10f)
                }
            }

            val tvTimer = TextView(context).apply {
                tag = "fw_audio_recorder_timer"
                text = "00:00"
                textSize = 32f
                typeface = android.graphics.Typeface.MONOSPACE
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            }

            val tvStatus = TextView(context).apply {
                tag = "fw_audio_recorder_status"
                text = "Ready • Stereo MP3 (${if (activeSampleRate == 48000) "48 kHz" else "44.1 kHz"} / 192 kbps)"
                textSize = 12f
                setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
                setTextColor(accentColor)
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(context, 4f)
                }
            }

            val tvSourceBadge = TextView(context).apply {
                tag = "fw_audio_recorder_source_badge"
                textSize = 11f
                setTextColor(Color.parseColor("#CBD5E1"))
                gravity = Gravity.CENTER
                setPadding(dp(context, 8f), dp(context, 4f), dp(context, 8f), dp(context, 4f))
                background = GradientDrawable().apply {
                    cornerRadius = dp(context, 8f).toFloat()
                    setColor(Color.parseColor("#0F172A"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(context, 6f)
                }
            }

            statusCard.addView(tvTimer)
            statusCard.addView(tvStatus)
            statusCard.addView(tvSourceBadge)

            // Source Toggles Card
            val togglesCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(context, 10f), dp(context, 8f), dp(context, 10f), dp(context, 8f))
                background = GradientDrawable().apply {
                    cornerRadius = dp(context, 10f).toFloat()
                    setColor(Color.parseColor("#1E293B"))
                    setStroke(1, Color.argb(65, 148, 163, 184))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(context, 10f)
                }
            }

            val switchSystem = Switch(context).apply {
                tag = "fw_rec_toggle_system"
                text = if (hasSystemSoundSupport()) {
                    "🔊 System Sound (200% Boost)"
                } else {
                    "🔊 System Sound (Android 10+)"
                }
                textSize = 12.5f
                setTextColor(Color.WHITE)
                isEnabled = hasSystemSoundSupport()
                isChecked = isSystemSoundEnabled
                setPadding(dp(context, 4f), dp(context, 6f), dp(context, 4f), dp(context, 6f))
            }

            val switchMic = Switch(context).apply {
                tag = "fw_rec_toggle_mic"
                text = "🎙️ Microphone Sound"
                textSize = 12.5f
                setTextColor(Color.WHITE)
                isChecked = isMicEnabled
                setPadding(dp(context, 4f), dp(context, 6f), dp(context, 4f), dp(context, 6f))
            }

            togglesCard.addView(switchSystem)
            togglesCard.addView(switchMic)

            // Controls Row: Start | Pause/Resume | Save MP3
            val controlsRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            fun makeControlButton(label: String, btnTag: String, bgColor: Int, textColor: Int): TextView {
                return TextView(context).apply {
                    tag = btnTag
                    text = label
                    textSize = 12.5f
                    setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
                    setTextColor(textColor)
                    gravity = Gravity.CENTER
                    setPadding(dp(context, 8f), dp(context, 10f), dp(context, 8f), dp(context, 10f))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(context, 10f).toFloat()
                        setColor(bgColor)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f
                    )
                }
            }

            val btnStart = makeControlButton("▶ Start", "fw_rec_btn_start", accentColor, Color.BLACK).apply {
                (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(context, 6f)
            }
            val btnPause = makeControlButton("⏸ Pause", "fw_rec_btn_pause", Color.parseColor("#334155"), Color.WHITE).apply {
                (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(context, 6f)
            }
            val btnSave = makeControlButton("💾 Save MP3", "fw_rec_btn_save", Color.parseColor("#10B981"), Color.BLACK)

            controlsRow.addView(btnStart)
            controlsRow.addView(btnPause)
            controlsRow.addView(btnSave)

            fun styleControlBtn(btn: TextView, enabled: Boolean, activeBg: Int, activeFg: Int) {
                btn.isEnabled = enabled
                btn.alpha = if (enabled) 1f else 0.42f
                (btn.background as? GradientDrawable)?.setColor(
                    if (enabled) activeBg else Color.parseColor("#1E293B")
                )
                btn.setTextColor(if (enabled) activeFg else Color.parseColor("#64748B"))
            }

            fun updateUi() {
                val elapsedSecs = getElapsedMs() / 1000L
                tvTimer.text = formatDurationSeconds(elapsedSecs)
                switchSystem.isChecked = isSystemSoundEnabled
                switchMic.isChecked = isMicEnabled

                val sourceText = when {
                    isSystemSoundEnabled && isMicEnabled -> "🔊 System 200% + 🎙️ Mic"
                    isSystemSoundEnabled -> "🔊 System Sound Only (200% Boost)"
                    isMicEnabled -> "🎙️ Microphone Only"
                    else -> "⚠ Select at least one audio source"
                }
                tvSourceBadge.text = sourceText

                val rateLabel = if (activeSampleRate == 48000) "48 kHz" else "44.1 kHz"
                when (state) {
                    RecorderState.IDLE -> {
                        tvStatus.text = lastSavedMessage ?: "Ready • Studio $rateLabel 192 kbps MP3"
                        tvStatus.setTextColor(accentColor)
                        styleControlBtn(btnStart, true, accentColor, Color.BLACK)
                        btnPause.text = "⏸ Pause"
                        styleControlBtn(btnPause, false, Color.parseColor("#334155"), Color.WHITE)
                        styleControlBtn(btnSave, false, Color.parseColor("#10B981"), Color.BLACK)
                    }
                    RecorderState.RECORDING -> {
                        tvStatus.text = "● Recording Studio $rateLabel 192 kbps MP3..."
                        tvStatus.setTextColor(Color.parseColor("#F87171"))
                        styleControlBtn(btnStart, false, accentColor, Color.BLACK)
                        btnPause.text = "⏸ Pause"
                        styleControlBtn(btnPause, true, Color.parseColor("#F59E0B"), Color.BLACK)
                        styleControlBtn(btnSave, true, Color.parseColor("#10B981"), Color.BLACK)
                    }
                    RecorderState.PAUSED -> {
                        tvStatus.text = "⏸ Paused • Tap Resume or Save MP3"
                        tvStatus.setTextColor(Color.parseColor("#FBBF24"))
                        styleControlBtn(btnStart, false, accentColor, Color.BLACK)
                        btnPause.text = "▶ Resume"
                        styleControlBtn(btnPause, true, accentColor, Color.BLACK)
                        styleControlBtn(btnSave, true, Color.parseColor("#10B981"), Color.BLACK)
                    }
                }
            }

            uiRefreshCallback = { updateUi() }

            switchSystem.setOnCheckedChangeListener { _, checked ->
                if (checked && !hasSystemSoundSupport()) {
                    switchSystem.isChecked = false
                    Toast.makeText(context, "System sound requires Android 10+", Toast.LENGTH_SHORT).show()
                    return@setOnCheckedChangeListener
                }
                isSystemSoundEnabled = checked
                saveTogglePrefs(context)
                if (checked && state != RecorderState.IDLE && !hasActiveProjection()) {
                    requestSystemCaptureConsent(context)
                }
                updateUi()
            }

            switchMic.setOnCheckedChangeListener { _, checked ->
                isMicEnabled = checked
                saveTogglePrefs(context)
                if (checked && !hasMicPermission(context)) {
                    requestMicPermission(context) { granted ->
                        if (!granted) {
                            isMicEnabled = false
                            saveTogglePrefs(context)
                        }
                        mainHandler.post { updateUi() }
                    }
                }
                updateUi()
            }

            btnStart.setOnClickListener {
                startRecording(context)
                updateUi()
            }

            btnPause.setOnClickListener {
                togglePauseResume()
                updateUi()
            }

            btnSave.setOnClickListener {
                saveAndStop(context) {
                    mainHandler.post { updateUi() }
                }
                updateUi()
            }

            container.addView(statusCard)
            container.addView(togglesCard)
            container.addView(controlsRow)

            updateUi()
            if (state == RecorderState.RECORDING) {
                mainHandler.removeCallbacks(tickerRunnable)
                mainHandler.postDelayed(tickerRunnable, 250L)
            }
            val onClose: () -> Unit = {
                uiRefreshCallback = null
                mainHandler.removeCallbacks(tickerRunnable)
            }
            container to onClose
        }
    }

    fun hasMicPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestMicPermission(context: Context, callback: (Boolean) -> Unit) {
        MediaPermissionActivity.launchPermissionPrompt(
            context = context,
            permissions = arrayOf(Manifest.permission.RECORD_AUDIO),
            onResult = callback
        )
    }

    private fun requestSystemCaptureConsent(context: Context) {
        val customLauncher = projectionPromptLauncher
        if (customLauncher != null) {
            customLauncher(context, isMicEnabled)
            return
        }
        val intent = Intent(context, ScreenRecordPermissionActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(ScreenRecordPermissionActivity.EXTRA_PURPOSE, PURPOSE_AUDIO_CAPTURE)
            putExtra(ScreenRecordPermissionActivity.EXTRA_REQUEST_MIC, isMicEnabled)
        }
        context.startActivity(intent)
    }

    fun startRecording(context: Context): Boolean {
        if (state != RecorderState.IDLE) return true
        if (!isSystemSoundEnabled && !isMicEnabled) {
            Toast.makeText(
                context,
                "Enable System Sound or Microphone first",
                Toast.LENGTH_SHORT
            ).show()
            return false
        }
        if (isSystemSoundEnabled && !hasSystemSoundSupport()) {
            isSystemSoundEnabled = false
        }

        val appCtx = context.applicationContext ?: context
        if (isMicEnabled && !hasMicPermission(appCtx)) {
            requestMicPermission(appCtx) { granted ->
                if (granted) {
                    mainHandler.post { startRecordingAfterMicCheck(appCtx) }
                } else {
                    mainHandler.post {
                        Toast.makeText(
                            appCtx,
                            "Microphone permission denied",
                            Toast.LENGTH_SHORT
                        ).show()
                        uiRefreshCallback?.invoke()
                    }
                }
            }
            return false
        }
        return startRecordingAfterMicCheck(appCtx)
    }

    private fun startRecordingAfterMicCheck(context: Context): Boolean {
        if (isSystemSoundEnabled && !hasActiveProjection() && !testModeNoHardwareCapture) {
            requestSystemCaptureConsent(context)
            return false
        }
        return beginRecordingInternal(context)
    }

    private fun beginRecordingInternal(context: Context): Boolean {
        if (state != RecorderState.IDLE) return true
        if (!isSystemSoundEnabled && !isMicEnabled) return false

        lastSavedMessage = null
        encodedSamplesCount = 0L

        if (!testModeNoHardwareCapture) {
            foregroundUpgradeCallback?.invoke(context, isSystemSoundEnabled, isMicEnabled)
        }

        val cacheDir = File(context.cacheDir, "mp3_temp").apply { mkdirs() }
        val tmpFile = File(cacheDir, "rec_${System.currentTimeMillis()}.mp3")
        tempMp3File = tmpFile

        if (testModeNoHardwareCapture) {
            state = RecorderState.RECORDING
            mainHandler.removeCallbacks(tickerRunnable)
            mainHandler.post(tickerRunnable)
            return true
        }

        val projectionObj = if (isSystemSoundEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ensureMediaProjection(context)
        } else {
            null
        }

        if (isSystemSoundEnabled && projectionObj == null) {
            Toast.makeText(context, "Unable to initialize System Sound capture", Toast.LENGTH_SHORT).show()
            if (!isMicEnabled) return false
        }

        state = RecorderState.RECORDING
        isCaptureThreadRunning = true
        mainHandler.removeCallbacks(tickerRunnable)
        mainHandler.post(tickerRunnable)

        captureThread = thread(start = true, name = "SmartDotMp3Capture") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            runCaptureLoop(context, projectionObj, tmpFile)
        }
        return true
    }

    private fun ensureMediaProjection(context: Context): MediaProjection? {
        mediaProjection?.let { return it }
        val data = pendingProjectionData ?: return null
        if (pendingProjectionResultCode != Activity.RESULT_OK) return null
        return runCatching {
            val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mgr.getMediaProjection(pendingProjectionResultCode, data)?.also { proj ->
                proj.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        mediaProjection = null
                    }
                }, mainHandler)
                mediaProjection = proj
            }
        }.onFailure { e ->
            Log.e("FloatingAudioRecorder", "Failed obtaining MediaProjection", e)
            pendingProjectionData = null
            pendingProjectionResultCode = Activity.RESULT_CANCELED
        }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun createSystemAudioRecord(projection: MediaProjection, targetRate: Int): AudioRecord? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(
                targetRate,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return null
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(targetRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val record = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(max(minBuf * 8, FRAME_SHORTS_STEREO * 12))
                .setAudioPlaybackCaptureConfig(config)
                .build()
            if (record.state == AudioRecord.STATE_INITIALIZED) {
                record
            } else {
                runCatching { record.release() }
                null
            }
        }.onFailure { e ->
            Log.w("FloatingAudioRecorder", "System AudioRecord init failed at $targetRate Hz", e)
        }.getOrNull()
    }

    private data class MicCaptureHandle(
        val record: AudioRecord,
        val channelCount: Int,
        val sampleRate: Int
    )

    @SuppressLint("MissingPermission")
    private fun createMicAudioRecord(context: Context, preferredRate: Int = PREFERRED_SAMPLE_RATE): MicCaptureHandle? {
        if (!hasMicPermission(context)) return null
        val rates = if (preferredRate == PREFERRED_SAMPLE_RATE) {
            listOf(PREFERRED_SAMPLE_RATE, FALLBACK_SAMPLE_RATE)
        } else {
            listOf(preferredRate, FALLBACK_SAMPLE_RATE).distinct()
        }
        val sources = listOf(
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        val masks = listOf(
            AudioFormat.CHANNEL_IN_STEREO to 2,
            AudioFormat.CHANNEL_IN_MONO to 1
        )
        for (rate in rates) {
            for ((mask, chCount) in masks) {
                val minBuf = AudioRecord.getMinBufferSize(
                    rate,
                    mask,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuf <= 0) continue
                val bufBytes = max(minBuf * 8, FRAME_SAMPLES * chCount * 12)
                for (src in sources) {
                    val candidate = runCatching {
                        AudioRecord(
                            src,
                            rate,
                            mask,
                            AudioFormat.ENCODING_PCM_16BIT,
                            bufBytes
                        )
                    }.getOrNull()
                    if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                        return MicCaptureHandle(candidate, chCount, rate)
                    }
                    runCatching { candidate?.release() }
                }
            }
        }
        Log.w("FloatingAudioRecorder", "Mic AudioRecord init failed across all sources/rates/masks")
        return null
    }

    private fun runCaptureLoop(context: Context, projection: MediaProjection?, outFile: File) {
        var sysRecord: AudioRecord? = null
        var micHandle: MicCaptureHandle? = null
        var fileStream: BufferedOutputStream? = null
        var localEncodeThread: Thread? = null
        val pcmQueue = LinkedBlockingQueue<ShortArray>(CAPTURE_QUEUE_CAPACITY)
        val stopSentinel = ShortArray(0)
        var sessionSampleRate = PREFERRED_SAMPLE_RATE

        try {
            if (isSystemSoundEnabled && projection != null) {
                sysRecord = createSystemAudioRecord(projection, PREFERRED_SAMPLE_RATE)
                    ?: createSystemAudioRecord(projection, FALLBACK_SAMPLE_RATE)?.also {
                        sessionSampleRate = FALLBACK_SAMPLE_RATE
                    }
                sysRecord?.startRecording()
                if (sysRecord != null) {
                    sessionSampleRate = sysRecord.sampleRate
                }
            }
            if (isMicEnabled) {
                micHandle = createMicAudioRecord(context, sessionSampleRate)
                micHandle?.record?.startRecording()
                if (sysRecord == null && micHandle != null) {
                    sessionSampleRate = micHandle.sampleRate
                }
            }
            activeSampleRate = sessionSampleRate
            mainHandler.post { uiRefreshCallback?.invoke() }

            if (sysRecord == null && micHandle == null) {
                Log.e("FloatingAudioRecorder", "Neither system nor mic AudioRecord could start")
                mainHandler.post {
                    state = RecorderState.IDLE
                    isCaptureThreadRunning = false
                    Toast.makeText(context, "Unable to open audio capture", Toast.LENGTH_SHORT).show()
                    uiRefreshCallback?.invoke()
                }
                return
            }

            fileStream = BufferedOutputStream(FileOutputStream(outFile), 64 * 1024)
            val encoder = Mp3AudioEncoder(
                outputStream = fileStream,
                sampleRate = sessionSampleRate,
                bitrateKbps = BITRATE_KBPS,
                channels = CHANNELS
            )

            localEncodeThread = thread(start = true, name = "SmartDotMp3Encode") {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                try {
                    while (true) {
                        val chunk = pcmQueue.poll(100L, TimeUnit.MILLISECONDS) ?: continue
                        if (chunk === stopSentinel) break
                        if (chunk.isNotEmpty()) {
                            encoder.writePcm(chunk, chunk.size)
                            encodedSamplesCount += chunk.size / CHANNELS
                        }
                    }
                    // Drain any residual buffers queued right before sentinel
                    while (true) {
                        val remaining = pcmQueue.poll() ?: break
                        if (remaining !== stopSentinel && remaining.isNotEmpty()) {
                            encoder.writePcm(remaining, remaining.size)
                            encodedSamplesCount += remaining.size / CHANNELS
                        }
                    }
                    encoder.finish()
                    fileStream.flush()
                } catch (e: Exception) {
                    Log.e("FloatingAudioRecorder", "Error in MP3 encoder consumer thread", e)
                }
            }
            encodeThread = localEncodeThread

            val sysBuf = ShortArray(FRAME_SHORTS_STEREO)
            val micBuf = ShortArray(FRAME_SHORTS_STEREO)

            while (isCaptureThreadRunning) {
                val wantSystem = isSystemSoundEnabled
                val wantMic = isMicEnabled

                // Dynamically start/stop mic or system capture if toggled during session
                if (wantMic && micHandle == null && hasMicPermission(context)) {
                    micHandle = createMicAudioRecord(context, sessionSampleRate)
                    micHandle?.record?.startRecording()
                } else if (!wantMic && micHandle != null) {
                    runCatching { micHandle?.record?.stop() }
                    runCatching { micHandle?.record?.release() }
                    micHandle = null
                }

                if (wantSystem && sysRecord == null && projection != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    sysRecord = createSystemAudioRecord(projection, sessionSampleRate)
                    sysRecord?.startRecording()
                } else if (!wantSystem && sysRecord != null) {
                    runCatching { sysRecord?.stop() }
                    runCatching { sysRecord?.release() }
                    sysRecord = null
                }

                val sysRead = if (sysRecord != null) {
                    sysRecord.read(sysBuf, 0, FRAME_SHORTS_STEREO, AudioRecord.READ_BLOCKING).coerceAtLeast(0)
                } else {
                    0
                }
                val activeMic = micHandle
                val micTargetShorts = if (activeMic != null) FRAME_SAMPLES * activeMic.channelCount else 0
                val micRead = if (activeMic != null && micTargetShorts > 0) {
                    activeMic.record.read(micBuf, 0, micTargetShorts, AudioRecord.READ_BLOCKING).coerceAtLeast(0)
                } else {
                    0
                }

                if (state == RecorderState.PAUSED) {
                    if (sysRead == 0 && micRead == 0) {
                        Thread.sleep(20L)
                    }
                    continue
                }

                val validSys = if (wantSystem && sysRead > 0) sysBuf else null
                val validMic = if (wantMic && micRead > 0) micBuf else null
                val mixed = AudioGainMixer.mixStereoPcm(
                    systemPcm = validSys,
                    systemShortCount = if (validSys != null) sysRead else 0,
                    systemChannels = CHANNELS,
                    micPcm = validMic,
                    micShortCount = if (validMic != null) micRead else 0,
                    micChannels = activeMic?.channelCount ?: 1,
                    systemGain = AudioGainMixer.SYSTEM_GAIN_BOOST,
                    micGain = AudioGainMixer.MIC_GAIN_DEFAULT
                )
                if (mixed.isNotEmpty()) {
                    if (!pcmQueue.offer(mixed)) {
                        // Drop oldest queued chunk only on extreme stall rather than blocking URGENT_AUDIO capture
                        pcmQueue.poll()
                        pcmQueue.offer(mixed)
                    }
                } else {
                    Thread.sleep(10L)
                }
            }

            if (!pcmQueue.offer(stopSentinel, 1000L, TimeUnit.MILLISECONDS)) {
                pcmQueue.clear()
                pcmQueue.offer(stopSentinel)
            }
            runCatching { localEncodeThread.join(2500L) }
        } catch (e: Exception) {
            Log.e("FloatingAudioRecorder", "Error during MP3 capture loop", e)
        } finally {
            runCatching { sysRecord?.stop() }
            runCatching { sysRecord?.release() }
            runCatching { micHandle?.record?.stop() }
            runCatching { micHandle?.record?.release() }
            runCatching { localEncodeThread?.join(1500L) }
            encodeThread = null
            runCatching { fileStream?.close() }
        }
    }

    fun togglePauseResume() {
        when (state) {
            RecorderState.RECORDING -> {
                state = RecorderState.PAUSED
                mainHandler.removeCallbacks(tickerRunnable)
                mainHandler.post { uiRefreshCallback?.invoke() }
            }
            RecorderState.PAUSED -> {
                state = RecorderState.RECORDING
                mainHandler.removeCallbacks(tickerRunnable)
                mainHandler.post(tickerRunnable)
            }
            RecorderState.IDLE -> Unit
        }
    }

    fun saveAndStop(context: Context, onSaved: ((Uri?) -> Unit)? = null) {
        if (state == RecorderState.IDLE && tempMp3File == null) {
            onSaved?.invoke(null)
            return
        }
        val appCtx = context.applicationContext ?: context
        state = RecorderState.IDLE
        isCaptureThreadRunning = false
        mainHandler.removeCallbacks(tickerRunnable)

        val threadToJoin = captureThread
        captureThread = null
        val encodeToJoin = encodeThread
        val sourceTemp = tempMp3File
        tempMp3File = null

        thread(start = true, name = "SmartDotMp3Save") {
            runCatching { threadToJoin?.join(2500L) }
            runCatching { encodeToJoin?.join(2500L) }
            val savedUri = if (sourceTemp != null && sourceTemp.exists() && sourceTemp.length() > 0L) {
                persistMp3ToMusicSmartShortcuts(appCtx, sourceTemp)
            } else if (testModeNoHardwareCapture) {
                val silentStereo = ShortArray(FRAME_SHORTS_STEREO)
                val bytes = Mp3AudioEncoder.encodeSamplesToByteArray(
                    samples = silentStereo,
                    sampleRate = activeSampleRate,
                    bitrateKbps = BITRATE_KBPS,
                    channels = CHANNELS
                )
                val fallbackTmp = File(appCtx.cacheDir, "test_mp3_${System.currentTimeMillis()}.mp3")
                fallbackTmp.writeBytes(bytes)
                val uri = persistMp3ToMusicSmartShortcuts(appCtx, fallbackTmp)
                runCatching { fallbackTmp.delete() }
                uri
            } else {
                null
            }
            if (sourceTemp != null) {
                runCatching { sourceTemp.delete() }
            }
            FloatingGalleryMusicHelper.cachedAudioTracks = null
            FloatingGalleryMusicHelper.cachedAllFiles = null

            val fileNameMsg = if (savedUri != null) {
                "Saved MP3 in Music/SmartShortcuts"
            } else {
                "Unable to save MP3 recording"
            }
            lastSavedMessage = fileNameMsg
            mainHandler.post {
                Toast.makeText(appCtx, fileNameMsg, Toast.LENGTH_LONG).show()
                uiRefreshCallback?.invoke()
                onSaved?.invoke(savedUri)
            }
        }
    }

    internal fun buildOutputFileName(timestampMs: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(timestampMs))
        return "SmartDot_Audio_$stamp.mp3"
    }

    internal fun persistMp3ToMusicSmartShortcuts(context: Context, tempFile: File): Uri? {
        val displayName = buildOutputFileName()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/mpeg")
                put(
                    MediaStore.Audio.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_MUSIC}/SmartShortcuts"
                )
                put(MediaStore.Audio.Media.IS_MUSIC, 1)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val inserted = runCatching {
                resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            }.getOrNull() ?: return saveToAppFallbackDir(context, tempFile, displayName)

            val copied = runCatching {
                resolver.openOutputStream(inserted)?.use { out ->
                    FileInputStream(tempFile).use { input ->
                        input.copyTo(out)
                    }
                } != null
            }.getOrDefault(false)

            return if (copied) {
                runCatching {
                    val done = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
                    resolver.update(inserted, done, null, null)
                }
                inserted
            } else {
                runCatching { resolver.delete(inserted, null, null) }
                saveToAppFallbackDir(context, tempFile, displayName)
            }
        } else {
            @Suppress("DEPRECATION")
            val musicRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
            val targetDir = File(musicRoot, "SmartShortcuts")
            if (targetDir.exists() || targetDir.mkdirs()) {
                val dest = File(targetDir, displayName)
                val ok = runCatching {
                    FileInputStream(tempFile).use { input ->
                        FileOutputStream(dest).use { out ->
                            input.copyTo(out)
                        }
                    }
                    MediaScannerConnection.scanFile(
                        context,
                        arrayOf(dest.absolutePath),
                        arrayOf("audio/mpeg"),
                        null
                    )
                    true
                }.getOrDefault(false)
                if (ok) return Uri.fromFile(dest)
            }
            return saveToAppFallbackDir(context, tempFile, displayName)
        }
    }

    private fun saveToAppFallbackDir(context: Context, tempFile: File, displayName: String): Uri? {
        val dir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir,
            "SmartShortcuts"
        ).apply { mkdirs() }
        val dest = File(dir, displayName)
        return runCatching {
            FileInputStream(tempFile).use { input ->
                FileOutputStream(dest).use { out ->
                    input.copyTo(out)
                }
            }
            Uri.fromFile(dest)
        }.getOrNull()
    }

    fun release(context: Context) {
        isCaptureThreadRunning = false
        mainHandler.removeCallbacks(tickerRunnable)
        uiRefreshCallback = null
        if (state != RecorderState.IDLE) {
            saveAndStop(context)
        }
        runCatching { captureThread?.join(1000L) }
        captureThread = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        pendingProjectionData = null
        pendingProjectionResultCode = Activity.RESULT_CANCELED
        projectionPromptLauncher = null
        foregroundUpgradeCallback = null
        state = RecorderState.IDLE
        encodedSamplesCount = 0L
    }
}
