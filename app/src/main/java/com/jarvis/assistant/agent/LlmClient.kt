package com.jarvis.assistant.agent

import com.jarvis.assistant.tools.ToolSpec
import org.json.JSONArray

sealed class LlmMessage {
    data class User(
        val content: String,
        val audioWav: ByteArray? = null
    ) : LlmMessage() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is User) return false
            if (content != other.content) return false
            if (audioWav == null && other.audioWav == null) return true
            if (audioWav == null || other.audioWav == null) return false
            return audioWav.contentEquals(other.audioWav)
        }

        override fun hashCode(): Int {
            var result = content.hashCode()
            result = 31 * result + (audioWav?.contentHashCode() ?: 0)
            return result
        }
    }
    data class Assistant(
        val content: String,
        val toolCalls: List<ToolCall> = emptyList(),
        val rawGeminiParts: JSONArray? = null
    ) : LlmMessage()

    data class ToolOutput(
        val toolCallId: String,
        val toolName: String,
        val output: String
    ) : LlmMessage()
}

data class LlmResponse(
    val text: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val rawGeminiParts: JSONArray? = null
)

interface LlmClient {
    suspend fun complete(
        systemPrompt: String,
        messages: List<LlmMessage>,
        tools: List<ToolSpec>
    ): LlmResponse

    suspend fun completeStreaming(
        systemPrompt: String,
        messages: List<LlmMessage>,
        tools: List<ToolSpec>,
        onTextDelta: (String) -> Unit
    ): LlmResponse = complete(systemPrompt, messages, tools)
}
