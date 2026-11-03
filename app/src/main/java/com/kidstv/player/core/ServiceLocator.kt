package com.kidstv.player.core

import android.content.Context
import com.kidstv.player.data.MediaRepository
import com.kidstv.player.data.SettingsStore
import com.kidstv.player.data.db.AppDatabase
import com.kidstv.player.scan.UsbScanner
import com.kidstv.player.scrape.ScrapeEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * 极简依赖容器。目标机内存有限，不使用 DI 框架（省掉反射与启动开销）。
 */
object ServiceLocator {

    private lateinit var appContext: Context

    /** 全局后台协程域：仅用于不阻塞界面的一次性任务 */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    val context: Context
        get() = appContext

    val settings: SettingsStore by lazy { SettingsStore(appContext) }

    val database: AppDatabase by lazy { AppDatabase.build(appContext) }

    val repository: MediaRepository by lazy {
        MediaRepository(database.collectionDao(), database.mediaDao(), settings)
    }

    val scanner: UsbScanner by lazy { UsbScanner(appContext, repository, settings) }

    val scraper: ScrapeEngine by lazy { ScrapeEngine(appContext, repository, settings) }
}
