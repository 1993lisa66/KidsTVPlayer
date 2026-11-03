package com.kidstv.player.ui

import android.app.Activity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.kidstv.player.R
import com.kidstv.player.databinding.DialogPinBinding

/**
 * 遥控器数字键输入的 PIN 面板。
 *
 * 电视没有软键盘，EditText 在这种场景下等于死路——这也是原来"进不去家长设置"的根因。
 * 这里直接监听 KEYCODE_0..9 与 DEL，满 4 位自动校验。
 */
class PinDialog(
    private val activity: Activity,
    private val title: String,
    private val expected: String,
    private val isDefaultPin: Boolean,
    private val onSuccess: () -> Unit
) {

    private val binding = DialogPinBinding.inflate(LayoutInflater.from(activity))
    private val entered = StringBuilder()
    private var attempts = 0
    private var done = false

    private val dialog = AlertDialog.Builder(activity)
        .setView(binding.root)
        .setCancelable(true)
        .create()

    fun show() {
        binding.pinTitle.text = title
        binding.pinMessage.text = activity.getString(
            if (isDefaultPin) R.string.pin_hint_default else R.string.pin_hint
        )
        render()

        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener true
            handleKey(keyCode)
            true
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
        binding.root.requestFocus()
    }

    private fun handleKey(keyCode: Int) {
        when {
            keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                if (entered.length >= 4) return
                entered.append(keyCode - KeyEvent.KEYCODE_0)
                render()
                if (entered.length == 4) verify()
            }

            keyCode == KeyEvent.KEYCODE_DEL || keyCode == KeyEvent.KEYCODE_FORWARD_DEL -> {
                if (entered.isNotEmpty()) {
                    entered.deleteCharAt(entered.length - 1)
                    render()
                }
            }

            keyCode == KeyEvent.KEYCODE_BACK -> dialog.cancel()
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
    }
}
