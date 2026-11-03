package com.kidstv.player.watch

import com.kidstv.player.data.Counters
import com.kidstv.player.data.SettingsStore
import com.kidstv.player.data.WatchConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 观看时长状态机（双闸门）。
 *
 * 闸门 1 —— 轮次：accumulated 达到单次时长 → 出题，答对后 accumulated 归零，重新获得整轮。
 * 闸门 2 —— 每日：dailyTotal 达到每日上限 → 当日锁定，不出题，答对也不解除。
 *
 * 状态只存在内存里，落盘由 [persist] 显式触发（服务每 15 秒 / 关键节点调用）。
 */
object WatchController {

    data class State(
        val playing: Boolean = false,
        val accumulatedSec: Long = 0L,
        val dailyTotalSec: Long = 0L,
        val sessionSec: Long = 30 * 60L,
        val dailySec: Long = 90 * 60L,
        val dailyEnabled: Boolean = true,
        val bonusMinutes: Int = 0,
        val restReason: RestReason? = null,
        val overlayVisible: Boolean = false
    ) {
        val dailyLimitSec: Long get() = dailySec + bonusMinutes * 60L
        val dailyLimitReached: Boolean get() = dailyEnabled && dailyTotalSec >= dailyLimitSec
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** 服务启动 / 家长改配置时刷新 */
    fun applyConfig(config: WatchConfig, counters: Counters) {
        _state.update {
            it.copy(
                sessionSec = config.sessionSec,
                dailySec = config.dailySec,
                dailyEnabled = config.dailyEnabled,
                bonusMinutes = counters.dailyBonusMinutes,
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

    /**
     * 播放中每秒调用一次。返回非空表示本秒触发熄屏。
     * 注意判定顺序：先每日，后轮次（每日优先，且不可被答题解除）。
     */
    fun tick(): RestReason? {
        val current = _state.value
        if (!current.playing || current.restReason != null) return null

        val accumulated = current.accumulatedSec + 1
        val daily = current.dailyTotalSec + 1

        val reason = when {
            current.dailyEnabled && daily >= current.dailyLimitSec -> RestReason.DAILY_LIMIT
            accumulated >= current.sessionSec -> RestReason.SESSION
            else -> null
        }

        _state.update {
            it.copy(
                accumulatedSec = accumulated,
                dailyTotalSec = daily,
                restReason = reason,
                playing = if (reason != null) false else it.playing
            )
        }
        return reason
    }

    /** 答对：只重置本轮，今日累计不动 */
    fun unlockSession() {
        _state.update {
            it.copy(accumulatedSec = 0L, restReason = null)
        }
    }

    fun clearRest() {
        _state.update { it.copy(restReason = null) }
    }

    /** 家长豁免：把当日上限提高 N 分钟，若因此重新低于上限则直接解锁 */
    fun grantBonus(minutes: Int) {
        if (minutes <= 0) return
        _state.update { current ->
            val newBonus = current.bonusMinutes + minutes
            val unlocked = current.restReason == RestReason.DAILY_LIMIT &&
                current.dailyTotalSec < current.dailySec + newBonus * 60L
            current.copy(
                bonusMinutes = newBonus,
                restReason = if (unlocked) null else current.restReason
            )
        }
    }

    /** 跨天：清掉今日累计与当日豁免；若因每日上限锁定则自动解除 */
    fun onNewDay() {
        _state.update {
            it.copy(
                dailyTotalSec = 0L,
                bonusMinutes = 0,
                restReason = if (it.restReason == RestReason.DAILY_LIMIT) null else it.restReason
            )
        }
    }

    fun snapshot(): State = _state.value

    suspend fun persist(settings: SettingsStore) {
        val s = _state.value
        settings.saveCounters(
            Counters(
                accumulatedSec = s.accumulatedSec,
                dailyTotalSec = s.dailyTotalSec,
                dayKey = settings.todayKey(),
                dailyBonusMinutes = s.bonusMinutes
            )
        )
    }

    /** 仅重置内存（进程重启后由服务从 DataStore 重新加载） */
    fun resetForTest() {
        _state.value = State()
    }
}
