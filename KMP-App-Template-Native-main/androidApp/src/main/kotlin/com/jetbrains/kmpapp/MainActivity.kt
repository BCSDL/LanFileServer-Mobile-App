package com.jetbrains.kmpapp

import android.os.Bundle
import android.os.Build
import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.util.Rational
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge

class MainActivity : ComponentActivity() {
    var openDownloads by mutableStateOf(false)
    var inPicture by mutableStateOf(false)
        private set
    val supportsPicture: Boolean get() = Build.VERSION.SDK_INT >= 26 &&
        packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    fun startPicture(width: Int, height: Int, bounds: android.graphics.Rect? = null): Boolean {
        if (Build.VERSION.SDK_INT < 26 || !supportsPicture || isFinishing || inPicture) return false
        val ratio = if (width > 0 && height > 0) width.toDouble() / height else 16.0 / 9
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(Rational((ratio.coerceIn(0.43, 2.38) * 1000).toInt(), 1000))
            .apply {
                if (bounds != null && !bounds.isEmpty) setSourceRectHint(bounds)
                // 仅由用户点选。返回桌面不应自动将私人文件浮到其他应用上方。
                if (Build.VERSION.SDK_INT >= 31) setAutoEnterEnabled(false)
            }
            .build()
        return runCatching { enterPictureInPictureMode(params) }.getOrDefault(false)
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPicture = isInPictureInPictureMode
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openDownloads = intent.action == "com.jetbrains.kmpapp.DOWNLOADS"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        inPicture = Build.VERSION.SDK_INT >= 26 && isInPictureInPictureMode
        openDownloads = savedInstanceState == null && intent.action == "com.jetbrains.kmpapp.DOWNLOADS"
        enableEdgeToEdge()
        setContent {
            App()
        }
    }
}
