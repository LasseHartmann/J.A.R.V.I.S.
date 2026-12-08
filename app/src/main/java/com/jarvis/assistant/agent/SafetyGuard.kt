package com.jarvis.assistant.agent

import com.jarvis.assistant.services.ScreenTreeSerializer
import com.jarvis.assistant.services.UiNodeSnapshot
import com.jarvis.assistant.tools.ToolSpec

data class SafetyAssessment(
    val riskLevel: RiskLevel,
    val requiresConfirmation: Boolean,
    val title: String,
    val detail: String,
    val reason: String
)

object SafetyGuard {

    private val criticalUiKeywords = listOf(
        "pay", "purchase", "buy now", "checkout", "transfer", "wire", "confirm payment",
        "delete", "erase", "remove permanently", "uninstall", "factory reset", "format",
        "authorize", "approve transaction", "place order"
    )

    private val sensitiveUiKeywords = listOf(
        "send", "post", "publish", "tweet", "share now", "call", "dial", "submit"
    )

    private val screenMutationTools = setOf("locate_and_tap", "tap_element", "tap_coordinates", "type_text", "drag_and_drop", "touch_gesture")

    fun assess(
        call: ToolCall,
        spec: ToolSpec?,
        safetyMode: SafetyMode,
        foregroundPackage: String,
        lastNodes: List<UiNodeSnapshot>
    ): SafetyAssessment {
        var risk = spec?.defaultRisk ?: RiskLevel.SENSITIVE
        var reason = when (risk) {
            RiskLevel.SAFE -> "Standard device action."
            RiskLevel.SENSITIVE -> "Action performs outbound communication or system policy change."
            RiskLevel.CRITICAL -> "High-impact action requiring explicit confirmation."
        }

        // Security shield for financial/password apps
        if (call.name in screenMutationTools && ScreenTreeSerializer.isSensitivePackage(foregroundPackage)) {
            risk = RiskLevel.CRITICAL
            reason = "Foreground app '$foregroundPackage' is protected under the Stark Security Shield."
        }

        // Inspect tap/drag/gesture targets for destructive/payment/outbound labels
        if (call.name in setOf("tap_element", "locate_and_tap", "drag_and_drop", "touch_gesture")) {
            val targetLabel = when (call.name) {
                "locate_and_tap", "touch_gesture" -> call.arguments.optString("target", "").trim().lowercase()
                "drag_and_drop" -> listOf(
                    call.arguments.optString("from_target", "").trim(),
                    call.arguments.optString("to_target", "").trim()
                ).filter { it.isNotBlank() }.joinToString(" ").lowercase()
                else -> resolveTargetLabel(call, lastNodes).lowercase()
            }
            if (targetLabel.isNotBlank()) {
                when {
                    criticalUiKeywords.any { targetLabel.contains(it) } -> {
                        risk = RiskLevel.CRITICAL
                        reason = "Target UI button ('$targetLabel') appears financial or destructive."
                    }

                    sensitiveUiKeywords.any { targetLabel.contains(it) } && risk == RiskLevel.SAFE -> {
                        risk = RiskLevel.SENSITIVE
                        reason = "Target UI button ('$targetLabel') may transmit or publish data."
                    }
                }
            }
        }

        if (call.name == "global_action" && call.arguments.optString("action").lowercase() in setOf("power_dialog")) {
            risk = RiskLevel.SENSITIVE
            reason = "System power menu interaction."
        }

        // Dynamic action-based safety elevation for Google Workspace outbound & destructive operations (v6.7.0)
        val wsAction = call.arguments.optString("action", "").trim().lowercase()
        when (call.name) {
            "google_gmail" -> when (wsAction) {
                "send", "reply" -> {
                    risk = RiskLevel.SENSITIVE
                    reason = "Outbound email transmission via Gmail."
                }
                "trash" -> {
                    risk = RiskLevel.SENSITIVE
                    reason = "Moves a Gmail message to Trash."
                }
            }
            "google_calendar" -> if (wsAction == "delete_event") {
                risk = RiskLevel.SENSITIVE
                reason = "Deletes a Google Calendar event."
            }
            "google_drive" -> if (wsAction == "trash_file") {
                risk = RiskLevel.SENSITIVE
                reason = "Moves a Google Drive file to Trash."
            }
            "google_tasks" -> if (wsAction == "delete_task") {
                risk = RiskLevel.SENSITIVE
                reason = "Deletes a Google Task."
            }
            "google_keep" -> if (wsAction == "delete") {
                risk = RiskLevel.SENSITIVE
                reason = "Deletes a Google Keep note."
            }
        }

        val requiresConfirmation = when (safetyMode) {
            SafetyMode.STRICT -> risk != RiskLevel.SAFE || call.name in screenMutationTools
            SafetyMode.BALANCED -> risk == RiskLevel.SENSITIVE || risk == RiskLevel.CRITICAL
            SafetyMode.AUTONOMOUS -> risk == RiskLevel.CRITICAL
        }

        val title = formatActionTitle(call)
        val detail = formatActionDetail(call, lastNodes)

        return SafetyAssessment(
            riskLevel = risk,
            requiresConfirmation = requiresConfirmation,
            title = title,
            detail = detail,
            reason = reason
        )
    }

    private fun resolveTargetLabel(call: ToolCall, lastNodes: List<UiNodeSnapshot>): String {
        val query = call.arguments.optString("query", "").trim()
        if (query.isNotBlank()) return query
        val nodeId = if (call.arguments.has("node_id") && !call.arguments.isNull("node_id")) {
            call.arguments.optInt("node_id", -1)
        } else -1
        if (nodeId > 0) {
            val node = lastNodes.firstOrNull { it.index == nodeId }
            if (node != null) return node.primaryLabel
        }
        return ""
    }

    private fun formatActionTitle(call: ToolCall): String = when (call.name) {
        "send_sms" -> "Authorize Outbound SMS"
        "make_call" -> "Authorize Phone Call"
        "reply_notification" -> "Authorize Notification Reply"
        "set_dnd" -> "Authorize Do Not Disturb Change"
        "locate_and_tap", "tap_element", "tap_coordinates", "drag_and_drop", "touch_gesture" -> "Authorize Screen Interaction"
        "type_text" -> "Authorize Text Entry"
        "create_calendar_event" -> "Authorize Calendar Entry"
        "google_gmail" -> when (call.arguments.optString("action").trim().lowercase()) {
            "send" -> "Authorize Outbound Gmail"
            "reply" -> "Authorize Gmail Reply"
            "trash" -> "Authorize Trash Gmail Message"
            else -> "Authorize Gmail Action"
        }
        "google_calendar" -> when (call.arguments.optString("action").trim().lowercase()) {
            "delete_event" -> "Authorize Delete Calendar Event"
            else -> "Authorize Google Calendar Action"
        }
        "google_drive" -> when (call.arguments.optString("action").trim().lowercase()) {
            "trash_file" -> "Authorize Trash Google Drive File"
            else -> "Authorize Google Drive Action"
        }
        "google_tasks" -> when (call.arguments.optString("action").trim().lowercase()) {
            "delete_task" -> "Authorize Delete Google Task"
            else -> "Authorize Google Tasks Action"
        }
        "google_keep" -> when (call.arguments.optString("action").trim().lowercase()) {
            "delete" -> "Authorize Delete Google Keep Note"
            else -> "Authorize Google Keep Action"
        }
        else -> "Authorize ${call.name.replace('_', ' ').replaceFirstChar { it.uppercase() }}"
    }

    private fun formatActionDetail(call: ToolCall, lastNodes: List<UiNodeSnapshot>): String = when (call.name) {
        "send_sms" -> "To ${call.arguments.optString("phone_number")}: \"${call.arguments.optString("message")}\""
        "make_call" -> "Dial ${call.arguments.optString("phone_number")}"
        "reply_notification" -> "Reply: \"${call.arguments.optString("reply_text")}\""
        "set_dnd" -> if (call.arguments.optBoolean("enabled")) "Enable Do Not Disturb" else "Disable Do Not Disturb"
        "tap_element" -> {
            val label = resolveTargetLabel(call, lastNodes)
            if (label.isNotBlank()) "Tap '$label'" else "Tap node #${call.arguments.optInt("node_id")}"
        }
        "google_gmail" -> {
            val act = call.arguments.optString("action").trim().lowercase()
            when (act) {
                "send" -> "Send email to ${call.arguments.optString("to")}: \"${call.arguments.optString("subject")}\""
                "reply" -> "Reply to message ${call.arguments.optString("message_id")}: \"${call.arguments.optString("body").take(100)}\""
                "trash" -> "Move Gmail message ${call.arguments.optString("message_id")} to Trash"
                else -> call.arguments.toString().take(180)
            }
        }
        "google_calendar" -> {
            val evId = call.arguments.optString("event_id")
            if (call.arguments.optString("action").equals("delete_event", ignoreCase = true)) {
                "Delete Google Calendar event '$evId'"
            } else call.arguments.toString().take(180)
        }
        "google_drive" -> {
            val fid = call.arguments.optString("file_id")
            if (call.arguments.optString("action").equals("trash_file", ignoreCase = true)) {
                "Move Google Drive file '$fid' to Trash"
            } else call.arguments.toString().take(180)
        }
        "google_tasks" -> {
            val tid = call.arguments.optString("task_id")
            if (call.arguments.optString("action").equals("delete_task", ignoreCase = true)) {
                "Delete Google Task '$tid'"
            } else call.arguments.toString().take(180)
        }
        "google_keep" -> {
            val nid = call.arguments.optString("note_id")
            if (call.arguments.optString("action").equals("delete", ignoreCase = true)) {
                "Delete Google Keep note '$nid'"
            } else call.arguments.toString().take(180)
        }

        else -> call.arguments.toString().take(180)
    }
}
