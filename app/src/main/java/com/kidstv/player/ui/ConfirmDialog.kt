package com.kidstv.player.ui

import android.app.Dialog
import android.content.Context
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import com.kidstv.player.R

/**
 * 全应用的二次确认弹窗（稿面组件库 `.dlg`）。
 *
 * 以前各处直接用平台 `AlertDialog`：浅灰底、12sp 小字、按钮挤在右下角，
 * 在 1920×1080 的电视上既看不清也不像这个 App 的界面，而且默认焦点落在
 * 「确定」上 —— 遥控器连按两下 OK 就把东西删了。这里统一成：
 *   - 深色面板 760 宽、4dp 圆角、layer_surface + 1dp 描边；
 *   - 标题 32sp / 正文 18sp / 按钮 156×57；
 *   - **默认焦点在「取消」**，误触最多只是关掉弹窗；
 *   - 遮罩自绘 layer_base 90%，不用系统的灰色 dim。
 */
object ConfirmDialog {

    fun show(
        context: Context,
        title: String,
        message: String,
        confirmText: String,
        onConfirm: () -> Unit
    ) {
        val dialog = Dialog(context, R.style.Theme_KidsTV_Dialog)
        dialog.setContentView(R.layout.dialog_confirm)
        dialog.setCanceledOnTouchOutside(false)

        dialog.findViewById<TextView>(R.id.dlg_title)?.text = title
        dialog.findViewById<TextView>(R.id.dlg_message)?.text = message
        dialog.findViewById<Button>(R.id.dlg_ok)?.apply {
            text = confirmText
            setOnClickListener {
                dialog.dismiss()
                onConfirm()
            }
        }
        dialog.findViewById<Button>(R.id.dlg_cancel)?.apply {
            setOnClickListener { dialog.dismiss() }
            // 默认焦点给「取消」：遥控器上一个 OK 是「打开弹窗」，再多按一下不该是删除
            post { requestFocus() }
        }

        dialog.setOnShowListener {
            // 遮罩盖满全屏，面板居中；窗口本身完全透明
            dialog.window?.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        dialog.show()
    }
}
