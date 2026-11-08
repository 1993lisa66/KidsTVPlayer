package com.kidstv.player.scan

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.kidstv.player.core.ServiceLocator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 开机广播。
 *
 * 每日总限时取消后，开机不再需要"检查额度、拉遮罩"这套逻辑；
 * 这里只做两件幂等的小事：跨天滚动今日统计、把本轮计时清零
 * （开机后第一次打开 App 本来就该是全新一轮）。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val settings = ServiceLocator.settings
                settings.rolloverIfNeeded()
                settings.resetSessionOnLaunch()
            } catch (t: Throwable) {
                // 开机广播失败不影响主流程，下次启动 App 会再次校正
            } finally {
                pending.finish()
            }
        }
    }
}
