package com.yashraj.ultron

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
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
                setPitch(0.78f); setSpeechRate(1.0f)
                voices?.firstOrNull { it.locale.country == "IN" && it.name.contains("male", true) && !it.isNetworkConnectionRequired }?.let { voice = it }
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
        stopListening(); restoreRing(ctx)
        WakeService.instance?.resumeWake()
    }

    private fun announce(ctx: Context, name: String) {
        init(ctx)
        WakeService.instance?.pauseWake(45000)
        muteRing(ctx)
        tries = 0
        val spoken = name.replace(Regex("[+\\d]{6,}")) { m -> m.value.toCharArray().joinToString(" ") }
        say(ctx, "Sir, $spoken is calling. Answer or decline?") { listen(ctx) }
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
            ANSWER.containsMatchIn(said) -> { restoreRing(ctx); press(ctx, call.answer, answer = true) }
            DECLINE.containsMatchIn(said) -> { restoreRing(ctx); press(ctx, call.decline, answer = false) }
            SCREEN.containsMatchIn(said) -> {
                restoreRing(ctx)
                say(ctx, "Tap Screen call, sir. Google will ask who is calling and why.") {}
            }
            tries++ < 1 -> say(ctx, "Answer or decline, sir?") { listen(ctx) }
            else -> restoreRing(ctx) // let it ring normally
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
