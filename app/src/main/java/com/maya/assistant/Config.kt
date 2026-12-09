package com.maya.assistant

/** API credentials are supplied to Gradle via MAYA_GEMINI_API_KEY; never commit live keys. */
object Config {
    const val API_KEY: String = BuildConfig.GEMINI_API_KEY
    const val PRIMARY_MODEL = "gemini-3.6-flash"
    const val FALLBACK_MODEL = "gemini-3.5-flash"
    const val SYSTEM_INSTRUCTION = "You are Maya, an Android automation agent. When the user asks you to do something on another app (like Instagram), you must break it down into a sequential JSON array of steps. Each step should contain an 'action' (e.g., OPEN_APP, CLICK_TEXT, TYPE_TEXT) and a 'target' (e.g., 'com.instagram.android', 'Follow', 'Hello'). The app will parse your JSON and execute the steps one by one."
    const val JSON_INSTRUCTION = "Respond with a JSON object only, shaped as {\"reply\": \"<short answer in the user's language>\", \"steps\": [{\"action\": \"...\", \"target\": \"...\"}]}. Allowed actions: OPEN_APP, CLICK_TEXT, TYPE_TEXT, WAIT, TOGGLE_TORCH, SET_VOLUME, TAKE_PHOTO. For casual chat, use an empty steps array."
}
