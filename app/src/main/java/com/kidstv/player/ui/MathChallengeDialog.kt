package com.kidstv.player.ui

import android.app.Activity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.kidstv.player.R
import com.kidstv.player.databinding.DialogMathBinding
import com.kidstv.player.watch.MathChallenge
import com.kidstv.player.watch.MathChallengeGenerator

/**
 * 家长验证：算对一道题才能继续看。
 *
 * 这台电视的遥控器没有数字键（连 0-9 都没有），光靠按键根本没法答题，
 * 所以面板自带 3×4 屏幕键盘：方向键移动、OK 确认，操作方式和「家长密码」面板完全一致。
 *
 * 答错 3 次自动关掉，由调用方决定接下来冷却多久。
 */
class MathChallengeDialog(
    private val activity: Activity,
    private val difficulty: Int,
    private val onSolved: () -> Unit,
    private val onFailed: () -> Unit = {}
) {

    private val binding = DialogMathBinding.inflate(LayoutInflater.from(activity))
    private var challenge: MathChallenge = MathChallengeGenerator.generate(difficulty)
    private val entered = StringBuilder()
    private var attempts = 0
    private var solved = false

    /** 键盘按 3 列排，方向键用下标加减移动，避开固件自带寻焦不可靠的问题 */
    private val keys: List<TextView> by lazy {
        listOf(
            binding.key1, binding.key2, binding.key3,
            binding.key4, binding.key5, binding.key6,
            binding.key7, binding.key8, binding.key9,
            binding.keyDel, binding.key0, binding.keyOk
        )
    }

    private val dialog = AlertDialog.Builder(activity)
        .setView(binding.root)
        .setCancelable(true)
        .create()

    fun show() {
        renderQuestion()
        keys.forEachIndexed { index, key -> key.setOnClickListener { onKey(index) } }

        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when {
                // 部分电视盒子遥控器带数字键，能直接打就直接打
                keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                    appendDigit(keyCode - KeyEvent.KEYCODE_0); true
                }

                keyCode in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> {
                    appendDigit(keyCode - KeyEvent.KEYCODE_NUMPAD_0); true
                }

                keyCode == KeyEvent.KEYCODE_DEL || keyCode == KeyEvent.KEYCODE_FORWARD_DEL -> {
                    backspace(); true
                }

                keyCode == KeyEvent.KEYCODE_DPAD_LEFT -> {
                    moveFocus(-1); true
                }

                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    moveFocus(1); true
                }

                keyCode == KeyEvent.KEYCODE_DPAD_UP -> {
                    moveFocus(-COLUMNS); true
                }

                keyCode == KeyEvent.KEYCODE_DPAD_DOWN -> {
                    moveFocus(COLUMNS); true
                }

                else -> false
            }
        }

        dialog.setOnDismissListener {
            // 没答对就关掉（返回键 / 答错次数用完），交给调用方决定要不要冷却
            if (!solved) onFailed()
        }

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT
            )
        }
        binding.key5.requestFocus()
    }

    private fun renderQuestion() {
        binding.mathQuestion.text = challenge.question
        binding.mathInput.text = ""
        binding.mathHint.text = activity.getString(R.string.math_keypad_hint)
        entered.setLength(0)
    }

    private fun onKey(index: Int) {
        when (index) {
            KEY_OK -> submit()
            KEY_DEL -> backspace()
            else -> appendDigit(KEYPAD_DIGITS[index])
        }
    }

    private fun appendDigit(digit: Int) {
        if (digit < 0) return
        if (entered.length >= MAX_LENGTH) return
        entered.append(digit)
        binding.mathInput.text = entered.toString()
    }

    private fun backspace() {
        if (entered.isNotEmpty()) {
            entered.deleteCharAt(entered.length - 1)
            binding.mathInput.text = entered.toString()
        }
    }

    private fun moveFocus(delta: Int) {
        val current = keys.indexOfFirst { it.hasFocus() }.let { if (it < 0) 0 else it }
        if (delta == 1 || delta == -1) {
            val target = current + delta
            if (target in keys.indices && target / COLUMNS == current / COLUMNS) {
                keys[target].requestFocus()
            }
        } else {
            val target = current + delta
            if (target in keys.indices) keys[target].requestFocus()
        }
    }

    private fun submit() {
        val answer = entered.toString().toIntOrNull()
        if (answer == null) {
            binding.mathHint.text = activity.getString(R.string.math_input_empty)
            return
        }
        if (answer == challenge.answer) {
            solved = true
            dialog.dismiss()
            onSolved()
            return
        }

        attempts++
        if (attempts >= MAX_ATTEMPTS) {
            dialog.dismiss()
            return
        }
        // 换一道同难度的新题，免得小孩靠穷举试出来
        challenge = MathChallengeGenerator.generate(difficulty)
        renderQuestion()
        binding.mathHint.text =
            activity.getString(R.string.math_wrong_attempts, MAX_ATTEMPTS - attempts)
    }

    companion object {
        private const val MAX_LENGTH = 4
        private const val MAX_ATTEMPTS = 3
        private const val COLUMNS = 3

        /** 键盘上 1-9 / 删除 / 0 / 确定 的位置，-1 表示不是数字键 */
        private val KEYPAD_DIGITS = intArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, -1, 0, -1)
        private const val KEY_DEL = 9
        private const val KEY_OK = 11
    }
}
