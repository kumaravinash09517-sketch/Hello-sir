package com.maya.assistant

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import android.content.pm.PackageManager

@Composable
fun PermissionScreen(onReady: () -> Unit) {
    val context = LocalContext.current
    val activity = context as Activity
    var mic by remember { mutableStateOf(false) }
    var camera by remember { mutableStateOf(false) }
    var notifications by remember { mutableStateOf(Build.VERSION.SDK_INT < 33) }
    var accessibility by remember { mutableStateOf(false) }
    var showAccessibilityHelp by remember { mutableStateOf(false) }
    var permanentlyDenied by remember { mutableStateOf(false) }
    var pendingPermission by remember { mutableStateOf<String?>(null) }

    fun refresh() {
        mic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        camera = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        notifications = Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val manager = context.getSystemService(Activity.ACCESSIBILITY_SERVICE) as AccessibilityManager
        accessibility = manager.getEnabledAccessibilityServiceList(android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { it.resolveInfo.serviceInfo.packageName == context.packageName && it.resolveInfo.serviceInfo.name == MayaAccessibilityService::class.java.name }
        if (mic && camera) onReady()
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted && pendingPermission != null && !activity.shouldShowRequestPermissionRationale(pendingPermission!!)) permanentlyDenied = true
        pendingPermission = null
        refresh()
    }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event -> if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) refresh() }
        lifecycle.lifecycle.addObserver(observer)
        refresh()
        onDispose { lifecycle.lifecycle.removeObserver(observer) }
    }
    fun request(permission: String) {
        pendingPermission = permission
        permissionLauncher.launch(permission)
    }

    Surface(Modifier.fillMaxSize(), color = androidx.compose.ui.graphics.Color(0xFF0A0A16)) {
        Column(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(androidx.compose.ui.graphics.Color(0xFF0A0A16), androidx.compose.ui.graphics.Color(0xFF1A0F33)))).padding(24.dp), verticalArrangement = Arrangement.Center) {
            Text("अनुमतियाँ", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onBackground)
            Text("Maya को शुरू करने के लिए माइक्रोफ़ोन और कैमरा की अन���मति दें।", color = MaterialTheme.colorScheme.onBackground.copy(alpha = .75f), modifier = Modifier.padding(top = 8.dp, bottom = 16.dp))
            PermissionCard("माइक्रोफ़ोन", "Maya needs this to hear your voice commands.", mic, { request(Manifest.permission.RECORD_AUDIO) })
            PermissionCard("कैमरा", "Maya needs this to take photos and turn on the flashlight.", camera, { request(Manifest.permission.CAMERA) })
            if (Build.VERSION.SDK_INT >= 33) PermissionCard("सूचनाएँ", "Maya uses this to show task progress.", notifications, { request(Manifest.permission.POST_NOTIFICATIONS) })
            PermissionCard("Accessibility Service", "Maya needs this to open apps and tap buttons for you.", accessibility, { showAccessibilityHelp = true })
            if (permanentlyDenied) OutlinedButton(onClick = { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) }, modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) { Text("ऐप Settings खोलें") }
            if (mic && camera) Button(onClick = onReady, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) { Text("चैट खोलें") }
        }
    }
    if (showAccessibilityHelp) AlertDialog(
        onDismissRequest = { showAccessibilityHelp = false },
        title = { Text("Maya Automation चालू करें") },
        text = { Text("Settings में Accessibility > Downloaded apps/Installed apps > Maya Automation खोलें और service चालू करें। फिर Maya ऐप पर वापस आएँ।") },
        confirmButton = { TextButton(onClick = {
            showAccessibilityHelp = false
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }) { Text("Settings खोलें") } },
        dismissButton = { TextButton(onClick = { showAccessibilityHelp = false }) { Text("अभी नहीं") } }
    )
}

@Composable
private fun PermissionCard(title: String, reason: String, granted: Boolean, onAllow: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(vertical = 5.dp), colors = CardDefaults.cardColors(containerColor = androidx.compose.ui.graphics.Color.White.copy(alpha = .08f))) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("${if (granted) "✓" else "○"}  $title", color = androidx.compose.ui.graphics.Color.White, fontWeight = FontWeight.SemiBold)
                Text(reason, color = androidx.compose.ui.graphics.Color.White.copy(alpha = .7f), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
            }
            if (!granted) TextButton(onClick = onAllow) { Text("Allow") } else Text("✓", color = androidx.compose.ui.graphics.Color(0xFF72EFDD))
        }
    }
}
