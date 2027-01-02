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
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import org.vosk.Model
import org.vosk.SpeakerModel
import org.vosk.Recognizer
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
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
class WakeService : Service() {

    companion object {
        private const val TAG = "UltronWake"
        private const val CHANNEL = "ultron_wake"
        private const val ALERT_CHANNEL = "ultron_wake_alert"
        private const val NOTE_ID = 7
        private const val MODEL_NAME = "vosk-model-small-en-in-0.4"
        private const val READY = ".ready"
        private const val REST_AFTER_MS = 10 * 60_000L // smart mode: rest this long after the screen goes off
        private val MODEL_URLS = listOf(
            "https://ultron-mobile-seven.vercel.app/models/$MODEL_NAME.zip", // Ultron's own site (fast)
            "https://alphacephei.com/vosk/models/$MODEL_NAME.zip",            // original source
        )

        // How "Ultron" is usually heard by the small model (it isn't a dictionary word).
        private val DEFAULT_PHRASES = listOf("ultra on", "ultra", "alter on", "all tron", "ultra one", "hey ultra")

        private fun lev(a: String, b: String): Int {
            val d = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                var prev = d[0]; d[0] = i
                for (j in 1..b.length) { val t = d[j]; d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1); prev = t }
            }
            return d[b.length]
        }
        private val TARGETS = listOf("ultron", "ultraon", "ultran", "altron", "ultrone")
        /** True only for what sounds like "Ultron" (ultra on, alter on, all tron...). Rejects ordinary words like "drawn". */
        fun soundsLikeUltron(text: String): Boolean {
            val w = text.lowercase().replace(Regex("[^a-z ]"), " ").split(Regex("\\s+")).filter { it.isNotBlank() && it != "hey" && it != "ok" && it != "hi" }
            if (w.isEmpty()) return false
            for (n in 1..minOf(2, w.size)) {
                val s = w.take(n).joinToString("")
                if (s.length in 4..9 && TARGETS.any { lev(s, it) <= 2 } && s[0] in "auoe") return true
            }
            return false
        }
        /** The part of a training line that is the wake word ("ultron call my mom" -> "ultra on" as heard). */
        fun wakePart(text: String): String {
            val w = text.lowercase().replace(Regex("[^a-z ]"), " ").split(Regex("\\s+")).filter { it.isNotBlank() }
            for (n in minOf(3, w.size) downTo 1) { val p = w.take(n).joinToString(" "); if (soundsLikeUltron(p)) return p.removePrefix("hey ").trim() }
            return ""
        }

        /** Phrases the user taught by saying "Ultron" (how the offline model hears *their* voice). */
        fun learned(ctx: Context): List<String> = try {
            val a = org.json.JSONArray(ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE).getString("wakePhrases", "[]"))
            (0 until a.length()).map { a.getString(it) }.filter { soundsLikeUltron(it) } // old bad entries ("drawn") are dropped
        } catch (_: Exception) { emptyList() }

        fun saveLearned(ctx: Context, list: List<String>) {
            ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE).edit()
                .putString("wakePhrases", org.json.JSONArray(list.distinct().takeLast(8)).toString()).apply()
        }

        /** smart = screen on, charging, or up to 10 minutes after the screen went off; screen; always; off */
        fun mode(ctx: Context): String = ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE).getString("wakeMode", "smart") ?: "smart"
        // Ways the offline model writes "Ultron" (it isn't a dictionary word).
        private val WAKE = Regex("\\b(ultra ?on|ultron|ultra|altron|alter ?on|all ?tron|electron|ultan|ulton|alton|ultra one|old ron|ultron's)\\b")
        @Volatile var heard: String = "" // last phrases the wake listener heard (diagnostics)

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

        fun modelReady(ctx: Context) = File(File(ctx.filesDir, MODEL_NAME), READY).exists()

        // ---- Voice ID: Ultron wakes only for the owner's voice ----
        private const val SPK_NAME = "vosk-model-spk-0.4"
        fun voiceIdOn(ctx: Context) = ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE).getBoolean("voiceId", true)
        fun voiceprint(ctx: Context): DoubleArray? = try {
            val a = org.json.JSONArray(ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE).getString("voiceprint", "[]"))
            if (a.length() < 32) null else DoubleArray(a.length()) { a.getDouble(it) }
        } catch (_: Exception) { null }
        fun voiceSamples(ctx: Context) = ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE).getInt("voiceSamples", 0)
        /** Add one spoken sample of the owner's voice to the running average voiceprint. */
        fun addVoiceSample(ctx: Context, v: DoubleArray) {
            val p = ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE)
            val n = p.getInt("voiceSamples", 0); val old = voiceprint(ctx)
            val unit = norm(v)
            val avg = if (old == null || old.size != unit.size) unit else DoubleArray(unit.size) { (old[it] * n + unit[it]) / (n + 1) }
            p.edit().putString("voiceprint", org.json.JSONArray(avg.toList()).toString()).putInt("voiceSamples", n + 1).apply()
        }
        fun clearVoice(ctx: Context) { ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE).edit().remove("voiceprint").putInt("voiceSamples", 0).apply() }
        private fun norm(v: DoubleArray): DoubleArray { val l = Math.sqrt(v.sumOf { it * it }).takeIf { it > 0 } ?: 1.0; return DoubleArray(v.size) { v[it] / l } }
        fun similarity(a: DoubleArray, b: DoubleArray): Double {
            if (a.size != b.size) return 0.0
            val x = norm(a); val y = norm(b); var s = 0.0; for (i in x.indices) s += x[i] * y[i]; return s
        }
        fun spkVector(json: String?): DoubleArray? = try {
            val o = JSONObject(json ?: "{}"); val a = o.optJSONArray("spk")
            if (a == null || a.length() < 32 || o.optInt("spk_frames", 100) < 25) null else DoubleArray(a.length()) { a.getDouble(it) }
        } catch (_: Exception) { null }
        @Volatile var lastSimilarity: Double = -1.0 // diagnostics
        fun spkReady(ctx: Context) = File(File(ctx.filesDir, SPK_NAME), READY).exists()
    }

    private val main = Handler(Looper.getMainLooper())
    private var model: Model? = null
    @Volatile var spk: SpeakerModel? = null
    private var speech: SpeechService? = null       // offline command recognizer (lock screen)
    @Volatile private var running = false             // gated wake-word loop
    private var loop: Thread? = null
    private var lastWake = 0L
    // Keeps the CPU running the wake-word listener while the screen is off (hours on the lock screen).
    private val cpu: PowerManager.WakeLock by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ultron:wakeword").apply { setReferenceCounted(false) }
    }
    private val autoResume = Runnable { resumeWake() }
    @Volatile private var conversation = false // the app is talking with the user: don't take the mic
    private var phrases: Set<String> = emptySet()
    private val screenRx = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            main.post {
                if (i?.action == Intent.ACTION_SCREEN_ON) micFails = 0
                watchScreen(); evaluate()
            }
        }
    }
    // Listening keeps the processor awake, so hours of it with the screen off is what drains the battery.
    private var screenOffAt = 0L // 0 = screen is on
    @Volatile private var micFails = 0
    private val restLater = Runnable { evaluate() }
    private fun watchScreen() {
        if (getSystemService(PowerManager::class.java)?.isInteractive == true) { screenOffAt = 0L; main.removeCallbacks(restLater) }
        else if (screenOffAt == 0L) { screenOffAt = SystemClock.elapsedRealtime(); main.removeCallbacks(restLater); main.postDelayed(restLater, REST_AFTER_MS + 1000) }
    }

    /** Why the listener should rest right now (null = fine to listen). Charging always allows it. */
    private fun restReason(): String? {
        val pm = getSystemService(PowerManager::class.java)
        val bm = getSystemService(android.os.BatteryManager::class.java)
        val charging = bm?.isCharging == true
        val interactive = pm?.isInteractive == true
        if (Build.VERSION.SDK_INT >= 29 && (pm?.currentThermalStatus ?: 0) >= PowerManager.THERMAL_STATUS_MODERATE)
            return "Cooling down — phone is warm, wake word paused for a bit"
        val m = mode(this)
        if (m == "off") return "Wake word off" // also while charging
        if (charging) return null
        val level = bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
        if (level in 1..14 && !interactive) return "Saving battery (below 15%) — open Ultron or plug in"
        if (pm?.isPowerSaveMode == true && !interactive) return "Battery Saver is on — wake word works while the screen is on"
        return when (m) {
            "always" -> null
            "screen" -> if (interactive) null else "Resting — screen off (Screen-on mode)"
            // smart: listens in the background too, but rests once the phone has been left alone or the battery is getting low
            else -> when {
                interactive -> null
                level in 1..24 -> "Saving battery (below 25%) — wake word works while the screen is on"
                screenOffAt > 0 && SystemClock.elapsedRealtime() - screenOffAt >= REST_AFTER_MS -> "Resting to save battery — turn the screen on to use \"Ultron\""
                else -> null
            }
        }
    }
    private fun allowed(): Boolean = restReason() == null
    private val thermal by lazy {
        if (Build.VERSION.SDK_INT >= 29) PowerManager.OnThermalStatusChangedListener { main.post { evaluate() } } else null
    }

    /** Start or rest the listener for the current screen / charging state (smart mode = no heat in your pocket). */
    fun evaluate() {
        if (model == null || conversation) return
        if (allowed()) { if (!running && speech == null) listen() }
        else if (running) {
            stopLoop()
            state = "resting"; update(restReason() ?: "Resting")
        }
    }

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
        val f = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(Intent.ACTION_BATTERY_LOW); addAction(Intent.ACTION_BATTERY_OKAY)
        }
        if (Build.VERSION.SDK_INT >= 29) thermal?.let { try { getSystemService(PowerManager::class.java).addThermalStatusListener(it) } catch (_: Exception) { } }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenRx, f, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(screenRx, f)
        watchScreen()
        thread(name = "ultron-wake-init") { prepare() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        main.removeCallbacks(autoResume); main.removeCallbacks(restLater)
        try { unregisterReceiver(screenRx) } catch (_: Exception) { }
        if (Build.VERSION.SDK_INT >= 29) thermal?.let { try { getSystemService(PowerManager::class.java).removeThermalStatusListener(it) } catch (_: Exception) { } }
        stopLoop()
        speech?.stop(); speech?.shutdown(); speech = null
        model?.close(); model = null
        try { if (cpu.isHeld) cpu.release() } catch (_: Exception) { }
        state = "off"; instance = null
        super.onDestroy()
    }

    // ---- model ----------------------------------------------------------------------

    private fun prepare() {
        val dir = File(filesDir, MODEL_NAME)
        for (attempt in 1..2) {
            try {
                if (!File(dir, READY).exists()) { dir.deleteRecursively(); download() }
                state = "loading"; update("Loading wake word…")
                model = Model(dir.absolutePath)
                loadSpeaker()
                state = "ready"
                main.post { evaluate() }
                return
            } catch (e: Exception) {
                Log.e(TAG, "model attempt $attempt failed", e)
                dir.deleteRecursively() // half-finished or damaged: start clean next time
                state = "error: ${e.message?.take(70) ?: e.javaClass.simpleName}"
            }
        }
        update("Wake word setup failed — open Ultron › Listening › Retry")
    }

    /** The small offline speaker model (voice ID). Failure is fine: Ultron then simply doesn't check voices. */
    private fun loadSpeaker() {
        try {
            val dir = File(filesDir, SPK_NAME)
            if (!File(dir, READY).exists()) { dir.deleteRecursively(); download(SPK_NAME) }
            spk = SpeakerModel(dir.absolutePath)
        } catch (e: Exception) { Log.w(TAG, "speaker model unavailable", e); File(filesDir, SPK_NAME).deleteRecursively() }
    }

    /** Download an offline model: Ultron's own site first (fast CDN), the original server as backup. */
    private fun download(name: String = MODEL_NAME) {
        val zip = File(cacheDir, "$name.zip")
        var lastErr: Exception? = null
        for (url in listOf("https://ultron-mobile-seven.vercel.app/models/$name.zip", "https://alphacephei.com/vosk/models/$name.zip")) {
            try {
                fetch(url, zip)
                unzip(zip)
                File(File(filesDir, name), READY).writeText(url)
                zip.delete()
                return
            } catch (e: Exception) { Log.w(TAG, "download from $url failed", e); lastErr = e; zip.delete() }
        }
        throw lastErr ?: IllegalStateException("download failed")
    }

    private fun fetch(url: String, zip: File) {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20000; conn.readTimeout = 30000
        if (conn.responseCode != 200) throw IllegalStateException("HTTP ${conn.responseCode}")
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
        if (got < 10_000_000) throw IllegalStateException("download incomplete ($got bytes)")
    }

    private fun unzip(zip: File) {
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
        if (!File(File(filesDir, MODEL_NAME), "am").exists()) throw IllegalStateException("model files missing after unpack")
    }

    /** Called from the app's Retry button. */
    fun retrySetup() {
        if (model != null) { main.post { evaluate() }; return }
        thread(name = "ultron-wake-retry") { prepare() }
    }

    // ---- listening ------------------------------------------------------------------

    /**
     * Low-heat wake word: the microphone is read in 100 ms chunks and the recognizer only runs while
     * someone is actually speaking (plus a short pre-roll), so a quiet room costs almost no CPU.
     */
    // ---- barge-in: while Ultron speaks, "Ultron" interrupts it ----
    @Volatile private var barge = false
    /** Set by the app: called when the owner says "Ultron" while Ultron is talking. */
    @Volatile var onBarge: (() -> Unit)? = null

    fun bargeStart() {
        main.post {
            if (model == null || barge) return@post
            stopLoop(); speech?.stop(); speech?.shutdown(); speech = null
            barge = true
            listen(true)
        }
    }
    fun bargeStop() {
        main.post { if (barge) { barge = false; stopLoop() } }
    }

    private fun listen(interrupt: Boolean = false) {
        val m = model ?: return
        if (running || speech != null) return
        if (!interrupt && (conversation || !allowed())) return
        running = true
        val list = (learned(this) + DEFAULT_PHRASES).map { it.lowercase().trim() }.filter { it.isNotBlank() }.distinct()
        phrases = list.toSet()
        val grammar = org.json.JSONArray(list + "[unk]").toString()
        try { if (!cpu.isHeld) cpu.acquire() } catch (_: Exception) { }
        if (!interrupt) { state = "listening"; update("Say \"Ultron\" anytime") }
        loop = thread(name = "ultron-wake") {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val rate = 16000; val chunk = 1600
            var rec: Recognizer? = null
            var ar: AudioRecord? = null
            try {
                rec = Recognizer(m, rate.toFloat(), grammar) // small phrase list: light on the processor
                val sm = spk
                if (sm != null && voiceIdOn(this) && voiceprint(this) != null) rec.setSpeakerModel(sm)
                val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                @Suppress("MissingPermission")
                // While Ultron talks, use the call-style mic with echo cancelling so its own voice is filtered out.
                ar = AudioRecord(if (interrupt) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, chunk * 2 * 4))
                if (ar.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("microphone busy")
                if (interrupt) try { android.media.audiofx.AcousticEchoCanceler.create(ar.audioSessionId)?.enabled = true } catch (_: Exception) { }
                ar.startRecording()
                val buf = ShortArray(chunk)
                val pre = ArrayDeque<ShortArray>()
                var noise = 80.0
                var hot = 0
                while (running) {
                    val n = ar.read(buf, 0, chunk)
                    if (n <= 0) { if (n < 0) throw IllegalStateException("microphone stopped ($n)"); continue }
                    micFails = 0
                    var sum = 0.0
                    for (i in 0 until n) { val v = buf[i].toDouble(); sum += v * v }
                    val rms = Math.sqrt(sum / n)
                    noise = (if (rms < noise) noise * 0.85 + rms * 0.15 else noise * 0.997 + rms * 0.003).coerceIn(20.0, 1500.0) // slow noise floor
                    if (rms > (if (interrupt) maxOf(noise * 2.4, 110.0) else maxOf(noise * 1.8, 55.0))) { // adaptive: ignores steady background noise, still hears you across the room
                        if (hot == 0) { for (p in pre) rec.acceptWaveForm(p, p.size); pre.clear() }
                        hot = 12 // keep listening 1.2 s after the last loud sound
                    }
                    if (hot > 0) {
                        hot--
                        val full = rec.acceptWaveForm(buf, n)
                        val r = if (full) rec.result else rec.partialResult
                        if (matches(r)) {
                            // Heard "Ultron": finish this bit of audio to get the speaker's voiceprint, then decide.
                            val fin = if (full) r else rec.finalResult
                            rec.reset(); hot = 0
                            fire(fin)
                        } else if (hot == 0) { val f = rec.finalResult; if (matches(f)) fire(f); rec.reset() }
                    } else {
                        pre.addLast(buf.copyOf(n)); if (pre.size > 5) pre.removeFirst()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "wake loop stopped", e)
                if (running && !interrupt) { state = "error: microphone busy"; update("Microphone busy — will retry"); main.postDelayed(autoResume, 8000L shl minOf(micFails++, 4)) } // 8 s, 16 s ... about 2 min
            } finally {
                running = false
                try { ar?.stop() } catch (_: Exception) { }
                ar?.release(); rec?.close()
                try { if (cpu.isHeld) cpu.release() } catch (_: Exception) { } // let the processor sleep
            }
        }
    }

    fun stopLoopPublic() = stopLoop()
    private fun stopLoop() {
        running = false
        try { loop?.join(600) } catch (_: Exception) { }
        loop = null
    }

    /**
     * Recognise one spoken command offline with the same Vosk model (used on the lock screen, where
     * Google's recognizer often refuses). Partial text goes to [partial]; [done] gets the final text ("" = silence).
     */
    fun listenCommand(partial: (String) -> Unit, done: (String) -> Unit, grammar: String? = null, timeoutMs: Int = 9000,
                      match: ((String, Boolean) -> Boolean)? = null, enroll: Boolean = false) {
        main.post {
            val m = model ?: run { done("!nomodel"); return@post }
            conversation = true
            stopLoop()
            speech?.stop(); speech?.shutdown(); speech = null
            main.removeCallbacks(autoResume)
            var finished = false
            val token = ++cmdToken
            val finish = { text: String ->
                if (!finished) { finished = true; main.post { if (token == cmdToken) { speech?.stop(); speech?.shutdown(); speech = null; done(text) } } }
            }
            try {
                val rec = if (grammar != null) Recognizer(m, 16000f, grammar) else Recognizer(m, 16000f)
                val sm = spk
                if (enroll && sm != null) rec.setSpeakerModel(sm)
                val learn = { json: String? ->
                    // Only learn the voice from lines that really were "Ultron…", so other people talking nearby aren't learned.
                    if (enroll && soundsLikeUltron(try { JSONObject(json ?: "{}").optString("text") } catch (_: Exception) { "" }))
                        spkVector(json)?.let { addVoiceSample(this, it) }
                }
                state = "command"
                speech = SpeechService(rec, 16000f).also {
                    it.startListening(object : RecognitionListener {
                        private fun text(json: String?, key: String) = try { JSONObject(json ?: "{}").optString(key) } catch (_: Exception) { "" }
                        // With [match]: keep listening through noise and other words until something matches (or time runs out).
                        override fun onPartialResult(h: String?) {
                            val t = text(h, "partial"); if (t.isBlank()) return
                            partial(t); if (match?.invoke(t, false) == true) finish(t)
                        }
                        override fun onResult(h: String?) {
                            val t = text(h, "text"); if (t.isBlank()) return
                            learn(h)
                            if (match == null || match(t, true)) finish(t)
                        }
                        override fun onFinalResult(h: String?) { val t = text(h, "text"); if (t.isNotBlank()) learn(h); finish(if (match == null || match(t, true)) t else "") }
                        override fun onError(e: Exception?) { finish("") }
                        override fun onTimeout() { finish("") }
                    }, timeoutMs)
                }
            } catch (e: Exception) { Log.w(TAG, "command listen failed", e); finish("") }
            main.postDelayed(autoResume, 90000)
        }
    }

    /** Record [seconds] of audio (16 kHz mono WAV) for song recognition; the wake word pauses meanwhile. */
    fun recordClip(seconds: Int, done: (ByteArray?) -> Unit) {
        main.post {
            conversation = true
            stopLoop()
            speech?.stop(); speech?.shutdown(); speech = null
            main.removeCallbacks(autoResume)
            main.postDelayed(autoResume, 90000)
            thread(name = "ultron-clip") { done(ClipRecorder.captureWav(seconds)) }
        }
    }

    /** Free the microphone for the normal speech recognizer (or while Ultron speaks). */
    /** Cancel an offline command listen without delivering anything. */
    fun stopCommand() {
        main.post { cmdToken++; speech?.stop(); speech?.shutdown(); speech = null }
    }
    @Volatile private var cmdToken = 0

    fun pauseWake(maxMs: Long = 90000) {
        conversation = true
        main.post {
            stopLoop()
            speech?.stop(); speech?.shutdown(); speech = null
            if (state == "listening") { state = "paused"; update("Ultron is active") }
            main.removeCallbacks(autoResume)
            main.postDelayed(autoResume, maxMs) // never stay deaf if the app forgets to resume
        }
    }

    fun resumeWake() {
        main.post {
            main.removeCallbacks(autoResume)
            conversation = false
            evaluate()
        }
    }

    private fun matches(json: String?): Boolean {
        val obj = try { JSONObject(json ?: "{}") } catch (_: Exception) { JSONObject() }
        val text = obj.optString("text").ifEmpty { obj.optString("partial") }
        if (obj.optString("text").isNotBlank()) heard = (obj.optString("text") + " | " + heard).take(160)
        val t = text.lowercase().trim()
        if (t.isBlank() || t == "[unk]") return false
        return t in phrases || phrases.any { p -> p.length >= 5 && t.contains(p) } || WAKE.containsMatchIn(t)
    }

    /** "Ultron" was heard: with voice ID on, only the owner's voice wakes Ultron. */
    private fun fire(json: String?) {
        val now = System.currentTimeMillis()
        if (now - lastWake < 4000) return // "Ultron... hey Ultron" = one wake
        val print = if (voiceIdOn(this)) voiceprint(this) else null
        val v = spkVector(json)
        if (print != null && v != null) {
            val sim = similarity(print, v); lastSimilarity = sim
            val need = when (getSharedPreferences("ultron", Context.MODE_PRIVATE).getString("voiceStrict", "normal")) { "relaxed" -> 0.30; "strict" -> 0.52; else -> 0.42 }
            heard = ("voice ${"%.2f".format(sim)}${if (sim < need) " ✗ not you" else " ✓"} | " + heard).take(160)
            if (sim < need) return // someone else said "Ultron"
        }
        if (barge) {
            if (print != null && v == null) return // too short to check the voice: don't let Ultron interrupt itself
            // Interrupting: without a trained voice, only a clear "Ultron" counts (not single look-alike words).
            if (print == null && !Regex("ultra on|hey ultra|ultron|alter on|all tron").containsMatchIn(heard.substringBefore("|").lowercase()) &&
                !Regex("ultra on|hey ultra|ultron|alter on|all tron").containsMatchIn(json?.lowercase() ?: "")) return
            lastWake = now
            heard = ("interrupt ✓ | " + heard).take(160)
            main.post { onBarge?.invoke() }
            return
        }
        lastWake = now
        woke()
    }

    private fun woke() {
        Log.i(TAG, "wake word")
        pauseWake()
        UltronAccess.instance?.snapshot() // see the app you were in, before Ultron covers it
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

/** Short microphone clip as a 16 kHz mono WAV (used for song recognition). */
object ClipRecorder {
    private const val TAG = "UltronClip"

    fun captureWav(seconds: Int): ByteArray? {
        val rate = 16000
        val total = rate * seconds.coerceIn(3, 15)
        val pcm = ShortArray(total)
        var ar: AudioRecord? = null
        return try {
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            @Suppress("MissingPermission")
            ar = AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 32000))
            ar.startRecording()
            var got = 0
            while (got < total) { val n = ar.read(pcm, got, minOf(1600, total - got)); if (n <= 0) break; got += n }
            wav(pcm, got, rate)
        } catch (e: Exception) { Log.w(TAG, "clip failed", e); null }
        finally { try { ar?.stop() } catch (_: Exception) { }; ar?.release() }
    }

    private fun wav(pcm: ShortArray, n: Int, rate: Int): ByteArray {
        val data = n * 2
        val b = java.nio.ByteBuffer.allocate(44 + data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1.toShort()).putShort(1.toShort()).putInt(rate).putInt(rate * 2).putShort(2.toShort()).putShort(16.toShort())
        b.put("data".toByteArray()).putInt(data)
        for (i in 0 until n) b.putShort(pcm[i])
        return b.array()
    }
}
