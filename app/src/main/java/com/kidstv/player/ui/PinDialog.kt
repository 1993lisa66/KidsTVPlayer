package com.kidstv.player.ui

import android.app.Activity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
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
        // 稿面：副标题固定一句，底部单独一行说明默认密码；答错时副标题换成剩余次数
        binding.pinMessage.setText(R.string.pin_subtitle)
        binding.pinFooter.setText(
            if (isDefaultPin) R.string.pin_hint_soft else R.string.pin_hint_custom
        )
        binding.pinError.visibility = View.INVISIBLE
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

        /*
         * 这里以前是 `setOnDismissListener { if (!done) activity.finish() }`，
         * 而且它把构造时挂的 onDismiss 回调整个顶掉了。真机走查后果是：
         *   1. 首页按「家长」弹出面板，随手一个返回 —— 整个 App 退出到桌面；
         *   2. 休息遮罩里按 MENU 弹面板再返回 —— onDismiss 没被调用，
         *      challengeShowing 永远是 true，之后再按 MENU 就彻底没反应了。
         * 关面板就该只是关面板，退出 / 冷却由调用方在 onDismiss 里自己决定
         * （MathChallengeDialog 就是这么做的）。
         */
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            // 电视固件会把 WRAP_CONTENT 的对话框压到 500 多像素高，四行键盘会被裁掉。
            // 给出明确的 720×800 窗口并居中：面板能完整显示，也不会顶到屏幕上沿。
            val density = activity.resources.displayMetrics.density
            setLayout((720 * density).toInt(), (800 * density).toInt())
            setGravity(android.view.Gravity.CENTER)
        }
        // 弹窗刚 show 时 window 还没拿到输入焦点，立刻 requestFocus 会落空；
        // 等第一帧布局完成后再把焦点放到中间的 5，遥控器一进来就有可见选中态。
        binding.key5.post {
            binding.key5.requestFocus()
        }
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
            // 错误写进下面那行固定高度的错误位，副标题保持稿面文案不乱跳
            binding.pinError.visibility = View.VISIBLE
            binding.pinError.text =
                activity.getString(R.string.pin_wrong_attempts, MAX_ATTEMPTS - attempts)
        }
    }

    private fun render() {
        val filled = entered.length
        // 四个圆点：实心 = 已输入
        val row = binding.pinDots
        for (i in 0 until row.childCount) {
            row.getChildAt(i).setBackgroundResource(
                if (i < filled) R.drawable.bg_pin_dot_on else R.drawable.bg_pin_dot_off
            )
        }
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
