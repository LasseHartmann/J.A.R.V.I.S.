package com.jarvis.assistant.tools

import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.ModelRouteDecision
import com.jarvis.assistant.agent.ModelRouter
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.TaskKind
import com.jarvis.assistant.assist.WebAppActionResult
import com.jarvis.assistant.assist.WebAppHtmlSanitizer
import com.jarvis.assistant.assist.WebAppPresets
import com.jarvis.assistant.assist.WebAppWindowManager
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Tool 1 (v6.1.0): Open a Movable & Resizable Floating Interactive Web App Window (`open_web_app_window`).
 *
 * Supports:
 * - Instant 0ms offline built-in presets (`dice`, `stopwatch`, `timer`, `pomodoro`, `calculator`,
 *   `counter`, `coin_flip`, `unit_converter`, `metronome`, `notepad`) with optional `config_json`
 * - Direct self-contained `html` mini-apps
 * - Custom AI-generated interactive HTML5/CSS3/JS mini-apps via Gemini (`ModelRouter`, `maxOutputTokens = 8192`)
 */
class OpenWebAppWindowTool(
    private val webAppWindowManager: WebAppWindowManager,
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val htmlGeneratorOverride: (suspend (decision: ModelRouteDecision, prompt: String, systemInstruction: String) -> String)? = null
) : JarvisTool {

    override val spec = ToolSpec(
        name = "open_web_app_window",
        description = "Open a movable & resizable Stark dark-glass floating interactive Web App window on top of ANY app. Pass 'preset' for instant zero-latency built-in tools ('dice', 'stopwatch', 'timer', 'pomodoro', 'calculator', 'counter', 'coin_flip', 'unit_converter', 'metronome', 'notepad') with optional 'config_json' (injected into window.__JARVIS_CONFIG__), OR pass natural-language 'prompt' to generate a bespoke interactive HTML5/CSS3/JS mini-app on the fly via Gemini (e.g. 'tip splitter', 'chess clock', 'guitar tuner', 'habit tracker', 'color picker', 'tic-tac-toe'), OR pass direct self-contained 'html'.",
        params = listOf(
            ToolParam(
                name = "preset",
                type = "string",
                description = "Built-in interactive mini-app preset ID (instant, zero tokens): 'dice', 'stopwatch', 'timer', 'pomodoro', 'calculator', 'counter', 'coin_flip', 'unit_converter', 'metronome', or 'notepad'.",
                required = false,
                enumValues = WebAppPresets.PRESET_IDS
            ),
            ToolParam(
                name = "prompt",
                type = "string",
                description = "Natural-language specification for a custom interactive HTML5/CSS3/JS mini-app generated via Gemini.",
                required = false
            ),
            ToolParam(
                name = "html",
                type = "string",
                description = "Optional direct self-contained offline HTML5/CSS3/JS markup to open immediately without calling Gemini.",
                required = false
            ),
            ToolParam(
                name = "config_json",
                type = "string",
                description = "Optional JSON object injected as window.__JARVIS_CONFIG__ (e.g. '{\"sides\":20,\"count\":2,\"modifier\":5,\"auto_roll\":true}', '{\"minutes\":5,\"label\":\"Tea\",\"auto_start\":true}', '{\"mode\":\"wheel\",\"options\":[\"Pizza\",\"Sushi\",\"Tacos\"]}').",
                required = false
            ),
            ToolParam(
                name = "title",
                type = "string",
                description = "Optional short header title displayed in the floating web app window.",
                required = false
            ),
            ToolParam(
                name = "position",
                type = "string",
                description = "Initial screen anchor position (default 'top_right').",
                required = false,
                enumValues = listOf("top_right", "top_left", "top_center", "bottom_right", "bottom_left", "bottom_center", "center")
            ),
            ToolParam(
                name = "width",
                type = "number",
                description = "Optional initial floating window width in dp (220..560, default ~310).",
                required = false
            ),
            ToolParam(
                name = "height",
                type = "number",
                description = "Optional initial floating window height in dp (220..760, default ~390).",
                required = false
            ),
            ToolParam(
                name = "window_id",
                type = "string",
                description = "Optional explicit window identifier.",
                required = false
            ),
            ToolParam(
                name = "complexity",
                type = "string",
                description = "Optional ModelRouter complexity hint for custom 'prompt' mini-app generation: 'auto' (default), 'simple', 'complex', or 'frontier'.",
                required = false,
                enumValues = listOf("auto", "simple", "complex", "frontier")
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val presetRaw = args.optString("preset", "").trim()
        val prompt = args.optString("prompt", "").trim()
        val directHtml = args.optString("html", "").trim()
        val configJson = extractVisualArgString(args, "config_json", "config")
        val title = args.optString("title", "").trim()
        val position = args.optString("position", "top_right").trim().ifBlank { "top_right" }
        val widthDp = optVisualDouble(args, "width")?.roundToInt()
        val heightDp = optVisualDouble(args, "height")?.roundToInt()
        val windowId = args.optString("window_id", "").trim().takeIf { it.isNotBlank() }
        val complexity = args.optString("complexity", "auto").trim().ifBlank { "auto" }

        // Mode A: Built-in Preset (0ms, zero API tokens)
        if (presetRaw.isNotBlank()) {
            val res = webAppWindowManager.openPreset(
                presetId = presetRaw,
                configJson = configJson,
                title = title,
                position = position,
                widthDp = widthDp,
                heightDp = heightDp,
                windowId = windowId
            )
            return buildOpenOutput(res)
        }

        // Mode B: Direct self-contained HTML
        if (directHtml.isNotBlank()) {
            val res = webAppWindowManager.openCustomHtml(
                rawHtml = directHtml,
                title = title,
                configJson = configJson,
                modelUsed = "",
                position = position,
                widthDp = widthDp,
                heightDp = heightDp,
                windowId = windowId
            )
            return buildOpenOutput(res)
        }

        // Mode C: Gemini-generated custom interactive HTML5/CSS3/JS mini-app
        if (prompt.isBlank()) {
            return ToolExecutionOutput(
                false,
                "Provide 'preset' (${WebAppPresets.PRESET_IDS.joinToString(", ")}), 'prompt' (for a custom AI mini-app), or direct 'html' to open_web_app_window."
            )
        }

        val settings = settingsProvider()
        if (htmlGeneratorOverride == null && settings.geminiApiKey.isBlank()) {
            return ToolExecutionOutput(
                false,
                "Gemini API key is required to generate custom interactive mini-apps (or pass a built-in 'preset' or direct 'html')."
            )
        }

        val decision = ModelRouter.route(
            text = prompt,
            settings = settings,
            taskKind = TaskKind.PROJECT,
            requestedComplexity = complexity
        )
        val systemInstruction = WEB_APP_GENERATION_SYSTEM_PROMPT
        val userTask = buildString {
            appendLine("Build an interactive mobile floating mini-app for: $prompt")
            if (title.isNotBlank()) appendLine("Title: $title")
            if (configJson.isNotBlank()) appendLine("Initial window.__JARVIS_CONFIG__ JSON: $configJson")
            appendLine("Target viewport: compact mobile floating window (260px..380px wide, 280px..520px tall), responsive to live resizing.")
            appendLine("Output ONLY raw self-contained offline HTML5/CSS3/JS (NO prose, NO markdown fences, ZERO external URLs/CDNs/iframes).")
        }

        val rawResponse = try {
            if (htmlGeneratorOverride != null) {
                htmlGeneratorOverride.invoke(decision, userTask, systemInstruction)
            } else {
                val client = GeminiLlmClient(
                    apiKey = settings.geminiApiKey,
                    model = decision.model,
                    thinkingLevel = decision.thinkingLevel
                )
                client.deepThink(
                    task = userTask,
                    imagesJpeg = emptyList(),
                    systemInstruction = systemInstruction,
                    maxOutputTokens = 8192,
                    temperature = 0.3
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            return ToolExecutionOutput(
                false,
                "Custom Web App generation (${decision.model}) failed: ${err.message ?: "unknown error"}"
            )
        }

        val generatedHtml = ProjectOnScreenTool.extractMarkupFromModelOutput(rawResponse)
        if (generatedHtml.isBlank()) {
            return ToolExecutionOutput(
                false,
                "Custom Web App generator (${decision.model}) did not return valid HTML markup."
            )
        }

        val resolvedTitle = title.ifBlank { prompt.take(32).replaceFirstChar { it.uppercase() } }
        val res = webAppWindowManager.openCustomHtml(
            rawHtml = generatedHtml,
            title = resolvedTitle,
            configJson = configJson,
            modelUsed = decision.model,
            position = position,
            widthDp = widthDp,
            heightDp = heightDp,
            windowId = windowId
        )
        return buildOpenOutput(res, decision)
    }

    private fun buildOpenOutput(
        res: WebAppActionResult,
        decision: ModelRouteDecision? = null
    ): ToolExecutionOutput {
        val snap = res.snapshot
        if (!res.ok || snap == null) {
            return ToolExecutionOutput(false, res.message)
        }
        val hostAttached = webAppWindowManager.isHostAttached()
        val hostNote = if (hostAttached) "" else {
            " (Note: enable J.A.R.V.I.S. Accessibility Service or 'Draw over other apps' in Settings to display the floating web app window.)"
        }
        val modelTag = if (decision != null) " via ${decision.model} (${decision.tier.name.lowercase()})" else ""
        val msg = "${res.message}$modelTag$hostNote"
        val data = JSONObject()
            .put("window_id", snap.windowId)
            .put("title", snap.title)
            .put("preset", snap.presetId)
            .put("revision", snap.revision)
            .put("x_px", snap.xPx)
            .put("y_px", snap.yPx)
            .put("width_px", snap.widthPx)
            .put("height_px", snap.heightPx)
            .put("host_attached", hostAttached)
            .put("html_bytes", snap.wrappedHtml.toByteArray(Charsets.UTF_8).size)
        if (decision != null) {
            data.put("model_used", decision.model)
                .put("tier", decision.tier.name.lowercase())
                .put("thinking_level", decision.thinkingLevel)
        }
        return ToolExecutionOutput(true, msg, data)
    }

    companion object {
        internal val WEB_APP_GENERATION_SYSTEM_PROMPT = """
            You are J.A.R.V.I.S. Interactive Floating Mini-App Architect (v6.1).
            Output ONLY raw self-contained offline HTML5/CSS3/JS (NO prose, NO markdown fences, ZERO external URLs/CDNs/fonts/images/fetch/XHR/WebSocket/iframes/objects/embeds).
            DESIGN RULES:
            - Dark Stark glass aesthetic on transparent background using the pre-injected CSS variables: `--accent`, `--accent-soft`, `--accent-glow`, `--surface`, `--surface-2`, `--text`, `--muted`, `--border`, `--ok`, `--danger`.
            - Fully tactile, finger-friendly touch buttons (>= 34px hit height) and fluid responsive layout fitting cleanly from 220px up to 420px wide without horizontal overflow.
            - Read optional initial configuration from `window.__JARVIS_CONFIG__ || {}`.
            - Use Web Audio API for subtle interactive sound cues where appropriate (wrapped safely in try/catch).
            - Keep total markup compact and well under 64 KB.
        """.trimIndent()
    }
}

/**
 * Tool 2 (v6.1.0): Control, Update, Switch Preset, Move, Resize, Undo, Reload, List, or Close
 * the Floating Interactive Web App Window (`control_web_app_window`).
 */
class ControlWebAppWindowTool(
    private val webAppWindowManager: WebAppWindowManager,
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val htmlUpdaterOverride: (suspend (decision: ModelRouteDecision, currentHtml: String, prompt: String, systemInstruction: String) -> String)? = null
) : JarvisTool {

    override val spec = ToolSpec(
        name = "control_web_app_window",
        description = "Control the active floating interactive Web App window: 'update' its HTML/JS via natural-language 'prompt' or direct 'html' (with 10-step undo history), 'undo' the last update/preset switch, 'move' to a screen position or (x,y), 'resize' by size preset ('small'|'medium'|'large'|'wide'|'tall'|'max') or width/height in dp, 'switch_preset' to any of the 10 built-in presets, 'reload', 'list' active window & available presets, or 'close'/'close_all'.",
        params = listOf(
            ToolParam(
                name = "action",
                type = "string",
                description = "Control action to perform on the floating web app window.",
                required = true,
                enumValues = listOf("update", "undo", "move", "resize", "switch_preset", "reload", "list", "close", "close_all")
            ),
            ToolParam(
                name = "window_id",
                type = "string",
                description = "Optional target window_id (defaults to the active web app window).",
                required = false
            ),
            ToolParam(
                name = "prompt",
                type = "string",
                description = "Natural-language modification to apply to the current mini-app when action='update' (e.g. 'add a dark mode toggle and sound effects', 'add D100 button').",
                required = false
            ),
            ToolParam(
                name = "html",
                type = "string",
                description = "Direct replacement self-contained HTML5/CSS3/JS when action='update'.",
                required = false
            ),
            ToolParam(
                name = "preset",
                type = "string",
                description = "Target built-in preset ID/alias when action='switch_preset'.",
                required = false
            ),
            ToolParam(
                name = "config_json",
                type = "string",
                description = "Optional JSON config injected into window.__JARVIS_CONFIG__ for action='switch_preset' or action='update'.",
                required = false
            ),
            ToolParam(
                name = "position",
                type = "string",
                description = "Screen anchor for action='move'.",
                required = false,
                enumValues = listOf("top_right", "top_left", "top_center", "bottom_right", "bottom_left", "bottom_center", "center")
            ),
            ToolParam(
                name = "size",
                type = "string",
                description = "Size preset for action='resize': 'small', 'medium', 'large', 'wide', 'tall', or 'max'.",
                required = false,
                enumValues = listOf("small", "medium", "large", "wide", "tall", "max")
            ),
            ToolParam(
                name = "x",
                type = "number",
                description = "Target left X pixel coordinate for action='move'.",
                required = false
            ),
            ToolParam(
                name = "y",
                type = "number",
                description = "Target top Y pixel coordinate for action='move'.",
                required = false
            ),
            ToolParam(
                name = "width",
                type = "number",
                description = "Target window width in dp for action='resize' (220..560).",
                required = false
            ),
            ToolParam(
                name = "height",
                type = "number",
                description = "Target window height in dp for action='resize' (220..760).",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val action = args.optString("action", "").trim().lowercase().replace('-', '_')
        val windowId = args.optString("window_id", "").trim().takeIf { it.isNotBlank() }

        return when (action) {
            "move" -> {
                val position = args.optString("position", "").trim().takeIf { it.isNotBlank() }
                val xPx = optVisualDouble(args, "x")?.roundToInt()
                val yPx = optVisualDouble(args, "y")?.roundToInt()
                if (position == null && xPx == null && yPx == null) {
                    return ToolExecutionOutput(false, "Provide 'position' or 'x'/'y' for action='move'.")
                }
                toToolOutput("move", webAppWindowManager.moveWindow(xPx = xPx, yPx = yPx, position = position, windowId = windowId))
            }

            "resize" -> {
                val sizePreset = args.optString("size", "").trim().takeIf { it.isNotBlank() }
                val wDp = optVisualDouble(args, "width")?.roundToInt()
                val hDp = optVisualDouble(args, "height")?.roundToInt()
                if (sizePreset == null && wDp == null && hDp == null) {
                    return ToolExecutionOutput(false, "Provide 'size' or 'width'/'height' for action='resize'.")
                }
                toToolOutput(
                    "resize",
                    webAppWindowManager.resizeWindow(widthDp = wDp, heightDp = hDp, sizePreset = sizePreset, windowId = windowId)
                )
            }

            "switch_preset" -> {
                val preset = args.optString("preset", "").trim()
                if (preset.isBlank()) {
                    return ToolExecutionOutput(
                        false,
                        "Provide 'preset' (${WebAppPresets.PRESET_IDS.joinToString(", ")}) for action='switch_preset'."
                    )
                }
                val configJson = extractVisualArgString(args, "config_json", "config")
                val title = args.optString("title", "").trim()
                toToolOutput("switch_preset", webAppWindowManager.switchPreset(preset, configJson = configJson, title = title, windowId = windowId))
            }

            "update" -> handleUpdate(args, windowId)

            "undo" -> toToolOutput("undo", webAppWindowManager.undo(windowId))

            "reload" -> toToolOutput("reload", webAppWindowManager.reload(windowId))

            "minimize" -> toToolOutput("minimize", webAppWindowManager.setMinimized(true, windowId))

            "expand", "restore" -> toToolOutput("expand", webAppWindowManager.setMinimized(false, windowId))

            "list" -> {
                val snap = webAppWindowManager.currentSnapshot()
                val presetsArr = JSONArray(WebAppPresets.PRESET_IDS)
                val data = JSONObject()
                    .put("action", "list")
                    .put("active", snap != null)
                    .put("presets", presetsArr)
                val msg = if (snap != null) {
                    data.put("window_id", snap.windowId)
                        .put("title", snap.title)
                        .put("preset", snap.presetId)
                        .put("revision", snap.revision)
                        .put("undo_depth", snap.undoDepth)
                        .put("minimized", snap.minimized)
                        .put("keyboard_focusable", snap.keyboardFocusable)
                    "Active floating web app: '${snap.title}' [window_id=${snap.windowId}, preset=${snap.presetId.ifBlank { "custom" }}, rev=${snap.revision}, undo=${snap.undoDepth}]. Built-in presets (${WebAppPresets.PRESET_IDS.size}): ${WebAppPresets.PRESET_IDS.joinToString(", ")}."
                } else {
                    "No floating web app window is currently open. Built-in presets (${WebAppPresets.PRESET_IDS.size}): ${WebAppPresets.PRESET_IDS.joinToString(", ")}."
                }
                ToolExecutionOutput(true, msg, data)
            }

            "close", "close_all" -> {
                val targetId = if (action == "close_all") null else windowId
                val closed = webAppWindowManager.close(targetId)
                val msg = if (closed) {
                    "Closed floating interactive web app window."
                } else {
                    "No active floating web app window to close."
                }
                ToolExecutionOutput(
                    true,
                    msg,
                    JSONObject().put("action", action).put("closed", closed)
                )
            }

            else -> ToolExecutionOutput(
                false,
                "Unknown control_web_app_window action '$action'. Supported: update, undo, move, resize, switch_preset, reload, list, close, close_all."
            )
        }
    }

    private suspend fun handleUpdate(args: JSONObject, windowId: String?): ToolExecutionOutput {
        val snap = webAppWindowManager.currentSnapshot()
            ?: return ToolExecutionOutput(false, "No floating web app window is open to update. Call open_web_app_window first.")
        if (windowId != null && snap.windowId != windowId) {
            return ToolExecutionOutput(false, "No active web app window matched '$windowId'.")
        }

        val directHtml = args.optString("html", "").trim()
        val prompt = args.optString("prompt", "").trim()
        val configRaw = extractVisualArgString(args, "config_json", "config")
        val hasConfig = args.has("config_json") || args.has("config")
        val newTitle = args.optString("title", "").trim().takeIf { it.isNotBlank() }

        if (directHtml.isNotBlank()) {
            return toToolOutput(
                "update",
                webAppWindowManager.updateHtml(
                    rawHtml = directHtml,
                    title = newTitle,
                    configJson = if (hasConfig) configRaw else null,
                    windowId = windowId
                )
            )
        }

        if (prompt.isBlank() && hasConfig && snap.presetId.isNotBlank()) {
            return toToolOutput(
                "update",
                webAppWindowManager.switchPreset(
                    presetId = snap.presetId,
                    configJson = configRaw,
                    title = newTitle ?: snap.title,
                    windowId = windowId
                )
            )
        }

        if (prompt.isBlank()) {
            return ToolExecutionOutput(false, "Provide 'prompt', direct 'html', or 'config_json' for action='update'.")
        }

        val settings = settingsProvider()
        if (htmlUpdaterOverride == null && settings.geminiApiKey.isBlank()) {
            return ToolExecutionOutput(false, "Gemini API key is required for prompt-based web app updates (or pass direct 'html').")
        }

        val decision = ModelRouter.route(
            text = prompt,
            settings = settings,
            taskKind = TaskKind.PROJECT
        )
        val systemInstruction = OpenWebAppWindowTool.WEB_APP_GENERATION_SYSTEM_PROMPT
        val userTask = buildString {
            appendLine("Update the existing interactive floating mini-app according to this request: $prompt")
            if (hasConfig) appendLine("Updated window.__JARVIS_CONFIG__: ${WebAppHtmlSanitizer.normalizeConfigJson(configRaw)}")
            appendLine("Current HTML/CSS/JS source:")
            appendLine(snap.rawHtml)
            appendLine("Return ONLY the complete updated offline HTML5/CSS3/JS markup (NO prose, NO markdown fences, ZERO external URLs/CDNs).")
        }

        val rawResp = try {
            if (htmlUpdaterOverride != null) {
                htmlUpdaterOverride.invoke(decision, snap.rawHtml, userTask, systemInstruction)
            } else {
                GeminiLlmClient(
                    apiKey = settings.geminiApiKey,
                    model = decision.model,
                    thinkingLevel = decision.thinkingLevel
                ).deepThink(
                    task = userTask,
                    imagesJpeg = emptyList(),
                    systemInstruction = systemInstruction,
                    maxOutputTokens = 8192,
                    temperature = 0.25
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            return ToolExecutionOutput(false, "Web App update (${decision.model}) failed: ${err.message ?: "unknown error"}")
        }

        val updatedHtml = ProjectOnScreenTool.extractMarkupFromModelOutput(rawResp)
        if (updatedHtml.isBlank()) {
            return ToolExecutionOutput(false, "Web App update (${decision.model}) did not return valid HTML markup.")
        }

        val res = webAppWindowManager.updateHtml(
            rawHtml = updatedHtml,
            title = newTitle,
            configJson = if (hasConfig) configRaw else null,
            modelUsed = decision.model,
            windowId = windowId
        )
        val out = toToolOutput("update", res)
        return out.copy(
            data = (out.data ?: JSONObject()).put("model_used", decision.model).put("tier", decision.tier.name.lowercase())
        )
    }

    private fun toToolOutput(action: String, res: WebAppActionResult): ToolExecutionOutput {
        val data = JSONObject().put("action", action)
        res.snapshot?.let { s ->
            data.put("window_id", s.windowId)
                .put("title", s.title)
                .put("preset", s.presetId)
                .put("revision", s.revision)
                .put("undo_depth", s.undoDepth)
                .put("x_px", s.xPx)
                .put("y_px", s.yPx)
                .put("width_px", s.widthPx)
                .put("height_px", s.heightPx)
                .put("minimized", s.minimized)
                .put("keyboard_focusable", s.keyboardFocusable)
                .put("reload_nonce", s.reloadNonce)
        }
        return ToolExecutionOutput(res.ok, res.message, data)
    }
}
