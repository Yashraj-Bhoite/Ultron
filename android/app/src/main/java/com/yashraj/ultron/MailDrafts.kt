package com.yashraj.ultron

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * When Gmail shows a new-mail notification, asks Ultron's server to prepare reply drafts in every connected account,
 * then says so in a notification. Drafts only: he opens Gmail, checks them and sends them himself.
 */
object MailDrafts {
    private const val CHANNEL = "drafts"
    private const val NOTE = 31
    private const val GMAIL = "com.google.android.gm"
    private const val GAP_MS = 5 * 60_000L // several mails in a row become one check
    private val main = Handler(Looper.getMainLooper())
    private var last = 0L
    private var waiting = false

    fun onMail(ctx: Context, pkg: String) {
        val p = ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE)
        if (pkg != GMAIL || waiting || !p.getBoolean("autoDraft", false) || p.getString("auth", "").isNullOrBlank() || Power.off(ctx)) return
        waiting = true
        val app = ctx.applicationContext
        main.postDelayed({ waiting = false; last = System.currentTimeMillis(); Thread { check(app) }.start() },
            maxOf(20_000L, last + GAP_MS - System.currentTimeMillis()))
    }

    private fun check(ctx: Context) {
        try {
            val p = ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE)
            val c = java.net.URL(MainActivity.HOME.substringBefore("/?") + "/api/mail").openConnection() as java.net.HttpURLConnection
            c.requestMethod = "POST"; c.connectTimeout = 10_000; c.readTimeout = 65_000; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("x-ultron-key", p.getString("auth", "") ?: "")
            c.outputStream.use { it.write("{\"op\":\"check\"}".toByteArray()) }
            if (c.responseCode != 200) return
            val drafts = org.json.JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optJSONArray("drafts") ?: return
            if (drafts.length() == 0) return
            val lines = (0 until drafts.length()).map { i -> drafts.getJSONObject(i).let { "${it.optString("from")}: ${it.optString("gist")}" } }
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Reply drafts", NotificationManager.IMPORTANCE_DEFAULT))
            val note = Notification.Builder(ctx, CHANNEL).setSmallIcon(R.drawable.ic_tile)
                .setContentTitle(if (lines.size == 1) "Reply draft ready" else "${lines.size} reply drafts ready")
                .setContentText(lines[0]).setStyle(Notification.BigTextStyle().bigText(lines.joinToString("\n") + "\nIn Gmail \u203a Drafts. Check before you send."))
                .setAutoCancel(true)
            ctx.packageManager.getLaunchIntentForPackage(GMAIL)?.let {
                val open = PendingIntent.getActivity(ctx, NOTE, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                note.setContentIntent(open).addAction(Notification.Action.Builder(null, "Open Gmail", open).build())
            }
            nm.notify(NOTE, note.build())
        } catch (e: Exception) { Log.w("MailDrafts", "check failed", e) }
    }
}
