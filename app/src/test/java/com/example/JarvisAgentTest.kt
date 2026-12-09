package com.example

import android.accessibilityservice.AccessibilityService
import android.content.SharedPreferences
import android.speech.SpeechRecognizer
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
    fun `offline engine handles navigation, hardware controls, calling, click, and floating tools`() {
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

        val volMax = JarvisOfflineCommandEngine.parseCommand("Volume max")
        assertEquals(JarvisSystemControlType.VOLUME_MAX, (volMax as JarvisParsedCommand.SystemControl).controlType)

        val brightUp = JarvisOfflineCommandEngine.parseCommand("Increase brightness")
        assertEquals(JarvisSystemControlType.BRIGHTNESS_UP, (brightUp as JarvisParsedCommand.SystemControl).controlType)

        val wifiPanel = JarvisOfflineCommandEngine.parseCommand("Open WiFi panel")
        assertEquals(JarvisSystemControlType.WIFI_PANEL, (wifiPanel as JarvisParsedCommand.SystemControl).controlType)

        val callEn = JarvisOfflineCommandEngine.parseCommand("Call Rahul")
        assertTrue(callEn is JarvisParsedCommand.CallContact)
        assertEquals("Rahul", (callEn as JarvisParsedCommand.CallContact).contactQuery)

        val callHi = JarvisOfflineCommandEngine.parseCommand("अमित को कॉल करो")
        assertTrue(callHi is JarvisParsedCommand.CallContact)
        assertEquals("अमित", (callHi as JarvisParsedCommand.CallContact).contactQuery)

        val floatingBrowser = JarvisOfflineCommandEngine.parseCommand("Open floating browser")
        assertTrue(floatingBrowser is JarvisParsedCommand.FloatingShortcut)
        assertEquals("floating_browser", (floatingBrowser as JarvisParsedCommand.FloatingShortcut).actionId)

        val ocrCopy = JarvisOfflineCommandEngine.parseCommand("Screen OCR copy")
        assertEquals("screen_copy", (ocrCopy as JarvisParsedCommand.FloatingShortcut).actionId)

        val scrollDownHi = JarvisOfflineCommandEngine.parseCommand("नीचे स्क्रॉल करो")
        assertTrue(scrollDownHi is JarvisParsedCommand.ScrollDirection)
        assertEquals("DOWN", (scrollDownHi as JarvisParsedCommand.ScrollDirection).direction)

        val clickHi = JarvisOfflineCommandEngine.parseCommand("Submit दबाओ")
        assertTrue(clickHi is JarvisParsedCommand.ClickUiNode)
        assertEquals("Submit", (clickHi as JarvisParsedCommand.ClickUiNode).targetQuery)
    }

    @Test
    fun `offline engine resolves bilingual app dictionary and escalates complex tasks to gemini`() {
        val openApp = JarvisOfflineCommandEngine.parseCommand("Open WhatsApp app.")
        assertTrue(openApp is JarvisParsedCommand.OpenApp)
        assertEquals("WhatsApp", (openApp as JarvisParsedCommand.OpenApp).appQuery)

        val apps = listOf(
            LauncherAppCandidate("com.example", "Smart Shortcuts"),
            LauncherAppCandidate("com.whatsapp", "WhatsApp"),
            LauncherAppCandidate("com.google.android.youtube", "YouTube"),
            LauncherAppCandidate("com.instagram.android", "Instagram"),
            LauncherAppCandidate("com.android.settings", "Settings"),
            LauncherAppCandidate("com.android.vending", "Google Play Store"),
            LauncherAppCandidate("com.android.chrome", "Chrome"),
            LauncherAppCandidate("com.google.android.apps.photos", "Photos"),
            LauncherAppCandidate("com.google.android.dialer", "Phone")
        )
        assertEquals("com.whatsapp", JarvisOfflineCommandEngine.findBestMatchingLauncherCandidate(apps, "व्हाट्सएप", "com.example")?.packageName)
        assertEquals("com.instagram.android", SmartDotAccessibilityService.findBestMatchingAppCandidate(apps, "इंस्टाग्राम", "com.example")?.packageName)
        assertEquals("com.android.settings", SmartDotAccessibilityService.findBestMatchingAppCandidate(apps, "सेटिंग", "com.example")?.packageName)
        assertEquals("com.android.vending", SmartDotAccessibilityService.findBestMatchingAppCandidate(apps, "प्ले स्टोर", "com.example")?.packageName)
        assertEquals("com.google.android.apps.photos", SmartDotAccessibilityService.findBestMatchingAppCandidate(apps, "गैलरी", "com.example")?.packageName)
        assertEquals("com.google.android.dialer", SmartDotAccessibilityService.findBestMatchingAppCandidate(apps, "डायलर", "com.example")?.packageName)

        assertTrue(JarvisOfflineCommandEngine.parseCommand("Open YouTube and play Arijit Singh songs") is JarvisParsedCommand.RequiresAutonomousAgent)
        assertTrue(JarvisOfflineCommandEngine.parseCommand("Search wireless earbuds on Amazon") is JarvisParsedCommand.RequiresAutonomousAgent)
        assertTrue(JarvisOfflineCommandEngine.parseCommand("Summarize this screen") is JarvisParsedCommand.RequiresAutonomousAgent)
    }

    @Test
    fun `autonomous agent parses new target-text-reply schema and enforces payment safety lock`() {
        val fencedType = """
            ```json
            {"action": "TYPE_AND_SUBMIT", "target": "Search", "text": "Arijit Singh songs", "reply": "Searching YouTube..."}
            ```
        """.trimIndent()
        val parsedType = JarvisAutonomousAgent.parseAgentDecisionJson(fencedType)
        assertNotNull(parsedType)
        assertEquals("TYPE_AND_SUBMIT", parsedType!!.action)
        assertEquals("Search", parsedType.targetText)
        assertEquals("Arijit Singh songs", parsedType.inputText)
        assertEquals("Searching YouTube...", parsedType.speech)

        val speakOnlyJson = """{"action":"SPEAK_ONLY","target":"","text":"","reply":"This page summarizes Android 15 privacy changes."}"""
        val parsedSpeak = JarvisAutonomousAgent.parseAgentDecisionJson(speakOnlyJson)
        assertNotNull(parsedSpeak)
        assertEquals("SPEAK_ONLY", parsedSpeak!!.action)
        assertEquals("This page summarizes Android 15 privacy changes.", parsedSpeak.speech)

        assertNull(JarvisAutonomousAgent.parseAgentDecisionJson("""{"action":"DROP_DB"}"""))

        assertTrue(JarvisAutonomousAgent.detectSensitiveScreen("com.phonepe.app", listOf("Send Money")).isSensitive)
        assertTrue(JarvisAutonomousAgent.detectSensitiveScreen("com.example", listOf("ऑर्डर भुगतान करें")).isSensitive)
        assertTrue(JarvisAutonomousAgent.detectSensitiveScreen("com.example", listOf("Proceed to Checkout")).isSensitive)
        assertFalse(JarvisAutonomousAgent.detectSensitiveScreen("com.example", listOf("Wikipedia", "Solar System")).isSensitive)
    }

    @Test
    fun `gemini engine validates primary-fallback endpoints, api key trimming, and vad cooldown helpers`() {
        assertTrue(AiAssistantHelper.GEMINI_PRIMARY_ENDPOINT.contains("gemini-3.5-flash-lite"))
        assertTrue(AiAssistantHelper.GEMINI_FALLBACK_ENDPOINT.contains("gemini-2.5-flash-lite"))
        assertEquals("AIzaTestKey123", AiAssistantHelper.sanitizeApiKey("  AIza Test\nKey123 \t "))
        assertTrue(AiAssistantHelper.shouldRetryWithFallback(404, ""))
        assertTrue(AiAssistantHelper.shouldRetryWithFallback(400, """{"error":{"message":"Model is no longer available"}}"""))
        assertFalse(AiAssistantHelper.shouldRetryWithFallback(401, """{"error":{"message":"API key invalid"}}"""))

        assertEquals(0.0, JarvisVoiceController.computePcm16Rms(ShortArray(640), 640), 0.01)
        val loud = ShortArray(640) { 2000 }
        assertTrue(JarvisVoiceController.computePcm16Rms(loud, 640) > JarvisVoiceController.VOICE_RMS_THRESHOLD)

        assertTrue(JarvisVoiceController.shouldIgnoreBackgroundSpeechError(SpeechRecognizer.ERROR_CLIENT))
        assertTrue(JarvisVoiceController.shouldIgnoreBackgroundSpeechError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT))
        assertTrue(JarvisVoiceController.shouldIgnoreBackgroundSpeechError(SpeechRecognizer.ERROR_NO_MATCH))
        assertFalse(JarvisVoiceController.shouldIgnoreBackgroundSpeechError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS))

        assertEquals(1000L, JarvisVoiceController.remainingCooldownMs(lastSessionEndElapsedMs = 5000L, nowElapsedMs = 5500L))
        assertEquals(0L, JarvisVoiceController.remainingCooldownMs(lastSessionEndElapsedMs = 5000L, nowElapsedMs = 6600L))
    }

    @Test
    fun `jarvis voice assistant is registered in shortcut catalog and gesture options`() {
        assertTrue(ACTION_LIST.any { it.id == "jarvis_voice" && it.name == "Jarvis Voice Assistant" })
        assertEquals("Jarvis", resolveShortcutShortLabel("jarvis_voice"))
        assertTrue(SwipeGestureHelper.GESTURE_ACTIONS.any { it.id == "jarvis_voice" })
        assertTrue(ScreenOffGestureHelper.SHAKE_ACTION_OPTIONS.any { it.id == "jarvis_voice" })
    }
}
