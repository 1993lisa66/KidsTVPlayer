package com.kidstv.player

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.util.Log
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.MediaRepository
import com.kidstv.player.web.LanServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 应用入口。目标机 1.5GB 内存，因此不做任何预热式初始化，
 * 数据库 / 刮削器全部懒加载（见 ServiceLocator）。
 */
class KidsTvApp : Application() {

    override fun onCreate() {
        super.onCreate()
        ServiceLocator.init(this)
        createNotificationChannel()

        // 语音播报引擎：开机欢迎与熄屏提示都走它。异步初始化，不阻塞冷启动。
        com.kidstv.player.util.TtsController.init(this)

        // 无操作熄屏：挂一次进程级监听，八个页面共用（PS10-01）
        com.kidstv.player.ui.IdleScreensaver.install(this)

        // 冷启动 = 新的一轮计时。
        //
        // 这里必须**同步**清：播放页一起来就会 startForegroundService，
        // WatchTimerService.loadState() 立刻读 counters；异步清会和它抢，读到的是
        // 上次退出时的累计（表现就是"刚打开就只剩几分钟"）。DataStore 首次初始化
        // 几十毫秒，放在冷启动里可以接受。
        runCatching {
            kotlinx.coroutines.runBlocking {
                ServiceLocator.settings.rolloverIfNeeded()
                ServiceLocator.settings.resetSessionOnLaunch()
            }
        }

        // 网盘不再同步进媒体库（2026-12 产品决定）：家长要的是「按需进网盘点一集」，
        // 而不是把几百个课程视频混进孩子的首页。入口只剩「家长 → 浏览网盘」。
        //
        // 这里每次冷启动清一次 `alist://` 条目：清理是幂等的单条 DELETE，成本可忽略，
        // 又能兜住「从带自动同步的旧版本升级上来」的那批设备——它们的库里有上千条
        // 网盘记录，不主动清会一直挂在海报墙上。若将来恢复同步，这段必须一起删掉。
        ServiceLocator.appScope.launch(Dispatchers.IO) {
            runCatching {
                ServiceLocator.repository.purgeRemoteMedia()
            }.onFailure { Log.w("KidsTV", "清理网盘条目失败：${it.message}") }
        }

        // 观看记录只保留最近 7 天：每次冷启动清一次过期的。
        //
        // 历史存在 media_item 的 positionMs / lastPlayedAt 上，没有独立表，
        // 所以清的是这两个字段而不是行 —— 海报墙的内容不能因为「一周没看」就消失。
        // 放 IO 里跑：一条 UPDATE，不参与冷启动关键路径。
        ServiceLocator.appScope.launch(Dispatchers.IO) {
            runCatching {
                val expired = ServiceLocator.repository.expireHistory()
                if (expired > 0) {
                    Log.i(
                        "KidsTV",
                        "已清理 $expired 条超过 ${MediaRepository.HISTORY_RETENTION_DAYS} 天的观看记录"
                    )
                }
            }.onFailure { Log.w("KidsTV", "历史清理失败：${it.message}") }
        }

        // 旧版本把「播完」的位置（= 片尾）存进了 positionMs，这些条目再点开会一闪就退出。
        // 条件本身幂等（片尾位置已被播放器改写为 0），每次启动顺带校正即可。
        ServiceLocator.appScope.launch(Dispatchers.IO) {
            runCatching {
                val fixed = ServiceLocator.repository.repairTailProgress()
                if (fixed > 0) android.util.Log.i("KidsTV", "已修正 $fixed 条片尾进度")
            }
        }

        // 局域网设置页随进程启动，家长不用先打开电视上的应用也能改配置。
        // 放 IO 线程里读开关，避免 DataStore 首次加载拖慢冷启动。
        ServiceLocator.appScope.launch(Dispatchers.IO) {
            runCatching {
                if (ServiceLocator.settings.lanEnabled()) {
                    LanServer.start(this@KidsTvApp, ServiceLocator.settings, ServiceLocator.repository)
                }
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_TIMER,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                setShowBadge(false)
                enableVibration(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_TIMER = "watch_timer"

    }
}
