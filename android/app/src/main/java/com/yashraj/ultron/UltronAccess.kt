package com.yashraj.ultron

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Base64
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * Ultron's eyes on the phone:
 *  - screen snapshot (text + picture) taken the moment you say "Ultron", so "what am I looking at?" sees the app you were in;
 *  - grammar helper: when you pause typing English, a small bubble suggests the corrected sentence; tap to use it.
 * Never reads password fields, banking/payment/password-manager apps, or Ultron itself. Snapshots live in memory for 2 minutes.
 */
class UltronAccess : AccessibilityService() {
    companion object {
        @Volatile var instance: UltronAccess? = null
        fun enabled() = instance != null

        private val PRIVATE = Regex(
            "bank|banking|pay|upi|wallet|phonepe|paytm|gpay|nbu|sbi|hdfc|icici|axis|kotak|yesbank|bhim|cred|zerodha|groww|upstox|angel|" +
            "password|1password|bitwarden|lastpass|keepass|dashlane|authenticator|authy|keychain|com\\.android\\.settings|packageinstaller|permissioncontroller",
            RegexOption.IGNORE_CASE)
        fun isPrivate(pkg: String) = PRIVATE.containsMatchIn(pkg)

        /** Last snapshot: package, visible text, JPEG (base64), time. */
        @Volatile var shot: JSONObject? = null
    }

    private val main = Handler(Looper.getMainLooper())
    override fun onServiceConnected() { instance = this }
    override fun onDestroy() { instance = null; hideBubble(); super.onDestroy() }
    override fun onInterrupt() { }

    // ---------------- screen snapshot ----------------

    private fun visibleText(root: AccessibilityNodeInfo?, limit: Int = 3500): String {
        root ?: return ""
        val sb = StringBuilder(); val stack = ArrayDeque<AccessibilityNodeInfo>(); stack.add(root)
        var n = 0
        while (stack.isNotEmpty() && sb.length < limit && n < 1500) {
            val x = stack.removeLast(); n++
            if (x.isPassword) continue
            if (x.isVisibleToUser) {
                val t = (x.text ?: x.contentDescription)?.toString()?.trim()
                if (!t.isNullOrBlank() && t.length > 1) sb.append(t.take(300)).append('\n')
            }
            for (i in x.childCount - 1 downTo 0) x.getChild(i)?.let { stack.add(it) }
        }
        return sb.toString().take(limit)
    }

    /** Called when "Ultron" is heard / the assistant opens, before Ultron covers the screen. */
    fun snapshot() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm?.isInteractive != true) { shot = null; return }
        val root = try { rootInActiveWindow } catch (_: Exception) { null }
        val pkg = root?.packageName?.toString() ?: ""
        if (pkg.isBlank() || pkg == packageName) return
        if (isPrivate(pkg)) { shot = JSONObject().put("pkg", pkg).put("private", true).put("at", System.currentTimeMillis()); return }
        val label = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg }
        val j = JSONObject().put("pkg", pkg).put("app", label).put("text", visibleText(root)).put("at", System.currentTimeMillis())
        shot = j
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                        Thread {
                            try {
                                val hw = Bitmap.wrapHardwareBuffer(r.hardwareBuffer, r.colorSpace) ?: return@Thread
                                val bmp = hw.copy(Bitmap.Config.ARGB_8888, false); hw.recycle(); r.hardwareBuffer.close()
                                val w = 900; val h = (bmp.height * w / bmp.width.toFloat()).toInt()
                                val small = Bitmap.createScaledBitmap(bmp, w, h, true); bmp.recycle()
                                val out = ByteArrayOutputStream(); small.compress(Bitmap.CompressFormat.JPEG, 70, out); small.recycle()
                                if (shot === j) j.put("image", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
                            } catch (_: Exception) { }
                        }.start()
                    }
                    override fun onFailure(code: Int) { }
                })
            } catch (_: Exception) { }
        }
        main.postDelayed({ if (shot === j) shot = null }, 120_000) // forget after 2 minutes
    }

    // ---------------- grammar helper ----------------

    private var pending: Runnable? = null
    private var lastChecked = ""
    private var target: AccessibilityNodeInfo? = null

    private fun grammarOn(): Boolean = getSharedPreferences("ultron", Context.MODE_PRIVATE).getBoolean("grammar", true)

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        e ?: return
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) { if (e.packageName?.toString() != packageName) hideBubble(); return }
        if (e.eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED || !grammarOn()) return
        val pkg = e.packageName?.toString() ?: return
        if (pkg == packageName || isPrivate(pkg) || e.isPassword) return
        val node = e.source ?: return
        if (!node.isEditable || node.isPassword) return
        val text = node.text?.toString() ?: return
        hideBubble()
        pending?.let { main.removeCallbacks(it) }
        if (!looksEnglish(text)) return
        pending = Runnable { check(node, text) }.also { main.postDelayed(it, 1800) } // only when you pause typing
    }

    private fun looksEnglish(t: String): Boolean {
        val s = t.trim()
        if (s.length < 12 || s.length > 1200 || s.split(Regex("\\s+")).size < 3) return false
        if (s.startsWith("http") || s.contains("@") && !s.contains(" ")) return false
        val letters = s.count { it.isLetter() }
        return letters > 0 && s.count { it in 'a'..'z' || it in 'A'..'Z' } >= letters * 0.9
    }

    private fun quotaOk(): Boolean {
        val p = getSharedPreferences("ultron", Context.MODE_PRIVATE)
        val day = (System.currentTimeMillis() / 86_400_000L).toInt()
        val n = if (p.getInt("gDay", 0) == day) p.getInt("gCount", 0) else 0
        if (n >= 150) return false // protects the free Gemini quota
        p.edit().putInt("gDay", day).putInt("gCount", n + 1).apply(); return true
    }

    private fun check(node: AccessibilityNodeInfo, text: String) {
        val t = text.trim()
        if (t == lastChecked || !quotaOk()) return
        lastChecked = t
        val key = getSharedPreferences("ultron", Context.MODE_PRIVATE).getString("auth", "") ?: ""
        if (key.isBlank()) return
        Thread {
            try {
                val c = java.net.URL(MainActivity.HOME.substringBefore("/?") + "/api/grammar").openConnection() as java.net.HttpURLConnection
                c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 4000; c.readTimeout = 6000
                c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("x-ultron-key", key)
                c.outputStream.use { it.write(JSONObject().put("text", t).toString().toByteArray()) }
                if (c.responseCode != 200) return@Thread
                val r = JSONObject(c.inputStream.bufferedReader().readText())
                val fixed = r.optString("fixed")
                if (r.optBoolean("changed") && fixed.isNotBlank() && fixed != t) main.post {
                    val now = try { node.refresh(); node.text?.toString()?.trim() } catch (_: Exception) { null }
                    if (now == t) showBubble(node, fixed) // still the same text: offer it
                }
            } catch (_: Exception) { }
        }.start()
    }

    private var bubble: View? = null
    private val hideLater = Runnable { hideBubble() }

    private fun showBubble(node: AccessibilityNodeInfo, fixed: String) {
        hideBubble(); target = node
        val d = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding((14 * d).toInt(), (10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 18 * d; setColor(0xF2101A24.toInt()); setStroke((1 * d).toInt(), 0xFF5FE3FF.toInt())
            }
            elevation = 8 * d
        }
        val msg = TextView(this).apply {
            text = "✎  $fixed"; setTextColor(0xFFE8FBFF.toInt()); textSize = 14f; maxLines = 4
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val use = TextView(this).apply {
            text = "USE"; setTextColor(0xFF5FE3FF.toInt()); textSize = 13f; typeface = Typeface.DEFAULT_BOLD
            setPadding((12 * d).toInt(), (6 * d).toInt(), (8 * d).toInt(), (6 * d).toInt())
            setOnClickListener { apply(fixed) }
        }
        val close = TextView(this).apply {
            text = "✕"; setTextColor(0x99FFFFFF.toInt()); textSize = 14f
            setPadding((8 * d).toInt(), (6 * d).toInt(), (4 * d).toInt(), (6 * d).toInt())
            setOnClickListener { hideBubble() }
        }
        box.addView(msg); box.addView(use); box.addView(close)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP; x = 0; y = (56 * d).toInt(); horizontalMargin = 0.03f }
        try { getSystemService(WindowManager::class.java).addView(box, lp); bubble = box } catch (_: Exception) { }
        main.removeCallbacks(hideLater); main.postDelayed(hideLater, 9000)
    }

    private fun apply(fixed: String) {
        val n = target
        if (n != null) {
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, fixed) }
            try { n.refresh(); n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args); lastChecked = fixed.trim() } catch (_: Exception) { }
        }
        hideBubble()
    }

    private fun hideBubble() {
        main.removeCallbacks(hideLater)
        bubble?.let { try { getSystemService(WindowManager::class.java).removeView(it) } catch (_: Exception) { } }
        bubble = null
    }
}
