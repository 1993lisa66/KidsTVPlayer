package com.kidstv.player.ui

import android.app.Activity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.kidstv.player.R
import com.kidstv.player.databinding.DialogPinBinding

/**
 * PIN 面板。
 *
 * 电视没有软键盘，而且部分遥控器连数字键都没有——所以面板上自带 3x4 屏幕键盘，
 * 方向键移动 + OK 输入即可；有数字键的遥控器也能直接打。
 */
class PinDialog(
    private val activity: Activity,
    private val title: String,
    private val expected: String,
    private val isDefaultPin: Boolean,
    private val onSuccess: () -> Unit,
    /** 面板被关掉（答错 3 次或按返回）时回调；调用方用它复位自己的弹层状态 */
    private val onDismiss: (() -> Unit)? = null
) {

    private val binding = DialogPinBinding.inflate(LayoutInflater.from(activity))
    private val entered = StringBuilder()
    private var attempts = 0
    private var done = false

    /** 屏幕键盘按 3 列排列，方向键用下标加减来移动，避开固件自带寻焦不可靠的问题 */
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
        .apply {
            onDismiss?.let { callback -> setOnDismissListener { if (!done) callback() } }
        }

    fun show() {
        binding.pinTitle.text = title
        binding.pinMessage.text = activity.getString(
            if (isDefaultPin) R.string.pin_hint_default else R.string.pin_hint
        )
        render()
        bindKeypad()

        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when {
                keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                    appendDigit(keyCode - KeyEvent.KEYCODE_0)
                    true
                }

                keyCode in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> {
                    appendDigit(keyCode - KeyEvent.KEYCODE_NUMPAD_0)
                    true
                }

                keyCode == KeyEvent.KEYCODE_DEL || keyCode == KeyEvent.KEYCODE_FORWARD_DEL -> {
                    backspace()
                    true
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
            if (!done) activity.finish()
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

    private fun bindKeypad() {
        keys.forEachIndexed { index, key ->
            key.setOnClickListener { onKey(index) }
        }
    }

    private fun onKey(index: Int) {
        when (index) {
            KEY_OK -> if (entered.isNotEmpty()) verify()
            KEY_DEL -> backspace()
            else -> appendDigit(KEYPAD_DIGITS[index])
        }
    }

    private fun appendDigit(digit: Int) {
        if (digit < 0) return
        if (entered.length >= LENGTH) return
        entered.append(digit)
        render()
        if (entered.length == LENGTH) verify()
    }

    private fun backspace() {
        if (entered.isNotEmpty()) {
            entered.deleteCharAt(entered.length - 1)
            render()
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

    private fun verify() {
        val input = entered.toString()
        if (input == expected) {
            done = true
            dialog.dismiss()
            onSuccess()
            return
        }

        attempts++
        entered.setLength(0)
        render()
        if (attempts >= MAX_ATTEMPTS) {
            Toast.makeText(activity, R.string.pin_locked, Toast.LENGTH_LONG).show()
            dialog.dismiss()
        } else {
            binding.pinMessage.text =
                activity.getString(R.string.pin_wrong_attempts, MAX_ATTEMPTS - attempts)
        }
    }

    private fun render() {
        val filled = entered.length
        binding.pinDots.text =
            (0 until LENGTH).joinToString(" ") { if (it < filled) "●" else "○" }
    }

    companion object {
        private const val LENGTH = 4
        private const val MAX_ATTEMPTS = 3
        private const val COLUMNS = 3

        /** 键盘上 1-9 / 删除 / 0 / 确定 的位置，-1 表示不是数字键 */
        private val KEYPAD_DIGITS = intArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, -1, 0, -1)
        private const val KEY_DEL = 9
        private const val KEY_OK = 11
    }
}
