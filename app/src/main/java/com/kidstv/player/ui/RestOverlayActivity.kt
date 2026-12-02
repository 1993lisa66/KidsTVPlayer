package com.kidstv.player.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.databinding.ActivityRestOverlayBinding
import com.kidstv.player.watch.RestReason
import com.kidstv.player.watch.WatchController
import kotlinx.coroutines.launch

/**
 * 休息遮罩：观看时长到期后叠在最上层，**直接全屏熄屏**，不弹任何提示框。
 *
 * 解锁方式：**长按 OK** → 弹家长验证（一道算术题 + 屏幕数字键盘）→ 答对继续播放。
 *
 * 和「熄屏等待屏」[ScreensaverActivity] 是两条流程，别再混：
 *  · 本页 = 不许继续看，要验证；
 *  · 熄屏 = 没人操作，任意键就回。
 *
 *  - SESSION：长按 OK 可验证解锁（冷却没走完时长按静默忽略）
 *  - DAILY：长按 OK 或按 MENU 先过 PIN 再进家长页（没有题可答，只能家长放行）
 *
 * 家长入口只认「短按 MENU」：小米电视固件（com.xiaomi.mitv.smartpanel）把长按 MENU
 * 抢成了系统快捷面板，长按事件到不了应用层，长按分支只是给别的固件留的后路。
 *
 * 观看时长是双闸门：本轮时长用尽出题（答对再给一轮），每日累计上限只能等跨天或家长改配置。
 */
class RestOverlayActivity : BaseActivity() {

    private lateinit var binding: ActivityRestOverlayBinding
    private var reason: RestReason = RestReason.SESSION
    private var difficulty = 2
    private var wrongCount = 0

    /**
     * 冷却截止时刻（elapsedRealtime，含深度休眠时间）。
     *
     * 以前用 Handler 每秒减 1，电视睡几小时后起来还按「醒着的时间」倒数，
     * 孩子长按 OK 被静默忽略，看起来就是熄屏页再也退不出去。
     */
    private var cooldownDeadlineMs = 0L

    /** 验证面板开着时不要重复弹 */
    private var challengeShowing = false

    /** 本次是孩子答对解锁的：只有这种情况才回播放页续播 */
    private var solvedByUser = false

    /** 每日上限跨天后已归零：等用户按 OK 再退场，避免零点自动续播 */
    private var dailyReset = false

    private val handler = Handler(Looper.getMainLooper())

    private val cooldownTicker = object : Runnable {
        override fun run() {
            if (isFinishing) return
            if (remainingCooldownSec() > 0) {
                renderHint()
                handler.postDelayed(this, 1_000L)
            } else {
                renderHint()
            }
        }

        fun start(seconds: Int) {
            handler.removeCallbacks(this)
            val wait = seconds.coerceAtLeast(0)
            cooldownDeadlineMs = SystemClock.elapsedRealtime() + wait * 1_000L
            renderHint()
            if (wait > 0) handler.postDelayed(this, 1_000L)
        }
    }

    /** 距可验证还有多少秒；睡过去的时间也算，唤醒后立刻归零 */
    private fun remainingCooldownSec(): Int =
        ((cooldownDeadlineMs - SystemClock.elapsedRealtime() + 999) / 1_000)
            .coerceAtLeast(0L).toInt()

    private val dayWatcher = object : Runnable {
        override fun run() {
            checkNewDay()
            handler.postDelayed(this, 30_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRestOverlayBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 「熄屏」就真的压暗：0.18 只剩一层轮廓，能看出电视没死机，又不刺眼。
        // 原来 0.45 是为了让中央面板看得清；面板去掉之后没必要亮着。
        window.attributes = window.attributes.apply {
            screenBrightness = REST_BRIGHTNESS
        }
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )

        reason = intent.getStringExtra(EXTRA_REASON)
            ?.let { runCatching { RestReason.valueOf(it) }.getOrNull() }
            ?: WatchController.state.value.restReason
            ?: RestReason.SESSION

        // 到点语音：本轮用「该休息了」，每日上限用「今天看够了」
        val tts = if (reason == RestReason.DAILY) R.raw.tts_daily else R.raw.tts_session
        com.kidstv.player.util.TtsController.play(tts)

        // 背景插画：从 12 张图池里抽一张，18% 透出，只要"电视还活着"的暗示。
        // 不再轮播——稿面是一张安静的画面，来回换图反而更吸引注意力。
        lifecycleScope.launch {
            binding.restImage.setImageResource(SaverPool.next(ServiceLocator.settings))
        }

        // 屏上没有可点控件了，焦点交给根容器：否则遥控器按键会落空，
        // 长按判定也可能因为窗口没有焦点而收不到。
        binding.root.post { binding.root.requestFocus() }

        lifecycleScope.launch {
            val config = ServiceLocator.settings.config()
            val counters = ServiceLocator.settings.rolloverIfNeeded()
            difficulty = config.difficulty
            // 昨天的每日上限已经归零：不自动解锁，先让用户按 OK
            dailyReset = reason == RestReason.DAILY &&
                config.dailyLimitSec > 0L &&
                counters.dailyTotalSec < config.dailyLimitSec
            // 每日上限不需要冷却：本来就不能靠答题解锁
            cooldownTicker.start(if (reason == RestReason.DAILY) 0 else config.cooldownSec)
            renderHint()
        }

        // 家长调高/关闭每日上限后遮罩要能自己退场；但只有前台才主动跳转，
        // 后台被清锁时不能把应用拉起来（更不能让播放页自动续播）。
        lifecycleScope.launch {
            WatchController.state.collect { state ->
                if (state.restReason == null && !challengeShowing && !solvedByUser &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                ) {
                    returnHome()
                }
            }
        }

        handler.postDelayed(dayWatcher, 30_000L)
    }

    override fun onResume() {
        super.onResume()
        // 后台被清锁（家长网页重置等）：回到前台时直接退场，别让用户停在黑屏上
        if (!solvedByUser && WatchController.state.value.restReason == null) {
            returnHome()
            return
        }
        WatchController.markOverlayVisible(true)
        window.attributes = window.attributes.apply { screenBrightness = REST_BRIGHTNESS }
        // 休眠唤醒后 Handler 的 tick 可能还没跑，先把冷却提示按真实时间刷一次
        renderHint()
        // 从验证弹层 / 家长页回来时，焦点可能丢了，补回来
        if (window.currentFocus == null && !challengeShowing) binding.root.requestFocus()
    }

    override fun onPause() {
        WatchController.markOverlayVisible(false)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    /** 底部那行小字：每日上限只说明天再来；跨天后提示按 OK；本轮冷却中报剩余时间 */
    private fun renderHint() {
        if (reason == RestReason.DAILY) {
            binding.restHint.setText(
                if (dailyReset) R.string.rest_daily_reset_hint else R.string.rest_daily_hint
            )
            return
        }
        val left = remainingCooldownSec()
        binding.restHint.text = when {
            left >= 60 -> getString(R.string.rest_countdown_min, left / 60)
            left > 0 -> getString(R.string.rest_countdown_sec, left)
            else -> getString(R.string.rest_hint)
        }
    }

    /** 长按 OK：每日上限不可答题；本轮冷却好了才出题 */
    private fun requestVerify() {
        if (challengeShowing || reason == RestReason.DAILY) return
        // 睡了几个小时后 Handler 的 tick 可能还没跑，这里按真实时间补判一次
        if (remainingCooldownSec() > 0) return
        showChallenge()
    }

    private fun showChallenge() {
        if (isFinishing || challengeShowing) return
        challengeShowing = true
        MathChallengeDialog(
            activity = this,
            difficulty = difficulty,
            onSolved = {
                challengeShowing = false
                onCorrect()
            },
            onFailed = {
                challengeShowing = false
                onVerifyFailed()
            }
        ).show()
    }

    private fun onCorrect() {
        // 先标记「用户解锁」，再清状态：collect 看到 rest=null 时才不会把页面送回首页
        solvedByUser = true
        WatchController.unlockSession()
        lifecycleScope.launch {
            WatchController.persist(ServiceLocator.settings)
            finish()
        }
    }

    /** 非用户解锁（跨天 / 家长改配置）退场：回首页，不回到还在播放栈里的播放页 */
    private fun returnHome() {
        if (isFinishing) return
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
        finish()
    }

    /**
     * 没答对就关掉了面板（答错满 3 次，或自己按返回）。
     * 按错误次数递增冷却，别让小孩靠乱按碰运气。
     */
    private fun onVerifyFailed() {
        wrongCount++
        val wait = when (wrongCount) {
            1 -> 10
            2 -> 30
            else -> 60
        }
        cooldownTicker.start(wait)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 返回键完全屏蔽
        if (event.keyCode == KeyEvent.KEYCODE_BACK) return true
        // 验证面板开着时，按键交给弹层自己处理
        if (challengeShowing) return super.dispatchKeyEvent(event)

        // 每日上限跨天已归零：按 OK 继续（回到播放页会自动续播；在首页则回首页）
        if (reason == RestReason.DAILY && dailyReset &&
            event.action == KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)
        ) {
            solvedByUser = true
            WatchController.clearRest()
            finish()
            return true
        }

        if (event.action == KeyEvent.ACTION_DOWN && event.isLongPress) {
            when (event.keyCode) {
                // 长按 OK：本轮休息出题；每日上限没有题可答，长按直接进家长验证
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (reason == RestReason.DAILY) openParentSettings() else requestVerify()
                    return true
                }

                KeyEvent.KEYCODE_MENU -> {
                    openParentSettings()
                    return true
                }
            }
        }

        // 短按 MENU 也进家长验证：小米电视固件把「长按 MENU」抢给了系统快捷面板
        // （com.xiaomi.mitv.smartpanel），长按事件根本到不了应用层。
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_MENU) {
            openParentSettings()
            return true
        }
        // 屏上没有可点控件：短按什么都不做，避免小孩拿短按一路试过去。
        // 只放行长按（上面已处理），其余按键吞掉，防止系统焦点搜索出杂音。
        return true
    }

    private fun checkNewDay() {
        if (isFinishing) return
        lifecycleScope.launch {
            val settings = ServiceLocator.settings
            val stored = settings.counters()
            val today = settings.todayKey()
            if (stored.dayKey != today) {
                settings.rolloverIfNeeded()
                WatchController.onNewDay()
                WatchController.persist(settings)
                if (reason == RestReason.DAILY) {
                    // 不自动退场：先改提示，等用户按 OK，避免零点自动续播
                    dailyReset = true
                    renderHint()
                }
            }
        }
    }

    private fun openParentSettings() {
        // 家长设置页自身的 PIN 已前置到入口，这条路径也要先验证
        if (challengeShowing) return
        challengeShowing = true
        lifecycleScope.launch {
            val changed = ServiceLocator.settings.pinChanged()
            val expected = ServiceLocator.settings.pin()
            PinDialog(
                activity = this@RestOverlayActivity,
                title = getString(R.string.parent_pin_title),
                expected = expected,
                isDefaultPin = !changed,
                onSuccess = {
                    challengeShowing = false
                    // 家长页要在 PIN 门后停留，别让看门狗每 2 秒把熄屏页盖回来
                    WatchController.setOverlaySuppressed(true)
                    startActivity(Intent(this@RestOverlayActivity, ParentSettingsActivity::class.java))
                    finish()
                },
                onDismiss = {
                    // 面板被返回键关掉：除了复位守卫，还要把焦点还给根容器，
                    // 否则遥控器在这里会「失灵」（没有任何 View 持有焦点）
                    challengeShowing = false
                    binding.root.post { binding.root.requestFocus() }
                }
            ).show()
        }
    }

    companion object {
        const val EXTRA_REASON = "extra_reason"

        /**
         * 遮罩页窗口亮度。以前是 0.18，配上 94% 的压暗层，整块画面几乎全黑，
         * 家长连「今天看够啦」这行字都得凑近看——护眼不是让人看不见。
         * 0.48 是夜间能看清插画与提示、又不刺眼的档位。
         */
        private const val REST_BRIGHTNESS = 0.48f
    }
}
