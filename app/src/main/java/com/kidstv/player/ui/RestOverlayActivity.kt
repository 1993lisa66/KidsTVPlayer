package com.kidstv.player.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.databinding.ActivityRestOverlayBinding
import com.kidstv.player.watch.RestReason
import com.kidstv.player.watch.WatchController
import kotlinx.coroutines.launch

/**
 * 黑屏遮罩：停播后全屏置顶，显示休息插画，屏蔽返回键。
 *
 * 解锁方式：**长按 OK** → 弹家长验证（一道算术题 + 屏幕数字键盘）→ 答对继续播放。
 *
 * 以前是冷却一结束就自动把题贴到屏幕上，可这台电视的遥控器连数字键都没有，
 * 题根本没法答，小孩只会看到一块一直挡着的屏。现在改成安静地等，
 * 想继续看就长按 OK，题也自带一块能用方向键操作的键盘。
 *
 *  - SESSION：长按 OK 可验证解锁（冷却没走完时长按静默忽略，屏幕上不写字）
 *  - 长按 MENU 进家长设置
 *
 * 每日总限时已取消，遮罩只由「本轮时长用尽」触发，答对即再给一轮。
 */
class RestOverlayActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRestOverlayBinding
    private var reason: RestReason = RestReason.SESSION
    private var difficulty = 2
    private var wrongCount = 0

    /** 冷却剩余秒数；0 表示可以长按 OK 答题了 */
    private var cooldownLeft = 0

    /** 验证面板开着时不要重复弹 */
    private var challengeShowing = false

    /** 冷却结束、允许答题 */
    private var canVerify = false

    private val handler = Handler(Looper.getMainLooper())

    private val cooldownTicker = object : Runnable {
        override fun run() {
            if (isFinishing) return
            if (cooldownLeft > 0) {
                cooldownLeft--
                handler.postDelayed(this, 1_000L)
            } else {
                canVerify = true
            }
        }

        fun start(seconds: Int) {
            handler.removeCallbacks(this)
            cooldownLeft = seconds.coerceAtLeast(0)
            canVerify = cooldownLeft <= 0
            if (cooldownLeft > 0) handler.postDelayed(this, 1_000L)
        }
    }

    private val dayWatcher = object : Runnable {
        override fun run() {
            checkNewDay()
            handler.postDelayed(this, 30_000L)
        }
    }

    /** 休息图轮播：一张图停在屏幕上太久会让小孩盯着不动，20 秒换一张 */
    private val imageTicker = object : Runnable {
        private var index = -1

        override fun run() {
            if (isFinishing) return
            index = (index + 1) % REST_IMAGES.size
            binding.restImage.setImageResource(REST_IMAGES[index])
            handler.postDelayed(this, IMAGE_INTERVAL_MS)
        }

        fun start() {
            // 每次进入随机起点，避免每天都从同一张开始
            index = (0 until REST_IMAGES.size).random() - 1
            run()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRestOverlayBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 原来把窗口亮度压到 0 是为了"熄屏"；现在要显示休息图，压到 0 就什么都看不见了。
        // 取 0.45：明显比看视频暗，又不至于让画面糊成一片。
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

        imageTicker.start()

        reason = intent.getStringExtra(EXTRA_REASON)
            ?.let { runCatching { RestReason.valueOf(it) }.getOrNull() }
            ?: WatchController.state.value.restReason
            ?: RestReason.SESSION

        // 熄屏语音：让小孩不用盯着屏幕就知道该歇了
        com.kidstv.player.util.TtsController.play(R.raw.tts_session)

        lifecycleScope.launch {
            val config = ServiceLocator.settings.config()
            difficulty = config.difficulty
            cooldownTicker.start(config.cooldownSec)
        }

        handler.postDelayed(dayWatcher, 30_000L)
    }

    override fun onResume() {
        super.onResume()
        WatchController.markOverlayVisible(true)
        window.attributes = window.attributes.apply { screenBrightness = REST_BRIGHTNESS }
    }

    override fun onPause() {
        WatchController.markOverlayVisible(false)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    /** 长按 OK：冷却好了才出题；冷却中静默忽略，不打扰画面 */
    private fun requestVerify() {
        if (challengeShowing) return
        if (!canVerify || cooldownLeft > 0) return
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
        canVerify = false
        WatchController.unlockSession()
        lifecycleScope.launch {
            WatchController.persist(ServiceLocator.settings)
            finish()
        }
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

        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.isLongPress) {
                when (event.keyCode) {
                    // 长按 OK = 家长验证；短按什么都不做
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        requestVerify()
                        return true
                    }

                    KeyEvent.KEYCODE_MENU -> {
                        openParentSettings()
                        return true
                    }
                }
            }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                event.keyCode == KeyEvent.KEYCODE_ENTER
            ) {
                // 短按不要落到下面的控件上，免得小孩乱按触发点击
                return true
            }
        }
        return super.dispatchKeyEvent(event)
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
                    startActivity(Intent(this@RestOverlayActivity, ParentSettingsActivity::class.java))
                    finish()
                },
                onDismiss = { challengeShowing = false }
            ).show()
        }
    }

    companion object {
        const val EXTRA_REASON = "extra_reason"

        /** AI 生成的猫咪休息图，drawable-nodpi/rest_01..10.jpg */
        private val REST_IMAGES = intArrayOf(
            R.drawable.rest_01, R.drawable.rest_02, R.drawable.rest_03, R.drawable.rest_04,
            R.drawable.rest_05, R.drawable.rest_06, R.drawable.rest_07, R.drawable.rest_08,
            R.drawable.rest_09, R.drawable.rest_10
        )
        private const val IMAGE_INTERVAL_MS = 20_000L
        private const val REST_BRIGHTNESS = 0.45f
    }
}
