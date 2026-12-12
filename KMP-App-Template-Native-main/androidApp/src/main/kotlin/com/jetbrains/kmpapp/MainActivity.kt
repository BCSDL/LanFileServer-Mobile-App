package com.jetbrains.kmpapp

import android.os.Bundle
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge

class MainActivity : ComponentActivity() {
    var openDownloads by mutableStateOf(false)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openDownloads = intent.action == "com.jetbrains.kmpapp.DOWNLOADS"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        openDownloads = savedInstanceState == null && intent.action == "com.jetbrains.kmpapp.DOWNLOADS"
        enableEdgeToEdge()
        setContent {
            App()
        }
    }
}
