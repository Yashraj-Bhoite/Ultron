package com.yashraj.ultron

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/** One-tap choices while the phone rings: Answer, Decline, or decline with a "I'll call you back" text. */
object CallButtons {
    private var bar: LinearLayout? = null

    fun show(ctx: Context, chosen: (String) -> Unit) {
        hide()
        val helper = UltronAccess.instance // its window also shows over the lock screen
        if (helper == null && !Settings.canDrawOverlays(ctx)) return
        val c = helper ?: ctx.applicationContext
        val d = c.resources.displayMetrics.density
        val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        for ((label, what, color) in listOf(Triple("Answer", "answer", 0xFF1F8F3A), Triple("Decline", "decline", 0xFFB3261E), Triple("Text: call back", "message", 0xFF1B4B66))) {
            row.addView(TextView(c).apply {
                text = label; textSize = 15f; setTextColor(0xFFFFFFFF.toInt()); minHeight = (48 * d).toInt(); gravity = Gravity.CENTER
                setPadding((16 * d).toInt(), 0, (16 * d).toInt(), 0)
                background = GradientDrawable().apply { cornerRadius = 24 * d; setColor(color.toInt()) }
                setOnClickListener { chosen(what) }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins((5 * d).toInt(), 0, (5 * d).toInt(), 0) })
        }
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            if (helper != null) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
            .apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = (c.resources.displayMetrics.heightPixels * 0.42).toInt() }
        try { c.getSystemService(WindowManager::class.java).addView(row, lp); bar = row } catch (e: Exception) { android.util.Log.w("CallButtons", "not shown", e) }
    }

    fun hide() {
        val b = bar ?: return; bar = null
        try { b.context.getSystemService(WindowManager::class.java).removeView(b) } catch (_: Exception) { }
    }
}
