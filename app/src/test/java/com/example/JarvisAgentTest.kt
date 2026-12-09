package com.example

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class JarvisAgentTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            @Suppress("UNCHECKED_CAST")
            return (map[key] as? MutableSet<String>) ?: defValues
        }
        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false
            private val removals = HashSet<String>()

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) map.clear()
                removals.forEach { map.remove(it) }
                pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            }
        }
    }

    @Test
    fun `jarvis prefs store wake word, language, and detect english and hindi wake phrases`() {
        val prefs = InMemorySharedPreferences()

        assertFalse(JarvisPrefs.isWakeWordEnabled(prefs))
        assertEquals(JarvisPrefs.LANG_AUTO, JarvisPrefs.getVoiceLanguage(prefs))
        assertFalse(JarvisPrefs.isTtsFeedbackEnabled(prefs))

        JarvisPrefs.setWakeWordEnabled(prefs, true)
        JarvisPrefs.setVoiceLanguage(prefs, JarvisPrefs.LANG_HI_IN)
        JarvisPrefs.setTtsFeedbackEnabled(prefs, true)

        assertTrue(JarvisPrefs.isWakeWordEnabled(prefs))
        assertEquals(JarvisPrefs.LANG_HI_IN, JarvisPrefs.getVoiceLanguage(prefs))
        assertTrue(JarvisPrefs.isTtsFeedbackEnabled(prefs))

        val plainWake = JarvisPrefs.detectWakeWordAndExtractCommand("Hey Jarvis")
        assertTrue(plainWake.detected)
        assertEquals("", plainWake.trailingCommand)

        val inlineEn = JarvisPrefs.detectWakeWordAndExtractCommand("Hey Jarvis open WhatsApp")
        assertTrue(inlineEn.detected)
        assertEquals("open WhatsApp", inlineEn.trailingCommand)

        val inlineHi = JarvisPrefs.detectWakeWordAndExtractCommand("हे जार्विस यूट्यूब खोलो")
        assertTrue(inlineHi.detected)
        assertEquals("यूट्यूब खोलो", inlineHi.trailingCommand)
        assertTrue(JarvisPrefs.containsDevanagari(inlineHi.trailingCommand))

        val nonWake = JarvisPrefs.detectWakeWordAndExtractCommand("Open Calculator")
        assertFalse(nonWake.detected)
    }

    @Test
    fun `offline engine parses navigation, hardware controls, scroll, click, and floating mini apps`() {
        val backEn = JarvisOfflineCommandEngine.parseCommand("Go back")
        assertTrue(backEn is JarvisParsedCommand.SystemNavigation)
        assertEquals(AccessibilityService.GLOBAL_ACTION_BACK, (backEn as JarvisParsedCommand.SystemNavigation).globalAction)

        val backHi = JarvisOfflineCommandEngine.parseCommand("वापस जाओ")
        assertTrue(backHi is JarvisParsedCommand.SystemNavigation)
        assertEquals(AccessibilityService.GLOBAL_ACTION_BACK, (backHi as JarvisParsedCommand.SystemNavigation).globalAction)

        val torchOn = JarvisOfflineCommandEngine.parseCommand("Turn on flashlight")
        assertTrue(torchOn is JarvisParsedCommand.SystemControl)
        assertEquals(JarvisSystemControlType.TORCH_ON, (torchOn as JarvisParsedCommand.SystemControl).controlType)

        val torchOffHi = JarvisOfflineCommandEngine.parseCommand("टॉर्च बंद करो")
        assertTrue(torchOffHi is JarvisParsedCommand.SystemControl)
        assertEquals(JarvisSystemControlType.TORCH_OFF, (torchOffHi as JarvisParsedCommand.SystemControl).controlType)

        val volUpHi = JarvisOfflineCommandEngine.parseCommand("आवाज़ बढ़ाओ")
        assertTrue(volUpHi is JarvisParsedCommand.SystemControl)
        assertEquals(JarvisSystemControlType.VOLUME_UP, (volUpHi as JarvisParsedCommand.SystemControl).controlType)

        val screenshot = JarvisOfflineCommandEngine.parseCommand("Take screenshot")
        assertTrue(screenshot is JarvisParsedCommand.SystemControl)
        assertEquals(JarvisSystemControlType.TAKE_SCREENSHOT, (screenshot as JarvisParsedCommand.SystemControl).controlType)

        val floatingBrowser = JarvisOfflineCommandEngine.parseCommand("Open floating browser")
        assertTrue(floatingBrowser is JarvisParsedCommand.FloatingShortcut)
        assertEquals("floating_browser", (floatingBrowser as JarvisParsedCommand.FloatingShortcut).actionId)

        val scrollDownHi = JarvisOfflineCommandEngine.parseCommand("नीचे स्क्रॉल करो")
        assertTrue(scrollDownHi is JarvisParsedCommand.ScrollDirection)
        assertEquals("DOWN", (scrollDownHi as JarvisParsedCommand.ScrollDirection).direction)

        val clickEn = JarvisOfflineCommandEngine.parseCommand("Click Submit")
        assertTrue(clickEn is JarvisParsedCommand.ClickUiNode)
        assertEquals("Submit", (clickEn as JarvisParsedCommand.ClickUiNode).targetQuery)

        val clickHi = JarvisOfflineCommandEngine.parseCommand("Submit पर क्लिक करो")
        assertTrue(clickHi is JarvisParsedCommand.ClickUiNode)
        assertEquals("Submit", (clickHi as JarvisParsedCommand.ClickUiNode).targetQuery)
    }

    @Test
    fun `offline engine resolves installed apps including Hindi aliases and escalates multi-step goals`() {
        val openApp = JarvisOfflineCommandEngine.parseCommand("Open WhatsApp app.")
        assertTrue(openApp is JarvisParsedCommand.OpenApp)
        assertEquals("WhatsApp", (openApp as JarvisParsedCommand.OpenApp).appQuery)

        val apps = listOf(
            LauncherAppCandidate("com.example", "Smart Shortcuts"),
            LauncherAppCandidate("com.whatsapp", "WhatsApp"),
            LauncherAppCandidate("com.google.android.youtube", "YouTube"),
            LauncherAppCandidate("com.android.settings", "Settings"),
            LauncherAppCandidate("com.android.vending", "Google Play Store"),
            LauncherAppCandidate("com.android.chrome", "Chrome"),
            LauncherAppCandidate("com.google.android.apps.photos", "Photos")
        )
        val hiMatch = JarvisOfflineCommandEngine.findBestMatchingLauncherCandidate(
            candidates = apps,
            rawQuery = "व्हाट्सएप",
            ownPackageName = "com.example"
        )
        assertNotNull(hiMatch)
        assertEquals("com.whatsapp", hiMatch!!.packageName)

        assertEquals(
            "com.android.settings",
            SmartDotAccessibilityService.findBestMatchingAppCandidate(apps, "सेटिंग", "com.example")?.packageName
        )
        assertEquals(
            "com.android.vending",
            SmartDotAccessibilityService.findBestMatchingAppCandidate(apps, "प्ले स्टोर", "com.example")?.packageName
        )
        assertEquals(
            "com.google.android.apps.photos",
            SmartDotAccessibilityService.findBestMatchingAppCandidate(apps, "गैलरी", "com.example")?.packageName
        )

        val complex1 = JarvisOfflineCommandEngine.parseCommand("Open YouTube and play lofi songs")
        assertTrue(complex1 is JarvisParsedCommand.RequiresAutonomousAgent)

        val complex2 = JarvisOfflineCommandEngine.parseCommand(
            "Open Floating Browser, go to Wikipedia, and search for solar system"
        )
        assertTrue(complex2 is JarvisParsedCommand.RequiresAutonomousAgent)

        val complex3 = JarvisOfflineCommandEngine.parseCommand("Fill this form with my name")
        assertTrue(complex3 is JarvisParsedCommand.RequiresAutonomousAgent)
    }

    @Test
    fun `autonomous agent parses fenced and plain strict JSON and enforces safety guardrail`() {
        val fencedJson = """
            ```json
            {"action": "CLICK", "target_text": "Search", "input_text": "", "speech": "Clicking Search"}
            ```
        """.trimIndent()
        val parsedClick = JarvisAutonomousAgent.parseAgentDecisionJson(fencedJson)
        assertNotNull(parsedClick)
        assertEquals("CLICK", parsedClick!!.action)
        assertEquals("Search", parsedClick.targetText)
        assertEquals("Clicking Search", parsedClick.speech)

        val typeJson = """{"action":"type","target_text":"Email","input_text":"user@example.com","speech":"Entered email"}"""
        val parsedType = JarvisAutonomousAgent.parseAgentDecisionJson(typeJson)
        assertNotNull(parsedType)
        assertEquals("TYPE", parsedType!!.action)
        assertEquals("user@example.com", parsedType.inputText)

        val openAppJson = """{"action":"OPEN_APP","target_text":"YouTube","input_text":"","speech":"Opening YouTube"}"""
        val parsedOpenApp = JarvisAutonomousAgent.parseAgentDecisionJson(openAppJson)
        assertNotNull(parsedOpenApp)
        assertEquals("OPEN_APP", parsedOpenApp!!.action)
        assertEquals("YouTube", parsedOpenApp.targetText)

        val answerJson = """{"action":"ANSWER","target_text":"","input_text":"","speech":"The capital of India is New Delhi."}"""
        val parsedAnswer = JarvisAutonomousAgent.parseAgentDecisionJson(answerJson)
        assertNotNull(parsedAnswer)
        assertEquals("ANSWER", parsedAnswer!!.action)
        assertEquals("The capital of India is New Delhi.", parsedAnswer.speech)

        assertNull(JarvisAutonomousAgent.parseAgentDecisionJson("""{"action":"DROP_DB"}"""))

        val bankingResult = JarvisAutonomousAgent.detectSensitiveScreen(
            foregroundPackage = "com.phonepe.app",
            visibleTexts = listOf("Send Money")
        )
        assertTrue(bankingResult.isSensitive)

        val payKeywordResult = JarvisAutonomousAgent.detectSensitiveScreen(
            foregroundPackage = "com.example",
            visibleTexts = listOf("Order Total Rs 499", "Buy Now")
        )
        assertTrue(payKeywordResult.isSensitive)

        val safeResult = JarvisAutonomousAgent.detectSensitiveScreen(
            foregroundPackage = "com.example",
            visibleTexts = listOf("Wikipedia", "Solar System", "Search articles"),
            currentUrl = "https://en.wikipedia.org/wiki/Solar_System"
        )
        assertFalse(safeResult.isSensitive)
    }

    @Test
    fun `ai assistant helper trims api key whitespace and formats explicit http errors`() {
        assertEquals("AIzaTestKey123", AiAssistantHelper.sanitizeApiKey("  AIza Test\nKey123 \t "))
        assertEquals(
            "HTTP 400: API key not valid.",
            AiAssistantHelper.formatHttpError(
                400,
                """{"error":{"code":400,"message":"API key not valid."}}"""
            )
        )
        assertEquals("HTTP 503", AiAssistantHelper.formatHttpError(503, ""))
    }

    @Test
    fun `jarvis voice assistant is registered in shortcut catalog and gesture options`() {
        assertTrue(ACTION_LIST.any { it.id == "jarvis_voice" && it.name == "Jarvis Voice Assistant" })
        assertEquals("Jarvis", resolveShortcutShortLabel("jarvis_voice"))
        assertTrue(SwipeGestureHelper.GESTURE_ACTIONS.any { it.id == "jarvis_voice" })
        assertTrue(ScreenOffGestureHelper.SHAKE_ACTION_OPTIONS.any { it.id == "jarvis_voice" })
    }
}
