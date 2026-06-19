package com.jetbrains.kmpapp

import com.jetbrains.kmpapp.data.LanClientRepository
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class KoinDependencies : KoinComponent {
    val lanClientRepository: LanClientRepository by inject()
}
