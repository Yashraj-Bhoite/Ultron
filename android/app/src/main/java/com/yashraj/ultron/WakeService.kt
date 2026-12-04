package com.yashraj.ultron

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

/**
 * Always-on wake word: a small offline Vosk model listens for "Ultron" (with the screen off or
 * locked) and opens Ultron. Runs as a foreground service with a visible notification, as Android
 * requires for background microphone use. Nothing is recorded or sent anywhere: audio stays on
 * the phone until Ultron is woken, then the normal speech recognizer takes over.
 */
class WakeService : Service(), RecognitionListener {

    companion object {
        private const val TAG = "UltronWake"
        private const val CHANNEL = "ultron_wake"
        private const val ALERT_CHANNEL = "ultron_wake_alert"
        private const val NOTE_ID = 7
        private const val MODEL_NAME = "vosk-model-small-en-in-0.4"
        private const val MODEL_URL = "https://alphacephei.com/vosk/models/$MODEL_NAME.zip"

        // How "Ultron" is usually heard by the small model (it isn't a dictionary word).
        private const val GRAMMAR = "[\"ultra on\", \"ultra\", \"ultron\", \"electron\", \"alter on\", \"all tron\", \"hey ultra\", \"[unk]\"]"
        private val WAKE = Regex("\\b(ultra|ultron|electron|alter on|all tron)\\b")

        @Volatile var instance: WakeService? = null
        @Volatile var state: String = "off"     // off | downloading 42% | loading | listening | paused | error ...

        fun start(ctx: Context) {
            try {
                ctx.startForegroundService(Intent(ctx, WakeService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "start failed", e); state = "error: open Ultron once to start"
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, WakeService::class.java))
        }

        fun modelReady(ctx: Context) = File(File(ctx.filesDir, MODEL_NAME), "am").exists()
    }

    private val main = Handler(Looper.getMainLooper())
    private var model: Model? = null
    private var speech: SpeechService? = null
    private var lastWake = 0L
    // Keeps the CPU running the wake-word listener while the screen is off (hours on the lock screen).
    private val cpu: PowerManager.WakeLock by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ultron:wakeword").apply { setReferenceCounted(false) }
    }
    private val autoResume = Runnable { resumeWake() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        channels()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTE_ID, note("Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTE_ID, note("Starting…"))
            }
        } catch (e: Exception) {
            // Android only allows starting background-mic services while Ultron is open.
            Log.w(TAG, "foreground start refused", e)
            state = "error: open Ultron to start background listening"
            stopSelf(); return
        }
        thread(name = "ultron-wake-init") { prepare() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        main.removeCallbacks(autoResume)
        speech?.stop(); speech?.shutdown(); speech = null
        model?.close(); model = null
        try { if (cpu.isHeld) cpu.release() } catch (_: Exception) { }
        state = "off"; instance = null
        super.onDestroy()
    }

    // ---- model ----------------------------------------------------------------------

    private fun prepare() {
        try {
            val dir = File(filesDir, MODEL_NAME)
            if (!File(dir, "am").exists()) download()
            state = "loading"; update("Loading wake word…")
            model = Model(dir.absolutePath)
            main.post { listen() }
        } catch (e: Exception) {
            Log.e(TAG, "model failed", e)
            state = "error: ${e.message?.take(80)}"
            update("Wake word unavailable — open Ultron to retry")
        }
    }

    private fun download() {
        val zip = File(cacheDir, "$MODEL_NAME.zip")
        val conn = URL(MODEL_URL).openConnection() as HttpURLConnection
        conn.connectTimeout = 20000; conn.readTimeout = 30000
        val total = conn.contentLengthLong.coerceAtLeast(1)
        var got = 0L; var lastPct = -1
        conn.inputStream.use { input ->
            zip.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf); if (n < 0) break
                    out.write(buf, 0, n); got += n
                    val pct = (got * 100 / total).toInt()
                    if (pct != lastPct && pct % 5 == 0) {
                        lastPct = pct; state = "downloading $pct%"; update("Setting up wake word… $pct%")
                    }
                }
            }
        }
        state = "unpacking"; update("Unpacking wake word…")
        val root = filesDir.canonicalPath
        ZipInputStream(zip.inputStream().buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val f = File(filesDir, e.name)
                if (!f.canonicalPath.startsWith(root)) continue // zip-slip guard
                if (e.isDirectory) f.mkdirs() else { f.parentFile?.mkdirs(); f.outputStream().use { z.copyTo(it) } }
            }
        }
        zip.delete()
    }

    // ---- listening ------------------------------------------------------------------

    private fun listen() {
        val m = model ?: return
        if (speech != null) return
        try {
            val rec = Recognizer(m, 16000f, GRAMMAR)
            speech = SpeechService(rec, 16000f).also { it.startListening(this) }
            try { if (!cpu.isHeld) cpu.acquire() } catch (_: Exception) { }
            state = "listening"; update("Say \"Ultron\" anytime")
        } catch (e: Exception) {
            Log.e(TAG, "listen failed", e); state = "error: microphone busy"; update("Microphone busy — will retry")
            main.postDelayed(autoResume, 15000)
        }
    }

    /**
     * Recognise one spoken command offline with the same Vosk model (used on the lock screen, where
     * Google's recognizer often refuses). Partial text goes to [partial]; [done] gets the final text ("" = silence).
     */
    fun listenCommand(partial: (String) -> Unit, done: (String) -> Unit) {
        main.post {
            val m = model ?: run { done("!nomodel"); return@post }
            speech?.stop(); speech?.shutdown(); speech = null
            main.removeCallbacks(autoResume)
            var finished = false
            val finish = { text: String ->
                if (!finished) { finished = true; main.post { speech?.stop(); speech?.shutdown(); speech = null; done(text) } }
            }
            try {
                val rec = Recognizer(m, 16000f)
                state = "command"
                speech = SpeechService(rec, 16000f).also {
                    it.startListening(object : RecognitionListener {
                        private fun text(json: String?, key: String) = try { JSONObject(json ?: "{}").optString(key) } catch (_: Exception) { "" }
                        override fun onPartialResult(h: String?) { val t = text(h, "partial"); if (t.isNotBlank()) partial(t) }
                        override fun onResult(h: String?) { val t = text(h, "text"); if (t.isNotBlank()) finish(t) }
                        override fun onFinalResult(h: String?) { finish(text(h, "text")) }
                        override fun onError(e: Exception?) { finish("") }
                        override fun onTimeout() { finish("") }
                    }, 9000)
                }
            } catch (e: Exception) { Log.w(TAG, "command listen failed", e); finish("") }
            main.postDelayed(autoResume, 90000)
        }
    }

    /** Free the microphone for the normal speech recognizer (or while Ultron speaks). */
    fun pauseWake(maxMs: Long = 90000) {
        main.post {
            speech?.stop(); speech?.shutdown(); speech = null
            if (state == "listening") { state = "paused"; update("Ultron is active") }
            main.removeCallbacks(autoResume)
            main.postDelayed(autoResume, maxMs) // never stay deaf if the app forgets to resume
        }
    }

    fun resumeWake() {
        main.post {
            main.removeCallbacks(autoResume)
            if (model != null && speech == null) listen()
        }
    }

    private fun check(json: String?) {
        val text = try { JSONObject(json ?: "{}").optString("text").ifEmpty { JSONObject(json ?: "{}").optString("partial") } } catch (_: Exception) { "" }
        if (text.isBlank() || !WAKE.containsMatchIn(text)) return
        val now = System.currentTimeMillis()
        if (now - lastWake < 2500) return
        lastWake = now
        woke()
    }

    private fun woke() {
        Log.i(TAG, "wake word")
        pauseWake()
        try {
            val v = getSystemService(Vibrator::class.java)
            v?.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) { }
        val open = Intent(this, MainActivity::class.java)
            .putExtra("wake", true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        var opened = false
        if (Build.VERSION.SDK_INT < 29 || Settings.canDrawOverlays(this)) {
            try { startActivity(open); opened = true } catch (e: Exception) { Log.w(TAG, "open failed", e) }
        }
        if (!opened) {
            // Without "Display over other apps", Android shows Ultron as a full-screen / heads-up alert instead.
            val pi = PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val n = Notification.Builder(this, ALERT_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Ultron")
                .setContentText("Yes sir? Tap to talk")
                .setCategory(Notification.CATEGORY_CALL)
                .setFullScreenIntent(pi, true)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setTimeoutAfter(20000)
                .build()
            getSystemService(NotificationManager::class.java).notify(8, n)
        }
    }

    // Vosk callbacks (background thread)
    override fun onPartialResult(hypothesis: String?) = check(hypothesis)
    override fun onResult(hypothesis: String?) = check(hypothesis)
    override fun onFinalResult(hypothesis: String?) = check(hypothesis)
    override fun onError(exception: Exception?) {
        Log.w(TAG, "vosk error", exception)
        speech = null; state = "error: listening stopped"
        main.postDelayed(autoResume, 5000)
    }
    override fun onTimeout() { speech = null; main.postDelayed(autoResume, 1000) }

    // ---- notifications ----------------------------------------------------------------

    private fun channels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Ultron listening", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shown while Ultron listens for its name"; setShowBadge(false)
        })
        nm.createNotificationChannel(NotificationChannel(ALERT_CHANNEL, "Ultron wake-up", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Opens Ultron when you say its name"
        })
    }

    private fun note(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Ultron")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun update(text: String) {
        try { getSystemService(NotificationManager::class.java).notify(NOTE_ID, note(text)) } catch (_: Exception) { }
    }
}
