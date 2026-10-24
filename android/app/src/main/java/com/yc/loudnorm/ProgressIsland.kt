package com.yc.loudnorm

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/** 由处理服务持有的顶部胶囊，仅在用户开启并授予悬浮窗权限后显示。 */
class ProgressIsland(private val context: Context) {
    private val windows = context.getSystemService(WindowManager::class.java)
    private var label: TextView? = null

    fun update(progress: Int, stage: String) {
        val enabled = context.getSharedPreferences("user_settings", Context.MODE_PRIVATE)
            .getBoolean("progress_island", false)
        if (!enabled || !Settings.canDrawOverlays(context)) {
            hide()
            return
        }
        try {
            val view = label ?: TextView(context).apply {
                setTextColor(Color.WHITE)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(18), dp(10), dp(18), dp(10))
                background = GradientDrawable().apply {
                    setColor(Color.rgb(24, 24, 24))
                    cornerRadius = dp(28).toFloat()
                }
                importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }.also {
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = dp(8)
                }
                windows.addView(it, params)
                label = it
            }
            view.text = if (stage.contains("取消")) "响度均衡 · 正在取消"
            else "响度均衡  ${progress.coerceIn(0, 100)}%"
            view.contentDescription = "${view.text}，${stage.substringBefore(" (预估剩余")}"
        } catch (_: RuntimeException) {
            // 权限撤销或厂商禁止显示时，继续通过常驻通知提供进度。
            hide()
        }
    }

    fun hide() {
        label?.let { view ->
            try {
                windows.removeView(view)
            } catch (_: RuntimeException) {
            }
        }
        label = null
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
}
