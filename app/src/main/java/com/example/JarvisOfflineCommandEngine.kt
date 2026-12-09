package com.example

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import java.util.Locale

enum class JarvisSystemControlType {
    TAKE_SCREENSHOT,
    LOCK_SCREEN,
    TORCH_ON,
    TORCH_OFF,
    TORCH_TOGGLE,
    VOLUME_UP,
    VOLUME_DOWN,
    VOLUME_MUTE,
    VOLUME_PANEL,
    MEDIA_PLAY_PAUSE,
    MEDIA_NEXT,
    MEDIA_PREVIOUS
}

sealed class JarvisParsedCommand {
    data class SystemNavigation(
        val globalAction: Int,
        val spokenReply: String
    ) : JarvisParsedCommand()

    data class SystemControl(
        val controlType: JarvisSystemControlType,
        val spokenReply: String
    ) : JarvisParsedCommand()

    data class FloatingShortcut(
        val actionId: String,
        val spokenReply: String
    ) : JarvisParsedCommand()

    data class OpenApp(
        val appQuery: String,
        val spokenReply: String
    ) : JarvisParsedCommand()

    data class ScrollDirection(
        val direction: String,
        val spokenReply: String
    ) : JarvisParsedCommand()

    data class ClickUiNode(
        val targetQuery: String,
        val spokenReply: String
    ) : JarvisParsedCommand()

    data class RequiresAutonomousAgent(
        val goal: String
    ) : JarvisParsedCommand()
}

data class LauncherAppCandidate(
    val packageName: String,
    val label: String
)

object JarvisOfflineCommandEngine {

    private val MULTI_STEP_CONNECTORS = listOf(
        " and ", " then ", " after that ", " और ", " फिर ", " उसके बाद "
    )

    private val AUTONOMOUS_ACTION_WORDS = listOf(
        "search ", "find ", "play ", "fill ", "type ", "enter ", "write ",
        "send ", "reply ", "book ", "order ", "go to ", "open website",
        "खोजो", "सर्च", "चलाओ ", "लगाओ", "भर ", "लिखो", "भेजो", "ढूंढो"
    )

    fun parseCommand(rawSpokenText: String): JarvisParsedCommand {
        val raw = rawSpokenText.trim()
        if (raw.isEmpty()) return JarvisParsedCommand.RequiresAutonomousAgent("")
        val lower = raw.lowercase(Locale.ROOT)
        val isHindi = JarvisPrefs.containsDevanagari(raw)

        // 1. Multi-step / complex agent goals should go straight to the Gemini autonomous planner
        if (looksLikeMultiStepGoal(lower)) {
            return JarvisParsedCommand.RequiresAutonomousAgent(raw)
        }

        // 2. Scroll / swipe screen directions (offline accessibility gesture)
        parseScrollDirection(lower, isHindi)?.let { return it }

        // 3. Built-in Floating Mini-Apps & SmartDot tools
        parseFloatingShortcut(lower, isHindi)?.let { return it }

        // 4. Instant System Navigation (Back, Home, Recents, Notifications, Quick Settings)
        parseSystemNavigation(lower, isHindi)?.let { return it }

        // 5. Hardware & Media controls (Screenshot, Lock Screen, Torch, Volume, Media)
        parseSystemControl(lower, isHindi)?.let { return it }

        // 6. Click visible UI button / node by spoken text
        extractClickTarget(raw, lower)?.let { target ->
            val reply = if (isHindi) "$target पर क्लिक कर रहा हूँ" else "Clicking $target"
            return JarvisParsedCommand.ClickUiNode(targetQuery = target, spokenReply = reply)
        }

        // 7. Open any installed Android app by name
        extractOpenAppQuery(raw, lower)?.let { appName ->
            val reply = if (isHindi) "$appName खोल रहा हूँ" else "Opening $appName"
            return JarvisParsedCommand.OpenApp(appQuery = appName, spokenReply = reply)
        }

        // 8. Anything else delegates to the Gemini autonomous loop
        return JarvisParsedCommand.RequiresAutonomousAgent(raw)
    }

    private fun looksLikeMultiStepGoal(lower: String): Boolean {
        if (MULTI_STEP_CONNECTORS.any { lower.contains(it) }) {
            // Allow single-intent "play and pause" phrasing, otherwise multi-step
            if (!lower.contains("play and pause")) return true
        }
        val hasOpenVerb = lower.startsWith("open ") || lower.startsWith("launch ") ||
            lower.contains("खोलो") || lower.contains("ओपन")
        if (hasOpenVerb && AUTONOMOUS_ACTION_WORDS.any { lower.contains(it) }) {
            return true
        }
        if (lower.startsWith("fill ") || lower.startsWith("type ") || lower.startsWith("search ") ||
            lower.startsWith("go to ") || lower.contains("wikipedia") || lower.contains(".com") ||
            lower.contains("फॉर्म") || lower.contains("सर्च करो") || lower.contains("खोजो")
        ) {
            return true
        }
        return false
    }

    private fun parseScrollDirection(lower: String, isHindi: Boolean): JarvisParsedCommand.ScrollDirection? {
        return when {
            lower in listOf("scroll down", "swipe up", "page down") ||
                lower.contains("scroll down") || lower.contains("नीचे स्क्रॉल") ||
                lower.contains("नीचे जाओ") || lower.contains("neeche scroll") ->
                JarvisParsedCommand.ScrollDirection(
                    direction = "DOWN",
                    spokenReply = if (isHindi) "नीचे स्क्रॉल कर रहा हूँ" else "Scrolling down"
                )

            lower in listOf("scroll up", "swipe down", "page up") ||
                lower.contains("scroll up") || lower.contains("ऊपर स्क्रॉल") ||
                lower.contains("ऊपर जाओ") || lower.contains("upar scroll") ->
                JarvisParsedCommand.ScrollDirection(
                    direction = "UP",
                    spokenReply = if (isHindi) "ऊपर स्क्रॉल कर रहा हूँ" else "Scrolling up"
                )

            lower == "swipe left" || lower.contains("swipe left") || lower.contains("बाएं स्वाइप") ->
                JarvisParsedCommand.ScrollDirection(
                    direction = "LEFT",
                    spokenReply = if (isHindi) "बाएं स्वाइप कर रहा हूँ" else "Swiping left"
                )

            lower == "swipe right" || lower.contains("swipe right") || lower.contains("दाएं स्वाइप") ->
                JarvisParsedCommand.ScrollDirection(
                    direction = "RIGHT",
                    spokenReply = if (isHindi) "दाएं स्वाइप कर रहा हूँ" else "Swiping right"
                )

            else -> null
        }
    }

    private fun parseFloatingShortcut(lower: String, isHindi: Boolean): JarvisParsedCommand.FloatingShortcut? {
        return when {
            lower.contains("floating browser") || lower.contains("mini browser") ||
                lower.contains("फ्लोटिंग ब्राउज़र") || lower.contains("फ्लोटिंग ब्राउजर") ->
                JarvisParsedCommand.FloatingShortcut(
                    actionId = "floating_browser",
                    spokenReply = if (isHindi) "फ्लोटिंग ब्राउज़र खोल रहा हूँ" else "Opening Floating Browser"
                )

            lower.contains("floating youtube") || lower.contains("फ्लोटिंग यूट्यूब") ->
                JarvisParsedCommand.FloatingShortcut(
                    actionId = "floating_youtube",
                    spokenReply = if (isHindi) "फ्लोटिंग यूट्यूब खोल रहा हूँ" else "Opening Floating YouTube"
                )

            lower.contains("ai mode") || lower.contains("google ai") || lower.contains("गूगल एआई") ->
                JarvisParsedCommand.FloatingShortcut(
                    actionId = "google_ai_mode",
                    spokenReply = if (isHindi) "गूगल एआई मोड खोल रहा हूँ" else "Opening Google AI Mode"
                )

            lower.contains("copy screen text") || lower.contains("screen text copy") ||
                lower.contains("text copy") || lower.contains("स्क्रीन कॉपी") ||
                lower.contains("टेक्स्ट कॉपी") ->
                JarvisParsedCommand.FloatingShortcut(
                    actionId = "screen_copy",
                    spokenReply = if (isHindi) "स्क्रीन टेक्स्ट कॉपी चालू कर रहा हूँ" else "Starting Screen Text Copy"
                )

            lower.contains("audio recorder") || lower.contains("mp3 recorder") ||
                lower.contains("voice recorder") || lower.contains("रिकॉर्डर") ||
                lower.contains("ऑडियो रिकॉर्ड") ->
                JarvisParsedCommand.FloatingShortcut(
                    actionId = "audio_record",
                    spokenReply = if (isHindi) "ऑडियो रिकॉर्डर खोल रहा हूँ" else "Opening Audio Recorder"
                )

            lower.contains("floating notes") || lower.contains("notes window") ||
                lower.contains("नोट्स विंडो") ->
                JarvisParsedCommand.FloatingShortcut(
                    actionId = "floating_notes",
                    spokenReply = if (isHindi) "फ्लोटिंग नोट्स खोल रहा हूँ" else "Opening Floating Notes"
                )

            else -> null
        }
    }

    private fun parseSystemNavigation(lower: String, isHindi: Boolean): JarvisParsedCommand.SystemNavigation? {
        return when {
            lower in listOf("back", "go back", "पीछे", "वापस", "वापस जाओ", "बैक") ||
                lower == "peeche jao" || lower == "wapas jao" ->
                JarvisParsedCommand.SystemNavigation(
                    globalAction = AccessibilityService.GLOBAL_ACTION_BACK,
                    spokenReply = if (isHindi) "वापस जा रहा हूँ" else "Going back"
                )

            lower in listOf("home", "go home", "go to home", "home screen", "होम", "होम स्क्रीन") ->
                JarvisParsedCommand.SystemNavigation(
                    globalAction = AccessibilityService.GLOBAL_ACTION_HOME,
                    spokenReply = if (isHindi) "होम स्क्रीन पर जा रहा हूँ" else "Going home"
                )

            lower in listOf("recents", "recent apps", "show recents", "रीसेंट", "रीसेंट ऐप्स") ->
                JarvisParsedCommand.SystemNavigation(
                    globalAction = AccessibilityService.GLOBAL_ACTION_RECENTS,
                    spokenReply = if (isHindi) "रीसेंट ऐप्स खोल रहा हूँ" else "Opening recents"
                )

            lower in listOf("notifications", "open notifications", "show notifications", "नोटिफिकेशन") ||
                lower.contains("notification panel") || lower.contains("नोटिफिकेशन खोलो") ->
                JarvisParsedCommand.SystemNavigation(
                    globalAction = AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS,
                    spokenReply = if (isHindi) "नोटिफिकेशन खोल रहा हूँ" else "Opening notifications"
                )

            lower.contains("quick settings") || lower.contains("क्विक सेटिंग्स") ->
                JarvisParsedCommand.SystemNavigation(
                    globalAction = AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS,
                    spokenReply = if (isHindi) "क्विक सेटिंग्स खोल रहा हूँ" else "Opening quick settings"
                )

            else -> null
        }
    }

    private fun parseSystemControl(lower: String, isHindi: Boolean): JarvisParsedCommand.SystemControl? {
        return when {
            lower.contains("screenshot") || lower.contains("स्क्रीनशॉट") || lower.contains("स्क्रीन शॉट") ->
                JarvisParsedCommand.SystemControl(
                    controlType = JarvisSystemControlType.TAKE_SCREENSHOT,
                    spokenReply = if (isHindi) "स्क्रीनशॉट ले रहा हूँ" else "Taking screenshot"
                )

            lower in listOf("lock screen", "lock phone", "lock the screen", "स्क्रीन लॉक", "फोन लॉक", "स्क्रीन बंद") ->
                JarvisParsedCommand.SystemControl(
                    controlType = JarvisSystemControlType.LOCK_SCREEN,
                    spokenReply = if (isHindi) "स्क्रीन लॉक कर रहा हूँ" else "Locking screen"
                )

            (lower.contains("torch") || lower.contains("flashlight") || lower.contains("flash") ||
                lower.contains("टॉर्च") || lower.contains("फ्लैशलाइट")) &&
                (lower.contains(" on") || lower.startsWith("on ") || lower.contains("turn on") ||
                    lower.contains("जलाओ") || lower.contains("चालू") || lower.contains("ऑन")) ->
                JarvisParsedCommand.SystemControl(
                    controlType = JarvisSystemControlType.TORCH_ON,
                    spokenReply = if (isHindi) "टॉर्च चालू कर रहा हूँ" else "Flashlight on"
                )

            (lower.contains("torch") || lower.contains("flashlight") || lower.contains("flash") ||
                lower.contains("टॉर्च") || lower.contains("फ्लैशलाइट")) &&
                (lower.contains(" off") || lower.startsWith("off ") || lower.contains("turn off") ||
                    lower.contains("बंद") || lower.contains("ऑफ") || lower.contains("बुझाओ")) ->
                JarvisParsedCommand.SystemControl(
                    controlType = JarvisSystemControlType.TORCH_OFF,
                    spokenReply = if (isHindi) "टॉर्च बंद कर रहा हूँ" else "Flashlight off"
                )

            lower in listOf("torch", "flashlight", "toggle torch", "toggle flashlight", "टॉर्च", "फ्लैशलाइट") ->
                JarvisParsedCommand.SystemControl(
                    controlType = JarvisSystemControlType.TORCH_TOGGLE,
                    spokenReply = if (isHindi) "टॉर्च बदल रहा हूँ" else "Toggling flashlight"
                )

            lower.contains("volume up") || lower.contains("increase volume") || lower.contains("louder") ||
                lower.contains("आवाज़ बढ़ाओ") || lower.contains("आवाज बढ़ाओ") || lower.contains("वॉल्यूम बढ़ाओ") ->
                JarvisParsedCommand.SystemControl(
                    controlType = JarvisSystemControlType.VOLUME_UP,
                    spokenReply = if (isHindi) "आवाज़ बढ़ा रहा हूँ" else "Volume up"
                )

            lower.contains("volume down") || lower.contains("decrease volume") || lower.contains("lower volume") ||
                lower.contains("आवाज़ कम") || lower.contains("आवाज कम") || lower.contains("वॉल्यूम कम") ->
                JarvisParsedCommand.SystemControl(
                    controlType = JarvisSystemControlType.VOLUME_DOWN,
                    spokenReply = if (isHindi) "आवाज़ कम कर रहा हूँ" else "Volume down"
                )

            lower == "mute" || lower.contains("mute volume") || lower.contains("silent volume") ||
                lower.contains("म्यूट") ->
                JarvisParsedCommand.SystemControl(
                    controlType = JarvisSystemControlType.VOLUME_MUTE,
                    spokenReply = if (isHindi) "आवाज़ म्यूट कर रहा हूँ" else "Muted"
                )

            lower.contains("volume panel") || lower.contains("sound panel") ->
                JarvisParsedCommand.SystemControl(
                    controlType = JarvisSystemControlType.VOLUME_PANEL,
                    spokenReply = if (isHindi) "वॉल्यूम पैनल खोल रहा हूँ" else "Opening volume panel"
                )

            lower in listOf(
                "play", "pause", "play pause", "play music", "pause music", "stop music",
                "resume music", "गाना चलाओ", "गाना रोको", "म्यूजिक चलाओ", "म्यूजिक रोको"
            ) ->
                JarvisParsedCommand.SystemControl(
                    controlType = JarvisSystemControlType.MEDIA_PLAY_PAUSE,
                    spokenReply = if (isHindi) "मीडिया टॉगल कर रहा हूँ" else "Toggling playback"
                )

            lower in listOf("next song", "next track", "skip song", "अगला गाना") ->
                JarvisParsedCommand.SystemControl(
                    controlType = JarvisSystemControlType.MEDIA_NEXT,
                    spokenReply = if (isHindi) "अगला गाना चला रहा हूँ" else "Next track"
                )

            lower in listOf("previous song", "previous track", "पिछला गाना") ->
                JarvisParsedCommand.SystemControl(
                    controlType = JarvisSystemControlType.MEDIA_PREVIOUS,
                    spokenReply = if (isHindi) "पिछला गाना चला रहा हूँ" else "Previous track"
                )

            else -> null
        }
    }

    private fun extractClickTarget(raw: String, lower: String): String? {
        val prefixes = listOf("click on ", "click ", "tap on ", "tap ", "press ", "क्लिक ")
        for (prefix in prefixes) {
            if (lower.startsWith(prefix)) {
                val target = raw.substring(prefix.length).trim()
                if (target.isNotEmpty()) return target
            }
        }
        val hindiClickRegex = Regex("^(.+?)\\s*(?:पर\\s*)?(?:क्लिक\\s*करो|दबाओ|टैप\\s*करो)$")
        hindiClickRegex.matchEntire(raw)?.let { m ->
            val target = m.groupValues.getOrElse(1) { "" }.trim()
            if (target.isNotEmpty()) return target
        }
        return null
    }

    private fun extractOpenAppQuery(raw: String, lower: String): String? {
        val prefixes = listOf("open ", "launch ", "start ", "खोलो ", "ओपन ")
        for (prefix in prefixes) {
            if (lower.startsWith(prefix)) {
                val target = raw.substring(prefix.length).trim()
                if (target.isNotEmpty()) return target
            }
        }
        val suffixRegex = Regex("^(.+?)\\s+(?:को\\s+)?(?:खोलो|ओपन\\s*करो|चालू\\s*करो)$")
        suffixRegex.matchEntire(raw)?.let { m ->
            val target = m.groupValues.getOrElse(1) { "" }.trim()
            if (target.isNotEmpty()) return target
        }
        return null
    }

    fun findBestMatchingLauncherCandidate(
        candidates: List<LauncherAppCandidate>,
        rawQuery: String,
        ownPackageName: String = ""
    ): LauncherAppCandidate? {
        val q = rawQuery.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return null
        val filtered = candidates.filter { it.packageName != ownPackageName && it.label.isNotBlank() }

        // Common bilingual aliases so Hindi spoken app names resolve cleanly even with English labels
        val normalizedQuery = when (q) {
            "व्हाट्सएप", "व्हाट्सअप", "वॉट्सऐप" -> "whatsapp"
            "यूट्यूब" -> "youtube"
            "गूगल", "क्रोम" -> if (q == "क्रोम") "chrome" else "google"
            "कैमरा" -> "camera"
            "गैलरी", "फोटो" -> "gallery"
            "सेटिंग्स" -> "settings"
            "कैलकुलेटर" -> "calculator"
            "इंस्टाग्राम" -> "instagram"
            "टेलीग्राम" -> "telegram"
            else -> q
        }

        filtered.firstOrNull { it.label.trim().lowercase(Locale.ROOT) == normalizedQuery }?.let { return it }
        filtered.firstOrNull { it.label.trim().lowercase(Locale.ROOT).startsWith(normalizedQuery) }?.let { return it }
        filtered.firstOrNull { it.label.trim().lowercase(Locale.ROOT).contains(normalizedQuery) }?.let { return it }
        return filtered.firstOrNull { normalizedQuery.contains(it.label.trim().lowercase(Locale.ROOT)) }
    }

    fun launchInstalledApp(context: Context, appQuery: String): LauncherAppCandidate? {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(mainIntent, 0) }.getOrNull().orEmpty()
        val candidates = resolved.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
            LauncherAppCandidate(packageName = pkg, label = label)
        }
        val best = findBestMatchingLauncherCandidate(
            candidates = candidates,
            rawQuery = appQuery,
            ownPackageName = context.packageName
        ) ?: return null

        val launchIntent = pm.getLaunchIntentForPackage(best.packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        } ?: return null

        return runCatching {
            context.startActivity(launchIntent)
            best
        }.getOrNull()
    }
}
