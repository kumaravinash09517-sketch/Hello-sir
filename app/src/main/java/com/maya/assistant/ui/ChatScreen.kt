package com.maya.assistant.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.provider.Settings
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.maya.assistant.*
import kotlinx.coroutines.launch
import java.util.Locale

private val purple = Color(0xFF9D4EDD)
private val blue = Color(0xFF3A86FF)

@Composable
fun MayaTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(primary = purple, secondary = blue, background = Color(0xFF0A0A16), surface = Color(0xFF17152A)), content = content)
}

@Composable
fun ChatScreen(vm: MayaViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val listState = rememberLazyListState()
    var input by remember { mutableStateOf("") }
    var recognizer by remember { mutableStateOf<SpeechRecognizer?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(state.messages.size) { if (state.messages.isNotEmpty()) listState.animateScrollToItem(state.messages.lastIndex) }
    DisposableEffect(Unit) { onDispose { recognizer?.destroy(); recognizer = null } }

    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF0A0A16), Color(0xFF1A0F33))))) {
        Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 16.dp)) {
            AvatarHeader(state.thinking, state.listening)
            if (MayaAccessibilityService.instance == null) {
                Card(Modifier.fillMaxWidth().padding(bottom = 8.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF4A3512))) {
                    Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("ऐप नियंत्रण के लिए Maya Automation चालू करें।", Modifier.weight(1f), color = Color.White, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) { Text("खोलें") }
                    }
                }
            }
            LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.messages) { message ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (message.fromUser) Arrangement.End else Arrangement.Start) {
                        Surface(color = if (message.fromUser) purple.copy(alpha = .8f) else Color.White.copy(alpha = .10f), shape = RoundedCornerShape(18.dp), modifier = Modifier.widthIn(max = 310.dp)) {
                            Text(message.text, Modifier.padding(horizontal = 14.dp, vertical = 10.dp), color = Color.White)
                        }
                    }
                }
                if (state.steps.isNotEmpty()) item { TaskPlan(state, vm) }
            }
            Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                OutlinedTextField(value = input, onValueChange = { input = it }, modifier = Modifier.weight(1f), placeholder = { Text("Maya से बात करें...", color = Color.White.copy(alpha = .5f)) }, maxLines = 3, shape = RoundedCornerShape(22.dp), colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedBorderColor = purple, unfocusedBorderColor = Color.White.copy(alpha = .25f)))
                IconButton(onClick = { vm.speakLastReply() }) { Icon(Icons.Default.VolumeUp, "जवाब सुनें", tint = Color.White) }
                FilledIconButton(onClick = {
                    if (state.listening) { recognizer?.stopListening(); vm.setListening(false) }
                    else if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                        vm.send("Voice recognition is not available on this device.")
                    } else {
                        recognizer?.destroy()
                        recognizer = SpeechRecognizer.createSpeechRecognizer(context).also { sr ->
                            sr.setRecognitionListener(object : RecognitionListener {
                                override fun onReadyForSpeech(params: Bundle?) = Unit
                                override fun onBeginningOfSpeech() = Unit
                                override fun onRmsChanged(rmsdB: Float) = Unit
                                override fun onBufferReceived(buffer: ByteArray?) = Unit
                                override fun onEndOfSpeech() { vm.setListening(false) }
                                override fun onError(error: Int) { vm.setListening(false) }
                                override fun onResults(results: Bundle?) {
                                    vm.setListening(false)
                                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                                    if (!spoken.isNullOrBlank()) vm.send(spoken)
                                }
                                override fun onPartialResults(partialResults: Bundle?) = Unit
                                override fun onEvent(eventType: Int, params: Bundle?) = Unit
                            })
                            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                                putExtra(RecognizerIntent.EXTRA_ONLY_RETURNみ, false)
                            }
                            sr.startListening(intent)
                        }
                        vm.setListening(true)
                    }
                }, colors = IconButtonDefaults.filledIconButtonColors(containerColor = if (state.listening) Color.Red else purple), modifier = Modifier.size(54.dp)) { Icon(if (state.listening) Icons.Default.Stop else Icons.Default.Mic, "आवाज़", tint = Color.White) }
                FilledIconButton(onClick = {
                    val message = input.trim()
                    if (message.isNotEmpty()) { vm.send(message); input = "" }
                }, enabled = !state.thinking, colors = IconButtonDefaults.filledIconButtonColors(containerColor = blue), modifier = Modifier.size(48.dp)) { Icon(Icons.Default.Send, "भेजें", tint = Color.White) }
            }
        }
    }
    if (state.dndDialog) AlertDialog(
        onDismissRequest = { vm.dismissDndDialog() },
        title = { Text("Do Not Disturb access") },
        text = { Text("वॉल्यूम बदलने में Android ने रोक लगाई। यदि यह device पर आवश्यक हो, Notification Policy access में Maya को अनुमति दें।") },
        confirmButton = { TextButton(onClick = {
            vm.dismissDndDialog()
            if (Build.VERSION.SDK_INT >= 23) context.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        }) { Text("Settings खोलें") } },
        dismissButton = { TextButton(onClick = { vm.dismissDndDialog() }) { Text("बंद करें") } }
    )
}

@Composable
private fun AvatarHeader(thinking: Boolean, listening: Boolean) {
    val infinite = rememberInfiniteTransition(label = "maya-glow")
    val alpha by infinite.animateFloat(0.18f, 0.42f, infiniteRepeatable(tween(1600), RepeatMode.Reverse), label = "glow")
    Column(Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(150.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(150.dp).blur(28.dp).background(RadialGradient(listOf(purple.copy(alpha = alpha), blue.copy(alpha = 0f)), radius = 150f), CircleShape))
            Box(Modifier.size(130.dp).clip(RoundedCornerShape(30.dp)).background(Color.White.copy(alpha = .12f)).border(1.dp, Brush.linearGradient(listOf(purple, blue)), RoundedCornerShape(30.dp)), contentAlignment = Alignment.Center) {
                Text("M", fontSize = 64.sp, fontWeight = FontWeight.Black, style = MaterialTheme.typography.displayLarge.copy(brush = Brush.linearGradient(listOf(purple, blue))))
            }
        }
        Text(when { listening -> "सुन रहा हूँ..."; thinking -> "सोच रहा हूँ..."; else -> "Maya तैयार है" }, color = Color.White, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun TaskPlan(state: MayaUiState, vm: MayaViewModel) {
    Card(colors = CardDefaults.cardColors(containerColor = Color.White.copy(alpha = .08f)), shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            Text("कार्य योजना", color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            state.steps.forEachIndexed { index, step ->
                val icon = when (step.status) { StepStatus.PENDING -> "○"; StepStatus.RUNNING -> "◉"; StepStatus.DONE -> "✓"; StepStatus.FAILED -> "✕" }
                Row(Modifier.fillMaxWidth().padding(top = 9.dp), verticalAlignment = Alignment.Top) {
                    Text(icon, color = when (step.status) { StepStatus.DONE -> Color(0xFF72EFDD); StepStatus.FAILED -> Color.Red; StepStatus.RUNNING -> blue; else -> Color.LightGray }, modifier = Modifier.width(26.dp))
                    Column {
                        Text("Step ${index + 1}: ${step.action}", color = Color.White, fontWeight = FontWeight.SemiBold)
                        Text(step.target, color = Color.White.copy(alpha = .7f), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Auto (3 सेकंड)", color = Color.White, modifier = Modifier.weight(1f))
                Switch(checked = state.auto, onCheckedChange = {
                    vm.setAuto(it)
                    if (it) vm.send("चेतावनी: Auto mode चालू है। हर अगला कदम 3 सेकंड बाद अपने-आप चलेगा।")
                })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { vm.startPlan() }, enabled = !state.busy, modifier = Modifier.weight(1f)) { Text("Start") }
                if (state.busy && state.awaitingNext) Button(onClick = { vm.nextStep() }, modifier = Modifier.weight(1f)) { Text("Next") }
                OutlinedButton(onClick = { vm.stopPlan() }, enabled = state.busy, modifier = Modifier.weight(1f)) { Text("Stop") }
            }
        }
    }
}
