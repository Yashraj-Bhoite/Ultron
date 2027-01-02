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
    private const val CALL_GRAMMAR = "[\"answer\", \"answer it\", \"answer the call\", \"accept\", \"pick up\", \"pick it up\", \"receive\", \"receive it\", \"yes\", \"okay\", \"decline\", \"decline it\", \"reject\", \"reject it\", \"cut the call\", \"hang up\", \"no\", \"ignore\", \"send a message\", \"message him\", \"message her\", \"call back later\", \"screen\", \"screen it\", \"screen the call\", \"who is it\", \"talk to them\", \"talk to him\", \"ask them\", \"find out\", \"[unk]\"]"
    private val ANSWER = Regex("\\b(answer|accept|pick( it)? up|receive|attend|haan|uthao|utha lo|connect)\\b", RegexOption.IGNORE_CASE)
    private val DECLINE = Regex("\\b(decline|reject|cut the call|hang ?up|disconnect)\\b", RegexOption.IGNORE_CASE)
    private val MESSAGE = Regex("\\b(message|call back later)\\b", RegexOption.IGNORE_CASE)
    private val SCREEN = Regex("\\b(screen|who is it|kaun|ask (him|her|them)|find out|talk to (him|her|them))\\b", RegexOption.IGNORE_CASE)
    private val YES = Regex("^(yes|okay|ok)$", RegexOption.IGNORE_CASE)
    const val BUSY_TEXT = "I can't talk right now. I'll call you back soon."

    /**
     * What he asked for: answer, decline, message, screen, or "" (not clear).
     * Rejecting can't be undone, so it needs a clear word and the finished phrase. Short sounds like "no", "cut" or
     * "busy" used to reject calls, and the small offline recognizer easily hears those in noise.
     */
    fun choice(said: String, final: Boolean): String {
        val x = said.trim()
        return when {
            final && DECLINE.containsMatchIn(x) -> "decline"
            final && MESSAGE.containsMatchIn(x) -> "message"
            SCREEN.containsMatchIn(x) -> "screen"
            ANSWER.containsMatchIn(x) || (final && YES.matches(x)) -> "answer"
            else -> ""
        }
    }

    /** Last call events, shown in Ultron › Advanced › Diagnostics. */
    val events = ArrayDeque<String>()
    fun log(msg: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(java.util.Date())
        synchronized(events) { events.addLast("$t  $msg"); while (events.size > 14) events.removeFirst() }
        Log.i(TAG, msg)
    }
    fun eventsText(): String = synchronized(events) { events.joinToString("\n") }

    private class Ringing(val key: String, val name: String, val number: String, val answer: PendingIntent?, val decline: PendingIntent?)

    private val main = Handler(Looper.getMainLooper())
    private var ringing: Ringing? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var stt: SpeechRecognizer? = null
    private var ringMuted = false
    private var tries = 0
    private var acted = false // he already answered, declined or texted this call

    fun enabled(ctx: Context) = ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE).getBoolean("calls", true) && !Power.off(ctx)

    /** Kill switch: stop talking/listening about the current call right away. */
    fun silence(ctx: Context) {
        screening = false
        CallButtons.hide()
        stopListening(); stopVoice()
        restoreRing(ctx); restoreVolume(ctx)
    }

    fun init(ctx: Context) {
        if (tts != null) return
        tts = TextToSpeech(ctx.applicationContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (!ttsReady) tts = null // try again next time
            else tts?.apply {
                language = Locale("en", "IN")
                setPitch(0.72f); setSpeechRate(0.95f)
                // Google's male voices (their names don't say "male"): en-IN end/ene, en-US iom/iol/tpd, en-GB rjs/gbd
                val male = Regex("en-in-x-(end|ene)|en-us-x-(iom|iol|tpd)|en-gb-x-(rjs|gbd)", RegexOption.IGNORE_CASE)
                voices?.filter { male.containsMatchIn(it.name) }?.sortedBy { if (it.locale.country == "IN") 0 else 1 }?.firstOrNull()?.let { voice = it }
                playSilentUtterance(1, TextToSpeech.QUEUE_ADD, "warm") // load the voice now, not when the phone rings
            }
            whenReady?.let { whenReady = null; main.post(it) }
        }
    }

    /** Called for every notification; returns true when it was an incoming-call notification. */
    fun onPosted(ctx: Context, pkg: String, key: String, n: Notification, postedAt: Long = System.currentTimeMillis()): Boolean {
        if (pkg !in DIALERS && n.category != Notification.CATEGORY_CALL) return false
        val actions = n.actions ?: return false
        val answer = actions.firstOrNull { ANSWER.containsMatchIn(it.title ?: "") }?.actionIntent
        val decline = actions.firstOrNull { Regex("decline|reject|dismiss|hang ?up", RegexOption.IGNORE_CASE).containsMatchIn(it.title ?: "") }?.actionIntent
        if (answer == null && ringing?.key == key) ended(ctx) // answered on the screen: stop talking and listening at once
        if (answer == null) return n.category == Notification.CATEGORY_CALL // ongoing call etc.: not ringing
        if (ringing?.key == key) return true
        val x = n.extras
        val shown = (x.getCharSequence(Notification.EXTRA_TITLE) ?: "Unknown caller").toString()
        val number = callerNumber(n, shown)
        // The phone app usually shows the saved name already; if it shows a number, look it up in the phone book here.
        val name = (if (shown.count { it.isDigit() } >= 7) Contacts.nameFor(ctx, shown) else null) ?: shown
        val now = System.currentTimeMillis()
        // The dialer often re-posts the same ringing call (screen on, full-screen view, new key): same caller within 45 s = same call.
        val same = (ringing?.name == name) || (lastName == name && now - lastAt < 45_000)
        ringing = Ringing(key, name, number, answer, decline)
        if (same) { log("same call re-posted, not announcing again"); return true }
        lastName = name; lastAt = now
        if (enabled(ctx)) announce(ctx, name, postedAt)
        return true
    }

    private fun callerNumber(n: Notification, title: String): String {
        val person = when {
            android.os.Build.VERSION.SDK_INT >= 31 -> n.extras.getParcelable<android.app.Person>(Notification.EXTRA_CALL_PERSON)
            else -> null
        } ?: if (android.os.Build.VERSION.SDK_INT >= 28) n.extras.getParcelableArrayList<android.app.Person>(Notification.EXTRA_PEOPLE_LIST)?.firstOrNull() else null
        val uri = if (android.os.Build.VERSION.SDK_INT >= 28) person?.uri.orEmpty() else ""
        return when {
            uri.startsWith("tel:") -> Contacts.dialable(android.net.Uri.decode(uri.removePrefix("tel:")))
            title.count { it.isDigit() } >= 7 -> Contacts.dialable(title)
            else -> ""
        }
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
        CallButtons.hide(); if (!acted) stopVoice() // keep "I told Rahul you'll call back"
        stopListening(); restoreRing(ctx); restoreVolume(ctx)
        notifyApp(ctx, "ended")
        WakeService.instance?.resumeWake()
    }

    /**
     * Says who is calling straight away, from the phone itself: a clip in Ultron's voice saved after an earlier call from
     * this person, else the phone's own voice. Nothing here waits for the internet. Until Ultron speaks, the ringtone plays.
     */
    private fun announce(ctx: Context, name: String, postedAt: Long) {
        val p = ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE)
        val title = p.getString("title", "Sir") ?: "Sir"
        val spoken = name.replace(Regex("[+\\d][+\\d ()-]{5,}")) { m -> m.value.filter { it.isDigit() }.toCharArray().joinToString(" ") }
        val text = "$title, $spoken is calling."
        val canListen = WakeService.instance != null && WakeService.modelReady(ctx) &&
            ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        tries = 0; acted = false
        louder(ctx)
        val started = { muteRing(ctx); log("speaking ${System.currentTimeMillis() - postedAt} ms after the phone rang") }
        val then = {
            if (ringing != null) {
                if (canListen) main.postDelayed({ listen(ctx) }, 200) // let the speaker go quiet first
                else { restoreRing(ctx); restoreVolume(ctx) }
            }
        }
        val clip = clipFile(ctx, text)
        if (clip.exists()) playClip(clip, started, then) { clip.delete(); say(ctx, text, started, then) }
        else {
            say(ctx, text, started, then)
            Thread { if (fetchVoice(ctx, text, clip, 15000)) trimClips(ctx) }.start() // Ultron's own voice from the next call on
        }
        CallButtons.show(ctx) { act(ctx, it, tapped = true) }
        WakeService.instance?.pauseWake(45000)
        notifyApp(ctx, "ringing")
        log("ringing: $name · listener ${if (canListen) "ready" else if (WakeService.instance == null) "not running" else "not set up"} · " +
            "phone-calls permission ${if (ctx.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED) "yes" else "NO"}")
    }

    private fun clipDir(ctx: Context) = java.io.File(ctx.filesDir, "callers").apply { mkdirs() }
    private fun clipFile(ctx: Context, text: String): java.io.File {
        val p = ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE)
        val id = "$text|${p.getString("tVoice", "")}|${p.getInt("depth", -12)}|${p.getInt("tRate", -6)}"
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).take(12).joinToString("") { "%02x".format(it) }
        return java.io.File(clipDir(ctx), "$hash.mp3")
    }
    private fun trimClips(ctx: Context) { clipDir(ctx).listFiles()?.sortedByDescending { it.lastModified() }?.drop(80)?.forEach { it.delete() } }

    private var player: MediaPlayer? = null
    private fun stopVoice() { try { tts?.stop() } catch (_: Exception) { }; try { player?.release() } catch (_: Exception) { }; player = null }
    private fun playClip(f: java.io.File, started: () -> Unit = {}, then: () -> Unit, failed: () -> Unit) {
        try {
            player = MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                setDataSource(f.absolutePath)
                setOnCompletionListener { it.release(); if (player === it) player = null; then() }
                setOnErrorListener { mp, _, _ -> mp.release(); if (player === mp) player = null; then(); true }
                prepare(); start()
            }
            started()
        } catch (_: Exception) { try { player?.release() } catch (_: Exception) { }; player = null; failed() }
    }

    /** Ultron's voice from the server into a file; false if it didn't work. */
    private fun fetchVoice(ctx: Context, text: String, to: java.io.File, readMs: Int): Boolean = try {
        val p = ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE)
        val body = org.json.JSONObject().put("text", text).put("voice", p.getString("tVoice", "en-US-ChristopherNeural"))
            .put("pitch", p.getInt("depth", -12)).put("rate", p.getInt("tRate", -6)).toString()
        val c = java.net.URL(MainActivity.HOME.substringBefore("/?") + "/api/tts").openConnection() as java.net.HttpURLConnection
        c.requestMethod = "POST"; c.connectTimeout = 1500; c.readTimeout = readMs; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("x-ultron-key", p.getString("auth", "") ?: "")
        c.outputStream.use { it.write(body.toByteArray()) }
        if (c.responseCode != 200) throw IllegalStateException("tts ${c.responseCode}")
        val part = java.io.File(to.path + ".part")
        c.inputStream.use { inp -> part.outputStream().use { inp.copyTo(it) } }
        part.renameTo(to)
    } catch (e: Exception) { Log.w(TAG, "cloud voice failed", e); false }

    /** Ultron's deep cloud voice (for app control, not calls); falls back to the phone voice after [waitMs]. */
    fun sayUltron(ctx: Context, text: String, waitMs: Long = 1800, then: () -> Unit) {
        if (ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE).getString("auth", "").isNullOrBlank()) { say(ctx, text, then = then); return }
        var settled = false
        val fallback = Runnable { if (!settled) { settled = true; say(ctx, text, then = then) } }
        main.postDelayed(fallback, waitMs)
        Thread {
            val f = java.io.File(ctx.cacheDir, "ultron-say-${System.nanoTime()}.mp3")
            val ok = fetchVoice(ctx, text, f, (waitMs + 700).toInt())
            main.post {
                if (settled) { f.delete(); return@post }
                main.removeCallbacks(fallback)
                if (!ok) { fallback.run(); return@post }
                settled = true
                playClip(f, then = { f.delete(); then() }) { say(ctx, text, then = then) }
            }
        }.start()
    }

    private var whenReady: (() -> Unit)? = null
    private fun say(ctx: Context, text: String, started: () -> Unit = {}, then: () -> Unit) {
        val t = tts
        if (t == null || !ttsReady) { // voice still loading: speak the moment it is ready
            var used = false
            whenReady = { if (!used) { used = true; if (ttsReady) say(ctx, text, started, then) else then() } }
            main.postDelayed({ if (!used) { used = true; then() } }, 4000)
            init(ctx); return
        }
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) { if (id == "ultron-call") main.post(started) }
            override fun onDone(id: String?) { if (id == "ultron-call") main.post(then) }
            @Deprecated("old API") override fun onError(id: String?) { if (id == "ultron-call") main.post(then) }
        })
        val r = t.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle().apply { putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC) }, "ultron-call")
        if (r == TextToSpeech.ERROR) { // Android closed the voice engine in the meantime: reconnect
            try { t.shutdown() } catch (_: Exception) { }
            tts = null; ttsReady = false; say(ctx, text, started, then)
        }
    }

    private fun listen(ctx: Context) {
        if (ringing == null) return
        val svc = WakeService.instance ?: run { restoreRing(ctx); return }
        log("listening for answer / decline / message (until it stops ringing)")
        svc.listenCommand(partial = { }, done = { t -> main.post { decide(ctx, if (t.startsWith("!")) "" else t) } }, grammar = CALL_GRAMMAR,
            timeoutMs = 25000,
            match = { t, final -> choice(t, final).isNotEmpty() })
    }

    private fun decide(ctx: Context, said: String) {
        stopListening()
        val call = ringing ?: run { restoreRing(ctx); return }
        log("heard: \"${said.ifBlank { "(nothing)" }}\"")
        val what = choice(said, true)
        when {
            what.isNotEmpty() -> act(ctx, what)
            tries++ < 1 -> listen(ctx) // still ringing: keep listening quietly (no repeated questions)
            else -> { restoreRing(ctx); restoreVolume(ctx) } // let it ring normally
        }
    }

    /** Answer, decline, message or screen, asked for by voice or with a tap on Ultron's buttons. */
    private fun act(ctx: Context, what: String, tapped: Boolean = false) {
        val call = ringing ?: run { CallButtons.hide(); return }
        if (tapped) { stopVoice(); stopListening(); log("tapped: $what") }
        if (what != "screen") { CallButtons.hide(); acted = true }
        when (what) {
            "answer" -> {
                restoreRing(ctx); restoreVolume(ctx)
                val how = press(ctx, call.answer, answer = true)
                log("answer → $how")
                if (how.startsWith("failed")) say(ctx, "I couldn't answer. Please allow the Phone calls permission in Ultron settings.") {}
                WakeService.instance?.pauseWake(60 * 60 * 1000L)
            }
            "decline", "message" -> {
                restoreRing(ctx)
                val how = press(ctx, call.decline, answer = false)
                log("$what → $how")
                if (how.startsWith("failed")) say(ctx, "I couldn't decline it, sir.") { restoreVolume(ctx) }
                else if (what == "message") {
                    val number = call.number.ifBlank { if (Contacts.allowed(ctx)) Contacts.match(call.name, Contacts.book(ctx)).let { f -> if (f.sure && f.people.size == 1) Contacts.dialable(f.people[0].number) else "" } else "" }
                    val sent = number.isNotBlank() && try { PhoneActions.sendSms(ctx, number, BUSY_TEXT) } catch (_: Exception) { false }
                    log("busy message → ${if (sent) "sent" else "not sent"}")
                    say(ctx, when {
                        sent -> "I told ${call.name} you'll call back."
                        number.isBlank() -> "I declined it, but I couldn't see the number to text."
                        else -> "I declined it, but I need the SMS permission to text. Open Ultron settings to allow it."
                    }) { restoreVolume(ctx) }
                } else restoreVolume(ctx)
                WakeService.instance?.resumeWake()
            }
            "screen" -> {
                restoreRing(ctx)
                val ok = UltronAccess.instance?.tapLabel(Regex("^screen( call)?$|screen call", RegexOption.IGNORE_CASE)) == true
                log("screen → ${if (ok) "tapped Screen call" else "button not found"}")
                if (ok) say(ctx, "Screening the call. Google is asking who they are. I'll tell you what they say.") { watchScreen(ctx) }
                else say(ctx, "Tap Screen call on the call screen, sir. Google will ask who is calling and why." +
                    if (UltronAccess.instance == null) " Switch on the Screen helper so I can tap it for you next time." else "") {}
            }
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
