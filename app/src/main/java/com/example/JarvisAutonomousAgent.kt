package com.example

import android.content.Context
import android.webkit.WebView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.coroutines.resume

data class AgentUiElement(
    val text: String = "",
    val contentDescription: String = "",
    val viewId: String = "",
    val className: String = "",
    val isClickable: Boolean = false,
    val isEditable: Boolean = false,
    val isScrollable: Boolean = false,
    val boundsText: String = ""
) {
    fun toJsonObject(): JSONObject {
        return JSONObject().apply {
            if (text.isNotBlank()) put("text", text.take(65))
            if (contentDescription.isNotBlank() && contentDescription != text) {
                put("contentDescription", contentDescription.take(55))
            }
            if (className.isNotBlank()) put("className", className)
            if (isEditable) put("isEditable", true)
            if (isClickable) put("isClickable", true)
            if (boundsText.isNotBlank()) put("bounds", boundsText)
        }
    }
}

data class AgentStepDecision(
    val action: String,
    val targetText: String = "",
    val inputText: String = "",
    val speech: String = ""
)

data class SafetyCheckResult(
    val isSensitive: Boolean,
    val reason: String = ""
)

interface JarvisAgentHost {
    fun onAgentStatusChanged(active: Boolean, statusLabel: String)
    fun updateHud(
        recognizedText: String,
        statusText: String,
        isCompleted: Boolean = false,
        isError: Boolean = false,
        autoDismissDelayMs: Long = 2500L
    )
    suspend fun speakForAgent(text: String)
    fun openAppByName(appName: String): Boolean
    fun openFloatingBrowserUrl(url: String): Boolean
    fun getActiveFloatingWebView(): WebView?
}

class JarvisAutonomousAgent {
    companion object {
        const val MAX_STEPS = 8
        const val STEP_DELAY_MS = 1400L

        private val SENSITIVE_PHRASE_PATTERNS = listOf(
            "buy now" to Regex("\\bbuy\\s+now\\b", RegexOption.IGNORE_CASE),
            "checkout" to Regex("\\bcheckout\\b", RegexOption.IGNORE_CASE),
            "transfer" to Regex("\\btransfer\\b", RegexOption.IGNORE_CASE),
            "upi" to Regex("\\bupi\\b", RegexOption.IGNORE_CASE),
            "pin" to Regex("\\b(?:enter\\s+pin|upi\\s+pin|mpin|atm\\s+pin|pin)\\b", RegexOption.IGNORE_CASE),
            "pay" to Regex("\\b(?:pay|pay\\s+now|make\\s+payment)\\b", RegexOption.IGNORE_CASE),
            "भुगतान" to Regex("भुगतान")
        )

        private val ALLOWED_ACTIONS = setOf(
            "OPEN_APP",
            "OPEN_URL",
            "CLICK",
            "TYPE_AND_SUBMIT",
            "TYPE",
            "SCROLL",
            "BACK",
            "SPEAK_ONLY",
            "ANSWER",
            "DONE"
        )

        fun detectSensitiveScreen(
            foregroundPackage: String?,
            visibleTexts: List<String>,
            currentUrl: String? = null
        ): SafetyCheckResult {
            if (!foregroundPackage.isNullOrBlank() &&
                SmartDotAccessibilityService.isProtectedBankingPackage(foregroundPackage)
            ) {
                return SafetyCheckResult(
                    isSensitive = true,
                    reason = "Protected banking/UPI app ($foregroundPackage)"
                )
            }
            val combined = buildString {
                if (!currentUrl.isNullOrBlank()) {
                    append(currentUrl)
                    append('\n')
                }
                for (item in visibleTexts) {
                    if (item.isNotBlank()) {
                        append(item)
                        append('\n')
                    }
                }
            }
            if (combined.isBlank()) return SafetyCheckResult(isSensitive = false)

            for ((keyword, regex) in SENSITIVE_PHRASE_PATTERNS) {
                if (regex.containsMatchIn(combined)) {
                    return SafetyCheckResult(
                        isSensitive = true,
                        reason = "Payment keyword detected: \"$keyword\""
                    )
                }
            }
            return SafetyCheckResult(isSensitive = false)
        }

        fun buildAgentStepPrompt(
            goal: String,
            stepIndex: Int,
            maxSteps: Int,
            foregroundPackage: String,
            currentUrl: String?,
            uiNodesJson: String,
            visibleScreenText: String,
            stepHistory: List<String>
        ): String {
            return buildString {
                appendLine("You are Jarvis Pro, an Android Accessibility & Web Autonomous Agent.")
                appendLine("User Goal: \"$goal\"")
                appendLine("Step: ${stepIndex + 1} of $maxSteps")
                appendLine("Foreground App Package: ${foregroundPackage.ifBlank { "unknown" }}")
                if (!currentUrl.isNullOrBlank()) {
                    appendLine("Active Floating Browser URL: $currentUrl")
                }
                if (stepHistory.isNotEmpty()) {
                    appendLine("Step History:")
                    stepHistory.takeLast(5).forEachIndexed { i, item ->
                        appendLine("  ${i + 1}. $item")
                    }
                }
                appendLine("Visible Interactive UI / DOM Nodes (JSON):")
                appendLine(uiNodesJson.ifBlank { "[]" })
                if (visibleScreenText.isNotBlank()) {
                    appendLine("Visible Screen Text Extract:")
                    appendLine(visibleScreenText.take(2500))
                }
                appendLine()
                appendLine("Return ONLY strict JSON (no extra commentary) using this schema:")
                appendLine("{\"action\": \"OPEN_APP\" | \"OPEN_URL\" | \"CLICK\" | \"TYPE_AND_SUBMIT\" | \"SCROLL\" | \"BACK\" | \"SPEAK_ONLY\" | \"DONE\", \"target\": \"...\", \"text\": \"...\", \"reply\": \"...\"}")
                appendLine("Rules:")
                appendLine("- Use SPEAK_ONLY with reply containing a concise 1-2 sentence answer/summary when answering a direct question or summarizing the screen.")
                appendLine("- Use OPEN_APP with target set to the Android app name (e.g. YouTube, Amazon, WhatsApp) when launching an app.")
                appendLine("- Use OPEN_URL with target set to a complete https:// URL to open a webpage or Floating Browser search (e.g. https://www.google.com/search?q=...).")
                appendLine("- Use CLICK with target matching an element's text or contentDescription.")
                appendLine("- Use TYPE_AND_SUBMIT with target identifying the search/input box (or empty for active field) and text containing what to type and submit.")
                appendLine("- Use SCROLL with target set to DOWN, UP, LEFT, or RIGHT.")
                appendLine("- Use BACK to navigate back.")
                appendLine("- Use DONE when the task is complete, putting a short status summary in reply.")
                appendLine("- Match the user's language (Hindi or English) in reply.")
            }
        }

        fun parseAgentDecisionJson(rawResponse: String): AgentStepDecision? {
            val jsonSlice = AiAssistantHelper.extractJsonObjectSlice(rawResponse) ?: return null
            val obj = runCatching { JSONObject(jsonSlice) }.getOrNull() ?: return null
            val action = obj.optString("action", "").trim().uppercase(Locale.ROOT)
            if (!ALLOWED_ACTIONS.contains(action)) return null

            val target = obj.optString("target", "").trim()
                .ifBlank { obj.optString("target_text", "").trim() }
            val text = obj.optString("text", "").trim()
                .ifBlank { obj.optString("input_text", "").trim() }
            val reply = obj.optString("reply", "").trim()
                .ifBlank { obj.optString("speech", "").trim() }

            return AgentStepDecision(
                action = action,
                targetText = target,
                inputText = text,
                speech = reply
            )
        }
    }

    @Volatile
    private var activeJob: Job? = null

    fun isRunning(): Boolean = activeJob?.isActive == true

    fun cancel() {
        activeJob?.cancel()
        activeJob = null
    }

    suspend fun runGoal(
        goal: String,
        apiKey: String,
        context: Context,
        host: JarvisAgentHost
    ) = coroutineScope {
        activeJob?.cancel()
        val job = launch {
            val trimmedKey = AiAssistantHelper.sanitizeApiKey(apiKey)
            if (trimmedKey.isEmpty()) {
                host.onAgentStatusChanged(false, "")
                val msg = if (JarvisPrefs.containsDevanagari(goal)) {
                    "कृपया पहले सेटिंग्स में Gemini API कुंजी जोड़ें।"
                } else {
                    "Please save your Gemini API key in Settings first."
                }
                host.updateHud(goal, msg, isCompleted = true, isError = true, autoDismissDelayMs = 3000L)
                host.speakForAgent(msg)
                return@launch
            }

            val stepHistory = ArrayList<String>()

            try {
                host.onAgentStatusChanged(true, "Thinking...")
                host.updateHud(goal, "Thinking...", isCompleted = false)

                for (step in 0 until MAX_STEPS) {
                    val snapshot = captureScreenSnapshot(goal, host)

                    // Hard Payment & Banking Safety Lock: abort immediately on protected screens
                    val safety = detectSensitiveScreen(
                        foregroundPackage = snapshot.foregroundPackage,
                        visibleTexts = snapshot.allVisibleTexts,
                        currentUrl = snapshot.browserUrl
                    )
                    if (safety.isSensitive) {
                        val lockMsg = if (JarvisPrefs.containsDevanagari(goal)) {
                            "🛑 सुरक्षा लॉक: भुगतान/बैंकिंग स्क्रीन पर कार्रवाई रोकी गई।"
                        } else {
                            "🛑 Safety Lock: Aborted on sensitive screen (${safety.reason})"
                        }
                        host.updateHud(goal, lockMsg, isCompleted = true, isError = true, autoDismissDelayMs = 3500L)
                        host.speakForAgent("Safety lock activated. Action aborted on payment screen.")
                        break
                    }

                    host.onAgentStatusChanged(true, "Step ${step + 1}/$MAX_STEPS")
                    val prompt = buildAgentStepPrompt(
                        goal = goal,
                        stepIndex = step,
                        maxSteps = MAX_STEPS,
                        foregroundPackage = snapshot.foregroundPackage,
                        currentUrl = snapshot.browserUrl,
                        uiNodesJson = snapshot.nodesJson,
                        visibleScreenText = snapshot.visibleScreenText,
                        stepHistory = stepHistory
                    )

                    val geminiResult = withContext(Dispatchers.IO) {
                        AiAssistantHelper.queryGemini(trimmedKey, prompt)
                    }
                    val rawReply = geminiResult.getOrNull()
                    if (rawReply.isNullOrBlank()) {
                        val err = geminiResult.exceptionOrNull()
                        val errDetail = err?.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: err?.javaClass?.simpleName
                            ?: "Unable to reach Gemini"
                        val errMsg = "Gemini: ${errDetail.take(120)}"
                        host.updateHud(goal, errMsg, isCompleted = true, isError = true, autoDismissDelayMs = 3800L)
                        host.speakForAgent(errMsg)
                        break
                    }

                    val decision = parseAgentDecisionJson(rawReply)
                    if (decision == null) {
                        stepHistory.add("Step ${step + 1}: Invalid JSON returned")
                        continue
                    }

                    if (decision.action == "SPEAK_ONLY" || decision.action == "ANSWER") {
                        val answer = decision.speech
                            .ifBlank { decision.inputText }
                            .ifBlank { decision.targetText }
                            .ifBlank { "Done." }
                        host.updateHud(goal, answer, isCompleted = true, isError = false, autoDismissDelayMs = 4500L)
                        host.speakForAgent(answer)
                        break
                    }

                    if (decision.action == "DONE") {
                        val finalMsg = decision.speech.ifBlank { "Done." }
                        host.updateHud(goal, finalMsg, isCompleted = true, isError = false, autoDismissDelayMs = 2500L)
                        host.speakForAgent(finalMsg)
                        break
                    }

                    val actionLabel = decision.speech.ifBlank { "${decision.action}: ${decision.targetText.ifBlank { decision.inputText }}" }
                    host.updateHud(goal, actionLabel, isCompleted = false)
                    val execNote = executeDecision(decision, host)
                    stepHistory.add("${decision.action}(${decision.targetText}) -> $execNote")

                    if (decision.speech.isNotBlank()) {
                        host.speakForAgent(decision.speech)
                    }

                    if (step == MAX_STEPS - 1) {
                        host.updateHud(goal, execNote, isCompleted = true, isError = false, autoDismissDelayMs = 2500L)
                    } else {
                        delay(STEP_DELAY_MS)
                    }
                }
            } catch (_: CancellationException) {
                // Stopped cleanly by user
            } finally {
                host.onAgentStatusChanged(false, "")
                activeJob = null
            }
        }
        activeJob = job
        job.join()
    }

    private data class ScreenSnapshot(
        val foregroundPackage: String,
        val browserUrl: String?,
        val nodesJson: String,
        val visibleScreenText: String,
        val allVisibleTexts: List<String>
    )

    private suspend fun captureScreenSnapshot(goal: String, host: JarvisAgentHost): ScreenSnapshot {
        return withContext(Dispatchers.Main) {
            val a11y = SmartDotAccessibilityService.instance
            val pkg = runCatching { a11y?.rootInActiveWindow?.packageName?.toString().orEmpty() }.getOrDefault("")
            val nodes = runCatching { a11y?.extractInteractiveUiNodes(35).orEmpty() }.getOrDefault(emptyList())
            val webView = host.getActiveFloatingWebView()
            val browserUrl = runCatching { webView?.url }.getOrNull()
            val domNodes = if (webView != null) captureBrowserDomNodes(webView) else emptyList()

            val merged = (domNodes + nodes).take(40)
            val jsonArr = JSONArray()
            for (el in merged) {
                jsonArr.put(el.toJsonObject())
            }

            val wantsSummary = goal.contains("summarize", ignoreCase = true) ||
                goal.contains("summary", ignoreCase = true) ||
                goal.contains("read screen", ignoreCase = true) ||
                goal.contains("what is on", ignoreCase = true) ||
                goal.contains("सारांश") ||
                goal.contains("पढ़ो")

            val screenText = if (wantsSummary) {
                AiAssistantHelper.collectVisibleScreenText()
            } else {
                ""
            }

            val allTexts = merged.flatMap { listOf(it.text, it.contentDescription) }.filter { it.isNotBlank() } +
                if (screenText.isNotBlank()) screenText.lines() else emptyList()

            ScreenSnapshot(
                foregroundPackage = pkg,
                browserUrl = browserUrl,
                nodesJson = jsonArr.toString(),
                visibleScreenText = screenText,
                allVisibleTexts = allTexts
            )
        }
    }

    private suspend fun executeDecision(
        decision: AgentStepDecision,
        host: JarvisAgentHost
    ): String {
        return withContext(Dispatchers.Main) {
            val a11y = SmartDotAccessibilityService.instance
            val webView = host.getActiveFloatingWebView()

            when (decision.action) {
                "OPEN_APP" -> {
                    val target = decision.targetText.ifBlank { decision.inputText }
                    if (target.isBlank()) return@withContext "No app name provided"
                    if (host.openAppByName(target)) {
                        "Opened $target"
                    } else {
                        "App '$target' not found"
                    }
                }
                "OPEN_URL" -> {
                    val url = decision.targetText.ifBlank { decision.inputText }
                    if (url.isBlank()) return@withContext "No URL provided"
                    if (host.openFloatingBrowserUrl(url)) {
                        "Opened URL $url"
                    } else {
                        "Failed to open URL"
                    }
                }
                "CLICK" -> {
                    val target = decision.targetText.ifBlank { decision.inputText }
                    if (target.isBlank()) return@withContext "No click target provided"
                    if (webView != null && executeWebDomClick(webView, target)) {
                        return@withContext "Clicked DOM element '$target'"
                    }
                    if (a11y?.clickNodeByText(target) == true) {
                        "Clicked '$target'"
                    } else {
                        "Element '$target' not found"
                    }
                }
                "TYPE_AND_SUBMIT", "TYPE" -> {
                    val textToType = decision.inputText.ifBlank { decision.targetText }
                    if (textToType.isEmpty()) return@withContext "Empty input text"
                    val submit = decision.action == "TYPE_AND_SUBMIT"
                    if (webView != null && executeWebDomType(webView, decision.targetText, textToType, submit)) {
                        return@withContext if (submit) "Searched '$textToType'" else "Typed into web field"
                    }
                    if (a11y?.setTextOnNodeAndSubmit(decision.targetText.ifBlank { null }, textToType, submit) == true) {
                        if (submit) "Typed & submitted '$textToType'" else "Typed '$textToType'"
                    } else {
                        "Editable field not found"
                    }
                }
                "SCROLL" -> {
                    val dir = decision.targetText.ifBlank { decision.inputText }.ifBlank { "DOWN" }.uppercase(Locale.ROOT)
                    if (webView != null) {
                        val deltaY = when (dir) {
                            "UP" -> -550
                            "DOWN" -> 550
                            else -> 0
                        }
                        if (deltaY != 0) {
                            webView.evaluateJavascript("window.scrollBy(0, $deltaY);", null)
                            return@withContext "Scrolled WebView $dir"
                        }
                    }
                    if (a11y?.performDirectionalScroll(dir) == true) {
                        "Scrolled $dir"
                    } else {
                        "Scroll failed"
                    }
                }
                "BACK" -> {
                    if (webView != null && webView.canGoBack()) {
                        webView.goBack()
                        "Navigated back inside Floating Browser"
                    } else if (a11y?.performGlobalBackFromAgent() == true) {
                        "Performed system Back"
                    } else {
                        "Back unavailable"
                    }
                }
                else -> "Ignored unknown action"
            }
        }
    }

    private suspend fun captureBrowserDomNodes(webView: WebView): List<AgentUiElement> {
        val js = """
            (function() {
                var out = [];
                var els = document.querySelectorAll('a,button,input,textarea,select,[role="button"],[role="link"],[role="textbox"]');
                for (var i = 0; i < els.length && out.length < 28; i++) {
                    var el = els[i];
                    var rect = el.getBoundingClientRect();
                    if (rect.width <= 0 || rect.height <= 0) continue;
                    var tag = (el.tagName || '').toLowerCase();
                    var txt = (el.innerText || el.value || el.placeholder || el.getAttribute('aria-label') || '').trim();
                    if (!txt && tag !== 'input' && tag !== 'textarea') continue;
                    out.push({
                        text: txt.slice(0, 70),
                        desc: (el.getAttribute('aria-label') || el.placeholder || '').slice(0, 60),
                        id: (el.id || el.name || '').slice(0, 40),
                        tag: tag,
                        editable: (tag === 'input' || tag === 'textarea' || el.isContentEditable === true),
                        clickable: true
                    });
                }
                return JSON.stringify(out);
            })();
        """.trimIndent()

        val rawResult = evaluateJsAsync(webView, js) ?: return emptyList()
        val unquoted = unquoteJsJsonString(rawResult) ?: return emptyList()
        val arr = runCatching { JSONArray(unquoted) }.getOrNull() ?: return emptyList()
        val list = ArrayList<AgentUiElement>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            list.add(
                AgentUiElement(
                    text = obj.optString("text", ""),
                    contentDescription = obj.optString("desc", ""),
                    viewId = obj.optString("id", ""),
                    className = "web:${obj.optString("tag", "")}",
                    isClickable = obj.optBoolean("clickable", true),
                    isEditable = obj.optBoolean("editable", false)
                )
            )
        }
        return list
    }

    private suspend fun executeWebDomClick(webView: WebView, target: String): Boolean {
        val safeTarget = JSONObject.quote(target.lowercase(Locale.ROOT))
        val js = """
            (function() {
                var q = $safeTarget;
                var els = Array.from(document.querySelectorAll('a,button,input[type="submit"],[role="button"],[role="link"]'));
                var hit = els.find(function(el) {
                    var hay = ((el.innerText || '') + ' ' + (el.getAttribute('aria-label') || '') + ' ' + (el.value || '') + ' ' + (el.id || '')).toLowerCase();
                    return hay.indexOf(q) !== -1;
                });
                if (!hit) return 'false';
                hit.click();
                return 'true';
            })();
        """.trimIndent()
        val res = evaluateJsAsync(webView, js)
        return res?.contains("true") == true
    }

    private suspend fun executeWebDomType(
        webView: WebView,
        target: String,
        inputText: String,
        submit: Boolean
    ): Boolean {
        val safeTarget = JSONObject.quote(target.lowercase(Locale.ROOT))
        val safeValue = JSONObject.quote(inputText)
        val submitFlag = if (submit) "true" else "false"
        val js = """
            (function() {
                var q = $safeTarget;
                var val = $safeValue;
                var shouldSubmit = $submitFlag;
                var inputs = Array.from(document.querySelectorAll('input:not([type="hidden"]),textarea,[contenteditable="true"]'));
                var field = null;
                if (q) {
                    field = inputs.find(function(el) {
                        var hay = ((el.placeholder || '') + ' ' + (el.getAttribute('aria-label') || '') + ' ' + (el.name || '') + ' ' + (el.id || '')).toLowerCase();
                        return hay.indexOf(q) !== -1;
                    });
                }
                if (!field) {
                    var active = document.activeElement;
                    if (active && (active.tagName === 'INPUT' || active.tagName === 'TEXTAREA' || active.isContentEditable)) {
                        field = active;
                    } else {
                        field = inputs.find(function(el) {
                            var r = el.getBoundingClientRect();
                            return r.width > 0 && r.height > 0;
                        });
                    }
                }
                if (!field) return 'false';
                field.focus();
                if (field.isContentEditable) {
                    field.textContent = val;
                } else {
                    field.value = val;
                }
                field.dispatchEvent(new Event('input', { bubbles: true }));
                field.dispatchEvent(new Event('change', { bubbles: true }));
                if (shouldSubmit) {
                    if (field.form) {
                        if (typeof field.form.requestSubmit === 'function') {
                            field.form.requestSubmit();
                        } else {
                            field.form.submit();
                        }
                    } else {
                        field.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                        field.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                    }
                }
                return 'true';
            })();
        """.trimIndent()
        val res = evaluateJsAsync(webView, js)
        return res?.contains("true") == true
    }

    private suspend fun evaluateJsAsync(webView: WebView, script: String): String? {
        return suspendCancellableCoroutine { cont ->
            webView.evaluateJavascript(script) { value ->
                if (cont.isActive) cont.resume(value)
            }
        }
    }

    private fun unquoteJsJsonString(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed == "null" || trimmed.isEmpty()) return null
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return runCatching { JSONArray("[$trimmed]").getString(0) }.getOrNull()
        }
        return trimmed
    }
}
