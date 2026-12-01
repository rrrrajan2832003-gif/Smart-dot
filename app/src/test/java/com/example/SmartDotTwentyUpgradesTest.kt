package com.example

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.SelectionToolbarHelper.ToolbarAction
import com.example.database.NoteEntry
import com.example.database.SmartDotDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1080dp-h2400dp-mdpi")
class SmartDotTwentyUpgradesTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private lateinit var appContext: Application

    @Before
    fun setUp() {
        appContext = ApplicationProvider.getApplicationContext()
        ShadowSettings.setCanDrawOverlays(true)
        appContext.getSharedPreferences(SelectionToolbarHelper.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        appContext.getSharedPreferences(NotesBackupManager.PREF_DRIVE_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        SmartDotAccessibilityService.setInstanceForTest(null)
        NotesBackupManager.httpClientOverride = null
        NotesBackupManager.tokenProviderOverride = null
        NotesBackupManager.signedInEmailOverride = null
        FloatingMiniApps.customSongSpeechHook = null
    }

    @After
    fun tearDown() {
        SmartDotAccessibilityService.setInstanceForTest(null)
        NotesBackupManager.httpClientOverride = null
        NotesBackupManager.tokenProviderOverride = null
        NotesBackupManager.signedInEmailOverride = null
        FloatingMiniApps.customSongSpeechHook = null
    }

    @Test
    fun `Req 1 - Copy Image after double-tap full-screen cutout saves PNG, sets clipboard URI, and toasts before close`() {
        val sharedDir = File(appContext.cacheDir, "shared_images")
        sharedDir.deleteRecursively()

        val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val scope = CoroutineScope(Dispatchers.Main + Job())
        val bitmap = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.CYAN)
        }
        val ocrHelper = ScreenOcrHelper(
            customOcrRunner = {
                listOf(ScreenOcrHelper.OcrRawItem("Banner", Rect(100, 300, 300, 360), isLine = false)) to emptyList()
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
            val deadline = System.currentTimeMillis() + 3000L
            while (!(controller.isOverlayShowing() && controller.isScanComplete()) && System.currentTimeMillis() < deadline) {
                ShadowLooper.idleMainLooper(20L, TimeUnit.MILLISECONDS)
                Thread.sleep(10)
            }
            assertTrue(controller.isOverlayShowing())
            assertTrue(controller.isScanComplete())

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
            selView.selectFullScreenCutout()
            assertTrue("Double-tap / full-screen selection must set isFullScreenImageSelected", selView.isFullScreenImageSelected)

            val cutoutCopyImgBtn = root.findViewById<View>(R.id.btn_cutout_copy_image)
            assertNotNull(cutoutCopyImgBtn)
            cutoutCopyImgBtn.performClick()

            val copyDeadline = System.currentTimeMillis() + 3000L
            while (controller.isOverlayShowing() && System.currentTimeMillis() < copyDeadline) {
                ShadowLooper.idleMainLooper(20L, TimeUnit.MILLISECONDS)
                Thread.sleep(10)
            }
            assertFalse("Overlay must dismiss after clipboard copy finishes", controller.isOverlayShowing())

            val clip = clipboard.primaryClip
            assertNotNull("Clipboard primaryClip must contain copied image URI", clip)
            val clipUri = clip!!.getItemAt(0).uri
            assertNotNull(clipUri)
            assertTrue("Clipboard URI must use FileProvider content scheme", clipUri.toString().startsWith("content://"))
            assertTrue(clipUri.toString().contains("copied_screen_"))

            val pngFiles = sharedDir.listFiles()?.filter { it.name.startsWith("copied_screen_") && it.name.endsWith(".png") }.orEmpty()
            assertTrue("PNG file must exist in cacheDir/shared_images", pngFiles.isNotEmpty())
            assertTrue("PNG must be non-empty", pngFiles.first().length() > 100L)
            assertEquals("Image Copied to Clipboard", ShadowToast.getTextOfLatestToast())
        } finally {
            controller.dismissOverlayIfShowing()
            scope.cancel()
        }
    }

    @Test
    fun `Req 2 - Find Song shortcut is registered and runs 100% in-app inside Floating Song Listener & Floating YouTube`() {
        assertTrue(ACTION_LIST.any { it.id == "find_song" && it.name.contains("Find Song") })
        assertEquals("Find Song", resolveShortcutShortLabel("find_song"))

        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val fwm = FloatingWindowManager(appContext, wm)
        var triggerResult: ((String) -> Unit)? = null
        FloatingMiniApps.customSongSpeechHook = { onRms, onPartial, onResult, _ ->
            onRms(7.5f)
            onPartial("Bohemian...")
            triggerResult = onResult
            {}
        }
        try {
            while (Shadows.shadowOf(appContext).nextStartedActivity != null) {
                // drain any startup permission intents from MainActivity
            }
            val win = FloatingMiniApps.openFloatingSongListener(appContext, fwm, Color.MAGENTA)
            assertNotNull("Floating Song Listener card must open", win)
            assertNull("Find Song must NEVER launch external Google Activity", Shadows.shadowOf(appContext).nextStartedActivity)
            assertNotNull(win!!.rootView.findViewWithTag<View>("fw_song_wave_row"))

            triggerResult?.invoke("Bohemian Rhapsody Queen")
            ShadowLooper.idleMainLooper(50L, TimeUnit.MILLISECONDS)

            assertFalse("Listener card closes when recognized", fwm.hasWindow("floating_song_listener"))
            assertTrue("Floating YouTube window opens in-app", fwm.hasWindow("floating_youtube"))
            val ytWebView = fwm.getWindow("floating_youtube")!!.contentHost.findViewWithTag<WebView>("fw_youtube_webview")
            val loadedUrl = Shadows.shadowOf(ytWebView).lastLoadedUrl.orEmpty()
            assertTrue(loadedUrl.startsWith("https://m.youtube.com/results?search_query="))
            assertTrue(loadedUrl.contains("Bohemian"))
            assertNull("Even after recognition, zero external Activity is launched", Shadows.shadowOf(appContext).nextStartedActivity)
        } finally {
            FloatingMiniApps.customSongSpeechHook = null
            fwm.closeAllWindows()
        }
    }

    @Test
    fun `Req 3 - Maximized Left-to-Right swipe & double-tap restore previous bounds and Bottom-Left diagonal swipe shrinks to Left mini-bubble`() {
        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val fwm = FloatingWindowManager(appContext, wm)
        val dm = appContext.resources.displayMetrics
        try {
            val win = FloatingMiniApps.openFloatingNotes(appContext, fwm, CoroutineScope(Dispatchers.Main + Job()), Color.CYAN)!!
            val origW = win.layoutParams.width
            val origH = win.layoutParams.height
            val origX = win.layoutParams.x
            val origY = win.layoutParams.y

            // Maximize window
            fwm.toggleFullscreen(win)
            assertTrue(win.isMaximized)
            assertEquals(WindowManager.LayoutParams.MATCH_PARENT, win.layoutParams.width)

            val root = win.rootView as BottomEdgeSwipeLinearLayout
            val maxW = dm.widthPixels
            val maxH = win.layoutParams.height
            root.measure(
                View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, maxW, maxH)

            // 1) Left-to-right horizontal swipe when maximized restores exact saved size & position
            root.dispatchTouchEvent(MotionEvent.obtain(100L, 100L, MotionEvent.ACTION_DOWN, 200f, 300f, 0))
            root.dispatchTouchEvent(MotionEvent.obtain(100L, 130L, MotionEvent.ACTION_MOVE, 340f, 310f, 0))
            root.dispatchTouchEvent(MotionEvent.obtain(100L, 150L, MotionEvent.ACTION_UP, 360f, 310f, 0))
            assertFalse("Left-to-right swipe must restore from maximized", win.isMaximized)
            assertEquals(origW, win.layoutParams.width)
            assertEquals(origH, win.layoutParams.height)
            assertEquals(origX, win.layoutParams.x)
            assertEquals(origY, win.layoutParams.y)

            // Re-maximize then test Double-Tap on non-input header area
            fwm.toggleFullscreen(win)
            assertTrue(win.isMaximized)
            root.dispatchTouchEvent(MotionEvent.obtain(200L, 200L, MotionEvent.ACTION_DOWN, 180f, 15f, 0))
            root.dispatchTouchEvent(MotionEvent.obtain(200L, 220L, MotionEvent.ACTION_UP, 180f, 15f, 0))
            root.dispatchTouchEvent(MotionEvent.obtain(200L, 260L, MotionEvent.ACTION_DOWN, 180f, 15f, 0))
            root.dispatchTouchEvent(MotionEvent.obtain(200L, 280L, MotionEvent.ACTION_UP, 180f, 15f, 0))
            ShadowLooper.idleMainLooper()
            assertFalse("Double-tap must restore from maximized", win.isMaximized)
            assertEquals(origW, win.layoutParams.width)
            assertEquals(origH, win.layoutParams.height)

            // Re-maximize & test Bottom-Left corner diagonal swipe (dx > 60px, dy < -60px) -> shrinks to LEFT edge bubble
            fwm.toggleFullscreen(win)
            assertTrue(win.isMaximized)
            val startX = 10f
            val startY = maxH - 10f
            root.dispatchTouchEvent(MotionEvent.obtain(300L, 300L, MotionEvent.ACTION_DOWN, startX, startY, 0))
            root.dispatchTouchEvent(MotionEvent.obtain(300L, 330L, MotionEvent.ACTION_MOVE, startX + 90f, startY - 90f, 0))
            root.dispatchTouchEvent(MotionEvent.obtain(300L, 350L, MotionEvent.ACTION_UP, startX + 95f, startY - 95f, 0))
            assertTrue("Diagonal bottom-left swipe must minimize window into edge bubble", win.isMinimized)
            assertEquals(FloatingWindowManager.EdgeDockSide.LEFT, win.edgeDockSide)
            assertNotNull("Bubble view must be created", win.bubbleView)

            // Restoring from edge bubble keeps x = 0 cleanly if still maximized
            val bubble = win.bubbleView!!
            bubble.dispatchTouchEvent(MotionEvent.obtain(400L, 400L, MotionEvent.ACTION_DOWN, 10f, 10f, 0))
            bubble.dispatchTouchEvent(MotionEvent.obtain(400L, 420L, MotionEvent.ACTION_UP, 10f, 10f, 0))
            assertFalse(win.isMinimized)
            assertEquals(0, win.layoutParams.x)
        } finally {
            fwm.closeAllWindows()
        }
    }

    @Test
    fun `Req 4 - Screen-Off O V W M gesture recognizer, OLED canvas trigger, Shake action dropdown, and wake lock wiring`() {
        // 1) Classify 'O' circle stroke
        val oPoints = (0..36).map { i ->
            val rad = Math.toRadians(i * 10.0)
            PointF((300 + 120 * cos(rad)).toFloat(), (400 + 120 * sin(rad)).toFloat())
        }
        assertEquals(ScreenOffGestureHelper.GestureShape.O, ScreenOffGestureHelper.classifyGesture(oPoints, 1f))

        // 2) Classify 'V' stroke
        val vPoints = buildPolyline(
            PointF(150f, 200f), PointF(250f, 450f), PointF(350f, 200f)
        )
        assertEquals(ScreenOffGestureHelper.GestureShape.V, ScreenOffGestureHelper.classifyGesture(vPoints, 1f))

        // 3) Classify 'W' stroke
        val wPoints = buildPolyline(
            PointF(100f, 200f), PointF(170f, 450f), PointF(240f, 220f), PointF(310f, 450f), PointF(380f, 200f)
        )
        assertEquals(ScreenOffGestureHelper.GestureShape.W, ScreenOffGestureHelper.classifyGesture(wPoints, 1f))

        // 4) Classify 'M' stroke
        val mPoints = buildPolyline(
            PointF(100f, 450f), PointF(170f, 200f), PointF(240f, 420f), PointF(310f, 200f), PointF(380f, 450f)
        )
        assertEquals(ScreenOffGestureHelper.GestureShape.M, ScreenOffGestureHelper.classifyGesture(mPoints, 1f))

        // 5) OLED Black Screen mode dispatches detected 'V' gesture when screen-off gestures enabled
        val prefs = composeRule.activity.getSharedPreferences(SelectionToolbarHelper.PREFS_NAME, Context.MODE_PRIVATE)
        ScreenOffGestureHelper.setScreenOffGesturesEnabled(prefs, true)
        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val proTools = ProToolsOverlayManager(appContext, wm)
        var detected: ScreenOffGestureHelper.GestureShape? = null
        proTools.onBlackScreenGestureDetected = { shape -> detected = shape }
        try {
            proTools.showBlackScreenMode(Color.CYAN)
            val blackOverlay = ProToolsOverlayManager::class.java
                .getDeclaredField("blackScreenView")
                .apply { isAccessible = true }
                .get(proTools) as View
            val canvas = blackOverlay.findViewWithTag<View>("pro_black_screen_gesture_canvas")
            assertNotNull(canvas)
            vPoints.forEachIndexed { idx, pt ->
                val action = when (idx) {
                    0 -> MotionEvent.ACTION_DOWN
                    vPoints.lastIndex -> MotionEvent.ACTION_UP
                    else -> MotionEvent.ACTION_MOVE
                }
                val ev = MotionEvent.obtain(500L, 500L + idx * 10L, action, pt.x, pt.y, 0)
                canvas.dispatchTouchEvent(ev)
                ev.recycle()
            }
            assertEquals(ScreenOffGestureHelper.GestureShape.V, detected)
        } finally {
            proTools.hideBlackScreenMode()
            ScreenOffGestureHelper.setScreenOffGesturesEnabled(prefs, false)
        }

        // 6) Verify MainActivity UI controls for Screen-Off gestures & configurable Shake Action
        composeRule.onNodeWithTag("btn_shake_action_dropdown").performScrollTo().performClick()
        composeRule.onNodeWithTag("shake_action_option_find_song").performClick()
        composeRule.onNodeWithTag("switch_shake_screen_off").performScrollTo().performClick()
        composeRule.onNodeWithTag("switch_screen_off_gestures").performScrollTo().performClick()
        composeRule.onNodeWithTag("btn_gesture_o_action").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("btn_gesture_v_action").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("btn_gesture_w_action").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("btn_gesture_m_action").performScrollTo().assertIsDisplayed()

        assertEquals("find_song", ScreenOffGestureHelper.getShakeAction(prefs))
        assertFalse(ScreenOffGestureHelper.isShakeScreenOffEnabled(prefs))
        assertTrue(ScreenOffGestureHelper.isScreenOffGesturesEnabled(prefs))

        // 7) Verify FloatingService holds PARTIAL_WAKE_LOCK when shake torch + screen-off shake enabled
        prefs.edit().putBoolean(FloatingService.PREF_SHAKE_TORCH_ENABLED, true).apply()
        ScreenOffGestureHelper.setShakeScreenOffEnabled(prefs, true)
        val controller = Robolectric.buildService(FloatingService::class.java).create()
        val service = controller.get()
        try {
            val wlField = FloatingService::class.java.getDeclaredField("shakeWakeLock").apply { isAccessible = true }
            val wakeLock = wlField.get(service) as? android.os.PowerManager.WakeLock
            assertNotNull("Shake WakeLock must be acquired when shake screen-off is enabled", wakeLock)
            assertTrue(wakeLock!!.isHeld)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `Req 5 - Google Drive AppData sync uploads & restores notes while local JSON export buttons are completely removed`() {
        // Confirm local JSON export buttons no longer exist in MainActivity
        composeRule.onNodeWithTag("notes_backup_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("btn_google_drive_signin").performScrollTo().assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithTag("btn_notes_export_json").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("btn_notes_restore_docs").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("btn_notes_import_file").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("btn_notes_share_backup").fetchSemanticsNodes().isEmpty())

        // Mock Google Drive REST v3 appDataFolder endpoints
        var storedJsonOnDrive = ""
        var remoteFileId: String? = null
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            val (code, respBody) = when {
                req.method == "GET" && url.contains("spaces=appDataFolder") -> {
                    val filesJson = if (remoteFileId != null) {
                        """{"files":[{"id":"$remoteFileId","name":"${NotesBackupManager.BACKUP_FILE_NAME}"}]}"""
                    } else {
                        """{"files":[]}"""
                    }
                    200 to filesJson
                }
                req.method == "POST" && url.contains("/upload/drive/v3/files") -> {
                    val buf = okio.Buffer()
                    req.body!!.writeTo(buf)
                    val multipart = buf.readUtf8()
                    val jsonStart = multipart.indexOf("\"version\"")
                    val rawPayload = "{" + multipart.substring(jsonStart).substringBefore("\r\n--smartdot_drive_boundary")
                    storedJsonOnDrive = rawPayload
                    remoteFileId = "drive_file_001"
                    200 to """{"id":"$remoteFileId"}"""
                }
                req.method == "PATCH" && url.contains("/upload/drive/v3/files/") -> {
                    val buf = okio.Buffer()
                    req.body!!.writeTo(buf)
                    storedJsonOnDrive = buf.readUtf8()
                    200 to """{"id":"$remoteFileId"}"""
                }
                req.method == "GET" && url.contains("alt=media") -> {
                    200 to storedJsonOnDrive
                }
                else -> 404 to "{}"
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("OK")
                .body(respBody.toResponseBody("application/json".toMediaType()))
                .build()
        }

        NotesBackupManager.httpClientOverride = OkHttpClient.Builder().addInterceptor(interceptor).build()
        NotesBackupManager.tokenProviderOverride = { "fake_oauth_token_123" }
        NotesBackupManager.signedInEmailOverride = "user@gmail.com"

        val dbName = "drive_sync_test_${System.currentTimeMillis()}.db"
        val db = Room.databaseBuilder(appContext, SmartDotDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = db.smartDotDao()
            val id1 = runBlocking {
                dao.insertNoteReturningId(NoteEntry(title = "Trip", content = "Book flight tickets", timestamp = 1000L, pinned = true))
            }
            val syncRes = runBlocking { NotesBackupManager.syncToDrive(appContext, dao) }
            assertTrue("Initial Drive sync upload must succeed", syncRes.isSuccess)
            assertEquals(1, syncRes.getOrThrow())
            assertTrue(storedJsonOnDrive.contains("Book flight tickets"))

            // Wipe local note & restore from Drive -> recovers 1 note without duplicates
            runBlocking { dao.deleteNoteById(id1) }
            assertEquals(0, runBlocking { dao.getAllNotesSnapshot() }.size)

            val restoreRes = runBlocking { NotesBackupManager.restoreAndMergeFromDrive(appContext, dao) }
            assertTrue(restoreRes.isSuccess)
            assertEquals(1, restoreRes.getOrThrow().importedCount)
            assertEquals(1, runBlocking { dao.getAllNotesSnapshot() }.size)
        } finally {
            db.close()
            appContext.deleteDatabase(dbName)
        }
    }

    @Test
    fun `Req 6 - Exact 12-item Default Selection Toolbar Order and Box 1 hidden by default while Box 2 is visible`() {
        val prefs = appContext.getSharedPreferences(SelectionToolbarHelper.PREFS_NAME, Context.MODE_PRIVATE)
        val expectedOrder = listOf(
            ToolbarAction.SHARE,
            ToolbarAction.GOOGLE_LENS,
            ToolbarAction.GEMINI,
            ToolbarAction.CHATGPT,
            ToolbarAction.SEARCH,
            ToolbarAction.SAVE_IMAGE,
            ToolbarAction.COPY_IMAGE,
            ToolbarAction.FULL_SCREEN_TRANSLATE,
            ToolbarAction.SPEAK,
            ToolbarAction.GOOGLE_AI_MODE,
            ToolbarAction.TRANSLATE,
            ToolbarAction.COPY
        )
        assertEquals(expectedOrder, SelectionToolbarHelper.DEFAULT_ORDER)
        assertEquals(expectedOrder, SelectionToolbarHelper.getToolbarOrder(prefs))
        assertFalse("Box 1 must default to OFF (false)", SelectionToolbarHelper.isShowQuestionBox1Enabled(prefs))
        assertTrue("Box 2 must default to ON (true)", SelectionToolbarHelper.isShowQuestionBox2Enabled(prefs))
    }

    @Test
    fun `Factory default floating menu shortcuts preload exact 18 items across 3x3 Page 1 and Page 2`() {
        val prefs = appContext.getSharedPreferences(SelectionToolbarHelper.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val controller = Robolectric.buildService(FloatingService::class.java).create()
        val service = controller.get()
        try {
            val pagesField = FloatingService::class.java.getDeclaredField("cachedShortcutPages").apply {
                isAccessible = true
            }
            @Suppress("UNCHECKED_CAST")
            val pages = pagesField.get(service) as List<List<String>>
            assertTrue("Must have at least 2 pre-loaded pages", pages.size >= 2)

            val expectedPage1 = listOf(
                "home",
                "back",
                "recent_apps",
                "floating_viewer",
                "flashlight",
                "screen_copy",
                "accessibility_settings",
                "google_ai_mode",
                "floating_browser"
            )
            val expectedPage2 = listOf(
                "floating_music",
                "chrome",
                "floating_youtube",
                "floating_meta_ai",
                "floating_facebook",
                "chatgpt",
                "floating_notes",
                "black_screen_mode",
                "floating_whatsapp"
            )

            assertEquals(expectedPage1, pages[0])
            assertEquals(expectedPage2, pages[1])

            val expectedLabelsPage1 = listOf("Home", "Back", "Recents", "Viewer", "Torch", "Text Copy", "Accessibility", "AI Mode", "Browser")
            val expectedLabelsPage2 = listOf("Music", "Chrome", "YT Float", "Meta AI", "Facebook", "ChatGPT", "Notes Win", "Pocket Mode", "WhatsApp")
            assertEquals(expectedLabelsPage1, pages[0].map { resolveShortcutShortLabel(it, prefs) })
            assertEquals(expectedLabelsPage2, pages[1].map { resolveShortcutShortLabel(it, prefs) })
        } finally {
            controller.destroy()
        }
    }

    private fun buildPolyline(vararg anchors: PointF): List<PointF> {
        val out = ArrayList<PointF>()
        for (i in 0 until anchors.size - 1) {
            val a = anchors[i]
            val b = anchors[i + 1]
            for (step in 0 until 8) {
                val t = step / 8f
                out.add(PointF(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
            }
        }
        out.add(anchors.last())
        return out
    }
}
