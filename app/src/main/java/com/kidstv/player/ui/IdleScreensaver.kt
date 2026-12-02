package com.kidstv.player.ui

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Window
import com.kidstv.player.watch.WatchController

/**
 * 无操作熄屏（PS10-01 / PS10-09）。
 *
 * 八个 Activity 各自没写"多久没按键"，这里统一挂一次：进程启动时注册
 * [Application.ActivityLifecycleCallbacks]，在页面 resume 时把窗口回调包一层，
 * 任何按键 / 触摸都重置计时器。
 *
 * 为什么用窗口回调用而不是给每个 Activity 加基类：
 *  · 基类要改 8 个类的继承关系，且 [androidx.appcompat.app.AppCompatActivity] 的主题 /
 *    委托初始化都在构造期，改继承的风险远大于收益；
 *  · 窗口回调是最外层入口，方向键、OK、返回、菜单全都经过它，漏不掉；
 *  · 只转发不改写（`by delegate`），原有按键分发链路完全不变。
 *
 * 不熄屏的页面：
 *  · [PlayerActivity]：正在看视频，屏幕自己变待机会被当成卡死；
 *  · [RestOverlayActivity]：已经在休息，两条流程不能叠；
 *  · [ScreensaverActivity]：自己就是待机屏。
 */
object IdleScreensaver : Application.ActivityLifecycleCallbacks {

    /**
     * 无操作多久熄屏。规格里 N 待产品签字（D-04，建议默认 5 分钟），
     * 这里先按建议值落地；改成家长可配时只需把常量换成 SettingsStore。
     */
    const val TIMEOUT_MS = 5 * 60 * 1000L

    private val handler = Handler(Looper.getMainLooper())
    private var current: Activity? = null

    /** 前台页面计数：给 WatchTimerService 的看门狗用，Home / 休眠时别再顶遮罩 */
    private var resumedCount = 0

    private val fire = Runnable { showIfIdle() }

    fun install(app: Application) {
        app.registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityResumed(activity: Activity) {
        resumedCount++
        WatchController.setAppForeground(true)
        if (!watched(activity)) {
            if (current === activity) current = null
            disarm()
            return
        }
        current = activity
        hookWindow(activity)
        arm()
    }

    override fun onActivityPaused(activity: Activity) {
        resumedCount = (resumedCount - 1).coerceAtLeast(0)
        WatchController.setAppForeground(resumedCount > 0)
        if (current === activity) {
            current = null
            disarm()
        }
    }

    /** 用户一动手就重新计时 */
    private fun onUserInput() = arm()

    private fun watched(activity: Activity): Boolean =
        activity !is ScreensaverActivity &&
            activity !is RestOverlayActivity &&
            activity !is PlayerActivity &&
            // 家长页不熄屏：家长在改配置时思考超过 5 分钟，不该被待机屏打断
            activity !is ParentSettingsActivity

    /**
     * 把窗口回调包一层。AppCompat 自己的回调只会被 [IdleCallback] 转发，
     * 所以按键分发、菜单、触摸行为都不变 —— 只是顺带记一笔"有人动过"。
     */
    private fun hookWindow(activity: Activity) {
        val window = activity.window ?: return
        val original = window.callback ?: return
        if (original is IdleCallback) return
        window.callback = IdleCallback(original) { onUserInput() }
    }

    private fun arm() {
        handler.removeCallbacks(fire)
        handler.postDelayed(fire, TIMEOUT_MS)
    }

    private fun disarm() {
        handler.removeCallbacks(fire)
    }

    private fun showIfIdle() {
        val activity = current ?: return
        if (activity.isFinishing || activity.isDestroyed) return

        // 弹窗（PIN / 确认框 / 算术题）打开时，窗口焦点在弹窗上。
        // 这时不熄屏：孩子正对着输入框，屏幕突然黑掉只会以为遥控器坏了。
        if (!activity.window.decorView.hasWindowFocus()) {
            arm()
            return
        }

        // 该休息了：时长到期由 WatchTimerService → RestOverlayActivity 负责，别抢
        if (WatchController.state.value.restReason != null) return

        activity.startActivity(Intent(activity, ScreensaverActivity::class.java))
    }

    private class IdleCallback(
        private val delegate: Window.Callback,
        private val onUserInput: () -> Unit
    ) : Window.Callback by delegate {

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            onUserInput()
            return delegate.dispatchKeyEvent(event)
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            onUserInput()
            return delegate.dispatchTouchEvent(event)
        }

        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
            onUserInput()
            return delegate.dispatchGenericMotionEvent(event)
        }

        override fun dispatchTrackballEvent(event: MotionEvent): Boolean {
            onUserInput()
            return delegate.dispatchTrackballEvent(event)
        }
    }

    // 其余生命周期回调不需要处理
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
