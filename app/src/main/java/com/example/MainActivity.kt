package com.example

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.viewmodel.compose.viewModel
import ai.skydive.agent.core.DeepXHostBridge
import com.example.ui.ChatViewModel
import com.example.ui.TapMindChatScreen
import com.example.ui.theme.MyApplicationTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        DeepXHostBridge.onHostIntent(intent, isFreshCreate = savedInstanceState == null)
        setContent {
            MyApplicationTheme {
                val chatViewModel: ChatViewModel = viewModel()
                TapMindChatScreen(viewModel = chatViewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        DeepXHostBridge.onHostIntent(intent, isFreshCreate = true)
    }
}
