package com.kidstv.player.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.lifecycle.lifecycleScope
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.databinding.ActivityScreensaverBinding
import kotlinx.coroutines.launch
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 熄屏等待屏（PS-10）——「没人碰遥控器」那条流程，与「观看时长到期」的休息遮罩分开。
 *
 * 与 [RestOverlayActivity] 的分工：
 *  · 这里没有任何门槛，任意键即回原页面，且原页面焦点不动（本 Activity 只是叠了一层，
 *    下面的 Activity 从未被销毁，返回时焦点自动回到原来那张卡）；
 *  · 休息遮罩有家长验证，是"不许继续看"，不能混在一起。
 *
 * 待机态没有任何可聚焦元素，所以不存在"焦点跑丢"。
 */
class ScreensaverActivity : BaseActivity() {

    private lateinit var binding: ActivityScreensaverBinding
    private val handler = Handler(Looper.getMainLooper())

    private val clockTick = object : Runnable {
        override fun run() {
            if (isFinishing) return
            renderClock()
            handler.postDelayed(this, 10_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityScreensaverBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 比看视频暗一档：既能看清插画与时间，又不会在夜里刺眼
        window.attributes = window.attributes.apply { screenBrightness = SCREEN_BRIGHTNESS }
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )

        renderClock()
        handler.postDelayed(clockTick, 10_000L)

        // 图池抽一张：洗牌 + 排除上一张 + 游标落盘（SaverPool）
        lifecycleScope.launch {
            binding.saverImage.setImageResource(SaverPool.next(ServiceLocator.settings))
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun renderClock() {
        val now = LocalDateTime.now()
        binding.saverTime.text = TIME_FORMAT.format(now)
        binding.saverDate.text = getString(
            R.string.saver_date,
            now.monthValue,
            now.dayOfMonth,
            getString(weekdayRes(now.dayOfWeek.value))
        )
    }

    private fun weekdayRes(isoDay: Int): Int = when (isoDay) {
        1 -> R.string.saver_weekday_mon
        2 -> R.string.saver_weekday_tue
        3 -> R.string.saver_weekday_wed
        4 -> R.string.saver_weekday_thu
        5 -> R.string.saver_weekday_fri
        6 -> R.string.saver_weekday_sat
        else -> R.string.saver_weekday_sun
    }

    /**
     * 任意键唤醒。
     *
     * 只吃 ACTION_DOWN：抬起事件不再往下发，避免"用 OK 唤醒"时顺手点开了下面页面那张卡
     * （点击需要同一控件收到完整的 down + up，down 已经被这里吞掉）。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            finish()
            return true
        }
        if (isFinishing) return true
        return super.dispatchKeyEvent(event)
    }

    companion object {
        /**
         * 熄屏亮度。
         *
         * 原来 0.30：叠加 35% 的 saver_dim 和左侧渐变之后，实际观感接近全黑，
         * 白天得凑近才看得清时间。提到 0.50，与休息遮罩（0.48）对齐 ——
         * 「比视频暗一档」靠的是那两层压暗，不该再靠压低背光来实现。
         */
        const val SCREEN_BRIGHTNESS = 0.50f
        private val TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm")
    }
}
