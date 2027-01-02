package com.yashraj.ultron

import android.Manifest
import android.app.Activity
import android.app.SearchManager
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.SmsManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Things Ultron can do on the phone itself: open any installed app, call or text a contact by
 * name, alarms, timers, navigation, flashlight, volume, music, camera and settings pages.
 * Returns a short result; a result starting with "!" is shown to the user as a notice.
 */
object PhoneActions {

    private val ALIASES = mapOf(
        "insta" to "instagram", "ig" to "instagram", "yt" to "youtube", "you tube" to "youtube",
        "gpay" to "google pay", "g pay" to "google pay", "phone pay" to "phonepe", "paytm" to "paytm",
        "fb" to "facebook", "messages" to "messages", "sms" to "messages", "dialer" to "phone",
        "browser" to "chrome", "mail" to "gmail", "email" to "gmail", "files" to "files", "gallery" to "photos",
        "play store" to "play store", "playstore" to "play store", "clock" to "clock", "calculator" to "calculator",
        "settings" to "settings", "music" to "youtube music", "maps" to "maps", "map" to "maps", "telegram" to "telegram",
    )

    private fun norm(s: String) = s.lowercase().replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()

    fun apps(a: Activity): List<Pair<String, String>> {
        val pm = a.packageManager
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(i, 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .filter { it.second != a.packageName }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
    }

    fun appsJson(a: Activity): String = JSONArray(apps(a).map { it.first }).toString()

    /** Opens the best match for a spoken app name; returns its label, or "" if none. */
    fun openApp(a: Activity, spoken: String): String {
        val q0 = norm(spoken).removePrefix("the ").removeSuffix(" app")
        val q = ALIASES[q0] ?: q0
        if (q.isBlank()) return ""
        val list = apps(a).map { Triple(norm(it.first), it.first, it.second) }
        val hit = list.firstOrNull { it.first == q }
            ?: list.firstOrNull { it.first.startsWith(q) }
            ?: list.firstOrNull { it.first.split(" ").any { w -> w == q } }
            ?: list.firstOrNull { it.first.contains(q) }
            ?: list.firstOrNull { it.first.length >= 4 && q.contains(it.first) }
            ?: return ""
        val launch = a.packageManager.getLaunchIntentForPackage(hit.third) ?: return ""
        start(a, launch)
        return hit.second
    }

    // ---- contacts ------------------------------------------------------------------------

    private fun has(a: Activity, p: String) = a.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private class Who(val name: String, val number: String, val reply: String = "")

    /** Who he means. reply is set when Ultron must speak first: "!" = a problem, "?" = a question for him. */
    private fun who(a: Activity, spoken: String): Who {
        if (spoken.count { it.isDigit() } >= 7) return Who(spoken, Contacts.dialable(spoken))
        if (!has(a, Manifest.permission.READ_CONTACTS)) return Who(spoken, "", needContacts(a, spoken))
        val f = Contacts.match(spoken, Contacts.book(a))
        return when {
            f.people.isEmpty() -> Who(spoken, "", "!I couldn't find $spoken in your contacts.")
            !f.sure -> Who(spoken, "", "?I don't see $spoken in your contacts. Did you mean ${Contacts.spokenList(f.people)}?")
            f.people.size > 1 -> Who(spoken, "", "?I found ${f.people.size} people: ${Contacts.spokenList(f.people)}. Which one?")
            else -> Who(f.people[0].name, Contacts.dialable(f.people[0].number))
        }
    }

    private fun needContacts(a: Activity, who: String): String {
        a.requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 21)
        return "!Allow Contacts so I can find $who, then ask again."
    }

    // ---- actions -------------------------------------------------------------------------

    fun run(a: Activity, json: String): String = try {
        val x = JSONObject(json)
        when (x.optString("type")) {
            "call" -> call(a, x.optString("name").ifBlank { x.optString("number") }, x.optBoolean("speaker"))
            "whatsapp" -> whatsapp(a, x.optString("name").ifBlank { x.optString("number") }, x.optString("text"))
            "sms" -> sms(a, x.optString("name").ifBlank { x.optString("number") }, x.optString("text"))
            "alarm" -> alarm(a, x.optInt("hour", -1), x.optInt("minute", 0), x.optString("label"))
            "timer" -> timer(a, x.optInt("seconds", 0), x.optString("label"))
            "navigate" -> navigate(a, x.optString("place"), x.optString("mode"))
            "torch" -> torch(a, x.optBoolean("on", true))
            "volume" -> volume(a, x.optInt("percent", 50))
            "play" -> play(a, x.optString("query"), x.optString("app"))
            // The secure camera opens over the lock screen without unlocking (like the camera shortcut).
            "camera" -> if (isLocked(a)) { a.startActivity(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Camera open." }
                        else view(a, Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA), "Camera")
            "settings" -> settings(a, x.optString("page"))
            "songsearch" -> songSearch(a)
            else -> "!I can't do that on the phone yet."
        }
    } catch (e: Exception) { "!That didn't work: ${e.message?.take(80)}" }

    private fun view(a: Activity, i: Intent, what: String): String {
        start(a, i); return if (isLocked(a)) "Opening $what — unlock with your fingerprint or face." else "Opened $what."
    }

    fun isLocked(a: Activity) = a.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true
    /** True while the lock screen is asking for fingerprint/face so an app can open (don't go back to the lock screen then). */
    @Volatile var unlocking = false

    /** Open an app/page. On a locked phone: show the fingerprint/face prompt right on the lock screen, then open it. */
    fun start(a: Activity, i: Intent) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!isLocked(a) || android.os.Build.VERSION.SDK_INT < 26) { a.startActivity(i); return }
        unlocking = true
        a.getSystemService(android.app.KeyguardManager::class.java).requestDismissKeyguard(a, object : android.app.KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() { unlocking = false; try { a.startActivity(i) } catch (_: Exception) { } }
            override fun onDismissCancelled() { unlocking = false }
            override fun onDismissError() { unlocking = false }
        })
    }

    private fun call(a: Activity, spoken: String, speaker: Boolean): String {
        val w = who(a, spoken); if (w.reply.isNotEmpty()) return w.reply
        val uri = Uri.fromParts("tel", w.number, null)
        if (!has(a, Manifest.permission.CALL_PHONE)) {
            a.requestPermissions(arrayOf(Manifest.permission.CALL_PHONE), 22)
            a.startActivity(Intent(Intent.ACTION_DIAL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "!Allow Phone calls so I can dial for you. For now ${w.name} is ready in the dialer."
        }
        // Dials straight away, also from the lock screen.
        @Suppress("MissingPermission")
        a.getSystemService(TelecomManager::class.java).placeCall(uri, Bundle().apply { putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, speaker) })
        return "Calling ${w.name}."
    }

    private fun whatsapp(a: Activity, spoken: String, text: String): String {
        val w = who(a, spoken); if (w.reply.isNotEmpty()) return w.reply
        start(a, Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/${w.number.removePrefix("+")}?text=${Uri.encode(text)}")))
        return "WhatsApp chat with ${w.name} is open with your message."
    }

    private fun sms(a: Activity, spoken: String, text: String): String {
        val w = who(a, spoken); if (w.reply.isNotEmpty()) return w.reply
        if (sendSms(a, w.number, text)) return "Message sent to ${w.name}."
        a.requestPermissions(arrayOf(Manifest.permission.SEND_SMS), 23)
        a.startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${w.number}")).putExtra("sms_body", text).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return "Message is ready in your SMS app; press send."
    }

    /** False when Android hasn't given Ultron permission to send texts. */
    @Suppress("DEPRECATION")
    fun sendSms(ctx: android.content.Context, number: String, text: String): Boolean {
        if (ctx.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) return false
        val sm = if (android.os.Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java) else SmsManager.getDefault()
        sm.sendMultipartTextMessage(number, null, sm.divideMessage(text), null, null)
        return true
    }

    private fun alarm(a: Activity, hour: Int, minute: Int, label: String): String {
        if (hour !in 0..23) return "!What time should the alarm be?"
        a.startActivity(Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour).putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
            .putExtra(AlarmClock.EXTRA_MESSAGE, label.ifBlank { "Ultron" }).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return "Alarm set for %02d:%02d.".format(hour, minute)
    }

    private fun timer(a: Activity, seconds: Int, label: String): String {
        if (seconds <= 0) return "!How long should the timer be?"
        a.startActivity(Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_MESSAGE, label.ifBlank { "Ultron timer" }).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return "Timer started."
    }

    private fun navigate(a: Activity, place: String, mode: String): String {
        val m = when (mode.lowercase()) { "walk", "walking", "w" -> "w"; "bike", "bicycle", "b" -> "b"; "two wheeler", "bike2", "l", "scooter" -> "l"; else -> "d" }
        val i = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=${Uri.encode(place)}&mode=$m")).setPackage("com.google.android.apps.maps")
        return try { view(a, i, "Maps"); "Starting navigation to $place." }
        catch (_: Exception) { view(a, Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(place)}")), "Maps") }
    }

    private fun torch(a: Activity, on: Boolean): String {
        val cm = a.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
            ?: return "!This phone has no flashlight."
        cm.setTorchMode(id, on)
        return if (on) "Flashlight on." else "Flashlight off."
    }

    private fun volume(a: Activity, percent: Int): String {
        val am = a.getSystemService(AudioManager::class.java)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, (max * percent.coerceIn(0, 100) / 100f).toInt(), AudioManager.FLAG_SHOW_UI)
        return "Volume set to ${percent.coerceIn(0, 100)} percent."
    }

    private fun play(a: Activity, query: String, app: String): String {
        val i = when {
            app.contains("spotify", true) -> Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:${Uri.encode(query)}"))
            app.contains("youtube music", true) || app.contains("yt music", true) ->
                Intent(Intent.ACTION_VIEW, Uri.parse("https://music.youtube.com/search?q=${Uri.encode(query)}"))
            app.contains("youtube", true) -> Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}"))
            else -> Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).putExtra(SearchManager.QUERY, query).putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
        }
        return try { view(a, i, "music"); "Playing $query." }
        catch (_: Exception) { view(a, Intent(Intent.ACTION_VIEW, Uri.parse("https://music.youtube.com/search?q=${Uri.encode(query)}")), "YouTube Music") }
    }

    /** Google's own "What's this song?" (also works by humming). */
    private fun songSearch(a: Activity): String = try {
        view(a, Intent("com.google.android.googlequicksearchbox.MUSIC_SEARCH"), "Google song search")
    } catch (_: Exception) {
        view(a, Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=what%27s+this+song")), "Google")
    }

    private fun settings(a: Activity, page: String): String {
        val action = when (page.lowercase()) {
            "wifi", "wi-fi", "internet" -> if (android.os.Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_WIFI_SETTINGS
            "mobile data", "data" -> Settings.ACTION_DATA_USAGE_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display", "brightness" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound", "volume", "ringtone" -> Settings.ACTION_SOUND_SETTINGS
            "battery", "battery saver" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "location", "gps" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "airplane", "flight mode" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
            "hotspot", "network" -> Settings.ACTION_WIRELESS_SETTINGS
            "dnd", "do not disturb" -> "android.settings.ZEN_MODE_SETTINGS"
            "apps" -> Settings.ACTION_APPLICATION_SETTINGS
            "storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            "nfc" -> Settings.ACTION_NFC_SETTINGS
            "date", "time" -> Settings.ACTION_DATE_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return view(a, Intent(action), "${page.ifBlank { "" }} settings".trim())
    }
}
