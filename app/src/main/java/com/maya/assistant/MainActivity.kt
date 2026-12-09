package com.maya.assistant

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.lifecycle.viewmodel.compose.viewModel
import com.maya.assistant.ui.ChatScreen
import com.maya.assistant.ui.MayaTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MayaTheme {
                val vm: MayaViewModel = viewModel()
                var permissionsReady by remember { mutableStateOf(false) }
                if (permissionsReady) ChatScreen(vm) else PermissionScreen { permissionsReady = true }
            }
        }
    }
}
