package com.yashraj.ultron

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lets Ultron answer "any new WhatsApp messages?" / "what's new on Instagram?".
 * Keeps the last day of notifications in memory only (never written to disk). The list is
 * handed to Ultron only when you ask about messages or updates.
 */
class NotifyService : NotificationListenerService() {

    data class Item(val key: String, val pkg: String, val app: String, val title: String, val text: String, val time: Long)

    companion object {
        private const val MAX = 400
        private const val DAY = 24 * 60 * 60 * 1000L
        private val items = ArrayDeque<Item>()
        private val labels = HashMap<String, String>()

        fun enabled(ctx: Context): Boolean {
            val flat = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
            val me = ComponentName(ctx, NotifyService::class.java).flattenToString()
            return flat.split(":").any { it.equals(me, ignoreCase = true) }
        }

        @Synchronized fun recent(minutes: Int): String {
            val since = System.currentTimeMillis() - minutes.coerceIn(5, 1440) * 60_000L
            val out = JSONArray()
            for (i in items.reversed()) {
                if (i.time < since) break
                out.put(JSONObject().put("app", i.app).put("title", i.title).put("text", i.text).put("time", i.time))
                if (out.length() >= 120) break
            }
            return out.toString()
        }

        @Synchronized private fun add(item: Item) {
            // Same conversation updated again: keep only the newest version.
            items.removeAll { it.key == item.key && it.text == item.text }
            items.addLast(item)
            val cutoff = System.currentTimeMillis() - DAY
            while (items.isNotEmpty() && (items.size > MAX || items.first().time < cutoff)) items.removeFirst()
        }
    }

    override fun onListenerConnected() {
        CallAssistant.init(this)
        try { activeNotifications?.forEach { onNotificationPosted(it) } } catch (_: Exception) { }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val n = sbn.notification ?: return
        if (sbn.packageName == packageName) return
        if (CallAssistant.onPosted(this, sbn.packageName, sbn.key, n)) return // incoming call: announce + voice answer
        if (sbn.isOngoing || n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (n.category in setOf(Notification.CATEGORY_PROGRESS, Notification.CATEGORY_SERVICE, Notification.CATEGORY_TRANSPORT, Notification.CATEGORY_SYSTEM)) return
        val x: Bundle = n.extras ?: return
        val title = (x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: x.getCharSequence(Notification.EXTRA_TITLE))?.toString().orEmpty()
        val text = messages(x) ?: (x.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: x.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        add(Item(sbn.key, sbn.packageName, label(sbn.packageName), title.take(120), text.take(600), sbn.postTime))
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        CallAssistant.onRemoved(this, sbn.key)
    }

    /** WhatsApp / Messages style: "Rahul: running late | Mom: call me" */
    private fun messages(x: Bundle): String? {
        val arr = x.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return null
        val lines = arr.takeLast(6).mapNotNull { p ->
            val b = p as? Bundle ?: return@mapNotNull null
            val t = b.getCharSequence("text")?.toString() ?: return@mapNotNull null
            val who = b.getCharSequence("sender")?.toString()
            if (who.isNullOrBlank()) t else "$who: $t"
        }
        return lines.joinToString(" | ").ifBlank { null }
    }

    private fun label(pkg: String): String = labels.getOrPut(pkg) {
        try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg }
    }
}
