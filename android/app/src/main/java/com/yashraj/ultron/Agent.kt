package com.yashraj.ultron

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Ultron operates apps for you ("order a chicken burger on Swiggy", "track my order", "book an auto").
 * Loop: read the screen -> Ultron's brain (/api/agent) picks ONE step -> do it -> repeat (max 40 steps).
 * Safety: asks you by voice before placing orders / paying / sending / posting; stops at payment, PIN, OTP
 * and password screens (you finish those); never runs in banking apps; a floating Stop button is always shown.
 */
object Agent {
    private const val TAG = "UltronAgent"
    private val main = Handler(Looper.getMainLooper())
    @Volatile var running = false
    @Volatile private var stop = false
    @Volatile var status = ""
    private var chip: TextView? = null
    private val SECRET = Regex("upi pin|enter (your )?pin|\\bcvv\\b|one[- ]time password|\\botp\\b|card number|net ?banking|enter password|mpin", RegexOption.IGNORE_CASE)

    fun start(ctx: Context, goal: String) {
        val svc = UltronAccess.instance
        if (svc == null) { say(ctx, "To use apps for you I need the Screen and typing helper switched on. Open Ultron settings and tap Fix next to it.") {}; return }
        if (Power.off(ctx)) return
        if (running) { say(ctx, "I'm already working on something. Tap stop first.") {}; return }
        running = true; stop = false
        WakeService.instance?.pauseWake(10 * 60_000)
        main.post { showChip(svc, "Ultron is working…") }
        Thread({ loop(ctx, svc, goal) }, "ultron-agent").start()
    }

    fun cancel() { stop = true }

    private fun loop(ctx: Context, svc: UltronAccess, goal: String) {
        val history = JSONArray()
        var last = "Stopped."
        try {
            for (step in 1..40) {
                if (stop) { last = "Okay, I stopped."; break }
                val scr = settled(svc)
                val pkg = scr.optString("pkg")
                if (UltronAccess.isPrivate(pkg) || SECRET.containsMatchIn(scr.optString("plain"))) {
                    last = "This is a payment or sign-in screen. Please complete it yourself — I don't enter PINs, OTPs or passwords."; break
                }
                val image = if (scr.optInt("count") < 10) svc.grabScreenshot() else null // pictures only when the app shows little text
                val req = JSONObject().put("goal", goal).put("step", step).put("history", history)
                    .put("screen", JSONObject().put("pkg", pkg).put("app", scr.optString("app")).put("nodes", scr.optJSONArray("nodes")))
                if (image != null) req.put("image", image)
                val act = post(ctx, req) ?: run { last = "I lost the connection. Try again in a moment."; null } ?: break
                val kind = act.optString("action")
                status = "$step · $kind ${act.optString("why").take(60)}"
                main.post { chip?.text = "Ultron: ${act.optString("why").ifBlank { kind }.take(50)}  ✕" }
                val result: String = when (kind) {
                    "tap" -> if (svc.tap(act.optInt("id", -1))) "tapped ${act.optInt("id")}" else "tap failed"
                    "type" -> if (!svc.type(act.optInt("id", -1), act.optString("text"))) "type failed"
                        else if (act.optBoolean("enter")) { Thread.sleep(250); if (svc.enter(act.optInt("id", -1))) "typed and pressed enter" else "typed, enter failed" }
                        else "typed"
                    "long_press" -> if (svc.longPress(act.optInt("id", -1))) "long pressed" else "long press failed"
                    "swipe" -> if (svc.swipe(act.optString("dir", "left"))) "swiped" else "swipe failed"
                    "home" -> { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME); "went home" }
                    "enter" -> if (svc.enter(act.optInt("id", -1))) "pressed enter" else "enter failed"
                    "scroll" -> if (svc.scroll(act.optString("dir", "down"))) "scrolled" else "scroll failed"
                    "back" -> { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); "went back" }
                    "open_app" -> { val ok = openApp(ctx, act.optString("name")); if (ok) "opened ${act.optString("name")}" else "app not found" }
                    "open_url" -> { openUrl(ctx, act.optString("url")); "opened link" }
                    "wait" -> { Thread.sleep(900); "waited" }
                    "ask", "confirm" -> {
                        val answer = askUser(ctx, act.optString("say"), kind == "confirm")
                        if (answer == null) { last = "I didn't hear an answer, so I stopped here."; stop = true; "no answer" }
                        else "user said: $answer"
                    }
                    "done" -> { last = act.optString("say").ifBlank { "Done." }; stop = true; "done" }
                    "fail" -> { last = act.optString("say").ifBlank { "I couldn't finish that." }; stop = true; "failed" }
                    else -> "unknown action"
                }
                history.put(JSONObject().put("step", step).put("action", act).put("result", result))
                while (history.length() > 14) history.remove(0)
                if (stop) break
            }
        } catch (e: Exception) { Log.w(TAG, "agent failed", e); last = "Something went wrong in the app, so I stopped." }
        finally {
            val bye = if (stop || last != "Stopped.") last else "I ran out of steps — the task may be half done."
            main.post { hideChip() }
            say(ctx, bye) { running = false; WakeService.instance?.resumeWake() }
        }
    }

    /** The screen once it has stopped changing: usually under half a second, never more than about 1.5 s. */
    private fun settled(svc: UltronAccess): JSONObject {
        Thread.sleep(250)
        val end = System.currentTimeMillis() + 1200
        var scr = svc.readScreen()
        while (System.currentTimeMillis() < end) {
            Thread.sleep(180)
            val next = svc.readScreen()
            val same = next.optInt("count") > 0 && next.optString("pkg") == scr.optString("pkg") && next.optString("plain") == scr.optString("plain")
            scr = next
            if (same) break
        }
        return scr
    }

    // ---------------- brain ----------------
    private fun post(ctx: Context, body: JSONObject): JSONObject? {
        val key = ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE).getString("auth", "") ?: return null
        for (attempt in 1..2) {
            try {
                val c = java.net.URL(MainActivity.HOME.substringBefore("/?") + "/api/agent").openConnection() as java.net.HttpURLConnection
                c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 6000; c.readTimeout = 40000
                c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("x-ultron-key", key)
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                if (c.responseCode == 200) return JSONObject(c.inputStream.bufferedReader().readText())
            } catch (e: Exception) { Log.w(TAG, "agent post", e) }
            Thread.sleep(1500)
        }
        return null
    }

    // ---------------- voice ----------------
    private fun say(ctx: Context, text: String, then: () -> Unit) {
        main.post { CallAssistant.init(ctx); CallAssistant.sayUltron(ctx, text, 2000) { then() } }
    }

    /** Speak a question and wait for the answer (offline recognizer, works over other apps). */
    private fun askUser(ctx: Context, question: String, yesNo: Boolean): String? {
        for (attempt in 1..2) {
            val spoke = CountDownLatch(1)
            say(ctx, if (attempt == 1) question else "Sorry, say that again?") { spoke.countDown() }
            spoke.await(40, TimeUnit.SECONDS)
            if (stop) return null
            val svc = WakeService.instance ?: return null
            val got = CountDownLatch(1); var answer = ""
            val grammar = if (yesNo) "[\"yes\", \"yes please\", \"yes place it\", \"place the order\", \"go ahead\", \"okay\", \"confirm\", \"no\", \"cancel\", \"stop\", \"don't\", \"[unk]\"]" else null
            main.postDelayed({
                svc.listenCommand(partial = { }, done = { t -> answer = if (t.startsWith("!")) "" else t; got.countDown() },
                    grammar = grammar, timeoutMs = 9000)
            }, 350)
            got.await(14, TimeUnit.SECONDS)
            if (answer.isNotBlank()) return answer
        }
        return null
    }

    // ---------------- apps ----------------
    private fun openApp(ctx: Context, name: String): Boolean {
        val q = name.lowercase().trim()
        val pm = ctx.packageManager
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        val hit = apps.firstOrNull { it.loadLabel(pm).toString().lowercase() == q } ?: apps.firstOrNull { it.loadLabel(pm).toString().lowercase().contains(q) }
            ?: return false
        if (UltronAccess.isPrivate(hit.activityInfo.packageName)) return false
        val i = pm.getLaunchIntentForPackage(hit.activityInfo.packageName) ?: return false
        ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return true
    }
    private fun openUrl(ctx: Context, url: String) {
        if (!url.startsWith("https://") && !url.contains("://")) return
        try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { }
    }

    // ---------------- stop chip ----------------
    private fun showChip(svc: UltronAccess, text: String) {
        hideChip()
        val d = svc.resources.displayMetrics.density
        val t = TextView(svc).apply {
            this.text = "$text  ✕"; setTextColor(0xFFE8FBFF.toInt()); textSize = 13f
            setPadding((14 * d).toInt(), (8 * d).toInt(), (14 * d).toInt(), (8 * d).toInt())
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = 20 * d; setColor(0xE6101A24.toInt()); setStroke((1 * d).toInt(), 0xFF5FE3FF.toInt()) }
            setOnClickListener { cancel(); this.text = "Stopping…" }
        }
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
            .apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = (90 * d).toInt() }
        try { svc.getSystemService(WindowManager::class.java).addView(t, lp); chip = t } catch (_: Exception) { }
    }
    private fun hideChip() {
        val c = chip ?: return; chip = null
        try { (c.context.getSystemService(WindowManager::class.java)).removeView(c) } catch (_: Exception) { }
    }
}
