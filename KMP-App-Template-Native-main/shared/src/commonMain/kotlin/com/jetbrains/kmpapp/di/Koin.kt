package com.jetbrains.kmpapp.di

import com.jetbrains.kmpapp.data.KeyValueStore
import com.jetbrains.kmpapp.data.LanClientRepository
import com.jetbrains.kmpapp.data.LanClientStorage
import com.jetbrains.kmpapp.data.LanFileServerApi
import com.jetbrains.kmpapp.data.FileDownloadStore
import com.jetbrains.kmpapp.data.createLanHttpClient
import kotlinx.serialization.json.Json
import org.koin.core.context.startKoin
import org.koin.core.module.Module
import org.koin.dsl.module

val dataModule = module {
    single {
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }

    single {
        val json: Json = get()
        createLanHttpClient(json)
    }

    single { KeyValueStore() }
    single { FileDownloadStore() }
    single { LanClientStorage(get(), get()) }
    single { LanFileServerApi(get(), get()) }
    single { LanClientRepository(get(), get(), get(), get()) }
}

fun initKoin() = initKoin(emptyList())

fun initKoin(extraModules: List<Module>) {
    startKoin {
        modules(
            dataModule,
            *extraModules.toTypedArray(),
        )
    }
}
