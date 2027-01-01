package dev.applewatchandroid.companion.apple_watch_companion

import android.content.Context
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMethodCodec

/** Receives compact battery readings from Flutter and refreshes all home widgets. */
internal class WatchBatteryWidgetAdapter(
    context: Context,
    engine: FlutterEngine,
) {
    private val appContext = context.applicationContext
    private val messenger = engine.dartExecutor.binaryMessenger
    private val channel = MethodChannel(
        messenger,
        CHANNEL,
        StandardMethodCodec.INSTANCE,
        messenger.makeBackgroundTaskQueue(),
    )

    init {
        channel.setMethodCallHandler { call, result ->
            when (call.method) {
                "update" -> {
                    val parsed = try {
                        WatchBatterySnapshotCodec.fromChannelUpdate(call.arguments)
                    } catch (_: IllegalArgumentException) {
                        result.error("INVALID", "Invalid battery widget snapshot", null)
                        return@setMethodCallHandler
                    }
                    if (!parsed.snapshot.hasReading) {
                        // Empty reading is a no-op (never wipes the last snapshot).
                        result.success(true)
                        return@setMethodCallHandler
                    }
                    val outcome = WatchBatteryWidgetStore.update(
                        context = appContext,
                        incoming = parsed.snapshot,
                        allowOlder = parsed.allowOlder,
                        nowMs = System.currentTimeMillis(),
                    )
                    if (outcome.changed) {
                        WatchBatteryWidgetProvider.updateAll(appContext)
                    }
                    result.success(true)
                }
                "clear" -> {
                    WatchBatteryWidgetStore.clear(appContext)
                    WatchBatteryWidgetProvider.updateAll(appContext)
                    result.success(true)
                }
                else -> result.notImplemented()
            }
        }
    }

    fun close() {
        channel.setMethodCallHandler(null)
    }

    companion object {
        const val CHANNEL = "dev.applewatchandroid.companion/battery_widget"
    }
}