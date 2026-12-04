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
    private const val CALL_GRAMMAR = "[\"answer\", \"answer it\", \"accept\", \"pick up\", \"receive\", \"yes\", \"decline\", \"reject\", \"cut\", \"cut it\", \"busy\", \"no\", \"ignore\", \"screen\", \"screen it\", \"who is it\", \"[unk]\"]"
    private val ANSWER = Regex("\\b(answer|accept|pick( it)? up|receive|attend|haan|uthao|utha lo|yes|connect)\\b", RegexOption.IGNORE_CASE)
    private val DECLINE = Regex("\\b(decline|reject|cut|busy|ignore|no|nahi|mat|later|disconnect)\\b", RegexOption.IGNORE_CASE)
    private val SCREEN = Regex("\\b(screen|who is it|kaun|ask (him|her|them)|find out)\\b", RegexOption.IGNORE_CASE)

    private class Ringing(val key: String, val name: String, val answer: PendingIntent?, val decline: PendingIntent?)

    private val main = Handler(Looper.getMainLooper())
    private var ringing: Ringing? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var stt: SpeechRecognizer? = null
    private var ringMuted = false
    private var tries = 0

    fun enabled(ctx: Context) = ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE).getBoolean("calls", true)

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
        ringing = Ringing(key, name, answer, decline)
        if (enabled(ctx)) announce(ctx, name)
        return true
    }

    fun onRemoved(ctx: Context, key: String) {
        if (ringing?.key != key) return
        ringing = null
        stopListening(); restoreRing(ctx); restoreVolume(ctx)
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
        val line = "$title, $spoken is calling. Answer or decline?"
        sayUltron(ctx, line) { listen(ctx) }
    }

    /** Ultron's deep cloud voice for the announcement; falls back to the phone voice after 3.5 s. */
    private fun sayUltron(ctx: Context, text: String, then: () -> Unit) {
        val p = ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE)
        val key = p.getString("auth", "") ?: ""
        if (key.isBlank()) { say(ctx, text, then); return }
        var settled = false
        val fallback = Runnable { if (!settled) { settled = true; say(ctx, text, then) } }
        main.postDelayed(fallback, 3500)
        Thread {
            try {
                val body = org.json.JSONObject().put("text", text).put("voice", p.getString("tVoice", "en-US-ChristopherNeural"))
                    .put("pitch", p.getInt("depth", -12)).put("rate", p.getInt("tRate", -6)).toString()
                val c = java.net.URL(MainActivity.HOME.substringBefore("/?") + "/api/tts").openConnection() as java.net.HttpURLConnection
                c.requestMethod = "POST"; c.connectTimeout = 3000; c.readTimeout = 4000; c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("x-ultron-key", key)
                c.outputStream.use { it.write(body.toByteArray()) }
                if (c.responseCode != 200) throw IllegalStateException("tts ${c.responseCode}")
                val f = java.io.File(ctx.cacheDir, "ultron-call.mp3")
                c.inputStream.use { inp -> f.outputStream().use { inp.copyTo(it) } }
                main.post {
                    if (settled) return@post
                    settled = true; main.removeCallbacks(fallback)
                    try {
                        MediaPlayer().apply {
                            setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                            setDataSource(f.absolutePath)
                            setOnCompletionListener { it.release(); then() }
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
        val svc = WakeService.instance
        if (svc != null && WakeService.modelReady(ctx)) {
            svc.listenCommand(partial = { }, done = { t -> main.post { decide(ctx, if (t.startsWith("!")) "" else t) } }, grammar = CALL_GRAMMAR, timeoutMs = 6000)
            return
        }
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ||
            !SpeechRecognizer.isRecognitionAvailable(ctx)) { restoreRing(ctx); return }
        stopListening()
        val r = SpeechRecognizer.createSpeechRecognizer(ctx.applicationContext)
        stt = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(b: Bundle?) { decide(ctx, b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.joinToString(" ") ?: "") }
            override fun onError(error: Int) { decide(ctx, "") }
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(b: Bundle?) {}
            override fun onEvent(t: Int, p: Bundle?) {}
        })
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3))
    }

    private fun decide(ctx: Context, said: String) {
        stopListening()
        val call = ringing ?: run { restoreRing(ctx); return }
        Log.i(TAG, "heard: $said")
        when {
            ANSWER.containsMatchIn(said) -> { restoreRing(ctx); restoreVolume(ctx); press(ctx, call.answer, answer = true); WakeService.instance?.pauseWake(60 * 60 * 1000L) }
            DECLINE.containsMatchIn(said) -> { restoreRing(ctx); restoreVolume(ctx); press(ctx, call.decline, answer = false); WakeService.instance?.resumeWake() }
            SCREEN.containsMatchIn(said) -> {
                restoreRing(ctx)
                say(ctx, "Tap Screen call, sir. Google will ask who is calling and why.") {}
            }
            tries++ < 1 -> say(ctx, "Answer or decline, sir?") { listen(ctx) }
            else -> { restoreRing(ctx); restoreVolume(ctx) } // let it ring normally
        }
    }

    @Suppress("MissingPermission", "DEPRECATION")
    private fun press(ctx: Context, pi: PendingIntent?, answer: Boolean) {
        try {
            if (pi != null) { pi.send(); return }
        } catch (e: Exception) { Log.w(TAG, "notification action failed", e) }
        try { // fallback needs the "Phone calls" permission
            val tm = ctx.getSystemService(TelecomManager::class.java)
            if (ctx.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED) {
                if (answer) tm.acceptRingingCall() else tm.endCall()
            }
        } catch (e: Exception) { Log.w(TAG, "telecom failed", e) }
    }

    private fun stopListening() { try { stt?.destroy() } catch (_: Exception) { }; stt = null }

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
