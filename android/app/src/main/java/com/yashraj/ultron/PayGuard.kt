package com.yashraj.ultron

import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast

/**
 * Payment apps may refuse to work while any accessibility helper is enabled. When one comes to the front and
 * Ultron's helper is on, this asks whether to switch the helper off. It only looks at the app's package name,
 * never at its screen, and it never hides the helper: it is either really on or really off.
 */
object PayGuard {
    private val PAYMENT = Regex(
        "nbu\\.paisa|phonepe|paytm|npci|bhim|dreamplug|mobikwik|freecharge|payzapp|walletnfcrel|spay|" +
        "(^|[._])(upi|sbi|yono|hdfc|icici|axis|kotak)|bank",
        RegexOption.IGNORE_CASE)
    private const val QUIET_MS = 10 * 60_000L
    private const val CHANNEL = "helper"
    private const val NOTE = 21
    private val asked = HashMap<String, Long>() // package -> when we last asked

    fun isPayment(pkg: String) = PAYMENT.containsMatchIn(pkg)

    /** Called by the helper when another app comes to the front. Asks at most once per app every 10 minutes. */
    fun onAppOpened(ctx: Context, pkg: String) {
        if (!isPayment(pkg)) return
        val now = SystemClock.elapsedRealtime()
        asked[pkg]?.let { if (now - it < QUIET_MS) return }
        asked[pkg] = now
        val name = try { ctx.packageManager.run { getApplicationLabel(getApplicationInfo(pkg, 0)).toString() } } catch (_: Exception) { "This payment app" }
        show(ctx, name)
    }

    /** name = the payment app that was opened, or null when Ultron itself was opened. */
    fun show(ctx: Context, name: String?) {
        try {
            ctx.startActivity(Intent(ctx, PayGuardActivity::class.java).putExtra("name", name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        } catch (e: Exception) { android.util.Log.w("PayGuard", "popup failed", e) }
    }

    fun settingsIntent(ctx: Context): Intent = (if (Build.VERSION.SDK_INT >= 33)
        Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
            .putExtra(Intent.EXTRA_COMPONENT_NAME, ComponentName(ctx, UltronAccess::class.java).flattenToString())
        else Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Android won't let Ultron switch the helper back on, so leave a tap-to-open reminder for after paying. */
    fun remind(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Screen and typing helper", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(ctx, 21, settingsIntent(ctx), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        try {
            nm.notify(NOTE, Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_tile)
                .setContentTitle("Ultron's screen helper is off")
                .setContentText("Finished paying? Tap to switch it back on.")
                .setContentIntent(open).setAutoCancel(true).build())
        } catch (_: Exception) { /* notifications not allowed */ }
    }

    fun clearReminder(ctx: Context) = ctx.getSystemService(NotificationManager::class.java).cancel(NOTE)
}

/** The popup itself: a normal Android dialog, not an overlay (payment apps may object to overlays too). */
class PayGuardActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (!UltronAccess.enabled()) { finish(); return }
        val name = intent.getStringExtra("name")
        val why = if (name == null) "Payment apps such as GPay may block payments while Ultron's screen and typing helper is on.\n\nTurn it off now? "
            else "$name may block payments while Ultron's screen and typing helper is on.\n\nTurn it off now? If $name still shows a warning, close it and open it again. "
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Accessibility helper is on")
            .setMessage(why + "You can switch the helper back on after paying.")
            .setPositiveButton("Turn off") { _, _ ->
                UltronAccess.switchOff()
                PayGuard.remind(applicationContext)
                Toast.makeText(applicationContext, "Ultron's helper is off", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Keep on", null)
            .setOnDismissListener { finish() }
            .show()
    }
}
