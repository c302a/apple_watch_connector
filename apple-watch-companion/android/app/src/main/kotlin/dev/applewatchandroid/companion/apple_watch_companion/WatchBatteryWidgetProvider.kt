package dev.applewatchandroid.companion.apple_watch_companion

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Single-threaded serializer for all battery widget store reads, bitmap renders, and AppWidget updates. */
internal object WatchBatteryWidgetExecutor {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "aw-battery-widget").apply { isDaemon = true }
    }

    fun execute(task: Runnable) {
        executor.execute(task)
    }
}

/** Android home-screen widget for the connected Apple Watch battery level. */
open class WatchBatteryWidgetProvider : AppWidgetProvider() {
    /** Component whose registered widget IDs this instance is responsible for. */
    protected open fun providerComponent(context: Context): ComponentName =
        ComponentName(context, WatchBatteryWidgetProvider::class.java)

    override fun onReceive(context: Context, intent: Intent) {
        if (BuildConfig.NATIVE_FACE_PROFILE_ISOLATED) return
        when (intent.action) {
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_DATE_CHANGED,
            Intent.ACTION_LOCALE_CHANGED,
            -> {
                val appContext = context.applicationContext
                runAsync { finishOnce ->
                    try {
                        renderRegisteredLocked(appContext)
                    } finally {
                        finishOnce()
                    }
                }
                return
            }
        }
        try {
            super.onReceive(context, intent)
        } catch (_: RuntimeException) {
            // Ignore malformed external broadcast extras.
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        if (BuildConfig.NATIVE_FACE_PROFILE_ISOLATED) return
        val appContext = context.applicationContext
        val requestedIds = appWidgetIds.copyOf()
        runAsync { finishOnce ->
            val manager = AppWidgetManager.getInstance(appContext)
            val registered = manager.getAppWidgetIds(providerComponent(appContext))
            val validIds = filterRegisteredIds(requestedIds, registered)
            if (validIds.isEmpty()) {
                finishOnce()
                return@runAsync
            }

            // Always render cached data for valid widgets immediately (even when
            // Bridge refresh is cooldown-skipped or coalesced).
            renderWidgetsLocked(appContext, manager, validIds)

            ActivityRingsBridgeRefresher.refresh(appContext) { result ->
                try {
                    WatchBatteryWidgetExecutor.execute {
                        try {
                            WidgetBridgeRefreshSink.apply(appContext, result)
                        } finally {
                            finishOnce()
                        }
                    }
                } catch (_: Throwable) {
                    finishOnce()
                }
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        if (BuildConfig.NATIVE_FACE_PROFILE_ISOLATED) return
        val appContext = context.applicationContext
        runAsync { finishOnce ->
            try {
                val manager = AppWidgetManager.getInstance(appContext)
                val registered = manager.getAppWidgetIds(providerComponent(appContext))
                if (appWidgetId in registered) {
                    renderWidgetsLocked(appContext, manager, intArrayOf(appWidgetId))
                }
            } finally {
                finishOnce()
            }
        }
    }

    override fun onDisabled(context: Context) {
        if (BuildConfig.NATIVE_FACE_PROFILE_ISOLATED) return
        val appContext = context.applicationContext
        runAsync { finishOnce ->
            try {
                if (allRegisteredIds(appContext).isEmpty()) {
                    WatchBatteryWidgetStore.clear(appContext)
                }
            } finally {
                finishOnce()
            }
        }
    }

    private fun runAsync(task: (finishOnce: () -> Unit) -> Unit) {
        val pending: PendingResult? = goAsync()
        val finished = AtomicBoolean(false)
        val finishOnce = {
            if (finished.compareAndSet(false, true)) {
                try {
                    pending?.finish()
                } catch (_: RuntimeException) {
                }
            }
        }
        try {
            WatchBatteryWidgetExecutor.execute {
                try {
                    task(finishOnce)
                } catch (_: Throwable) {
                    finishOnce()
                }
            }
        } catch (_: Throwable) {
            finishOnce()
        }
    }

    companion object {
        private const val LAUNCH_REQUEST_CODE = 1002

        fun updateAll(context: Context) {
            if (BuildConfig.NATIVE_FACE_PROFILE_ISOLATED) return
            val appContext = context.applicationContext
            try {
                WatchBatteryWidgetExecutor.execute {
                    renderRegisteredLocked(appContext)
                }
            } catch (_: Throwable) {
            }
        }

        private fun componentName(context: Context): ComponentName =
            ComponentName(context, WatchBatteryWidgetProvider::class.java)

        /**
         * Registered widget IDs across both battery widget picker entries (the
         * 4×2 and the 2×2 receiver), so one render pass and one disabled check
         * cover every instance.
         */
        private fun allRegisteredIds(context: Context): IntArray {
            val manager = AppWidgetManager.getInstance(context)
            val ids = LinkedHashSet<Int>()
            ids.addAll(
                manager.getAppWidgetIds(
                    ComponentName(context, WatchBatteryWidgetProvider::class.java),
                ).toList(),
            )
            ids.addAll(
                manager.getAppWidgetIds(
                    ComponentName(context, WatchBatteryCompactWidgetProvider::class.java),
                ).toList(),
            )
            return ids.toIntArray()
        }

        private fun renderRegisteredLocked(appContext: Context) {
            val ids = allRegisteredIds(appContext)
            if (ids.isEmpty()) return
            renderWidgetsLocked(
                appContext,
                AppWidgetManager.getInstance(appContext),
                ids,
            )
        }

        private fun renderWidgetsLocked(
            appContext: Context,
            manager: AppWidgetManager,
            widgetIds: IntArray,
        ) {
            if (widgetIds.isEmpty()) return
            val snapshot = WatchBatteryWidgetStore.read(appContext)
            val nowMs = System.currentTimeMillis()
            val density = appContext.resources.displayMetrics.density
            // Per-invocation local bitmap map, recycled strictly after all synchronous
            // updateAppWidget() calls finish parcelling the bitmaps.
            val bitmaps = mutableMapOf<Int, Bitmap>()
            try {
                for (widgetId in widgetIds) {
                    val options = manager.getAppWidgetOptions(widgetId)
                    val minWidth = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)
                    val minHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)
                    val bucket = LayoutBucket.select(minWidth, minHeight)
                    val gaugeSizePx = WatchBatteryWidgetRenderer.bitmapPxFor(bucket.ringSizeDp, density)
                    val bitmap = bitmaps.getOrPut(gaugeSizePx) {
                        WatchBatteryWidgetRenderer.render(
                            context = appContext,
                            snapshot = snapshot,
                            sizeDp = bucket.ringSizeDp,
                            targetPx = gaugeSizePx,
                        )
                    }
                    val views = buildRemoteViews(
                        context = appContext,
                        bucket = bucket,
                        bitmap = bitmap,
                        snapshot = snapshot,
                        nowMs = nowMs,
                    )
                    manager.updateAppWidget(widgetId, views)
                }
            } finally {
                for (bitmap in bitmaps.values) {
                    if (!bitmap.isRecycled) {
                        bitmap.recycle()
                    }
                }
                bitmaps.clear()
            }
        }

        private fun buildRemoteViews(
            context: Context,
            bucket: LayoutBucket,
            bitmap: Bitmap,
            snapshot: WatchBatterySnapshot?,
            nowMs: Long,
        ): RemoteViews {
            val layout = when (bucket) {
                LayoutBucket.COMPACT -> R.layout.watch_battery_widget_compact
                LayoutBucket.MEDIUM -> R.layout.watch_battery_widget_medium
                LayoutBucket.STANDARD -> R.layout.watch_battery_widget_standard
                LayoutBucket.SQUARE -> R.layout.watch_battery_widget_square
            }
            val views = RemoteViews(context.packageName, layout)
            views.setImageViewBitmap(R.id.widget_gauge, bitmap)

            if (snapshot == null || !snapshot.hasReading) {
                views.setViewVisibility(R.id.widget_gauge_container, View.GONE)
                views.setViewVisibility(R.id.widget_details, View.GONE)
                views.setViewVisibility(R.id.widget_empty, View.VISIBLE)
            } else {
                views.setViewVisibility(R.id.widget_gauge_container, View.VISIBLE)
                views.setViewVisibility(R.id.widget_details, View.VISIBLE)
                views.setViewVisibility(R.id.widget_empty, View.GONE)

                val level = snapshot.batteryLevel ?: 0
                views.setTextViewText(R.id.widget_percent, "$level%")
                views.setTextColor(
                    R.id.widget_percent,
                    BatteryGaugeGeometry.colorFor(
                        level = level,
                        charging = snapshot.isCharging,
                        high = context.getColor(R.color.battery_widget_high),
                        mid = context.getColor(R.color.battery_widget_mid),
                        low = context.getColor(R.color.battery_widget_low),
                    ),
                )

                val statusParts = buildList {
                    if (snapshot.isCharging == true) {
                        add(context.getString(R.string.battery_widget_charging))
                    }
                    if (snapshot.isStale(nowMs)) {
                        add(context.getString(R.string.battery_widget_stale))
                    }
                }
                if (statusParts.isEmpty()) {
                    views.setViewVisibility(R.id.widget_status, View.GONE)
                } else {
                    views.setTextViewText(
                        R.id.widget_status,
                        statusParts.joinToString(
                            context.getString(R.string.battery_widget_status_separator),
                        ),
                    )
                    views.setViewVisibility(R.id.widget_status, View.VISIBLE)
                }
            }

            views.setOnClickPendingIntent(R.id.widget_root, launchIntent(context))
            return views
        }

        private fun launchIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addCategory(Intent.CATEGORY_LAUNCHER)
                putExtra(
                    AppNavigationRequest.EXTRA_OPEN_TAB,
                    AppNavigationRequest.TAB_WATCH,
                )
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            return PendingIntent.getActivity(
                context,
                LAUNCH_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }
}

/**
 * Compact 2×2 picker entry for the battery widget. Shares the provider class,
 * app-private store, executor, and refresh pipeline with the 4×2 entry; only
 * the [ComponentName] and widget-info xml (square target cells and preview)
 * differ. Per-widget size options still select the layout bucket, so a
 * resized instance renders the matching layout either way.
 */
class WatchBatteryCompactWidgetProvider : WatchBatteryWidgetProvider() {
    override fun providerComponent(context: Context): ComponentName =
        ComponentName(context, WatchBatteryCompactWidgetProvider::class.java)
}