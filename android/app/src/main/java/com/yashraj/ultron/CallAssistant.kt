package com.yashraj.ultron

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telecom.TelecomManager
import android.util.Log
import java.util.Locale

/**
 * Incoming calls on the phone: "Sir, Rahul is calling" → you say "answer" / "decline".
 * Reads the dialer's own incoming-call notification (needs notification access only) and presses
 * its Answer / Decline buttons, so no extra phone permissions are needed. The ringtone is muted
 * for the few seconds Ultron speaks and listens, then restored.
 */
object CallAssistant {
    private const val TAG = "UltronCall"
    private val DIALERS = setOf(
        "com.google.android.dialer", "com.android.dialer", "com.android.server.telecom",
        "com.samsung.android.incallui", "com.android.incallui",
    )
    // Small offline vocabulary for call commands: fast and accurate, works while the phone rings.
    private const val CALL_GRAMMAR = "[\"answer\", \"answer it\", \"answer the call\", \"accept\", \"pick up\", \"pick it up\", \"receive\", \"receive it\", \"yes\", \"okay\", \"decline\", \"reject\", \"cut\", \"cut it\", \"busy\", \"no\", \"ignore\", \"screen\", \"screen it\", \"screen the call\", \"who is it\", \"talk to them\", \"talk to him\", \"ask them\", \"find out\", \"[unk]\"]"
    // Clear multi-syllable words act at once (even mid-word); short ones (yes / no / cut) only when the phrase is complete.
    private val STRONG = Regex("\\b(answer|accept|receive|pick( it)? up|decline|reject|ignore|screen|who is it|talk to|ask them|find out)\\b", RegexOption.IGNORE_CASE)
    private val WEAK = Regex("^(yes|okay|no|cut( it)?|busy)$", RegexOption.IGNORE_CASE)
    private val ANSWER = Regex("\\b(answer|accept|pick( it)? up|receive|attend|haan|uthao|utha lo|yes|okay|ok|connect)\\b", RegexOption.IGNORE_CASE)
    private val DECLINE = Regex("\\b(decline|reject|cut|busy|ignore|no|nahi|mat|later|disconnect)\\b", RegexOption.IGNORE_CASE)
    private val SCREEN = Regex("\\b(screen|who is it|kaun|ask (him|her|them)|find out|talk to (him|her|them))\\b", RegexOption.IGNORE_CASE)

    /** Last call events, shown in Ultron › Advanced › Diagnostics. */
    val events = ArrayDeque<String>()
    fun log(msg: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(java.util.Date())
        synchronized(events) { events.addLast("$t  $msg"); while (events.size > 14) events.removeFirst() }
        Log.i(TAG, msg)
    }
    fun eventsText(): String = synchronized(events) { events.joinToString("\n") }

    private class Ringing(val key: String, val name: String, val answer: PendingIntent?, val decline: PendingIntent?)

    private val main = Handler(Looper.getMainLooper())
    private var ringing: Ringing? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var stt: SpeechRecognizer? = null
    private var ringMuted = false
    private var tries = 0

    fun enabled(ctx: Context) = ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE).getBoolean("calls", true) && !Power.off(ctx)

    /** Kill switch: stop talking/listening about the current call right away. */
    fun silence(ctx: Context) {
        screening = false
        stopListening(); try { tts?.stop() } catch (_: Exception) { }
        restoreRing(ctx); restoreVolume(ctx)
    }

    fun init(ctx: Context) {
        if (tts != null) return
        tts = TextToSpeech(ctx.applicationContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) tts?.apply {
                language = Locale("en", "IN")
                setPitch(0.72f); setSpeechRate(0.95f)
                // Google's male voices (their names don't say "male"): en-IN end/ene, en-US iom/iol/tpd, en-GB rjs/gbd
                val male = Regex("en-in-x-(end|ene)|en-us-x-(iom|iol|tpd)|en-gb-x-(rjs|gbd)", RegexOption.IGNORE_CASE)
                voices?.filter { male.containsMatchIn(it.name) }?.sortedBy { if (it.locale.country == "IN") 0 else 1 }?.firstOrNull()?.let { voice = it }
            }
        }
    }

    /** Called for every notification; returns true when it was an incoming-call notification. */
    fun onPosted(ctx: Context, pkg: String, key: String, n: Notification): Boolean {
        if (pkg !in DIALERS && n.category != Notification.CATEGORY_CALL) return false
        val actions = n.actions ?: return false
        val answer = actions.firstOrNull { ANSWER.containsMatchIn(it.title ?: "") }?.actionIntent
        val decline = actions.firstOrNull { Regex("decline|reject|dismiss|hang ?up", RegexOption.IGNORE_CASE).containsMatchIn(it.title ?: "") }?.actionIntent
        if (answer == null) return n.category == Notification.CATEGORY_CALL // ongoing call etc.: not ringing
        if (ringing?.key == key) return true
        val x = n.extras
        val name = (x.getCharSequence(Notification.EXTRA_TITLE) ?: "Unknown caller").toString()
        val now = System.currentTimeMillis()
        // The dialer often re-posts the same ringing call (screen on, full-screen view, new key): same caller within 45 s = same call.
        val same = (ringing?.name == name) || (lastName == name && now - lastAt < 45_000)
        ringing = Ringing(key, name, answer, decline)
        if (same) { log("same call re-posted, not announcing again"); return true }
        lastName = name; lastAt = now
        if (enabled(ctx)) announce(ctx, name)
        return true
    }

    // ---- Pixel Call Screen: Google's Call Assist talks to the caller, Ultron reads it to you and taps your reply ----
    @Volatile private var screening = false
    private val UI_WORDS = Regex("^(answer|decline|screen call|screen|hang up|report( as)? spam|speaker|mute|keypad|more|end call|tap to|call assist|[0-9: ]+|.{0,3})$", RegexOption.IGNORE_CASE)
    private const val SCREEN_GRAMMAR = "[\"answer\", \"answer it\", \"pick up\", \"decline\", \"hang up\", \"cut\", \"call back\", \"call you back\", \"i will call back\", \"tell me more\", \"is it urgent\", \"urgent\", \"spam\", \"report spam\", \"[unk]\"]"

    private fun watchScreen(ctx: Context) {
        screening = true
        val seen = HashSet<String>()
        UltronAccess.instance?.readScreen()?.optJSONArray("nodes")?.let { a -> for (i in 0 until a.length()) seen.add(a.getJSONObject(i).optString("text")) }
        Thread {
            var quiet = 0
            while (screening && ringing != null && quiet < 40) {
                Thread.sleep(2500)
                val nodes = UltronAccess.instance?.readScreen()?.optJSONArray("nodes") ?: break
                val fresh = (0 until nodes.length()).map { nodes.getJSONObject(it).optString("text").trim() }
                    .filter { it.isNotBlank() && it !in seen && !UI_WORDS.matches(it) && it.length > 6 }
                fresh.forEach { seen.add(it) }
                if (fresh.isEmpty()) { quiet++; continue }
                quiet = 0
                val heard = fresh.joinToString(". ").take(300)
                log("screen says: $heard")
                val latch = java.util.concurrent.CountDownLatch(1)
                main.post { say(ctx, "They said: $heard. Answer, decline, or I'll call you back?") { latch.countDown() } }
                latch.await(30, java.util.concurrent.TimeUnit.SECONDS)
                if (!screening || ringing == null) break
                val got = java.util.concurrent.CountDownLatch(1); var reply = ""
                main.postDelayed({ WakeService.instance?.listenCommand(partial = { }, done = { t -> reply = if (t.startsWith("!")) "" else t; got.countDown() },
                    grammar = SCREEN_GRAMMAR, timeoutMs = 8000) }, 350)
                got.await(12, java.util.concurrent.TimeUnit.SECONDS)
                if (reply.isNotBlank()) main.post { screenReply(ctx, reply) }
            }
            screening = false
        }.start()
    }

    private fun screenReply(ctx: Context, said: String) {
        val acc = UltronAccess.instance
        val (label, what) = when {
            Regex("call( you)? back|later", RegexOption.IGNORE_CASE).containsMatchIn(said) -> Regex("call you back|call back", RegexOption.IGNORE_CASE) to "Told them you'll call back."
            Regex("more", RegexOption.IGNORE_CASE).containsMatchIn(said) -> Regex("tell me more|more", RegexOption.IGNORE_CASE) to "Asking for more."
            Regex("urgent", RegexOption.IGNORE_CASE).containsMatchIn(said) -> Regex("urgent", RegexOption.IGNORE_CASE) to "Asking if it's urgent."
            Regex("spam", RegexOption.IGNORE_CASE).containsMatchIn(said) -> Regex("spam", RegexOption.IGNORE_CASE) to "Reported as spam."
            Regex("answer|pick", RegexOption.IGNORE_CASE).containsMatchIn(said) -> Regex("^answer$|answer", RegexOption.IGNORE_CASE) to ""
            Regex("decline|hang|cut", RegexOption.IGNORE_CASE).containsMatchIn(said) -> Regex("hang up|decline|end call", RegexOption.IGNORE_CASE) to ""
            else -> return
        }
        val ok = acc?.tapLabel(label) == true
        log("screen reply \"$said\" → ${if (ok) "tapped" else "not found"}")
        if (Regex("answer|pick|decline|hang|cut", RegexOption.IGNORE_CASE).containsMatchIn(said)) screening = false
        if (what.isNotBlank()) say(ctx, if (ok) what else "I couldn't find that button.") {}
    }

    private var lastName = ""
    private var lastAt = 0L

    fun onRemoved(ctx: Context, key: String) {
        if (ringing?.key != key) return
        // Wait a moment: if the dialer just swapped notifications, the call is still ringing under a new key.
        main.postDelayed({ if (ringing?.key == key) ended(ctx) }, 1500)
    }

    private fun ended(ctx: Context) {
        ringing = null; lastAt = 0L; screening = false
        stopListening(); restoreRing(ctx); restoreVolume(ctx)
        notifyApp(ctx, "ended")
        WakeService.instance?.resumeWake()
    }

    private fun announce(ctx: Context, name: String) {
        init(ctx)
        WakeService.instance?.pauseWake(45000)
        muteRing(ctx)
        louder(ctx)
        tries = 0
        val spoken = name.replace(Regex("[+\\d]{6,}")) { m -> m.value.toCharArray().joinToString(" ") }
        val p = ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE)
        val title = p.getString("title", "Sir") ?: "Sir"
        notifyApp(ctx, "ringing")
        val canListen = WakeService.instance != null && WakeService.modelReady(ctx) &&
            ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        log("ringing: $name · listener ${if (canListen) "ready" else if (WakeService.instance == null) "not running" else "not set up"} · " +
            "phone-calls permission ${if (ctx.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED) "yes" else "NO"}")
        if (canListen) sayUltron(ctx, "$title, $spoken is calling. Answer?") { main.postDelayed({ listen(ctx) }, 450) } // let the speaker go quiet first
        else sayUltron(ctx, "$title, $spoken is calling.") { restoreRing(ctx); restoreVolume(ctx) }
    }

    /** Ultron's deep cloud voice for the announcement; falls back to the phone voice after 3.5 s. */
    fun sayUltron(ctx: Context, text: String, waitMs: Long = 1800, then: () -> Unit) {
        val p = ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE)
        val key = p.getString("auth", "") ?: ""
        if (key.isBlank()) { say(ctx, text, then); return }
        var settled = false
        val fallback = Runnable { if (!settled) { settled = true; say(ctx, text, then) } }
        main.postDelayed(fallback, waitMs)
        Thread {
            try {
                val body = org.json.JSONObject().put("text", text).put("voice", p.getString("tVoice", "en-US-ChristopherNeural"))
                    .put("pitch", p.getInt("depth", -12)).put("rate", p.getInt("tRate", -6)).toString()
                val c = java.net.URL(MainActivity.HOME.substringBefore("/?") + "/api/tts").openConnection() as java.net.HttpURLConnection
                c.requestMethod = "POST"; c.connectTimeout = 1500; c.readTimeout = (waitMs + 700).toInt(); c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("x-ultron-key", key)
                c.outputStream.use { it.write(body.toByteArray()) }
                if (c.responseCode != 200) throw IllegalStateException("tts ${c.responseCode}")
                val f = java.io.File(ctx.cacheDir, "ultron-say-${System.nanoTime()}.mp3")
                c.inputStream.use { inp -> f.outputStream().use { inp.copyTo(it) } }
                main.post {
                    if (settled) return@post
                    settled = true; main.removeCallbacks(fallback)
                    try {
                        MediaPlayer().apply {
                            setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                            setDataSource(f.absolutePath)
                            setOnCompletionListener { it.release(); f.delete(); then() }
                            setOnErrorListener { mp, _, _ -> mp.release(); then(); true }
                            prepare(); start()
                        }
                    } catch (_: Exception) { say(ctx, text, then) }
                }
            } catch (e: Exception) { Log.w(TAG, "cloud voice failed", e); main.post(fallback) }
        }.start()
    }

    private fun say(ctx: Context, text: String, then: () -> Unit) {
        val t = tts
        if (t == null || !ttsReady) { main.postDelayed({ if (ttsReady) say(ctx, text, then) else then() }, 600); return }
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { main.post(then) }
            @Deprecated("old API") override fun onError(id: String?) { main.post(then) }
        })
        t.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle().apply { putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC) }, "ultron-call")
    }

    private fun listen(ctx: Context) {
        if (ringing == null) return
        val svc = WakeService.instance ?: run { restoreRing(ctx); return }
        log("listening for answer / decline (until it stops ringing)")
        svc.listenCommand(partial = { }, done = { t -> main.post { decide(ctx, if (t.startsWith("!")) "" else t) } }, grammar = CALL_GRAMMAR,
            timeoutMs = 25000,
            match = { t, final -> val x = t.trim().lowercase(); STRONG.containsMatchIn(x) || (final && WEAK.matches(x)) })
    }

    private fun decide(ctx: Context, said: String) {
        stopListening()
        val call = ringing ?: run { restoreRing(ctx); return }
        log("heard: \"${said.ifBlank { "(nothing)" }}\"")
        when {
            ANSWER.containsMatchIn(said) -> {
                restoreRing(ctx); restoreVolume(ctx)
                val how = press(ctx, call.answer, answer = true)
                log("answer → $how")
                if (how.startsWith("failed")) say(ctx, "I couldn't answer. Please allow the Phone calls permission in Ultron settings.") {}
                WakeService.instance?.pauseWake(60 * 60 * 1000L)
            }
            DECLINE.containsMatchIn(said) -> {
                restoreRing(ctx); restoreVolume(ctx)
                val how = press(ctx, call.decline, answer = false)
                log("decline → $how")
                if (how.startsWith("failed")) say(ctx, "I couldn't decline it, sir.") {}
                WakeService.instance?.resumeWake()
            }
            SCREEN.containsMatchIn(said) -> {
                restoreRing(ctx)
                val tapped = UltronAccess.instance?.tapLabel(Regex("^screen( call)?$|screen call", RegexOption.IGNORE_CASE)) == true
                log("screen → ${if (tapped) "tapped Screen call" else "button not found"}")
                if (tapped) say(ctx, "Screening the call. Google is asking who they are. I'll tell you what they say.") { watchScreen(ctx) }
                else say(ctx, "Tap Screen call on the call screen, sir. Google will ask who is calling and why." +
                    if (UltronAccess.instance == null) " Switch on the Screen helper so I can tap it for you next time." else "") {}
            }
            tries++ < 1 -> listen(ctx) // still ringing: keep listening quietly (no repeated questions)
            else -> { restoreRing(ctx); restoreVolume(ctx) } // let it ring normally
        }
    }

    @Suppress("MissingPermission", "DEPRECATION")
    private fun press(ctx: Context, pi: PendingIntent?, answer: Boolean): String {
        if (ctx.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED) {
            try {
                val tm = ctx.getSystemService(TelecomManager::class.java)
                if (answer) { tm.acceptRingingCall(); return "ok (phone API)" }
                if (tm.endCall()) return "ok (phone API)"
            } catch (e: Exception) { log("phone API error: ${e.javaClass.simpleName}") }
        }
        return try {
            if (pi == null) "failed: no button and no Phone calls permission"
            else { pi.send(); "sent to the call button" }
        } catch (e: Exception) { "failed: ${e.javaClass.simpleName}" }
    }

    /** Tell the open Ultron screen a call is ringing (it stops talking and listening). */
    private fun notifyApp(ctx: Context, state: String) {
        try { ctx.sendBroadcast(Intent("com.yashraj.ultron.CALL_STATE").setPackage(ctx.packageName).putExtra("state", state)) } catch (_: Exception) { }
    }

    private fun stopListening() { try { stt?.destroy() } catch (_: Exception) { }; stt = null; WakeService.instance?.stopCommand() }

    private var savedVolume = -1
    private fun louder(ctx: Context) {
        try {
            val am = ctx.getSystemService(AudioManager::class.java)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC); val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (cur < max * 0.75) { savedVolume = cur; am.setStreamVolume(AudioManager.STREAM_MUSIC, (max * 0.75).toInt(), 0) }
        } catch (_: Exception) { }
    }
    private fun restoreVolume(ctx: Context) {
        if (savedVolume < 0) return
        try { ctx.getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_MUSIC, savedVolume, 0) } catch (_: Exception) { }
        savedVolume = -1
    }

    private fun muteRing(ctx: Context) {
        try {
            ctx.getSystemService(AudioManager::class.java).adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_MUTE, 0)
            ringMuted = true
        } catch (_: Exception) { }
    }

    private fun restoreRing(ctx: Context) {
        if (!ringMuted) return
        try { ctx.getSystemService(AudioManager::class.java).adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_UNMUTE, 0) } catch (_: Exception) { }
        ringMuted = false
    }
}
