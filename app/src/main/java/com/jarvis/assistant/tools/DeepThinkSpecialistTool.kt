package com.jarvis.assistant.tools

import android.content.Context
import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.ThinkingLevel
import com.jarvis.assistant.device.CameraPeekHelper
import com.jarvis.assistant.services.JarvisAccessibilityService
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * Tier 2 Deep Reasoning Specialist Tool.
 * Escalates complex coding, debugging, architectural planning, math/logic, or detailed
 * visual analysis tasks to Gemini 4 Neon (thinkingLevel = MEDIUM).
 */
class DeepThinkSpecialistTool(
    private val context: Context?,
    private val settingsProvider: () -> JarvisSettings,
    private val prepareScreenForPilot: suspend () -> Unit = {}
) : JarvisTool {

    override val spec = ToolSpec(
        name = "deep_think_specialist",
        description = "Escalate a complex reasoning, coding, debugging, multi-step planning, math/logic, or detailed visual analysis task to the Tier 2 specialist model (Gemini 4 Neon with MEDIUM thinking). Optionally attaches a screenshot of the current phone screen and/or a rear camera photo.",
        params = listOf(
            ToolParam(
                name = "task",
                type = "string",
                description = "Full description of the complex reasoning, coding, debugging, planning, or visual analysis task.",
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

        val strongModel = settings.strongModel.trim().ifBlank { GeminiModel.NEON.apiId }
        val promptWithNotes = if (notes.isEmpty()) {
            task
        } else {
            "$task\n\n[Capture notes: ${notes.joinToString("; ")}]"
        }

        val client = GeminiLlmClient(
            apiKey = settings.geminiApiKey,
            model = strongModel,
            thinkingLevel = ThinkingLevel.MEDIUM.apiValue
        )
        val answer = client.deepThink(
            task = promptWithNotes,
            imagesJpeg = images
        )

        return ToolExecutionOutput(
            success = true,
            message = answer,
            data = JSONObject()
                .put("model", strongModel)
                .put("thinking_level", ThinkingLevel.MEDIUM.apiValue)
                .put("attached_images", images.size)
        )
    }
}
