package dev.applewatchandroid.companion.apple_watch_companion

import android.content.Context

/** Thread-safe app-private persistence for the single latest battery reading. */
internal object WatchBatteryWidgetStore {
    private const val PREFS_NAME = "aw_watch_battery_widget"
    private const val KEY_SNAPSHOT = "snapshot_v1"

    data class UpdateResult(
        val changed: Boolean,
    )

    @Synchronized
    fun read(context: Context): WatchBatterySnapshot? {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SNAPSHOT, null)
        return WatchBatterySnapshotCodec.fromJson(raw)
    }

    @Synchronized
    fun update(
        context: Context,
        incoming: WatchBatterySnapshot,
        allowOlder: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): UpdateResult {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = WatchBatterySnapshotCodec.fromJson(prefs.getString(KEY_SNAPSHOT, null))
        val stored = WatchBatteryWidgetPolicy.resolve(
            existing = existing,
            incoming = incoming,
            allowOlder = allowOlder,
            nowMs = nowMs,
        ) ?: return UpdateResult(changed = false)
        val encoded = WatchBatterySnapshotCodec.toJson(stored)
        val committed = prefs.edit().putString(KEY_SNAPSHOT, encoded).commit()
        return UpdateResult(changed = committed)
    }

    @Synchronized
    fun clear(context: Context): Boolean {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_SNAPSHOT)) return false
        return prefs.edit().remove(KEY_SNAPSHOT).commit()
    }
}