package com.example

import android.content.Context
import android.webkit.WebView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
    fun summaryLine(): String {
        val parts = mutableListOf<String>()
        if (text.isNotBlank()) parts.add("text=\"${text.take(60)}\"")
        if (contentDescription.isNotBlank() && contentDescription != text) {
            parts.add("desc=\"${contentDescription.take(50)}\"")
        }
        if (viewId.isNotBlank()) parts.add("id=\"${viewId.substringAfterLast('/')}\"")
        if (isEditable) parts.add("EDITABLE")
        if (isClickable) parts.add("CLICKABLE")
        if (isScrollable) parts.add("SCROLLABLE")
        if (boundsText.isNotBlank()) parts.add(boundsText)
        return parts.joinToString(" | ")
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
    fun showBanner(text: String, durationMs: Long = 3500L, isError: Boolean = false)
    suspend fun speakForAgent(text: String, forceQuestionTts: Boolean = false)
    suspend fun requestManualSafetyConfirmation(reason: String): Boolean
    fun openAppByName(appName: String): Boolean
    fun openFloatingBrowserUrl(url: String)
    fun getActiveFloatingWebView(): WebView?
}

class JarvisAutonomousAgent {
    companion object {
        const val MAX_STEPS = 10
        const val STEP_DELAY_MS = 1500L

        private val SENSITIVE_PHRASE_PATTERNS = listOf(
            "buy now" to Regex("\\bbuy\\s+now\\b", RegexOption.IGNORE_CASE),
            "checkout" to Regex("\\bcheckout\\b", RegexOption.IGNORE_CASE),
            "transfer" to Regex("\\btransfer\\b", RegexOption.IGNORE_CASE),
            "upi" to Regex("\\bupi\\b", RegexOption.IGNORE_CASE),
            "pin" to Regex("\\b(?:enter\\s+pin|upi\\s+pin|mpin|atm\\s+pin|pin)\\b", RegexOption.IGNORE_CASE),
            "pay" to Regex("\\b(?:pay|pay\\s+now|make\\s+payment)\\b", RegexOption.IGNORE_CASE)
        )

        private val ALLOWED_ACTIONS = setOf(
            "OPEN_APP", "CLICK", "TYPE", "SCROLL", "OPEN_URL", "BACK", "ANSWER", "DONE"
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
                        reason = "Sensitive transaction keyword detected: \"$keyword\""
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
            uiElementsSummary: String,
            lastActionSummary: String?
        ): String {
            return buildString {
                appendLine("You are Jarvis, an Android UI & Web autonomous action agent.")
                appendLine("User Goal: \"$goal\"")
                appendLine("Step: ${stepIndex + 1} of $maxSteps")
                appendLine("Foreground App Package: ${foregroundPackage.ifBlank { "unknown" }}")
                if (!currentUrl.isNullOrBlank()) {
                    appendLine("Active Floating Browser URL: $currentUrl")
                }
                if (!lastActionSummary.isNullOrBlank()) {
                    appendLine("Previous Action Result: $lastActionSummary")
                }
                appendLine("Visible Interactive UI / DOM Elements:")
                appendLine(uiElementsSummary.ifBlank { "(none captured)" })
                appendLine()
                appendLine("Return ONLY strict JSON (no markdown, no explanation) with keys:")
                appendLine("{\"action\": \"OPEN_APP\" | \"CLICK\" | \"TYPE\" | \"SCROLL\" | \"OPEN_URL\" | \"BACK\" | \"ANSWER\" | \"DONE\", \"target_text\": \"...\", \"input_text\": \"...\", \"speech\": \"...\"}")
                appendLine("Rules:")
                appendLine("- Use ANSWER with speech set to a helpful 1-2 sentence reply when the user asks a direct question (facts, definitions, advice, translations) without needing UI steps.")
                appendLine("- Use OPEN_APP with target_text set to the Android app name (e.g. YouTube, WhatsApp, Settings, Play Store) when opening an app for a multi-step workflow.")
                appendLine("- Use OPEN_URL with target_text set to a full https:// URL when the user wants to open a webpage or Floating Browser search.")
                appendLine("- Use CLICK with target_text matching an interactive element's text, desc, or id.")
                appendLine("- Use TYPE with target_text identifying the input field (or empty for currently focused field) and input_text containing what to type.")
                appendLine("- Use SCROLL with target_text as DOWN, UP, LEFT, or RIGHT.")
                appendLine("- Use BACK to navigate back one step.")
                appendLine("- Use DONE when the user's goal has been fulfilled, putting a short confirmation in speech.")
                appendLine("- Reply in Hindi if the user spoke Hindi else English.")
            }
        }

        fun parseAgentDecisionJson(rawResponse: String): AgentStepDecision? {
            var cleaned = rawResponse.trim()
            if (cleaned.isEmpty()) return null

            if (cleaned.startsWith("```")) {
                cleaned = cleaned
                    .removePrefix("```json")
                    .removePrefix("```JSON")
                    .removePrefix("```")
                    .trim()
                if (cleaned.endsWith("```")) {
                    cleaned = cleaned.removeSuffix("```").trim()
                }
            }

            val startIdx = cleaned.indexOf('{')
            val endIdx = cleaned.lastIndexOf('}')
            if (startIdx < 0 || endIdx <= startIdx) return null
            val jsonSlice = cleaned.substring(startIdx, endIdx + 1)

            val obj = runCatching { JSONObject(jsonSlice) }.getOrNull() ?: return null
            val action = obj.optString("action", "").trim().uppercase(Locale.ROOT)
            if (!ALLOWED_ACTIONS.contains(action)) return null

            return AgentStepDecision(
                action = action,
                targetText = obj.optString("target_text", "").trim(),
                inputText = obj.optString("input_text", "").trim(),
                speech = obj.optString("speech", "").trim()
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
                host.showBanner(msg, durationMs = 4500L, isError = true)
                host.speakForAgent(msg)
                return@launch
            }

            var lastActionSummary: String? = null
            var safetyApprovedForCurrentScreen = false

            try {
                host.onAgentStatusChanged(true, "Thinking...")
                for (step in 0 until MAX_STEPS) {
                    val snapshot = captureScreenSnapshot(host)

                    // Guardrail check before any planning/action
                    val safety = detectSensitiveScreen(
                        foregroundPackage = snapshot.foregroundPackage,
                        visibleTexts = snapshot.allVisibleTexts,
                        currentUrl = snapshot.browserUrl
                    )
                    if (safety.isSensitive && !safetyApprovedForCurrentScreen) {
                        host.onAgentStatusChanged(true, "Paused for confirmation")
                        host.showBanner("Confirmation needed: ${safety.reason}", durationMs = 4000L, isError = true)
                        val approved = host.requestManualSafetyConfirmation(safety.reason)
                        if (!approved) {
                            host.showBanner("Action cancelled for safety.", durationMs = 2800L, isError = false)
                            break
                        }
                        safetyApprovedForCurrentScreen = true
                    } else if (!safety.isSensitive) {
                        safetyApprovedForCurrentScreen = false
                    }

                    host.onAgentStatusChanged(true, "Step ${step + 1}/$MAX_STEPS...")
                    val prompt = buildAgentStepPrompt(
                        goal = goal,
                        stepIndex = step,
                        maxSteps = MAX_STEPS,
                        foregroundPackage = snapshot.foregroundPackage,
                        currentUrl = snapshot.browserUrl,
                        uiElementsSummary = snapshot.summaryText,
                        lastActionSummary = lastActionSummary
                    )

                    val geminiResult = withContext(Dispatchers.IO) {
                        AiAssistantHelper.queryGemini(trimmedKey, prompt)
                    }
                    val rawReply = geminiResult.getOrNull()
                    if (rawReply.isNullOrBlank()) {
                        val err = geminiResult.exceptionOrNull()
                        val errDetail = err?.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: err?.javaClass?.simpleName
                            ?: "Unknown network error"
                        val errMsg = "Gemini error: ${errDetail.take(140)}"
                        host.showBanner(errMsg, durationMs = 5200L, isError = true)
                        host.speakForAgent(errMsg)
                        break
                    }

                    val decision = parseAgentDecisionJson(rawReply)
                    if (decision == null) {
                        lastActionSummary = "Previous AI response was invalid JSON; return strict JSON."
                        continue
                    }

                    if (decision.action == "ANSWER") {
                        val answerText = decision.speech
                            .ifBlank { decision.inputText }
                            .ifBlank { decision.targetText }
                            .ifBlank { "Done." }
                        host.showBanner(answerText, durationMs = 6500L, isError = false)
                        host.speakForAgent(answerText, forceQuestionTts = true)
                        break
                    }

                    if (decision.action == "DONE") {
                        val finalSpeech = decision.speech.ifBlank { "Done." }
                        host.showBanner(finalSpeech, durationMs = 3600L, isError = false)
                        host.speakForAgent(finalSpeech)
                        break
                    }

                    val execNote = executeDecision(decision, host, context)
                    lastActionSummary = "Action=${decision.action}, Result=$execNote"
                    val stepDisplay = decision.speech.ifBlank { execNote }
                    host.showBanner(stepDisplay, durationMs = 2600L, isError = false)

                    if (decision.speech.isNotBlank()) {
                        host.speakForAgent(decision.speech)
                    }

                    delay(STEP_DELAY_MS)
                }
            } catch (_: CancellationException) {
                // Stopped by user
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
        val summaryText: String,
        val allVisibleTexts: List<String>
    )

    private suspend fun captureScreenSnapshot(host: JarvisAgentHost): ScreenSnapshot {
        return withContext(Dispatchers.Main) {
            val a11y = SmartDotAccessibilityService.instance
            val pkg = runCatching { a11y?.rootInActiveWindow?.packageName?.toString().orEmpty() }.getOrDefault("")
            val nodes = runCatching { a11y?.extractInteractiveUiNodes().orEmpty() }.getOrDefault(emptyList())
            val webView = host.getActiveFloatingWebView()
            val browserUrl = runCatching { webView?.url }.getOrNull()
            val domNodes = if (webView != null) captureBrowserDomNodes(webView) else emptyList()

            val merged = (domNodes + nodes).take(45)
            val allTexts = merged.flatMap { listOf(it.text, it.contentDescription) }.filter { it.isNotBlank() }
            val summary = merged.mapIndexed { idx, el -> "${idx + 1}. ${el.summaryLine()}" }.joinToString("\n")
            ScreenSnapshot(
                foregroundPackage = pkg,
                browserUrl = browserUrl,
                summaryText = summary,
                allVisibleTexts = allTexts
            )
        }
    }

    private suspend fun executeDecision(
        decision: AgentStepDecision,
        host: JarvisAgentHost,
        context: Context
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
                    host.openFloatingBrowserUrl(url)
                    "Opened URL $url in Floating Browser"
                }
                "CLICK" -> {
                    val target = decision.targetText.ifBlank { decision.inputText }
                    if (target.isBlank()) return@withContext "No click target provided"
                    if (webView != null && executeWebDomClick(webView, target)) {
                        return@withContext "Clicked DOM element '$target'"
                    }
                    if (a11y?.clickNodeByText(target) == true) {
                        "Clicked accessibility node '$target'"
                    } else {
                        "Element '$target' not found"
                    }
                }
                "TYPE" -> {
                    val textToType = decision.inputText
                    if (textToType.isEmpty()) return@withContext "Empty input text"
                    if (webView != null && executeWebDomType(webView, decision.targetText, textToType)) {
                        return@withContext "Typed into web field"
                    }
                    if (a11y?.setTextOnNode(decision.targetText.ifBlank { null }, textToType) == true) {
                        "Typed into accessibility field"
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

    private suspend fun executeWebDomType(webView: WebView, target: String, inputText: String): Boolean {
        val safeTarget = JSONObject.quote(target.lowercase(Locale.ROOT))
        val safeValue = JSONObject.quote(inputText)
        val js = """
            (function() {
                var q = $safeTarget;
                var val = $safeValue;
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
