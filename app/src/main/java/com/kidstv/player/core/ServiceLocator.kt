package com.kidstv.player.core

import android.content.Context
import com.kidstv.player.data.MediaRepository
import com.kidstv.player.data.SettingsStore
import com.kidstv.player.data.live.LiveFileStore
import com.kidstv.player.data.live.LiveRepository
import com.kidstv.player.data.live.LogoCache
import com.kidstv.player.data.source.RemoteScanner
import com.kidstv.player.data.source.SourceConfig
import com.kidstv.player.data.source.SourceFactory
import com.kidstv.player.data.source.StorageSource
import com.kidstv.player.data.db.AppDatabase
import com.kidstv.player.scan.CoverGenerator
import com.kidstv.player.scan.UsbScanner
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

    /** 封面生成：目录里的 poster / -thumb 优先，截帧兜底并回写媒体文件夹 */
    val coverGenerator: CoverGenerator by lazy {
        CoverGenerator(appContext, repository, settings)
    }

    val scanner: UsbScanner by lazy {
        UsbScanner(appContext, repository, settings, coverGenerator)
    }

    /** 网盘同步器。客户端用提供函数注入，配置改了立刻生效，不用重启应用 */
    val remoteScanner: RemoteScanner by lazy {
        RemoteScanner(appContext, repository, settings) { source() }
    }

    /** 网页端导入的直播列表（应用沙箱里的 imported.m3u） */
    val liveStore: LiveFileStore by lazy { LiveFileStore(appContext) }

    /** 直播订阅：拉 m3u（或读导入的文件）、解析、合并镜像。配置改了要 [LiveRepository.invalidate] */
    val live: LiveRepository by lazy { LiveRepository(settings, liveStore) }

    /**
     * 台标本地缓存。台标都是外链，同一张图不该每次进频道墙都重新下一次；
     * 落盘之后换分组、重启应用都是本地读。
     */
    val logos: LogoCache by lazy { LogoCache(appContext) }

    /**
     * 当前配置对应的网盘客户端。配置没变就复用同一个实例：
     * Alist 的 token 不必每次起播都重新登录一次（电视上多一次往返就是几百毫秒）。
     */
    @Volatile
    private var cachedSource: Pair<SourceConfig, StorageSource>? = null

    suspend fun source(): StorageSource {
        val config = settings.source()
        cachedSource?.let { (cached, source) -> if (cached == config) return source }
        return synchronized(this) {
            val fresh = SourceFactory.create(config)
            cachedSource = config to fresh
            fresh
        }
    }

    /** 用「还没保存」的配置测连接，网页端点测试时用 */
    fun source(config: SourceConfig): StorageSource = SourceFactory.create(config)
}
