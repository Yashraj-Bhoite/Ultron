package com.yashraj.ultron

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * The kill switch: one tap and Ultron stops everything — no listening, no speaking, no call announcements,
 * no screen reading, no app control — until it's switched on again (app button or Quick Settings tile).
 * It also switches the accessibility helper off in Android itself, because payment apps may refuse to work
 * while one is enabled. Android only lets the owner switch it back on, by hand.
 */
object Power {
    fun off(ctx: Context) = ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE).getBoolean("killed", false)

    fun set(ctx: Context, killed: Boolean) {
        val p = ctx.getSharedPreferences("ultron", Context.MODE_PRIVATE)
        p.edit().putBoolean("killed", killed).apply()
        if (killed) {
            Agent.cancel()
            CallAssistant.silence(ctx)
            WakeService.stop(ctx)
            UltronAccess.switchOff()
        } else if (p.getBoolean("wake", true) &&
            ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            WakeService.start(ctx)
        }
        MainActivity.onPower?.invoke(killed)
        try { TileService.requestListeningState(ctx, ComponentName(ctx, UltronTile::class.java)) } catch (_: Exception) { }
    }
}

/** Quick Settings tile "Ultron": works from the notification shade, even on the lock screen. */
class UltronTile : TileService() {
    override fun onStartListening() { refresh() }
    override fun onClick() {
        Power.set(this, !Power.off(this))
        refresh()
    }
    private fun refresh() {
        val t = qsTile ?: return
        val off = Power.off(this)
        t.state = if (off) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        t.label = "Ultron"
        if (android.os.Build.VERSION.SDK_INT >= 29) t.subtitle = if (off) "Off" else "On"
        t.updateTile()
    }
}
