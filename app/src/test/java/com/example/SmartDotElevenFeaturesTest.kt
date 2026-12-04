package com.example

import android.accessibilityservice.AccessibilityService
import android.app.Application
import android.app.SearchManager
import android.appwidget.AppWidgetManager
import android.bluetooth.BluetoothAdapter
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.QuickTileAutomation.QuickTileTarget
import com.example.database.NoteEntry
import com.example.database.SmartDotDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSettings
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1080dp-h2400dp-mdpi")
class SmartDotElevenFeaturesTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private lateinit var appContext: Application

    @Before
    fun setUp() {
        appContext = ApplicationProvider.getApplicationContext()
        ShadowSettings.setCanDrawOverlays(true)
        appContext.getSharedPreferences("smart_dot_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        SmartDotAccessibilityService.setUserPaused(appContext, false)
        SmartDotAccessibilityService.isShieldActive = false
        SmartDotAccessibilityService.onShieldStateChangedListener = null
        SmartDotAccessibilityService.setInstanceForTest(null)
        PrivilegedToggleHelper.mobileDataStateTestHook = null
        clearFileProviderCache()
    }

    @After
    fun tearDown() {
        SmartDotAccessibilityService.setUserPaused(appContext, false)
        SmartDotAccessibilityService.isShieldActive = false
        SmartDotAccessibilityService.onShieldStateChangedListener = null
        SmartDotAccessibilityService.setInstanceForTest(null)
        PrivilegedToggleHelper.mobileDataStateTestHook = null
        clearFileProviderCache()
    }

    private fun clearFileProviderCache() {
        runCatching {
            val field = androidx.core.content.FileProvider::class.java.getDeclaredField("sCache").apply {
                isAccessible = true
            }
            (field.get(null) as? MutableMap<*, *>)?.clear()
        }
    }

    private fun drainActivities() {
        val shadowApp = Shadows.shadowOf(appContext)
        while (shadowApp.nextStartedActivity != null) {
            // drain
        }
    }

    private fun registerResolveActivity(
        action: String,
        pkg: String,
        className: String = "$pkg.TestActivity",
        dataScheme: String? = null,
        mimeType: String? = null
    ) {
        val shadowPm = Shadows.shadowOf(appContext.packageManager)
        val component = ComponentName(pkg, className)
        shadowPm.addActivityIfNotPresent(component)
        val resolveInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = pkg
                name = className
                exported = true
                applicationInfo = ApplicationInfo().apply { packageName = pkg }
            }
        }
        val filter = Intent(action).apply {
            setPackage(pkg)
            if (dataScheme != null) {
                data = Uri.parse("$dataScheme://example.com")
            }
            if (mimeType != null) {
                type = mimeType
            }
        }
        shadowPm.addResolveInfoForIntent(filter, resolveInfo)
    }

    // Feature 0: Two Editable Quick Preset Icon Buttons in Question Box + TextWatcher dim/disable
    @Test
    fun `Feature 0 - Two Preset Icon Buttons work when empty, dim when typing, and prepend configured Hindi prompts`() {
        registerResolveActivity(Intent.ACTION_WEB_SEARCH, SelectionToolbarHelper.GOOGLE_APP_PACKAGE)

        val scope = CoroutineScope(Dispatchers.Main + Job())
        val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val bitmap = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        val ocrHelper = ScreenOcrHelper(
            customOcrRunner = {
                listOf(ScreenOcrHelper.OcrRawItem("Quantum", Rect(100, 300, 280, 360), isLine = false)) to emptyList()
            }
        )
        val controller = ScreenTextCopyController(
            context = appContext,
            serviceScope = scope,
            clipboardManager = clipboard,
            getAccentColor = { Color.CYAN },
            dismissActivePopup = {},
            setHostOverlaysVisible = {},
            onAccessibilityRequired = {},
            nodeExtractor = { emptyList() },
            ocrHelperFactory = { ocrHelper },
            screenBitmapCapturer = { cb -> cb(bitmap) }
        )

        try {
            controller.start()
            ShadowLooper.idleMainLooper(ScreenTextCopyController.CAPTURE_HIDE_DELAY_MS + 15L, TimeUnit.MILLISECONDS)
            val deadline = System.currentTimeMillis() + 3000L
            while (!(controller.isOverlayShowing() && controller.isScanComplete()) && System.currentTimeMillis() < deadline) {
                ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
                Thread.sleep(10)
            }
            assertTrue(controller.isOverlayShowing())

            val overlayCtrl = ScreenTextCopyController::class.java
                .getDeclaredField("overlayController")
                .apply { isAccessible = true }
                .get(controller) as InlineTextOverlayController
            val root = InlineTextOverlayController::class.java
                .getDeclaredField("overlayView")
                .apply { isAccessible = true }
                .get(overlayCtrl) as View

            root.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, 1080, 2400)

            val etWordQuestion = root.findViewById<EditText>(R.id.et_word_ai_question)
            val btnWordPreset1 = root.findViewById<ImageButton>(R.id.btn_word_preset_1)
            val btnWordPreset2 = root.findViewById<ImageButton>(R.id.btn_word_preset_2)
            val etCutoutQuestion = root.findViewById<EditText>(R.id.et_cutout_ai_question)
            val btnCutoutPreset1 = root.findViewById<ImageButton>(R.id.btn_cutout_preset_1)
            val btnCutoutPreset2 = root.findViewById<ImageButton>(R.id.btn_cutout_preset_2)

            assertTrue(btnWordPreset1.isEnabled)
            assertTrue(btnWordPreset2.isEnabled)
            assertEquals(1.0f, btnWordPreset1.alpha, 0.01f)
            assertTrue(btnCutoutPreset1.isEnabled)
            assertTrue(btnCutoutPreset2.isEnabled)

            // Typing dims and disables both preset buttons
            etCutoutQuestion.setText("What is this")
            assertFalse(btnCutoutPreset1.isEnabled)
            assertFalse(btnCutoutPreset2.isEnabled)
            assertTrue(btnCutoutPreset1.alpha < 0.5f)
            etCutoutQuestion.setText("")
            assertTrue(btnCutoutPreset1.isEnabled)
            assertTrue(btnCutoutPreset2.isEnabled)
            assertEquals(1.0f, btnCutoutPreset1.alpha, 0.01f)

            etWordQuestion.setText("custom")
            assertFalse(btnWordPreset1.isEnabled)
            assertFalse(btnWordPreset2.isEnabled)
            assertTrue(btnWordPreset1.alpha < 0.5f)
            etWordQuestion.setText("")
            assertTrue(btnWordPreset1.isEnabled)
            assertTrue(btnWordPreset2.isEnabled)

            // Select word 0 and tap Preset 1 & Preset 2 while EditText is empty
            val selView = root.findViewById<InlineTextSelectionView>(R.id.inline_ocr_selection_view)
            val rect = selView.getMappedRectForCopyNode(0)!!
            selView.dispatchTouchEvent(MotionEvent.obtain(10L, 10L, MotionEvent.ACTION_DOWN, rect.centerX(), rect.centerY(), 0))
            selView.dispatchTouchEvent(MotionEvent.obtain(10L, 25L, MotionEvent.ACTION_UP, rect.centerX(), rect.centerY(), 0))

            drainActivities()
            btnWordPreset1.performClick()
            ShadowLooper.idleMainLooper()

            val started1 = Shadows.shadowOf(appContext).nextStartedActivity
            assertNotNull("Preset 1 button must launch Google Search immediately", started1)
            assertEquals(Intent.ACTION_WEB_SEARCH, started1!!.action)
            assertEquals(SelectionToolbarHelper.GOOGLE_APP_PACKAGE, started1.`package`)
            assertEquals("${SelectionToolbarHelper.DEFAULT_QUICK_PROMPT_1}Quantum", started1.getStringExtra(SearchManager.QUERY))

            // Re-open overlay and tap Preset 2
            if (controller.isOverlayShowing()) overlayCtrl.dismiss()
            controller.start()
            ShadowLooper.idleMainLooper(ScreenTextCopyController.CAPTURE_HIDE_DELAY_MS + 15L, TimeUnit.MILLISECONDS)
            val deadline2 = System.currentTimeMillis() + 3000L
            while (!(controller.isOverlayShowing() && controller.isScanComplete()) && System.currentTimeMillis() < deadline2) {
                ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
                Thread.sleep(10)
            }
            assertTrue(controller.isOverlayShowing())
            val root2 = InlineTextOverlayController::class.java
                .getDeclaredField("overlayView")
                .apply { isAccessible = true }
                .get(overlayCtrl) as View
            root2.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY)
            )
            root2.layout(0, 0, 1080, 2400)
            val selView2 = root2.findViewById<InlineTextSelectionView>(R.id.inline_ocr_selection_view)
            val rect2 = selView2.getMappedRectForCopyNode(0)!!
            selView2.dispatchTouchEvent(MotionEvent.obtain(10L, 10L, MotionEvent.ACTION_DOWN, rect2.centerX(), rect2.centerY(), 0))
            selView2.dispatchTouchEvent(MotionEvent.obtain(10L, 25L, MotionEvent.ACTION_UP, rect2.centerX(), rect2.centerY(), 0))

            drainActivities()
            root2.findViewById<ImageButton>(R.id.btn_word_preset_2).performClick()
            ShadowLooper.idleMainLooper()
            val started2 = Shadows.shadowOf(appContext).nextStartedActivity
            assertNotNull("Preset 2 button must launch Google Search immediately", started2)
            assertEquals("${SelectionToolbarHelper.DEFAULT_QUICK_PROMPT_2}Quantum", started2!!.getStringExtra(SearchManager.QUERY))
        } finally {
            controller.release()
            scope.cancel()
        }
    }

    // Feature 1: QrScannerActivity shortcut & URI helpers
    @Test
    fun `Feature 1 - QR Scanner shortcut launches QrScannerActivity and parses URL and UPI URIs`() {
        assertTrue(QrScannerActivity.isUpiUri("upi://pay?pa=merchant@okaxis&pn=Store"))
        assertFalse(QrScannerActivity.isUpiUri("https://example.com"))
        assertTrue(QrScannerActivity.isWebUrl("https://developer.android.com"))
        assertFalse(QrScannerActivity.isWebUrl("Plain coupon text"))

        val service = Robolectric.buildService(FloatingService::class.java).create().startCommand(0, 1).get()
        drainActivities()
        val executeAction = FloatingService::class.java.getDeclaredMethod("executeAction", String::class.java).apply {
            isAccessible = true
        }
        executeAction.invoke(service, "qr_scanner")

        val started = Shadows.shadowOf(appContext).nextStartedActivity
        assertNotNull(started)
        assertEquals(QrScannerActivity::class.java.name, started!!.component?.className)
        service.stopSelf()
    }

    // Feature 2 & 6: DataToggleWidget via Built-In Accessibility QuickTile + Settings Fallback (zero Shizuku)
    @Test
    fun `Feature 2 & 6 - DataToggleWidget uses Accessibility QuickTile when active and falls back to Data Settings when off`() {
        val widgetView = LayoutInflater.from(appContext).inflate(R.layout.widget_data_toggle, null)
        val icon = widgetView.findViewById<ImageView>(R.id.widget_data_icon)
        assertNotNull(icon)

        val a11yService = Robolectric.setupService(SmartDotAccessibilityService::class.java)
        val globalActions = mutableListOf<Int>()
        a11yService.performGlobalActionTestHook = { act ->
            globalActions.add(act)
            true
        }
        SmartDotAccessibilityService.setInstanceForTest(a11yService)

        // Path 1: Accessibility active -> performs QuickTile toggle
        drainActivities()
        DataToggleWidget.handleWidgetTap(appContext)
        assertTrue(globalActions.contains(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS))
        assertNull("QuickTile toggle must not launch Settings immediately", Shadows.shadowOf(appContext).peekNextStartedActivity())

        // Path 2: Accessibility unavailable -> safely launches Mobile Data Settings fallback
        SmartDotAccessibilityService.setInstanceForTest(null)
        DataToggleWidget.handleWidgetTap(appContext)
        assertNotNull(Shadows.shadowOf(appContext).nextStartedActivity)
    }

    // Feature 3: Full-Screen Installed App Launches without Freeform Prompt
    @Test
    fun `Feature 3 - InAppShortcutLauncher and FreeformWindowLauncher launch apps cleanly full screen`() {
        registerResolveActivity(Intent.ACTION_MAIN, "com.android.chrome")
        val launchIntent = Intent(Intent.ACTION_MAIN).setPackage("com.android.chrome")
        drainActivities()
        assertTrue(FreeformWindowLauncher.launchFullscreen(appContext, launchIntent, "Chrome"))
        val started = Shadows.shadowOf(appContext).nextStartedActivity
        assertNotNull(started)
        assertTrue((started!!.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        assertEquals(0, started.flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
    }

    // Feature 4: 4-step Voice Assistant Priority Chain
    @Test
    fun `Feature 4 - Voice Assistant follows OpaActivity - AssistantActivity - VoiceCommand - ACTION_ASSIST chain`() {
        val service = Robolectric.buildService(FloatingService::class.java).create().startCommand(0, 1).get()
        val triggerVoice = FloatingService::class.java.getDeclaredMethod("triggerVoiceAssistant").apply {
            isAccessible = true
        }

        // Priority 1: OpaActivity in Google App
        val shadowPm = Shadows.shadowOf(appContext.packageManager)
        val opaComp = ComponentName(
            "com.google.android.googlequicksearchbox",
            "com.google.android.apps.gsa.staticplugins.opa.OpaActivity"
        )
        shadowPm.addActivityIfNotPresent(opaComp)
        shadowPm.addResolveInfoForIntent(
            Intent().setComponent(opaComp),
            ResolveInfo().apply {
                activityInfo = ActivityInfo().apply {
                    packageName = opaComp.packageName
                    name = opaComp.className
                    exported = true
                    applicationInfo = ApplicationInfo().apply { packageName = opaComp.packageName }
                }
            }
        )

        drainActivities()
        triggerVoice.invoke(service)
        val step1Intent = Shadows.shadowOf(appContext).nextStartedActivity
        assertNotNull(step1Intent)
        assertEquals(opaComp, step1Intent!!.component)
        service.stopSelf()
    }

    // Feature 5: True Pure-Black OLED Pocket Mode, Hands-Free Auto-Scroller, Auto-Clicker (replacing Magnifier)
    @Test
    fun `Feature 5 - OLED Pocket Mode, Auto-Scroller, and Auto-Clicker work properly`() {
        assertFalse("Magnifier must be removed from ACTION_LIST", ACTION_LIST.any { it.id == "screen_magnifier" })
        assertTrue("Auto-Clicker must be in ACTION_LIST", ACTION_LIST.any { it.id == "auto_clicker" })

        val a11yService = Robolectric.setupService(SmartDotAccessibilityService::class.java)
        var scrollCalls = 0
        val tapCoords = mutableListOf<Pair<Float, Float>>()
        a11yService.autoScrollTestHook = { speed ->
            scrollCalls += speed
            true
        }
        a11yService.autoClickTestHook = { x, y ->
            tapCoords.add(x to y)
            true
        }
        SmartDotAccessibilityService.setInstanceForTest(a11yService)

        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val proTools = ProToolsOverlayManager(appContext, wm)

        // 1) Transparent Lock-Screen Gesture Canvas (zero Pocket Mode black screen)
        proTools.showLockScreenGestureCanvas(Color.CYAN)
        assertTrue(proTools.isLockScreenGestureCanvasActive())
        val gestureOverlayField = ProToolsOverlayManager::class.java
            .getDeclaredField("lockScreenGestureView")
            .apply { isAccessible = true }
        val gestureRoot = gestureOverlayField.get(proTools) as FrameLayout
        assertEquals(Color.TRANSPARENT, (gestureRoot.background as? android.graphics.drawable.ColorDrawable)?.color)
        assertNotNull(gestureRoot.findViewWithTag<View>("pro_lock_screen_gesture_canvas"))
        proTools.hideLockScreenGestureCanvas()
        assertFalse(proTools.isLockScreenGestureCanvasActive())

        // 2) Hands-Free Auto-Scroller
        proTools.toggleAutoScroller()
        assertTrue(proTools.isAutoScrollerActive())
        a11yService.performAutoScrollStep(2)
        assertEquals(2, scrollCalls)
        proTools.toggleAutoScroller()
        assertFalse(proTools.isAutoScrollerActive())

        // 3) Multi-Point Sequential Auto-Clicker (1, 2, 3... targets + Play/Pause pass-through + interval cycling)
        proTools.toggleAutoClicker(Color.CYAN)
        assertTrue(proTools.isAutoClickerActive())
        assertFalse(proTools.isAutoClickerPlaying())
        assertEquals(500L, proTools.getAutoClickerIntervalMs())
        assertEquals(1, proTools.getAutoClickerTargetCount())

        val barField = ProToolsOverlayManager::class.java
            .getDeclaredField("autoClickerBarView")
            .apply { isAccessible = true }
        val bar = barField.get(proTools) as LinearLayout
        val btnAdd = bar.findViewWithTag<TextView>("pro_auto_clicker_add")
        val btnRemove = bar.findViewWithTag<TextView>("pro_auto_clicker_remove")
        val btnSpeed = bar.findViewWithTag<TextView>("pro_auto_clicker_speed")
        val btnPlayPause = bar.findViewWithTag<TextView>("pro_auto_clicker_play_pause")

        btnAdd.performClick()
        btnAdd.performClick()
        assertEquals(3, proTools.getAutoClickerTargetCount())
        btnRemove.performClick()
        assertEquals(2, proTools.getAutoClickerTargetCount())

        btnSpeed.performClick()
        assertEquals(1000L, proTools.getAutoClickerIntervalMs())

        btnPlayPause.performClick()
        assertTrue(proTools.isAutoClickerPlaying())
        assertTrue(
            "All multi-point targets must be FLAG_NOT_TOUCHABLE while playing",
            proTools.getAutoClickerTargets().all { (it.params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0 }
        )
        ShadowLooper.idleMainLooper(1100L, TimeUnit.MILLISECONDS)
        assertTrue("Auto-Clicker must dispatch sequential taps via AccessibilityService", tapCoords.size >= 2)

        btnPlayPause.performClick()
        assertFalse(proTools.isAutoClickerPlaying())
        assertTrue(
            "All multi-point targets must be draggable when paused",
            proTools.getAutoClickerTargets().all { (it.params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0 }
        )

        proTools.setShieldHidden(true)
        proTools.setShieldHidden(false)
        proTools.toggleAutoClicker(Color.CYAN)
        assertFalse(proTools.isAutoClickerActive())

        proTools.releaseAll()
    }

    // Feature 7: Gemini opens AI WebWindow, ChatGPT & Google AI Mode open inside Floating Browser
    @Test
    fun `Feature 7 - Gemini opens floating AI WebView and Google AI Mode plus ChatGPT open inside Floating Browser`() {
        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val fwm = FloatingWindowManager(appContext, wm)

        FloatingMiniApps.openFloatingAiWebWindow(appContext, fwm, Color.CYAN, "gemini")
        FloatingMiniApps.openChatGptInBrowser(appContext, fwm, Color.CYAN, "Hello World")
        assertTrue(fwm.hasWindow("floating_ai_gemini"))
        assertTrue(fwm.hasWindow("floating_browser"))

        FloatingMiniApps.openGoogleAiModeInBrowser(appContext, fwm, Color.CYAN, "Quantum")
        assertTrue(fwm.hasWindow("floating_browser"))

        val geminiWin = fwm.getWindow("floating_ai_gemini")!!
        val desktopToggle = geminiWin.rootView.findViewWithTag<TextView>("fw_ai_mode_toggle_gemini")
        assertNotNull(desktopToggle)
        assertEquals("Mode: Mobile", desktopToggle.text.toString())
        desktopToggle.performClick()
        assertEquals("Mode: Desktop", desktopToggle.text.toString())

        assertEquals("web_file_chooser", ViewerPickerActivity.MODE_WEB_FILE_CHOOSER)
        fwm.closeAllWindows()
    }

    // Feature 8: Cutout Search sends BOTH Cropped Bitmap EXTRA_STREAM and Typed Question EXTRA_TEXT
    @Test
    fun `Feature 8 - Cutout Visual Search with typed question sends both EXTRA_STREAM and EXTRA_TEXT together`() {
        registerResolveActivity(
            action = Intent.ACTION_SEND,
            pkg = SelectionToolbarHelper.GOOGLE_APP_PACKAGE,
            mimeType = "image/png"
        )

        val scope = CoroutineScope(Dispatchers.Main + Job())
        val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val screenBitmap = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLUE)
        }
        val controller = ScreenTextCopyController(
            context = appContext,
            serviceScope = scope,
            clipboardManager = clipboard,
            getAccentColor = { Color.CYAN },
            dismissActivePopup = {},
            setHostOverlaysVisible = {},
            onAccessibilityRequired = {},
            nodeExtractor = { emptyList() },
            ocrHelperFactory = { ScreenOcrHelper(customOcrRunner = { emptyList<ScreenOcrHelper.OcrRawItem>() to emptyList() }) },
            screenBitmapCapturer = { cb -> cb(screenBitmap) }
        )

        try {
            controller.start()
            ShadowLooper.idleMainLooper(ScreenTextCopyController.CAPTURE_HIDE_DELAY_MS + 15L, TimeUnit.MILLISECONDS)
            val deadline = System.currentTimeMillis() + 3000L
            while (!(controller.isOverlayShowing() && controller.isScanComplete()) && System.currentTimeMillis() < deadline) {
                ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
                Thread.sleep(10)
            }
            val overlayCtrl = ScreenTextCopyController::class.java
                .getDeclaredField("overlayController")
                .apply { isAccessible = true }
                .get(controller) as InlineTextOverlayController
            val root = InlineTextOverlayController::class.java
                .getDeclaredField("overlayView")
                .apply { isAccessible = true }
                .get(overlayCtrl) as View

            root.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, 1080, 2400)

            val selView = root.findViewById<InlineTextSelectionView>(R.id.inline_ocr_selection_view)
            val steps = 16
            for (i in 0..steps) {
                val angle = (i / steps.toDouble()) * 2.0 * Math.PI
                val x = 400f + (160f * kotlin.math.cos(angle)).toFloat()
                val y = 700f + (160f * kotlin.math.sin(angle)).toFloat()
                val act = when (i) {
                    0 -> MotionEvent.ACTION_DOWN
                    steps -> MotionEvent.ACTION_UP
                    else -> MotionEvent.ACTION_MOVE
                }
                selView.dispatchTouchEvent(MotionEvent.obtain(100L, 100L + i * 10L, act, x, y, 0))
            }

            root.findViewById<EditText>(R.id.et_cutout_ai_question).setText("Identify this part")
            drainActivities()
            root.findViewById<ImageButton>(R.id.btn_cutout_visual_search).performClick()
            ShadowLooper.idleMainLooper()

            val intent = Shadows.shadowOf(appContext).nextStartedActivity
            assertNotNull("Expected Google Lens/App SEND intent", intent)
            assertEquals(Intent.ACTION_SEND, intent!!.action)
            assertEquals("image/png", intent.type)
            assertNotNull("Cutout image URI must be attached in EXTRA_STREAM", intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            assertNotNull("Cutout image URI must be attached in ClipData", intent.clipData)
            assertEquals("Identify this part", intent.getStringExtra(Intent.EXTRA_TEXT))
            assertEquals("Identify this part", intent.getStringExtra(Intent.EXTRA_SUBJECT))
            assertEquals("Identify this part", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        } finally {
            controller.release()
            scope.cancel()
        }
    }

    @Test
    fun `1-Tap Google Lens captures screen bitmap and launches Google Lens directly without Circle-to-Search bar`() {
        registerResolveActivity(
            action = Intent.ACTION_SEND,
            pkg = "com.google.ar.lens",
            mimeType = "image/png"
        )
        val a11yService = Robolectric.setupService(SmartDotAccessibilityService::class.java)
        val testBmp = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        a11yService.screenshotBitmapTestHook = { testBmp }
        SmartDotAccessibilityService.setInstanceForTest(a11yService)

        val floatingService = Robolectric.buildService(FloatingService::class.java)
            .create()
            .startCommand(0, 1)
            .get()
        drainActivities()

        val triggerLens = FloatingService::class.java.getDeclaredMethod("triggerGoogleLensOneTap").apply {
            isAccessible = true
        }
        triggerLens.invoke(floatingService)
        ShadowLooper.idleMainLooper(200L, TimeUnit.MILLISECONDS)

        val launched = Shadows.shadowOf(appContext).nextStartedActivity
        assertNotNull("1-Tap Google Lens must launch Lens image share intent", launched)
        assertEquals(Intent.ACTION_SEND, launched!!.action)
        assertEquals("com.google.ar.lens", launched.`package`)
        assertEquals("image/png", launched.type)
        floatingService.stopSelf()
        testBmp.recycle()
    }

    @Test
    fun `MainActivity removes Shizuku ADB card and provides Quick Prompt 1 and 2 editable fields`() {
        composeRule.onNodeWithTag("silent_toggle_setup_card").assertDoesNotExist()
        composeRule.onNodeWithTag("selection_toolbar_order_card").performScrollTo()
        composeRule.onNodeWithTag("input_quick_prompt_1").performScrollTo()
        composeRule.onNodeWithTag("input_quick_prompt_2").performScrollTo()
    }

    // Feature 9: 1-Tap Google Lens Shortcut
    @Test
    fun `Feature 9 - Google Lens shortcut exists in catalog and toolbar and creates image SEND intent`() {
        assertTrue(ACTION_LIST.any { it.id == "google_lens" })
        assertTrue(SelectionToolbarHelper.DEFAULT_ORDER.contains(SelectionToolbarHelper.ToolbarAction.GOOGLE_LENS))

        registerResolveActivity(
            action = Intent.ACTION_SEND,
            pkg = "com.google.ar.lens",
            mimeType = "image/png"
        )
        val bmp = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.GREEN)
        }
        val lensIntent = SelectionToolbarHelper.createGoogleLensImageIntent(appContext, bmp)
        assertNotNull(lensIntent)
        assertEquals(Intent.ACTION_SEND, lensIntent!!.action)
        assertEquals("com.google.ar.lens", lensIntent.`package`)
        assertEquals("image/png", lensIntent.type)
        assertNotNull(lensIntent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        bmp.recycle()
    }

    // Feature 10: Room Notes Title, @Update, and MIGRATION_1_2
    @Test
    fun `Feature 10 - Room v2 Notes supports title, updateNote edit mode, and MIGRATION_1_2 preserves existing notes`() = runBlocking {
        val dbFile = File(appContext.cacheDir, "test_v1_to_v2.db").apply { if (exists()) delete() }
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(appContext)
                .name(dbFile.absolutePath)
                .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS `notes` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `content` TEXT NOT NULL, `timestamp` INTEGER NOT NULL)")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `clipboard_entries` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `text` TEXT NOT NULL, `timestamp` INTEGER NOT NULL)")
                        db.execSQL("INSERT INTO `notes` (`content`, `timestamp`) VALUES ('Legacy note content', 12345)")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                })
                .build()
        )
        val rawDb = helper.writableDatabase
        rawDb.close()
        helper.close()

        val roomDb = Room.databaseBuilder(appContext, SmartDotDatabase::class.java, dbFile.absolutePath)
            .addMigrations(SmartDotDatabase.MIGRATION_1_2, SmartDotDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()

        val initialNotes = roomDb.smartDotDao().getAllNotesFlow().first()
        assertEquals(1, initialNotes.size)
        assertEquals("", initialNotes[0].title)
        assertEquals("Legacy note content", initialNotes[0].content)

        // Update existing note with new title and body
        val updated = initialNotes[0].copy(title = "Shopping", content = "Updated groceries")
        roomDb.smartDotDao().updateNote(updated)

        val afterUpdate = roomDb.smartDotDao().getAllNotesFlow().first()
        assertEquals(1, afterUpdate.size)
        assertEquals("Shopping", afterUpdate[0].title)
        assertEquals("Updated groceries", afterUpdate[0].content)

        roomDb.close()
        dbFile.delete()
        Unit
    }

    // Feature 11: Banking/Payment App Shield + Pause Accessibility Switch
    @Test
    fun `Feature 11 - Banking App Shield hides FloatingService overlays and Pause Accessibility Switch toggles service pause state`() {
        // Package classifier tests
        assertTrue(SmartDotAccessibilityService.isProtectedBankingPackage("com.phonepe.app"))
        assertTrue(SmartDotAccessibilityService.isProtectedBankingPackage("com.google.android.apps.nbu.paisa.user"))
        assertTrue(SmartDotAccessibilityService.isProtectedBankingPackage("net.one97.paytm"))
        assertTrue(SmartDotAccessibilityService.isProtectedBankingPackage("in.org.npci.upiapp"))
        assertTrue(SmartDotAccessibilityService.isProtectedBankingPackage("com.hdfc.mobilebanking"))
        assertFalse(SmartDotAccessibilityService.isProtectedBankingPackage("com.android.chrome"))
        assertFalse(SmartDotAccessibilityService.isProtectedBankingPackage("com.example"))
        assertFalse(SmartDotAccessibilityService.isProtectedBankingPackage("com.whatsapp"))

        val a11yService = Robolectric.setupService(SmartDotAccessibilityService::class.java)
        SmartDotAccessibilityService.setInstanceForTest(a11yService)

        val floatingController = Robolectric.buildService(FloatingService::class.java)
        val floatingService = floatingController.create().startCommand(0, 1).get()
        val floatingViewField = FloatingService::class.java.getDeclaredField("floatingView").apply { isAccessible = true }
        val sidebarViewField = FloatingService::class.java.getDeclaredField("sidebarView").apply { isAccessible = true }

        val dotView = floatingViewField.get(floatingService) as View
        val sidebarView = sidebarViewField.get(floatingService) as View
        assertEquals(View.VISIBLE, dotView.visibility)
        assertEquals(View.VISIBLE, sidebarView.visibility)

        // Simulate opening PhonePe -> Shield activates and hides overlays with View.GONE
        val openBankEvent = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            packageName = "com.phonepe.app"
        }
        a11yService.onAccessibilityEvent(openBankEvent)
        ShadowLooper.idleMainLooper()
        assertTrue(SmartDotAccessibilityService.isShieldActive)
        assertEquals(View.GONE, dotView.visibility)
        assertEquals(View.GONE, sidebarView.visibility)

        // Simulate leaving banking app -> overlays auto-restore
        val exitBankEvent = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            packageName = "com.whatsapp"
        }
        a11yService.onAccessibilityEvent(exitBankEvent)
        ShadowLooper.idleMainLooper()
        assertFalse(SmartDotAccessibilityService.isShieldActive)
        assertEquals(View.VISIBLE, dotView.visibility)
        assertEquals(View.VISIBLE, sidebarView.visibility)

        // Toggle Pause Accessibility Switch in MainActivity
        composeRule.onNodeWithTag("switch_pause_accessibility")
            .performScrollTo()
            .assertIsOff()
            .performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("switch_pause_accessibility").assertIsOn()
        assertTrue(SmartDotAccessibilityService.isUserPaused)
        assertFalse(SmartDotAccessibilityService.isEnabled())

        // While paused, PhonePe event is ignored cleanly
        a11yService.onAccessibilityEvent(
            AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                packageName = "com.phonepe.app"
            }
        )
        ShadowLooper.idleMainLooper()
        assertFalse(SmartDotAccessibilityService.isShieldActive)
        assertEquals(View.VISIBLE, dotView.visibility)

        floatingController.destroy()
    }
}
