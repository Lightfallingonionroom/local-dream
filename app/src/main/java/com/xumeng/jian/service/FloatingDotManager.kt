package com.xumeng.jian.service

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * 1x1 像素全透明悬浮窗。
 *
 * 为什么要这个：Android 的进程优先级里，"有可见窗口"的进程处于 perceptible
 * 档位，比普通后台进程高一级。厂商 ROM 的清理器也会跳过有窗口的应用。
 * 所以一个看不见的像素点就能明显降低被杀概率。
 *
 * 三个必须的属性：
 * - FLAG_NOT_TOUCHABLE：不影响用户点击其它应用
 * - FLAG_NOT_FOCUSABLE：不抢输入法焦点，不会让背后的应用失焦
 * - FLAG_NOT_TOUCH_MODAL：事件穿透到下层窗口
 *
 * 权限被拒时静默失败，不阻断其它三层保活。
 */
class FloatingDotManager(private val context: Context) {

    companion object {
        private const val TAG = "FloatingDot"
    }

    private var windowManager: WindowManager? = null
    private var dotView: View? = null

    fun canShow(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return Settings.canDrawOverlays(context)
    }

    fun isAttached(): Boolean = dotView?.isAttachedToWindow == true

    fun show() {
        if (isAttached()) return
        if (!canShow()) {
            Log.w(TAG, "overlay permission not granted, skipping floating dot")
            return
        }

        try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                ?: return
            windowManager = wm

            val view = View(context).apply {
                // 完全透明的 1x1 视图：不画东西，只占一个窗口名额
                setBackgroundColor(0x00000000)
            }

            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
            }

            val params = WindowManager.LayoutParams(
                1,
                1,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                // 降到最低层级，盖不到任何实际界面
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }

            wm.addView(view, params)
            dotView = view
            Log.i(TAG, "floating dot attached")
        } catch (e: Exception) {
            // 厂商 ROM 可能直接拒绝 addView；不让它拖垮保活服务
            Log.w(TAG, "addView failed: ${e.message}")
            dotView = null
        }
    }

    fun hide() {
        val view = dotView ?: return
        try {
            windowManager?.removeView(view)
            Log.i(TAG, "floating dot removed")
        } catch (e: Exception) {
            Log.w(TAG, "removeView failed: ${e.message}")
        }
        dotView = null
    }
}
