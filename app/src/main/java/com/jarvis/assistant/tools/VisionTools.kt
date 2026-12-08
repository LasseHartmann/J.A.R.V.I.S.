package com.jarvis.assistant.tools

import android.content.Context
import android.util.Log
import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.device.CameraPeekHelper
import com.jarvis.assistant.services.JarvisAccessibilityService
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject

internal const val DUAL_SOURCE_VISION_SYSTEM_PROMPT =
    "You are J.A.R.V.I.S. Dual-Source Visual Core. You may receive BOTH the user's live Phone Screen AND their Rear Camera photo in the same request. " +
        "Inspect ALL provided images and determine which view actually shows what the user is asking about (e.g. a cat, car, person, plant, product, or text displayed on the phone screen vs. a real-world subject in front of the rear camera). " +
        "Ignore irrelevant views such as a dark desk/tabletop, ceiling, floor, or plain home/chat UI when the requested subject clearly appears in the other image. " +
        "Answer accurately and concisely in plain spoken text without listing irrelevant views unless helpful."

class AnalyzeScreenVisionTool(
    private val settingsProvider: () -> JarvisSettings,
    private val prepareScreenForPilot: suspend () -> Unit = {},
    private val context: Context? = null,
    private val screenCaptureOverride: (suspend () -> Pair<ByteArray?, String>)? = null,
    private val cameraCaptureOverride: (suspend () -> Pair<ByteArray?, String>)? = null,
    private val visionAnalyzerOverride: (suspend (images: List<Pair<String, ByteArray>>, prompt: String, systemInstruction: String) -> String)? = null
) : JarvisTool {
    override val spec = ToolSpec(
        name = "analyze_screen_vision",
        description = "Capture a visual screenshot of the current phone screen (and optionally scan the rear camera in parallel when include_camera=true) and inspect with Gemini 4 Vision. Use for photos, images, maps, charts, videos, translations, QR codes, visual identification, or locating unlabeled icon buttons.",
        params = listOf(
            ToolParam(
                "question",
                "string",
                "What to inspect, identify, translate, summarize, or locate on the screen (mention if you need normalized 0.0-1.0 x,y coordinates for tapping an unlabeled icon).",
                required = true
            ),
            ToolParam(
                "include_camera",
                "boolean",
                "Optional. Set true to ALSO snap the rear camera in parallel so both screen and real-world camera are checked in one pass (default false).",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val question = args.optString("question", "").trim().ifBlank { "Describe what is currently shown on the screen." }
        val includeCamera = args.optBoolean("include_camera", false)
        val settings = settingsProvider()
        if (visionAnalyzerOverride == null && settings.geminiApiKey.isBlank()) {
            return ToolExecutionOutput(false, "Gemini API key is required for visual screen analysis.")
        }

        val t0 = System.currentTimeMillis()
        val (screenRes, camRes) = coroutineScope {
            val screenJob = async {
                if (screenCaptureOverride != null) {
                    screenCaptureOverride.invoke()
                } else {
                    val a11y = JarvisAccessibilityService.instance
                    if (a11y == null) {
                        null to "Accessibility Phone Pilot is offline. Enable it in Jarvis permissions for Screen Vision."
                    } else {
                        prepareScreenForPilot()
                        a11y.captureScreenJpeg(maxDimension = 960, quality = 74)
                    }
                }
            }
            val camJob = if (includeCamera) {
                async {
                    if (cameraCaptureOverride != null) {
                        cameraCaptureOverride.invoke()
                    } else if (context != null) {
                        CameraPeekHelper.captureRearCameraJpeg(context)
                    } else {
                        null to "Rear camera unavailable."
                    }
                }
            } else null

            screenJob.await() to camJob?.await()
        }
        val captureMs = System.currentTimeMillis() - t0

        val images = mutableListOf<Pair<String, ByteArray>>()
        val sources = mutableListOf<String>()
        val screenBytes = screenRes.first
        if (screenBytes != null && screenBytes.isNotEmpty()) {
            images.add("Phone Screen" to screenBytes)
            sources.add("screen")
        }
        val camBytes = camRes?.first
        if (camBytes != null && camBytes.isNotEmpty()) {
            images.add("Rear Camera" to camBytes)
            sources.add("camera")
        }
        if (images.isEmpty()) {
            return ToolExecutionOutput(false, screenRes.second.ifBlank { camRes?.second ?: "Unable to capture screen or camera." })
        }

        val isDual = images.size > 1
        val sysPrompt = if (isDual) {
            DUAL_SOURCE_VISION_SYSTEM_PROMPT
        } else {
            "You are J.A.R.V.I.S. visual analysis module. Answer accurately and concisely based strictly on the image."
        }
        val prompt = if (isDual) {
            "User question: $question\nInspect both the Phone Screen and the Rear Camera photo and answer directly from whichever view shows the subject."
        } else {
            """
                Analyze this smartphone screenshot to answer the user's request.
                If asked to locate a clickable icon/button, also include its approximate normalized screen coordinates (x_norm, y_norm from 0.0 to 1.0).
                Request: $question
            """.trimIndent()
        }

        val answer = if (visionAnalyzerOverride != null) {
            visionAnalyzerOverride.invoke(images, prompt, sysPrompt)
        } else {
            val client = GeminiLlmClient(apiKey = settings.geminiApiKey, model = settings.geminiModel)
            client.analyzeImages(images, prompt, sysPrompt)
        }
        val totalMs = System.currentTimeMillis() - t0
        Log.i("VisionBench", "analyze_screen_vision ok sources=$sources captureMs=$captureMs totalMs=$totalMs")
        return ToolExecutionOutput(
            success = true,
            message = answer,
            data = JSONObject()
                .put("sources_scanned", JSONArray(sources))
                .put("capture_ms", captureMs)
                .put("total_ms", totalMs)
        )
    }
}

class LookWithCameraTool(
    private val context: Context?,
    private val settingsProvider: () -> JarvisSettings,
    private val prepareScreenForPilot: suspend () -> Unit = {},
    private val screenCaptureOverride: (suspend () -> Pair<ByteArray?, String>)? = null,
    private val cameraCaptureOverride: (suspend () -> Pair<ByteArray?, String>)? = null,
    private val visionAnalyzerOverride: (suspend (images: List<Pair<String, ByteArray>>, prompt: String, systemInstruction: String) -> String)? = null
) : JarvisTool {
    override val spec = ToolSpec(
        name = "look_with_camera",
        description = "Scan BOTH the rear camera AND the live phone screen in parallel (include_screen=true default) with Gemini 4 Vision — ideal for 'what breed is this cat?', 'what car is this?', 'what is this?', or any real-world/on-screen identification. Set include_screen=false only when the user asks strictly for the camera alone.",
        params = listOf(
            ToolParam("question", "string", "What to look for, identify, read, or translate across the camera and/or screen.", required = true),
            ToolParam(
                "include_screen",
                "boolean",
                "When true (default), ALSO captures the live phone screen in parallel so subjects shown on screen (photos, videos, articles) are identified just as seamlessly as real-world objects in front of the rear camera. Set false for rear-camera-only.",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val question = args.optString("question", "").trim().ifBlank { "Describe what is visible on the screen or in front of the camera." }
        val includeScreen = args.optBoolean("include_screen", true)
        val settings = settingsProvider()
        if (visionAnalyzerOverride == null && settings.geminiApiKey.isBlank()) {
            return ToolExecutionOutput(false, "Gemini API key is required for visual analysis.")
        }

        val t0 = System.currentTimeMillis()
        val (camRes, screenRes) = coroutineScope {
            val camJob = async {
                if (cameraCaptureOverride != null) {
                    cameraCaptureOverride.invoke()
                } else if (context != null) {
                    CameraPeekHelper.captureRearCameraJpeg(context)
                } else {
                    null to "Rear camera unavailable."
                }
            }
            val screenJob = if (includeScreen) {
                async {
                    if (screenCaptureOverride != null) {
                        screenCaptureOverride.invoke()
                    } else {
                        val a11y = JarvisAccessibilityService.instance
                        if (a11y == null) {
                            null to "Accessibility Phone Pilot offline."
                        } else {
                            prepareScreenForPilot()
                            a11y.captureScreenJpeg(maxDimension = 896, quality = 72)
                        }
                    }
                }
            } else null

            camJob.await() to screenJob?.await()
        }
        val captureMs = System.currentTimeMillis() - t0

        val images = mutableListOf<Pair<String, ByteArray>>()
        val sources = mutableListOf<String>()
        val screenBytes = screenRes?.first
        if (screenBytes != null && screenBytes.isNotEmpty()) {
            images.add("Phone Screen" to screenBytes)
            sources.add("screen")
        }
        val camBytes = camRes.first
        if (camBytes != null && camBytes.isNotEmpty()) {
            images.add("Rear Camera" to camBytes)
            sources.add("camera")
        }

        if (images.isEmpty()) {
            val err = listOfNotNull(
                camRes.second.takeIf { it.isNotBlank() },
                screenRes?.second?.takeIf { it.isNotBlank() }
            ).joinToString(" | ").ifBlank { "Unable to capture rear camera or screen." }
            return ToolExecutionOutput(false, err)
        }

        val isDual = images.size > 1
        val sysPrompt = if (isDual) {
            DUAL_SOURCE_VISION_SYSTEM_PROMPT
        } else {
            "You are J.A.R.V.I.S. visual analysis module. Answer accurately and concisely based strictly on the image."
        }
        val prompt = if (isDual) {
            "User question: $question\nInspect BOTH the Phone Screen and the Rear Camera photo and answer directly from whichever view shows what the user is asking about."
        } else {
            question
        }

        val answer = if (visionAnalyzerOverride != null) {
            visionAnalyzerOverride.invoke(images, prompt, sysPrompt)
        } else {
            val client = GeminiLlmClient(apiKey = settings.geminiApiKey, model = settings.geminiModel)
            client.analyzeImages(images, prompt, sysPrompt)
        }
        val totalMs = System.currentTimeMillis() - t0
        Log.i("VisionBench", "look_with_camera ok sources=$sources captureMs=$captureMs totalMs=$totalMs")
        return ToolExecutionOutput(
            success = true,
            message = answer,
            data = JSONObject()
                .put("sources_scanned", JSONArray(sources))
                .put("capture_ms", captureMs)
                .put("total_ms", totalMs)
        )
    }
}
