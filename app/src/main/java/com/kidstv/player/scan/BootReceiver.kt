package com.kidstv.player.scan

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.ui.RestOverlayActivity
import com.kidstv.player.watch.RestReason
import com.kidstv.player.watch.WatchTimerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 开机自启：若当日额度已用尽，直接拉起黑屏遮罩。
 * 目的：防止"重启电视"绕过每日上限。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val settings = ServiceLocator.settings
                val counters = settings.rolloverIfNeeded()
                val config = settings.config()
                val limitSec = config.dailySec + counters.dailyBonusMinutes * 60L

                if (config.dailyEnabled && counters.dailyTotalSec >= limitSec) {
                    // 同时拉起计时服务，保证 Watchdog 能把遮罩顶回前台
                    WatchTimerService.start(context)
                    context.startActivity(
                        Intent(context, RestOverlayActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            .putExtra(RestOverlayActivity.EXTRA_REASON, RestReason.DAILY_LIMIT.name)
                    )
                }
            } catch (t: Throwable) {
                // 开机广播失败不影响主流程，下次启动 App 会再次校验
            } finally {
                pending.finish()
            }
        }
    }
}
