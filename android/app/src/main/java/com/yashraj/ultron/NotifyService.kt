package com.yashraj.ultron

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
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
        /** Reply buttons (WhatsApp/Telegram/Messages "Reply") per conversation, newest last. Memory only. */
        private val replies = LinkedHashMap<String, Triple<String, String, Notification.Action>>() // key -> (app, title, action)

        private fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N} ]"), "").trim()

        /** Send a reply through the chat app's own notification reply box (no app opening, works locked). */
        @Synchronized fun reply(ctx: Context, app: String, to: String, text: String): String {
            if (!enabled(ctx)) return "!Turn on notification access for Ultron first (Settings, Advanced)."
            val want = norm(to); val wantApp = norm(app)
            if (want.isBlank() || text.isBlank()) return "!Who should I reply to?"
            val cands = replies.entries.reversed().filter { (_, v) -> wantApp.isBlank() || norm(v.first).contains(wantApp) || wantApp.contains(norm(v.first)) }
            val hit = cands.firstOrNull { norm(it.value.second) == want }
                ?: cands.firstOrNull { norm(it.value.second).contains(want) || want.contains(norm(it.value.second)) }
                ?: cands.firstOrNull { norm(it.value.second).split(" ").any { w -> w.length > 2 && want.split(" ").contains(w) } }
                ?: return "!I don't see a recent message from $to that I can reply to. I can only reply to chats that are still in your notifications."
            val act = hit.value.third
            val inputs = act.remoteInputs ?: return "!That chat can't be replied to from the notification."
            val data = Intent(); val b = Bundle()
            for (ri in inputs) b.putCharSequence(ri.resultKey, text)
            RemoteInput.addResultsToIntent(inputs, data, b)
            return try { act.actionIntent.send(ctx, 0, data); "Sent to ${hit.value.second} on ${hit.value.first}." }
            catch (e: Exception) { "!The reply didn't go through. Open the chat and try again." }
        }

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
        if (CallAssistant.onPosted(this, sbn.packageName, sbn.key, n, sbn.postTime)) return // incoming call: announce + voice answer
        if (sbn.isOngoing || n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (n.category in setOf(Notification.CATEGORY_PROGRESS, Notification.CATEGORY_SERVICE, Notification.CATEGORY_TRANSPORT, Notification.CATEGORY_SYSTEM)) return
        val x: Bundle = n.extras ?: return
        val title = (x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: x.getCharSequence(Notification.EXTRA_TITLE))?.toString().orEmpty()
        val text = messages(x) ?: (x.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: x.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        add(Item(sbn.key, sbn.packageName, label(sbn.packageName), title.take(120), text.take(600), sbn.postTime))
        if (System.currentTimeMillis() - sbn.postTime < 60_000) MailDrafts.onMail(this, sbn.packageName)
        n.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }?.let { act ->
            synchronized(Companion) {
                replies.remove(sbn.key); replies[sbn.key] = Triple(label(sbn.packageName), title.take(120), act)
                while (replies.size > 60) replies.remove(replies.keys.first())
            }
        }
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
