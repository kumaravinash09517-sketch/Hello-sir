package com.maya.assistant

import com.google.ai.client.generativeai.GenerativeModel
import com.google.ai.client.generativeai.type.content

class GeminiHelper {
    suspend fun ask(prompt: String, previousTurns: List<Pair<String, String>>): String {
        require(Config.API_KEY.isNotBlank()) { "Gemini API key is not configured. Set MAYA_GEMINI_API_KEY in the build environment and rebuild." }
        val instruction = content { text(Config.SYSTEM_INSTRUCTION + "\n" + Config.JSON_INSTRUCTION) }
        suspend fun call(modelName: String): String {
            val model = GenerativeModel(
                modelName = modelName,
                apiKey = Config.API_KEY,
                systemInstruction = instruction
            )
            val history = previousTurns.flatMap { (user, assistant) ->
                listOf(content { text(user) }, content { text(assistant) })
            }
            return model.startChat(history = history).sendMessage(prompt).text
                ?: throw IllegalStateException("Gemini returned an empty response.")
        }
        return try {
            call(Config.PRIMARY_MODEL)
        } catch (_: Exception) {
            call(Config.FALLBACK_MODEL)
        }
    }
}
