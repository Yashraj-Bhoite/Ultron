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

        /** Turns the helper off in Android's Accessibility settings (not just paused), e.g. before paying. */
        fun switchOff() {
            val svc = instance ?: return
            svc.getSharedPreferences("ultron", Context.MODE_PRIVATE).edit().putBoolean("accessOffByUltron", true).apply()
            svc.hideBubble()
            svc.disableSelf()
            instance = null
            shot = null
        }

        private val PRIVATE = Regex(
            "bank|banking|pay|upi|wallet|phonepe|paytm|gpay|nbu|sbi|hdfc|icici|axis|kotak|yesbank|bhim|cred|zerodha|groww|upstox|angel|" +
            "password|1password|bitwarden|lastpass|keepass|dashlane|authenticator|authy|keychain|com\\.android\\.settings|packageinstaller|permissioncontroller",
            RegexOption.IGNORE_CASE)
        fun isPrivate(pkg: String) = PRIVATE.containsMatchIn(pkg)

        /** Last snapshot: package, visible text, JPEG (base64), time. */
        @Volatile var shot: JSONObject? = null
    }

    private val main = Handler(Looper.getMainLooper())
    override fun onServiceConnected() {
        instance = this
        getSharedPreferences("ultron", Context.MODE_PRIVATE).edit().remove("accessOffByUltron").apply()
        PayGuard.clearReminder(this)
        android.util.Log.i("UltronAccess", "helper connected")
    }
    override fun onUnbind(intent: android.content.Intent?): Boolean { instance = null; return super.onUnbind(intent) }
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
        if (Power.off(this)) return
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

    // ---------------- agent: read the screen & act ----------------

    private var nodes: List<AccessibilityNodeInfo> = emptyList()

    /** Numbered list of what's on screen (text, buttons, fields) for the agent. Password fields are never included. */
    fun readScreen(): JSONObject {
        val root = try { rootInActiveWindow } catch (_: Exception) { null }
        val pkg = root?.packageName?.toString() ?: ""
        val label = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg }
        val out = org.json.JSONArray(); val keep = ArrayList<AccessibilityNodeInfo>(); val plain = StringBuilder()
        if (root != null) {
            val stack = ArrayDeque<AccessibilityNodeInfo>(); stack.add(root); var n = 0
            val r = android.graphics.Rect()
            while (stack.isNotEmpty() && keep.size < 160 && n < 2500) {
                val x = stack.removeLast(); n++
                if (x.isPassword || !x.isVisibleToUser) { if (!x.isPassword) for (i in x.childCount - 1 downTo 0) x.getChild(i)?.let { stack.add(it) }; continue }
                val text = (x.text ?: "").toString().trim().take(120)
                val desc = (x.contentDescription ?: "").toString().trim().take(80)
                val hint = if (android.os.Build.VERSION.SDK_INT >= 26) (x.hintText ?: "").toString().take(60) else ""
                val useful = text.isNotEmpty() || desc.isNotEmpty() || x.isClickable || x.isEditable || x.isScrollable || x.isCheckable
                if (useful && (text.isNotEmpty() || desc.isNotEmpty() || x.isEditable || x.isScrollable || hint.isNotEmpty())) {
                    x.getBoundsInScreen(r)
                    val o = JSONObject().put("id", keep.size)
                    if (text.isNotEmpty()) o.put("text", text)
                    if (desc.isNotEmpty() && desc != text) o.put("desc", desc)
                    if (hint.isNotEmpty()) o.put("hint", hint)
                    val cls = x.className?.toString()?.substringAfterLast('.') ?: ""
                    if (cls.isNotEmpty() && cls != "TextView" && cls != "View") o.put("type", cls)
                    if (x.isClickable || x.parent?.isClickable == true) o.put("click", true)
                    if (x.isEditable) o.put("edit", true)
                    if (x.isScrollable) o.put("scroll", true)
                    if (x.isCheckable) o.put("checked", x.isChecked)
                    if (!x.isEnabled) o.put("disabled", true)
                    o.put("y", r.centerY())
                    out.put(o); keep.add(x); plain.append(text).append(' ').append(desc).append(' ')
                }
                for (i in x.childCount - 1 downTo 0) x.getChild(i)?.let { stack.add(it) }
            }
        }
        nodes = keep
        return JSONObject().put("pkg", pkg).put("app", label).put("nodes", out).put("count", keep.size).put("plain", plain.toString().take(4000))
    }

    private fun node(id: Int) = nodes.getOrNull(id)

    /** Tap the first visible button whose text/description matches (e.g. Pixel's "Screen call"). */
    fun tapLabel(label: Regex): Boolean {
        val scr = readScreen(); val a = scr.optJSONArray("nodes") ?: return false
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val t = (o.optString("text") + " " + o.optString("desc")).trim()
            if (t.isNotBlank() && label.containsMatchIn(t) && tap(o.optInt("id"))) return true
        }
        return false
    }

    fun tap(id: Int): Boolean {
        var x = node(id) ?: return false
        var hops = 0
        while (!x.isClickable && hops < 5) { x = x.parent ?: break; hops++ }
        if (x.isClickable && x.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        val r = android.graphics.Rect(); (node(id) ?: return false).getBoundsInScreen(r)
        return gesture(r.exactCenterX(), r.exactCenterY(), r.exactCenterX(), r.exactCenterY(), 60)
    }

    fun type(id: Int, text: String): Boolean {
        val x = node(id) ?: return false
        if (x.isPassword) return false
        x.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val b = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return x.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)
    }

    fun longPress(id: Int): Boolean {
        val x = node(id) ?: return false
        if (x.isLongClickable && x.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return true
        val r = android.graphics.Rect(); x.getBoundsInScreen(r)
        return gesture(r.exactCenterX(), r.exactCenterY(), r.exactCenterX(), r.exactCenterY(), 700)
    }

    /** Swipe the page sideways, such as to the next photo or story. */
    fun swipe(dir: String): Boolean {
        val m = resources.displayMetrics; val y = m.heightPixels / 2f; val a = m.widthPixels * 0.85f; val b = m.widthPixels * 0.15f
        return if (dir == "right") gesture(b, y, a, y, 250) else gesture(a, y, b, y, 250)
    }

    /** Submit a search box (IME "search/enter"). */
    fun enter(id: Int): Boolean {
        val x = node(id) ?: return false
        return if (android.os.Build.VERSION.SDK_INT >= 30) x.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) else false
    }

    fun scroll(dir: String): Boolean {
        val target = nodes.firstOrNull { it.isScrollable }
        val fwd = dir != "up"
        if (target != null && target.performAction(if (fwd) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) return true
        val m = resources.displayMetrics; val cx = m.widthPixels / 2f
        return if (fwd) gesture(cx, m.heightPixels * 0.75f, cx, m.heightPixels * 0.3f, 350) else gesture(cx, m.heightPixels * 0.3f, cx, m.heightPixels * 0.75f, 350)
    }

    private fun gesture(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long): Boolean {
        val path = android.graphics.Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val g = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, ms)).build()
        val done = java.util.concurrent.CountDownLatch(1); var ok = false
        main.post { dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(d: android.accessibilityservice.GestureDescription?) { ok = true; done.countDown() }
            override fun onCancelled(d: android.accessibilityservice.GestureDescription?) { done.countDown() }
        }, null) }
        done.await(3, java.util.concurrent.TimeUnit.SECONDS)
        return ok
    }

    /** Screenshot as base64 JPEG (Android 11+), waiting up to 3 s. */
    fun grabScreenshot(): String? {
        if (android.os.Build.VERSION.SDK_INT < 30) return null
        val done = java.util.concurrent.CountDownLatch(1); var out: String? = null
        main.post {
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                        Thread {
                            try {
                                val hw = Bitmap.wrapHardwareBuffer(r.hardwareBuffer, r.colorSpace)
                                if (hw != null) {
                                    val bmp = hw.copy(Bitmap.Config.ARGB_8888, false); hw.recycle(); r.hardwareBuffer.close()
                                    val w = 720; val h = (bmp.height * w / bmp.width.toFloat()).toInt()
                                    val small = Bitmap.createScaledBitmap(bmp, w, h, true); bmp.recycle()
                                    val o = ByteArrayOutputStream(); small.compress(Bitmap.CompressFormat.JPEG, 65, o); small.recycle()
                                    out = Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP)
                                }
                            } catch (_: Exception) { }
                            done.countDown()
                        }.start()
                    }
                    override fun onFailure(code: Int) { done.countDown() }
                })
            } catch (_: Exception) { done.countDown() }
        }
        done.await(3, java.util.concurrent.TimeUnit.SECONDS)
        return out
    }

    // ---------------- grammar helper ----------------

    private var pending: Runnable? = null
    private var lastChecked = ""
    private var target: AccessibilityNodeInfo? = null

    private fun grammarOn(): Boolean = getSharedPreferences("ultron", Context.MODE_PRIVATE).getBoolean("grammar", true) && !Power.off(this)

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        // Never let one odd event crash the helper (Android would switch it off and show "not working").
        try { handle(e) } catch (x: Exception) { android.util.Log.w("UltronAccess", "event", x) }
    }

    private fun handle(e: AccessibilityEvent?) {
        e ?: return
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val app = e.packageName?.toString()
            if (app != packageName) { hideBubble(); if (app != null) PayGuard.onAppOpened(this, app) }
            return
        }
        if (e.eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED || !grammarOn() || Agent.running) return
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
