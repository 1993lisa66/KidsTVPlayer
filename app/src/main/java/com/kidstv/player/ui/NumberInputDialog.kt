package com.kidstv.player.ui

import android.app.Activity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import com.kidstv.player.R
import com.kidstv.player.databinding.DialogNumberBinding

/**
 * 遥控器数字键输入数字的面板。
 *
 * 电视上没有软键盘，EditText 等于不可编辑——家长设置里的"观看时长"原来正是因此改不了。
 * 这里用纯数字键输入：0-9 追加、DEL 删除、OK 确认、BACK 取消。
 */
class NumberInputDialog(
    private val activity: Activity,
    private val title: String,
    initial: Int,
    private val maxLength: Int,
    private val min: Int,
    private val max: Int,
    private val onConfirm: (Int) -> Unit
) {

    private val binding = DialogNumberBinding.inflate(LayoutInflater.from(activity))
    private val buffer = StringBuilder(initial.coerceAtLeast(0).toString())

    /** 打开后第一次按数字直接覆盖旧值，省得家长先按 DEL 清空 */
    private var replaceOnNextDigit = true

    private val dialog = AlertDialog.Builder(activity)
        .setView(binding.root)
        .setCancelable(true)
        .create()

    fun show() {
        binding.numberTitle.text = title
        binding.numberHint.text = activity.getString(R.string.number_hint, min, max)
        render()

        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener true
            handleKey(keyCode)
            true
        }

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT
            )
        }
        binding.root.requestFocus()
    }

    private fun handleKey(keyCode: Int) {
        when {
            keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                val digit = keyCode - KeyEvent.KEYCODE_0
                if (replaceOnNextDigit) {
                    buffer.setLength(0)
                    replaceOnNextDigit = false
                }
                if (buffer.length == 1 && buffer[0] == '0') {
                    buffer.setLength(0)
                }
                if (buffer.length < maxLength) buffer.append(digit)
                render()
            }

            keyCode == KeyEvent.KEYCODE_DEL || keyCode == KeyEvent.KEYCODE_FORWARD_DEL -> {
                replaceOnNextDigit = false
                if (buffer.isNotEmpty()) buffer.deleteCharAt(buffer.length - 1)
                render()
            }

            keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                keyCode == KeyEvent.KEYCODE_ENTER ||
                keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                val value = buffer.toString().toIntOrNull()
                if (value == null) {
                    render()
                    return
                }
                val clamped = value.coerceIn(min, max)
                dialog.dismiss()
                onConfirm(clamped)
            }

            keyCode == KeyEvent.KEYCODE_BACK -> dialog.dismiss()
        }
    }

    private fun render() {
        binding.numberValue.text =
            if (buffer.isEmpty()) "—" else buffer.toString()
    }
}
