package com.kidstv.player.watch

import com.kidstv.player.data.Counters
import com.kidstv.player.data.SettingsStore
import com.kidstv.player.data.WatchConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 观看时长状态机（单闸门）。
 *
 * 只有一道闸门 —— 本轮：accumulated 达到单次时长 → 出题，答对后 accumulated 归零，
 * 重新获得一整轮。
 *
 * 每日总时长不再限制：`dailyTotalSec` 只用于「今天看了多久」的统计（网页端 / 家长页），
 * 不参与任何锁定判定。冷启动时由 [SettingsStore.resetSessionOnLaunch] 把本轮清零。
 *
 * 状态只存在内存里，落盘由 [persist] 显式触发（服务每 15 秒 / 关键节点调用）。
 */
object WatchController {

    data class State(
        val playing: Boolean = false,
        val accumulatedSec: Long = 0L,
        /** 今日累计，仅统计 */
        val dailyTotalSec: Long = 0L,
        val sessionSec: Long = 30 * 60L,
        val restReason: RestReason? = null,
        val overlayVisible: Boolean = false,
        /** App 有页面处于前台；退到桌面 / 长时间休眠时不要把休息遮罩往回顶 */
        val appForeground: Boolean = false,
        /** 家长页等被允许停留的页面打开时，看门狗暂不拉遮罩 */
        val overlaySuppressed: Boolean = false
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** 服务启动 / 家长改配置时刷新 */
    fun applyConfig(config: WatchConfig, counters: Counters) {
        _state.update {
            it.copy(
                sessionSec = config.sessionSec,
                accumulatedSec = counters.accumulatedSec,
                dailyTotalSec = counters.dailyTotalSec
            )
        }
    }

    fun setPlaying(playing: Boolean) {
        _state.update { it.copy(playing = playing) }
    }

    fun markOverlayVisible(visible: Boolean) {
        _state.update { it.copy(overlayVisible = visible) }
    }

    /** 由进程的 ActivityLifecycleCallbacks 统计，避免 Home / 休眠后看门狗无限重拉 */
    fun setAppForeground(foreground: Boolean) {
        _state.update { it.copy(appForeground = foreground) }
    }

    fun setOverlaySuppressed(suppressed: Boolean) {
        _state.update { it.copy(overlaySuppressed = suppressed) }
    }

    /**
     * 播放中每秒调用一次。返回非空表示本秒触发熄屏。
     * `dailyTotalSec` 仍在累加，但只用于统计，不锁屏。
     */
    fun tick(): RestReason? {
        val current = _state.value
        if (!current.playing || current.restReason != null) return null

        val accumulated = current.accumulatedSec + 1
        val daily = current.dailyTotalSec + 1
        val reason = if (accumulated >= current.sessionSec) RestReason.SESSION else null

        _state.update {
            it.copy(
                accumulatedSec = accumulated,
                dailyTotalSec = daily,
                restReason = reason,
                playing = if (reason != null) false else it.playing,
                // 新一轮到点：上一次「进家长页」的抑制标记不能再挡住遮罩
                overlaySuppressed = if (reason != null) false else it.overlaySuppressed
            )
        }
        return reason
    }

    /** 答对：重新给一整轮 */
    fun unlockSession() {
        _state.update {
            it.copy(accumulatedSec = 0L, restReason = null, overlaySuppressed = false)
        }
    }

    fun clearRest() {
        _state.update { it.copy(restReason = null, overlaySuppressed = false) }
    }

    /** 跨天：只清今日统计 */
    fun onNewDay() {
        _state.update { it.copy(dailyTotalSec = 0L) }
    }

    suspend fun persist(settings: SettingsStore) {
        val s = _state.value
        settings.saveCounters(
            Counters(
                accumulatedSec = s.accumulatedSec,
                dailyTotalSec = s.dailyTotalSec,
                dayKey = settings.todayKey()
            )
        )
    }
}
