package com.jarvis.assistant.tools

import com.jarvis.assistant.agent.RiskLevel
import org.json.JSONObject

class EndConversationTool : JarvisTool {
    override val spec = ToolSpec(
        name = "end_conversation",
        description = "Ends the current active voice conversation cleanly after your brief spoken sign-off so J.A.R.V.I.S. does not reopen the follow-up microphone. ALWAYS call this whenever the user indicates they are done, satisfied, thanking you to wrap up, or saying goodbye (e.g. 'that's it', 'that's all', 'thank you Jarvis', 'thanks, I'm good', 'danke', 'das war's', 'fertig', 'alles klar, danke', 'tschüss'). After calling it, give a brief polite sign-off and the session will close automatically.",
        params = listOf(
            ToolParam(
                name = "farewell_reason",
                type = "string",
                description = "Optional brief reason for ending the conversation (e.g. 'user_thanks', 'user_done', 'goodbye').",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput =
        ToolExecutionOutput(
            success = true,
            message = "Conversation marked to end cleanly after your brief sign-off."
        )
}
