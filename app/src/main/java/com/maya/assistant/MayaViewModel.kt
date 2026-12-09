package com.maya.assistant

import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale

data class ChatMessage(val text: String, val fromUser: Boolean)
data class PlanStep(val action: String, val target: String, val status: StepStatus = StepStatus.PENDING)
enum class StepStatus { PENDING, RUNNING, DONE, FAILED }

data class MayaUiState(
    val messages: List<ChatMessage> = listOf(ChatMessage("नमस्ते! मैं Maya हूँ। आप क्या करना चाहेंगे?", false)),
    val steps: List<PlanStep> = emptyList(),
    val busy: Boolean = false,
    val listening: Boolean = false,
    val thinking: Boolean = false,
    val auto: Boolean = false,
    val awaitingNext: Boolean = false,
    val dndDialog: Boolean = false
)

class MayaViewModel(application: Application) : AndroidViewModel(application), TextToSpeech.OnInitListener {
    private val helper = GeminiHelper()
    private val turns = ArrayDeque<Pair<String, String>>()
    private var executionJob: Job? = null
    private var nextGate: CompletableDeferred<Unit>? = null
    private var tts: TextToSpeech? = TextToSpeech(application, this)
    private val _state = kotlinx.coroutines.flow.MutableStateFlow(MayaUiState())
    val state: kotlinx.coroutines.flow.StateFlow<MayaUiState> = _state

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val result = tts?.setLanguage(Locale("hi", "IN"))
            if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.setLanguage(Locale.US)
            }
        }
    }

    fun setListening(value: Boolean) { _state.value = _state.value.copy(listening = value) }
    fun setAuto(value: Boolean) { _state.value = _state.value.copy(auto = value) }
    fun dismissDndDialog() { _state.value = _state.value.copy(dndDialog = false) }
    fun speakLastReply() {
        val text = _state.value.messages.lastOrNull { !it.fromUser }?.text ?: return
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "maya-last-reply")
    }

    fun send(text: String) {
        val prompt = text.trim()
        if (prompt.isEmpty() || _state.value.thinking) return
        _state.value = _state.value.copy(messages = _state.value.messages + ChatMessage(prompt, true), thinking = true)
        viewModelScope.launch {
            try {
                val raw = helper.ask(prompt, turns.toList())
                val parsed = parseResponse(raw)
                turns.addLast(prompt to parsed.first)
                while (turns.size > 20) turns.removeFirst()
                _state.value = _state.value.copy(
                    messages = _state.value.messages + ChatMessage(parsed.first, false),
                    steps = parsed.second,
                    thinking = false
                )
            } catch (error: Exception) {
                val message = "माफ़ कीजिए, Maya अभी जवाब नहीं दे पाई: ${error.message ?: "नेटवर्क या API त्रुटि"}"
                _state.value = _state.value.copy(messages = _state.value.messages + ChatMessage(message, false), thinking = false)
            }
        }
    }

    private fun parseResponse(raw: String): Pair<String, List<PlanStep>> {
        val clean = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        return try {
            val obj = JSONObject(clean)
            val reply = obj.optString("reply", raw).ifBlank { raw }
            val allowed = setOf("OPEN_APP", "CLICK_TEXT", "TYPE_TEXT", "WAIT", "TOGGLE_TORCH", "SET_VOLUME", "TAKE_PHOTO")
            val array = obj.optJSONArray("steps")
            val steps = buildList {
                if (array != null) for (i in 0 until array.length()) {
                    val step = array.optJSONObject(i) ?: continue
                    val action = step.optString("action").uppercase(Locale.ROOT)
                    if (action in allowed) add(PlanStep(action, step.optString("target")))
                }
            }
            reply to steps
        } catch (_: Exception) { raw to emptyList() }
    }

    fun startPlan() {
        if (executionJob?.isActive == true || _state.value.steps.isEmpty()) return
        executionJob = viewModelScope.launch {
            _state.value = _state.value.copy(busy = true)
            val snapshot = _state.value.steps
            for (index in snapshot.indices) {
                if (index > 0) {
                    if (_state.value.auto) delay(3_000) else {
                        _state.value = _state.value.copy(awaitingNext = true)
                        nextGate = CompletableDeferred()
                        nextGate?.await()
                        nextGate = null
                    }
                }
                _state.value = _state.value.copy(awaitingNext = false)
                updateStep(index, StepStatus.RUNNING)
                val result = executeStep(snapshot[index])
                if (!result.first) {
                    updateStep(index, StepStatus.FAILED)
                    addSystemMessage("Step ${index + 1} ${snapshot[index].action} असफल हुआ: ${result.second}")
                    break
                }
                updateStep(index, StepStatus.DONE)
            }
            _state.value = _state.value.copy(busy = false, awaitingNext = false)
        }
    }

    fun nextStep() { nextGate?.complete(Unit) }
    fun stopPlan() {
        executionJob?.cancel()
        nextGate?.cancel()
        executionJob = null
        _state.value = _state.value.copy(busy = false, awaitingNext = false)
    }

    private suspend fun executeStep(step: PlanStep): Pair<Boolean, String> {
        val context = getApplication<Application>()
        return try {
            when (step.action) {
                "OPEN_APP" -> {
                    val service = MayaAccessibilityService.instance
                        ?: return false to "Accessibility Service चालू करें।"
                    (service.openApp(step.target) to "ऐप नहीं खुल सका")
                }
                "CLICK_TEXT" -> {
                    val service = MayaAccessibilityService.instance
                        ?: return false to "Accessibility Service चालू करें।"
                    service.performClickByText(step.target) to "'${step.target}' बटन नहीं मिला"
                }
                "TYPE_TEXT" -> {
                    val service = MayaAccessibilityService.instance
                        ?: return false to "Accessibility Service चालू करें।"
                    service.typeTextInFocusedField(step.target) to "टेक्स्ट फ़ील्ड नहीं मिला"
                }
                "WAIT" -> {
                    delay(step.target.toLongOrNull()?.coerceIn(0, 60_000) ?: 1_000L)
                    true to ""
                }
                "TOGGLE_TORCH" -> (toggleTorch(context, step.target.equals("ON", true) || step.target.equals("TRUE", true)) to "फ्लैशलाइट उपलब्ध नहीं है")
                "SET_VOLUME" -> {
                    val ok = adjustVolume(context, step.target.toIntOrNull() ?: 50)
                    if (!ok) {
                        _state.value = _state.value.copy(dndDialog = true)
                        false to "वॉल्यूम नियंत्रित नहीं हुआ; Do Not Disturb access जाँचें।"
                    } else true to ""
                }
                "TAKE_PHOTO" -> (takePhoto(context) to "कैमरा ऐप उपलब्ध नहीं है")
                else -> false to "असमर्थित action"
            }
        } catch (e: Exception) { false to (e.message ?: "अज्ञात त्रुटि") }
    }

    private fun updateStep(index: Int, status: StepStatus) {
        _state.value = _state.value.copy(steps = _state.value.steps.mapIndexed { i, step -> if (i == index) step.copy(status = status) else step })
    }
    private fun addSystemMessage(text: String) {
        _state.value = _state.value.copy(messages = _state.value.messages + ChatMessage(text, false))
    }

    override fun onCleared() {
        executionJob?.cancel()
        tts?.stop()
        tts?.shutdown()
        tts = null
        super.onCleared()
    }
}
