package com.kidstv.player

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.kidstv.player.core.ServiceLocator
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

        // 启动时修正跨天计数（若上次运行是昨天，今日累计清零）
        ServiceLocator.appScope.launch(Dispatchers.IO) {
            runCatching { ServiceLocator.settings.rolloverIfNeeded() }
        }

        // Alist 改成「浏览点播」后不再进媒体库，清掉旧版本同步进来的远端条目
        ServiceLocator.appScope.launch(Dispatchers.IO) {
            runCatching { ServiceLocator.repository.purgeRemoteMedia() }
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
