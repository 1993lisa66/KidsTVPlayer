package com.kidstv.player.watch

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.kidstv.player.KidsTvApp
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.ui.MainActivity
import com.kidstv.player.ui.RestOverlayActivity
import com.kidstv.player.util.Formats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 前台计时服务：
 *  - 播放中每秒累加，双闸门判定（轮次 / 每日）
 *  - 触发后拉起黑屏遮罩
 *  - Watchdog 每 2 秒校验遮罩是否在前台，被 Home 键打断则重拉
 *  - 每 15 秒落盘，防杀进程 / 断电绕过
 */
class WatchTimerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var tickJob: Job? = null
    private var watchdogJob: Job? = null
    private var ticks = 0L
    private var lastDayKey = ""
    private var loaded = false

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIF_ID, buildNotification(getString(R.string.notif_title), "00:00"))
        scope.launch(Dispatchers.IO) { loadState() }
        startTicking()
        startWatchdog()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!loaded) scope.launch(Dispatchers.IO) { loadState() }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun loadState() {
        if (loaded) return
        val settings = ServiceLocator.settings
        val counters = settings.rolloverIfNeeded()
        val config = settings.config()
        lastDayKey = settings.todayKey()
        WatchController.applyConfig(config, counters)
        loaded = true
        updateNotification()
    }

    private fun startTicking() {
        tickJob?.cancel()
        tickJob = scope.launch {
            while (isActive) {
                delay(1_000)
                val reason = WatchController.tick()

                if (reason != null) {
                    persist()
                    showRest(reason)
                }

                ticks++
                if (ticks % 15L == 0L) persist()
                if (ticks % 30L == 0L) updateNotification()
                if (ticks % 60L == 0L) checkDayChange()
            }
        }
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive) {
                delay(2_000)
                val state = WatchController.state.value
                val reason = state.restReason
                // 只在 App 前台、遮罩确实丢了的时候补拉。
                // 按 Home / 电视休眠后进程还活着，以前这里每 2 秒重拉一次，
                // 于是回到电视永远停在熄屏页；进家长设置页也会被反复盖掉。
                if (reason != null && !state.overlayVisible &&
                    state.appForeground && !state.overlaySuppressed
                ) {
                    launchOverlay(reason)
                }
            }
        }
    }

    private suspend fun checkDayChange() {
        val settings = ServiceLocator.settings
        val today = settings.todayKey()
        if (today != lastDayKey) {
            lastDayKey = today
            settings.rolloverIfNeeded()
            WatchController.onNewDay()
            persist()
            updateNotification()
        }
    }

    private fun showRest(reason: RestReason) {
        launchOverlay(reason)
        updateNotification()
    }

    private fun launchOverlay(reason: RestReason) {
        val intent = Intent(this, RestOverlayActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(RestOverlayActivity.EXTRA_REASON, reason.name)
        runCatching { startActivity(intent) }
    }

    private fun persist() {
        scope.launch(Dispatchers.IO) {
            runCatching { WatchController.persist(ServiceLocator.settings) }
        }
    }

    private fun updateNotification() {
        val state = WatchController.state.value
        val text = when {
            state.restReason == RestReason.DAILY -> getString(R.string.notif_daily)
            state.restReason != null -> getString(R.string.notif_rest)
            else -> getString(R.string.notif_text, Formats.watchTime(state.dailyTotalSec))
        }
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIF_ID, buildNotification(getString(R.string.notif_title), text))
    }

    private fun buildNotification(title: String, text: String): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, KidsTvApp.CHANNEL_TIMER)
            .setSmallIcon(R.drawable.ic_play)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(openApp)
            .build()
    }

    companion object {
        private const val NOTIF_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, WatchTimerService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** 仅在未处于休息状态时停止，避免遮罩失去 Watchdog */
        fun stopIfIdle(context: Context) {
            if (WatchController.state.value.restReason == null) {
                context.stopService(Intent(context, WatchTimerService::class.java))
            }
        }
    }
}
