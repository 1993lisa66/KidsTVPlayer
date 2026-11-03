package com.kidstv.player.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.databinding.ActivityRestOverlayBinding
import com.kidstv.player.watch.MathChallenge
import com.kidstv.player.watch.MathChallengeGenerator
import com.kidstv.player.watch.RestReason
import com.kidstv.player.watch.WatchController
import kotlinx.coroutines.launch

/**
 * 黑屏遮罩：停播后全屏纯黑置顶，窗口亮度归零，屏蔽返回键。
 *  - SESSION：冷却结束后在遮罩上出算术题，答对重置本轮
 *  - DAILY_LIMIT：当日锁定，不出题，跨天自动解除
 *  - 长按 OK 3 秒可进入家长设置（需 PIN）
 */
class RestOverlayActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRestOverlayBinding
    private var reason: RestReason = RestReason.SESSION
    private var difficulty = 2
    private var challenge: MathChallenge? = null
    private var inputEnabled = false
    private var wrongCount = 0
    private val input = StringBuilder()
    private val handler = Handler(Looper.getMainLooper())

    private val cooldownTicker = object : Runnable {
        private var remaining = 0

        override fun run() {
            if (remaining > 0) {
                binding.mathHint.text = getString(R.string.math_cooldown, remaining)
                remaining--
                handler.postDelayed(this, 1_000L)
            } else {
                showChallenge()
            }
        }

        fun start(seconds: Int) {
            remaining = seconds
            if (seconds <= 0) {
                showChallenge()
            } else {
                inputEnabled = false
                binding.mathPanel.isVisible = true
                binding.mathQuestion.text = ""
                binding.mathHint.text = getString(R.string.math_cooldown, seconds)
                handler.postDelayed(this, 1_000L)
            }
        }
    }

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
        window.attributes = window.attributes.apply {
            screenBrightness = 0.0f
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

        binding.mathPanel.isVisible = false
        binding.lockNote.isVisible = false

        lifecycleScope.launch {
            val config = ServiceLocator.settings.config()
            difficulty = config.difficulty
            if (reason == RestReason.DAILY_LIMIT) {
                showLocked()
            } else {
                cooldownTicker.start(config.cooldownSec)
            }
        }

        handler.postDelayed(dayWatcher, 30_000L)
    }

    override fun onResume() {
        super.onResume()
        WatchController.markOverlayVisible(true)
        window.attributes = window.attributes.apply { screenBrightness = 0.0f }
    }

    override fun onPause() {
        WatchController.markOverlayVisible(false)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun showLocked() {
        binding.mathPanel.isVisible = false
        binding.lockNote.isVisible = true
        inputEnabled = false
    }

    private fun showChallenge() {
        if (isFinishing) return
        inputEnabled = false
        challenge = MathChallengeGenerator.generate(difficulty)
        input.clear()
        binding.mathQuestion.text = challenge?.question.orEmpty()
        binding.mathInput.text = ""
        binding.mathHint.text = getString(R.string.math_hint)
        binding.mathPanel.isVisible = true
        binding.lockNote.isVisible = false
        inputEnabled = true
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 返回键完全屏蔽
        if (event.keyCode == KeyEvent.KEYCODE_BACK) return true

        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER && event.isLongPress) {
                openParentSettings()
                return true
            }

            if (inputEnabled) {
                val digit = digitOf(event.keyCode)
                if (digit != null) {
                    if (input.length < 4) {
                        input.append(digit)
                        binding.mathInput.text = input.toString()
                    }
                    return true
                }
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DEL -> {
                        if (input.isNotEmpty()) {
                            input.deleteCharAt(input.length - 1)
                            binding.mathInput.text = input.toString()
                        }
                        return true
                    }

                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        submit()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun digitOf(keyCode: Int): Int? = when (keyCode) {
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> keyCode - KeyEvent.KEYCODE_0
        in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> keyCode - KeyEvent.KEYCODE_NUMPAD_0
        else -> null
    }

    private fun submit() {
        val expected = challenge?.answer ?: return
        val answer = input.toString().toIntOrNull() ?: return
        if (answer == expected) {
            onCorrect()
        } else {
            onWrong()
        }
    }

    private fun onCorrect() {
        inputEnabled = false
        WatchController.unlockSession()
        lifecycleScope.launch {
            WatchController.persist(ServiceLocator.settings)
            finish()
        }
    }

    private fun onWrong() {
        inputEnabled = false
        wrongCount++
        input.clear()
        binding.mathInput.text = ""
        binding.mathHint.text = getString(R.string.math_wrong)

        val wait = when (wrongCount) {
            1 -> 10
            2 -> 30
            else -> 60
        }
        handler.postDelayed({
            if (!isFinishing) {
                binding.mathHint.text = getString(R.string.math_cooldown, wait)
                showChallenge()
            }
        }, wait * 1_000L)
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
                if (reason == RestReason.DAILY_LIMIT) finish()
            }
        }
    }

    private fun openParentSettings() {
        startActivity(Intent(this, ParentSettingsActivity::class.java))
        finish()
    }

    companion object {
        const val EXTRA_REASON = "extra_reason"
    }
}
