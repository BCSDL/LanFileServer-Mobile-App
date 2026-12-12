package com.jetbrains.kmpapp

import android.app.Application
import com.jetbrains.kmpapp.data.AndroidLanContext
import com.jetbrains.kmpapp.di.initKoin
import com.jetbrains.kmpapp.downloads.DownloadQueue
import com.jetbrains.kmpapp.screens.LanFileClientViewModel
import org.koin.dsl.module

class LanFileServerApp : Application() {
    val downloads by lazy { DownloadQueue(this) }

    override fun onCreate() {
        super.onCreate()
        AndroidLanContext.appContext = applicationContext
        initKoin(
            listOf(
                module {
                    factory { LanFileClientViewModel(get()) }
                }
            )
        )
        downloads.recover()
    }
}
