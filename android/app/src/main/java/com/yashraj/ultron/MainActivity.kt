package com.yashraj.ultron

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.app.KeyguardManager
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.widget.FrameLayout
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebChromeClient
import android.webkit.PermissionRequest
import android.webkit.WebViewClient
import org.json.JSONObject

/**
 * Ultron's screen is the same web app as the browser version (always up to date), shown full-screen.
 * Native parts: speech recognition (WebViews can't use the browser's), the background wake word,
 * opening links/apps, and phone setup shortcuts — exposed to the page as window.UltronNative.
 */
class MainActivity : Activity() {

    companion object {
        const val HOME = "https://ultron-mobile-seven.vercel.app/?app=android"
        /** The page is told when the kill switch changes (tile or app button). */
        @Volatile var onPower: ((Boolean) -> Unit)? = null
        private val HOST = Uri.parse(HOME).host
    }

    private lateinit var web: WebView
    private var pendingCam: PermissionRequest? = null
    private val main = Handler(Looper.getMainLooper())
    private var stt: SpeechRecognizer? = null
    private var pageReady = false
    private var pendingWake = false
    private val prefs by lazy { getSharedPreferences("ultron", MODE_PRIVATE) }
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        web = WebView(this)
        web.setBackgroundColor(0xFF03050A.toInt())
        // Edge-to-edge (Android 15+): keep Ultron clear of the status bar, gesture bar, notch and keyboard.
        val root = FrameLayout(this)
        root.setBackgroundColor(0xFF03050A.toInt())
        root.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                v.setPadding(i.left, i.top, i.right, i.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        setContentView(root)
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false // Ultron can speak without a tap first
            cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
            userAgentString = "$userAgentString UltronApp/${BuildConfigCompat.version(this@MainActivity)}"
        }
        web.addJavascriptInterface(Bridge(), "UltronNative")
        // Camera vision: the page's viewfinder asks for the camera; grant it once Android permission is given.
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(req: PermissionRequest) {
                main.post {
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in req.resources && PermissionRequest.RESOURCE_VIDEO_CAPTURE !in req.resources) {
                        // Live voice mode: the page streams the mic to Gemini (Ultron already has microphone permission).
                        if (hasMic()) req.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) else { req.deny(); askBasics() }
                        return@post
                    }
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE !in req.resources) { req.deny(); return@post }
                    if (checkSelfPermission(Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        req.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                    } else { pendingCam = req; requestPermissions(arrayOf(Manifest.permission.CAMERA), 7) }
                }
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                if (req.url.host == HOST) return false
                openExternal(req.url.toString()) // Google sign-in, YouTube, WhatsApp, calls…
                return true
            }
        }
        if (saved != null) web.restoreState(saved) else web.loadUrl(HOME)
        askBasics()
        handle(intent)
        val cf = android.content.IntentFilter("com.yashraj.ultron.CALL_STATE")
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(callRx, cf, RECEIVER_NOT_EXPORTED) else registerReceiver(callRx, cf)
        // Built-in Android voice: backup when the cloud voice can't play (offline, lock screen).
        tts = TextToSpeech(this) { st ->
            ttsReady = st == TextToSpeech.SUCCESS
            if (ttsReady) tts?.apply {
                language = java.util.Locale("en", "IN"); setPitch(0.78f)
                setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { js("window.__ultronSpoken && window.__ultronSpoken()") }
                    @Deprecated("old API") override fun onError(id: String?) { js("window.__ultronSpoken && window.__ultronSpoken()") }
                })
            }
        }
    }

    private fun locked() = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); web.saveState(out) }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); handle(intent) }

    override fun onResume() {
        super.onResume()
        // Background-mic services may only be started while Ultron is on screen.
        if (wakeWanted() && hasMic() && WakeService.instance == null) WakeService.start(this)
    }

    private val callRx = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context?, i: Intent?) {
            if (i?.getStringExtra("state") == "ringing") { stt?.cancel(); tts?.stop(); unmuteEarcons() }
            js("window.__ultronCall && window.__ultronCall(${JSONObject.quote(i?.getStringExtra("state") ?: "")})")
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(callRx) } catch (_: Exception) { }
        stt?.destroy(); stt = null; tts?.shutdown(); tts = null; unmuteEarcons(); super.onDestroy()
    }

    // Google's recognizer beeps every time it starts/stops; silence those system sounds while Ultron listens.
    private var earconsMuted = false
    private fun muteEarcons() {
        if (earconsMuted) return
        try {
            val am = getSystemService(android.media.AudioManager::class.java)
            am.adjustStreamVolume(android.media.AudioManager.STREAM_SYSTEM, android.media.AudioManager.ADJUST_MUTE, 0)
            am.adjustStreamVolume(android.media.AudioManager.STREAM_NOTIFICATION, android.media.AudioManager.ADJUST_MUTE, 0)
            earconsMuted = true
        } catch (_: Exception) { }
    }
    private fun unmuteEarcons() {
        if (!earconsMuted) return
        try {
            val am = getSystemService(android.media.AudioManager::class.java)
            am.adjustStreamVolume(android.media.AudioManager.STREAM_SYSTEM, android.media.AudioManager.ADJUST_UNMUTE, 0)
            am.adjustStreamVolume(android.media.AudioManager.STREAM_NOTIFICATION, android.media.AudioManager.ADJUST_UNMUTE, 0)
        } catch (_: Exception) { }
        earconsMuted = false
    }

    @Deprecated("Back keeps Ultron running in the background")
    override fun onBackPressed() { if (web.canGoBack()) web.goBack() else moveTaskToBack(true) }

    private fun handle(i: Intent?) {
        val wake = i?.getBooleanExtra("wake", false) == true ||
            i?.action == Intent.ACTION_ASSIST || i?.action == Intent.ACTION_VOICE_COMMAND
        if (!wake) return
        if (i?.action == Intent.ACTION_ASSIST || i?.action == Intent.ACTION_VOICE_COMMAND) UltronAccess.instance?.snapshot()
        i?.removeExtra("wake")
        if (pageReady) js("window.__ultronWake && window.__ultronWake()") else pendingWake = true
    }

    // ---- permissions & setup ---------------------------------------------------------

    private fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun hasNotify() = Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    private fun wakeWanted() = prefs.getBoolean("wake", true)

    private fun askBasics() {
        val need = mutableListOf<String>()
        if (!hasMic()) need += Manifest.permission.RECORD_AUDIO
        if (!hasNotify()) need += Manifest.permission.POST_NOTIFICATIONS
        if (checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) need += Manifest.permission.ANSWER_PHONE_CALLS
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
    }

    @SuppressLint("BatteryLife")
    private fun askBatteryOnce() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm?.isIgnoringBatteryOptimizations(packageName) == true || prefs.getBoolean("askedBattery", false)) return
        prefs.edit().putBoolean("askedBattery", true).apply()
        try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) } catch (_: Exception) { }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        if (code == 7) { val r = pendingCam; pendingCam = null
            if (r != null) { if (res.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) r.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) else r.deny() } }
        super.onRequestPermissionsResult(code, perms, res)
        if (code == 1 && hasMic()) askBatteryOnce()
        if (wakeWanted() && hasMic()) WakeService.start(this)
        js("window.__ultronStatus && window.__ultronStatus()")
    }

    private fun openSetup(what: String) {
        val pkg = Uri.parse("package:$packageName")
        val intent = when (what) {
            "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg)
            "battery" -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg)
            "assistant" -> Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)
            "fullscreen" -> if (Build.VERSION.SDK_INT >= 34) Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkg) else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
            "permissions" -> { askBasics(); return }
            "access" -> if (Build.VERSION.SDK_INT >= 33) Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
                .putExtra(Intent.EXTRA_COMPONENT_NAME, android.content.ComponentName(this, UltronAccess::class.java).flattenToString())
                else Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "location" -> { requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 4); return }
            "phone" -> { requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE, Manifest.permission.SEND_SMS, Manifest.permission.ANSWER_PHONE_CALLS), 3); return }
            "notify" -> if (Build.VERSION.SDK_INT >= 30) Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, android.content.ComponentName(this, NotifyService::class.java).flattenToString())
                else Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
        }
        try { startActivity(intent) } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg))
        }
    }

    private fun openExternal(url: String) {
        try {
            val i = if (url.startsWith("intent:")) Intent.parseUri(url, Intent.URI_INTENT_SCHEME) else Intent(Intent.ACTION_VIEW, Uri.parse(url))
            PhoneActions.start(this, i)
        } catch (_: Exception) { }
    }

    // ---- speech recognition (Google on-device recognizer) ------------------------------

    /** Every listen gets a number; results from an older (cancelled) listen are dropped, so one sentence = one answer. */
    @Volatile private var turn = 0
    private fun heardJs(t: Int, text: String, final: Boolean, err: String = "") {
        if (t != turn) return
        js("window.__ultronHeard(${JSONObject.quote(text)}, $final${if (err.isNotEmpty()) ", ${JSONObject.quote(err)}" else ""})")
    }

    private fun listenOffline(t: Int = turn) {
        val svc = WakeService.instance
        if (svc == null) { heardJs(t, "", true, "offline-unavailable"); return }
        js("window.__ultronLog && window.__ultronLog('listen: offline (locked)')")
        js("window.__ultronListening && window.__ultronListening(true)")
        svc.listenCommand(
            partial = { x -> heardJs(t, x, false) },
            done = { x -> heardJs(t, if (x.startsWith("!")) "" else x, true, if (x.isBlank() || x.startsWith("!")) "silence" else "") },
        )
    }

    private fun stopAllListening() {
        turn++
        try { stt?.cancel(); stt?.destroy() } catch (_: Exception) { }
        stt = null
        WakeService.instance?.stopCommand()
    }

    private fun listen(lang: String) {
        stopAllListening()
        val t = turn
        WakeService.instance?.pauseWake()
        if (locked() && WakeService.instance != null && WakeService.modelReady(this)) { listenOffline(t); return }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { listenOffline(t); return }
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        stt = r
        muteEarcons()
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) { js("window.__ultronListening && window.__ultronListening(true)") }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rms: Float) { js("window.__ultronLevel && window.__ultronLevel($rms)") }
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) {
                main.postDelayed({ unmuteEarcons() }, 400)
                // 5 client, 9 permissions, 11 server disconnected, 13 language unavailable: Google refused (often when locked)
                if (t != turn) return
                if (error in setOf(5, 9, 11, 12, 13) && WakeService.instance != null) { js("window.__ultronLog && window.__ultronLog('google stt e$error → offline')"); listenOffline(t) }
                else heardJs(t, "", true, "e$error")
            }
            override fun onResults(b: Bundle?) {
                main.postDelayed({ unmuteEarcons() }, 400)
                val text = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                heardJs(t, text, true, if (text.isBlank()) "silence" else "")
                turn++ // one result per listen: anything late from this recognizer is ignored
            }
            override fun onPartialResults(b: Bundle?) {
                val text = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
                heardJs(t, text, false)
            }
            override fun onEvent(t: Int, p: Bundle?) {}
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang.ifBlank { "en-IN" })
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
        r.startListening(i)
    }

    /** Run on the UI thread and wait briefly for the answer (JS bridge calls arrive on a background thread). */
    private fun <T> onMain(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var out: T? = null
        val done = java.util.concurrent.CountDownLatch(1)
        main.post { try { out = block() } catch (_: Exception) { } finally { done.countDown() } }
        done.await(4, java.util.concurrent.TimeUnit.SECONDS)
        return out
    }

    private fun js(code: String) = main.post { if (::web.isInitialized) web.evaluateJavascript(code, null) }

    // ---- window.UltronNative ------------------------------------------------------------

    inner class Bridge {
        @JavascriptInterface fun version(): Int = BuildConfigCompat.code(this@MainActivity)
        @JavascriptInterface fun ready() {
            main.post {
                pageReady = true
                onPower = { off -> js("window.__ultronPower && window.__ultronPower($off)") }
                if (pendingWake) { pendingWake = false; js("window.__ultronWake && window.__ultronWake()") }
            }
        }
        @JavascriptInterface fun listen(lang: String) { main.post { this@MainActivity.listen(lang) } }
        @JavascriptInterface fun stopListen() { main.post { stopAllListening() } }
        // While Ultron talks the wake word pauses; it resumes only when the page says the conversation is over (idle()).
        @JavascriptInterface fun speaking(on: Boolean) {
            val w = WakeService.instance ?: return
            if (on) {
                w.pauseWake()
                if (prefs.getBoolean("bargeIn", true)) {
                    w.onBarge = { js("window.__ultronBarge && window.__ultronBarge()") }
                    w.bargeStart() // say "Ultron" to interrupt
                }
            } else w.bargeStop()
        }
        @JavascriptInterface fun setBargeIn(on: Boolean) { prefs.edit().putBoolean("bargeIn", on).apply() }
        /** The page calls this when a conversation is over: wake word listens again. */
        @JavascriptInterface fun idle() {
            main.post { unmuteEarcons() }
            main.postDelayed({ if (!Agent.running) WakeService.instance?.resumeWake() }, 400)
        }
        @JavascriptInterface fun setWake(on: Boolean) {
            prefs.edit().putBoolean("wake", on).apply()
            main.post { if (on) { if (hasMic()) WakeService.start(this@MainActivity) else askBasics() } else WakeService.stop(this@MainActivity) }
        }
        @JavascriptInterface fun open(url: String) { main.post { openExternal(url) } }
        @JavascriptInterface fun setup(what: String) { main.post { openSetup(what) } }
        /** Recent phone notifications (WhatsApp, Instagram, YouTube…) — only read when you ask Ultron about them. */
        @JavascriptInterface fun notifications(minutes: Int): String = if (NotifyService.enabled(this@MainActivity)) NotifyService.recent(minutes) else "null"
        /** Speak with the phone's own voice (backup). Calls window.__ultronSpoken() when finished. */
        @JavascriptInterface fun speak(text: String): Boolean {
            if (!ttsReady) return false
            main.post { tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ultron") }
            return true
        }
        @JavascriptInterface fun stopSpeak() { main.post { tts?.stop() } }
        @JavascriptInterface fun isLocked(): Boolean = locked()
        /** Wake listening: smart (screen on or charging) | always | off. */
        @JavascriptInterface fun setWakeMode(mode: String) {
            prefs.edit().putString("wakeMode", if (mode in setOf("smart", "screen", "always", "off")) mode else "smart").apply()
            main.post { WakeService.instance?.evaluate() }
        }
        /** Teach the wake word: listen to one "Ultron" and report how the offline model heard it. */
        @JavascriptInterface fun trainWake() {
            val svc = WakeService.instance
            if (svc == null) { js("window.__ultronTrained && window.__ultronTrained('', 'not running')"); return }
            if (!WakeService.modelReady(this@MainActivity)) { js("window.__ultronTrained && window.__ultronTrained('', 'not ready')"); return }
            svc.listenCommand(partial = { }, done = { t ->
                js("window.__ultronTrained && window.__ultronTrained(${JSONObject.quote(if (t.startsWith("!")) "" else t)})")
            }, enroll = true) // each "Ultron" also teaches Ultron your voice
        }
        /** Voice ID: {on, samples, strict, ready, last} */
        @JavascriptInterface fun voiceId(): String = JSONObject()
            .put("on", WakeService.voiceIdOn(this@MainActivity)).put("samples", WakeService.voiceSamples(this@MainActivity))
            .put("strict", prefs.getString("voiceStrict", "normal")).put("ready", WakeService.instance?.spk != null)
            .put("last", WakeService.lastSimilarity).toString()
        @JavascriptInterface fun setVoiceId(on: Boolean, strict: String) {
            prefs.edit().putBoolean("voiceId", on).putString("voiceStrict", if (strict in setOf("relaxed", "normal", "strict")) strict else "normal").apply()
            main.post { WakeService.instance?.let { it.stopLoopPublic(); it.evaluate() } } // restart the loop with the new setting
        }
        @JavascriptInterface fun clearVoice() { WakeService.clearVoice(this@MainActivity); main.post { WakeService.instance?.let { it.stopLoopPublic(); it.evaluate() } } }
        /** Retry the wake engine setup (or start the listener service if it isn't running). */
        @JavascriptInterface fun retryWake() {
            main.post {
                prefs.edit().putBoolean("wake", true).apply()
                val svc = WakeService.instance
                if (svc != null) svc.retrySetup() else if (hasMic()) WakeService.start(this@MainActivity) else askBasics()
            }
        }
        @JavascriptInterface fun wakePhrases(): String = org.json.JSONArray(WakeService.learned(this@MainActivity)).toString()
        /** Returns the wake phrase it learned ("" = rejected because it didn't sound like "Ultron"). */
        @JavascriptInterface fun addWakePhrase(p: String): String {
            val part = WakeService.wakePart(p)
            if (part.isNotBlank()) WakeService.saveLearned(this@MainActivity, WakeService.learned(this@MainActivity) + part)
            return part
        }
        @JavascriptInterface fun clearWakePhrases() { WakeService.saveLearned(this@MainActivity, emptyList()) }
        /** Record a short clip for "what's this song?"; result arrives as window.__ultronClip(base64Wav or ""). */
        @JavascriptInterface fun recordClip(seconds: Int) {
            val done: (ByteArray?) -> Unit = { bytes ->
                val b64 = if (bytes == null) "" else android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                js("window.__ultronClip && window.__ultronClip(${JSONObject.quote(b64)})")
            }
            val svc = WakeService.instance
            when {
                svc != null -> svc.recordClip(seconds, done)
                hasMic() -> Thread { done(ClipRecorder.captureWav(seconds)) }.start()
                else -> done(null)
            }
        }
        /** Keep the screen on while a conversation is active (so it doesn't lock mid-answer). */
        @JavascriptInterface fun keepOn(on: Boolean) {
            main.post {
                if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    // Conversation over on a locked phone: go back to the lock screen.
                    if (getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true && !PhoneActions.unlocking) moveTaskToBack(true)
                }
            }
        }
        /** Installed apps (names only) — lets Ultron know what "open X" can mean. */
        @JavascriptInterface fun apps(): String = onMain { PhoneActions.appsJson(this@MainActivity) } ?: "[]"
        @JavascriptInterface fun openApp(name: String): String = onMain { PhoneActions.openApp(this@MainActivity, name) } ?: ""
        /** Calls, texts, alarms, timers, navigation, torch, volume, music, camera, settings (see PhoneActions). */
        @JavascriptInterface fun replyNotification(app: String, to: String, text: String): String = NotifyService.reply(this@MainActivity, app, to, text)
        @JavascriptInterface fun action(json: String): String = onMain { PhoneActions.run(this@MainActivity, json) } ?: "!Phone busy, try again."
        /** The app password + voice choices, so call announcements can use Ultron's voice even when the app is closed. */
        @JavascriptInterface fun setAuth(key: String) { prefs.edit().putString("auth", key).apply() }
        @JavascriptInterface fun setVoice(voice: String, depth: Int, rate: Int, title: String) {
            prefs.edit().putString("tVoice", voice).putInt("depth", depth).putInt("tRate", rate).putString("title", title.take(20).ifBlank { "Sir" }).apply()
        }
        @JavascriptInterface fun setCalls(on: Boolean) { prefs.edit().putBoolean("calls", on).apply() }
        /** Current position as JSON {lat, lon, acc, age} (fresh fix up to 5 s, else the last known), or "" if off/denied. */
        @JavascriptInterface fun location(): String {
            val ok = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (!ok) { main.post { requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 4) }; return "!permission" }
            val lm = getSystemService(android.location.LocationManager::class.java) ?: return "!off"
            if (Build.VERSION.SDK_INT >= 28 && !lm.isLocationEnabled) return "!off"
            @Suppress("MissingPermission")
            fun last(): android.location.Location? = lm.getProviders(true).mapNotNull { p -> try { lm.getLastKnownLocation(p) } catch (_: Exception) { null } }
                .maxByOrNull { it.time }
            var loc = last()
            val stale = loc == null || System.currentTimeMillis() - loc.time > 2 * 60_000
            if (stale && Build.VERSION.SDK_INT >= 30) {
                val latch = java.util.concurrent.CountDownLatch(1)
                val provider = if (lm.isProviderEnabled(android.location.LocationManager.FUSED_PROVIDER)) android.location.LocationManager.FUSED_PROVIDER
                    else if (lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)) android.location.LocationManager.GPS_PROVIDER
                    else android.location.LocationManager.NETWORK_PROVIDER
                try {
                    @Suppress("MissingPermission")
                    lm.getCurrentLocation(provider, null, mainExecutor) { l -> if (l != null) loc = l; latch.countDown() }
                    latch.await(4, java.util.concurrent.TimeUnit.SECONDS)
                } catch (_: Exception) { }
            }
            val l = loc ?: return "!nofix"
            return JSONObject().put("lat", l.latitude).put("lon", l.longitude).put("acc", l.accuracy.toInt())
                .put("age", ((System.currentTimeMillis() - l.time) / 1000).toInt()).toString()
        }
        /** The screen as it was when you said "Ultron": {app, text, image(base64 jpeg), age} or {error}. */
        @JavascriptInterface fun screen(): String {
            if (!UltronAccess.enabled()) return JSONObject().put("error", "off").toString()
            val s = UltronAccess.shot ?: return JSONObject().put("error", "none").toString()
            if (s.optBoolean("private")) return JSONObject().put("error", "private").toString()
            val out = JSONObject(s.toString()); out.put("age", ((System.currentTimeMillis() - s.optLong("at")) / 1000).toInt()); out.remove("at")
            return out.toString()
        }
        /** Hand a multi-step task to the app-control agent (it speaks and asks by itself, over other apps). */
        @JavascriptInterface fun agent(goal: String): String {
            if (!UltronAccess.enabled()) return "!off"
            main.post {
                val km = getSystemService(KeyguardManager::class.java)
                if (km?.isKeyguardLocked == true) {
                    // Apps can't be used behind the lock screen: fingerprint/face first, then the agent starts.
                    PhoneActions.unlocking = true
                    km.requestDismissKeyguard(this@MainActivity, object : KeyguardManager.KeyguardDismissCallback() {
                        override fun onDismissSucceeded() { PhoneActions.unlocking = false; Agent.start(applicationContext, goal.take(400)) }
                        override fun onDismissCancelled() { PhoneActions.unlocking = false }
                        override fun onDismissError() { PhoneActions.unlocking = false }
                    })
                } else Agent.start(applicationContext, goal.take(400))
            }
            return "ok"
        }
        @JavascriptInterface fun agentStop() { Agent.cancel() }
        /** Kill switch: true = Ultron completely off (no listening, speaking, calls, screen, app control). */
        @JavascriptInterface fun kill(off: Boolean) { main.post { Power.set(applicationContext, off) } }
        /** "Accessibility helper is on" popup with a Turn off button, shown when Ultron is opened. */
        @JavascriptInterface fun helperPopup() { main.post { if (UltronAccess.enabled()) PayGuard.show(this@MainActivity, null) } }
        @JavascriptInterface fun killed(): Boolean = Power.off(this@MainActivity)
        /** Live voice mode owns the mic while on: the wake listener steps aside. */
        @JavascriptInterface fun liveMode(on: Boolean) {
            main.post {
                if (on) { WakeService.instance?.pauseWake(20 * 60_000); window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                else { unmuteEarcons(); main.postDelayed({ if (!Agent.running) WakeService.instance?.resumeWake() }, 500) }
            }
        }
        @JavascriptInterface fun setAutoDraft(on: Boolean) { prefs.edit().putBoolean("autoDraft", on).apply() }
        @JavascriptInterface fun setGrammar(on: Boolean) { prefs.edit().putBoolean("grammar", on).apply() }
        /** The Accessibility switch itself (even if Android hasn't started the helper yet). */
        private fun accessSwitchOn(): Boolean {
            val list = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return list.split(':').any { it.equals("$packageName/${UltronAccess::class.java.name}", true) || it.equals("$packageName/.UltronAccess", true) }
        }
        @JavascriptInterface fun status(): String {
            val pm = getSystemService(PowerManager::class.java)
            return JSONObject()
                .put("version", BuildConfigCompat.code(this@MainActivity))
                .put("mic", hasMic())
                .put("notifications", hasNotify())
                .put("access", UltronAccess.enabled())
                .put("accessOn", accessSwitchOn())
                .put("accessOffByUltron", prefs.getBoolean("accessOffByUltron", false))
                .put("location", checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)
                .put("overlay", Build.VERSION.SDK_INT < 29 || Settings.canDrawOverlays(this@MainActivity))
                .put("battery", pm?.isIgnoringBatteryOptimizations(packageName) == true)
                .put("wakeWanted", wakeWanted())
                .put("wake", WakeService.state)
                .put("model", WakeService.modelReady(this@MainActivity))
                .put("notify", NotifyService.enabled(this@MainActivity))
                .put("heard", WakeService.heard)
                .put("callLog", CallAssistant.eventsText())
                .put("wakeMode", WakeService.mode(this@MainActivity))
                .put("phrases", org.json.JSONArray(WakeService.learned(this@MainActivity)))
                .put("calls", prefs.getBoolean("calls", true))
                .put("phone", checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED &&
                    checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED &&
                    checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED)
                .toString()
        }
    }
}

/** Version info without generating BuildConfig. */
object BuildConfigCompat {
    @Suppress("DEPRECATION")
    fun code(a: Activity): Int = try {
        val p = a.packageManager.getPackageInfo(a.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) p.longVersionCode.toInt() else p.versionCode
    } catch (_: Exception) { 0 }

    fun version(a: Activity): Int = code(a)
}
