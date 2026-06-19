package com.jetbrains.kmpapp

import android.app.Application
import com.jetbrains.kmpapp.data.AndroidLanContext
import com.jetbrains.kmpapp.di.initKoin
import com.jetbrains.kmpapp.screens.LanFileClientViewModel
import org.koin.dsl.module

class LanFileServerApp : Application() {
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
    }
}
