package com.kidstv.player.scan

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.kidstv.player.core.ServiceLocator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * U 盘插拔监听：插入即扫描；拔出把媒体标为离线（海报墙保留记录，重插后恢复）。
 */
class MountReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_MEDIA_MOUNTED -> {
                ServiceLocator.scanner.scanAsync()
            }

            Intent.ACTION_MEDIA_EJECT,
            Intent.ACTION_MEDIA_UNMOUNTED -> {
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    runCatching { ServiceLocator.repository.markAllOffline() }
                    pending.finish()
                }
            }
        }
    }
}
