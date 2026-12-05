package com.jarvis.assistant.tools

import android.content.Context
import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.ModelRouter
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.TaskKind
import com.jarvis.assistant.device.CameraPeekHelper
import com.jarvis.assistant.services.JarvisAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * Multi-Tier Deep & Frontier Reasoning Specialist Tool (v5.6.0).
 * Automatically routes complex coding, debugging, architectural planning, math/science, or detailed
 * visual analysis tasks via [ModelRouter] to Gemini 4 Neon (DEEP, MEDIUM thinking) or upgrades
 * formal proofs, advanced math/physics, and deep security/system design to Gemini 4 Carbon (FRONTIER).
 */
class DeepThinkSpecialistTool(
    private val context: Context?,
    private val settingsProvider: () -> JarvisSettings,
    private val prepareScreenForPilot: suspend () -> Unit = {}
) : JarvisTool {

    override val spec = ToolSpec(
        name = "deep_think_specialist",
        description = "READ-ONLY reasoning & visual analysis specialist (cannot tap, type, fill forms, or draw on screen). Escalate a complex reasoning, coding, debugging, math/science, formal proof, multi-step planning, or detailed visual analysis task to the multi-tier specialist core via ModelRouter (Gemini 4 Neon DEEP or Gemini 4 Carbon FRONTIER, MEDIUM thinking). Optionally attaches the current phone screen and/or rear camera photo. For worksheets or forms on screen, use this tool ONLY to read and solve the questions, then fill editable fields via locate_and_tap/type_text or write answers onto static PDF/image worksheets via draw_on_screen.",
        params = listOf(
            ToolParam(
                name = "task",
                type = "string",
                description = "Full description of the complex reasoning, coding, debugging, proof, planning, or visual analysis task.",
                required = true
            ),
            ToolParam(
                name = "include_screen",
                type = "boolean",
                description = "Optional. Set true to capture and attach the current phone screen for deep visual analysis.",
                required = false
            ),
            ToolParam(
                name = "include_camera",
                type = "boolean",
                description = "Optional. Set true to capture and attach a rear camera photo for deep real-world visual analysis.",
                required = false
            ),
            ToolParam(
                name = "complexity",
                type = "string",
                description = "Optional tier override: 'auto' (default, automatically chooses Gemini 4 Neon or upgrades to Gemini 4 Carbon for proofs/frontier math/system design), 'deep' (Gemini 4 Neon), or 'frontier' (Gemini 4 Carbon).",
                required = false,
                enumValues = listOf("auto", "deep", "frontier")
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val task = args.optString("task", "").trim()
        if (task.isBlank()) {
            return ToolExecutionOutput(false, "Parameter 'task' is required for deep_think_specialist.")
        }

        val settings = settingsProvider()
        if (settings.geminiApiKey.isBlank()) {
            return ToolExecutionOutput(false, "Gemini API key is required for deep_think_specialist.")
        }

        val includeScreen = args.optBoolean("include_screen", false)
        val includeCamera = args.optBoolean("include_camera", false)
        val complexity = args.optString("complexity", "auto").trim().ifBlank { "auto" }

        val images = mutableListOf<Pair<String, ByteArray>>()
        val notes = mutableListOf<String>()

        if (includeScreen) {
            val a11y = JarvisAccessibilityService.instance
            if (a11y != null) {
                prepareScreenForPilot()
                delay(120L)
                val (jpeg, msg) = a11y.captureScreenJpeg()
                if (jpeg != null && jpeg.isNotEmpty()) {
                    images.add("Current phone screenshot" to jpeg)
                } else {
                    notes.add("Screen capture unavailable: $msg")
                }
            } else {
                notes.add("Screen capture unavailable: Accessibility Phone Pilot is offline.")
            }
        }

        if (includeCamera) {
            if (context != null) {
                val (jpeg, msg) = CameraPeekHelper.captureRearCameraJpeg(context)
                if (jpeg != null && jpeg.isNotEmpty()) {
                    images.add("Rear camera snapshot" to jpeg)
                } else {
                    notes.add("Camera capture unavailable: $msg")
                }
            } else {
                notes.add("Camera capture unavailable in this environment.")
            }
        }

        val routeDecision = ModelRouter.route(
            text = task,
            settings = settings,
            taskKind = TaskKind.DEEP_THINK,
            requestedComplexity = complexity
        )
        val promptWithNotes = if (notes.isEmpty()) {
            task
        } else {
            "$task\n\n[Capture notes: ${notes.joinToString("; ")}]"
        }

        val client = GeminiLlmClient(
            apiKey = settings.geminiApiKey,
            model = routeDecision.model,
            thinkingLevel = routeDecision.thinkingLevel
        )
        val answer = try {
            client.deepThink(
                task = promptWithNotes,
                imagesJpeg = images
            ).trim()
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            return ToolExecutionOutput(
                false,
                "Deep Think Specialist (${routeDecision.model}) failed: ${err.message ?: "unknown error"}"
            )
        }
        if (answer.isBlank()) {
            return ToolExecutionOutput(
                false,
                "Deep Think Specialist (${routeDecision.model}) returned an empty response."
            )
        }

        return ToolExecutionOutput(
            success = true,
            message = answer,
            data = JSONObject()
                .put("model", routeDecision.model)
                .put("tier", routeDecision.tier.name.lowercase())
                .put("thinking_level", routeDecision.thinkingLevel)
                .put("route_reason", routeDecision.reason)
                .put("attached_images", images.size)
        )
    }
}
