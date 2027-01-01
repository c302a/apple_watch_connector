package dev.applewatchandroid.companion.apple_watch_companion

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal data class BridgeStateRequest(
    val what: Int,
    val version: Int,
    val requestId: String,
    val timeoutMs: Long,
)

internal data class BridgeStateReply(
    val what: Int,
    val version: Int,
    val requestId: String?,
    val status: String?,
    val connected: Boolean,
    val healthPresent: Boolean,
    val healthDashboardJson: String?,
    val batteryLevel: Int? = null,
    val isCharging: Boolean? = null,
    val chargingObserved: Boolean = false,
    val batteryObservedAt: Long = 0L,
)

/** Both widget domains extractable from a single trusted `GET_STATE` reply. */
internal data class BridgeRefreshResult(
    val healthJson: String?,
    val battery: WatchBatteryReading?,
)

internal interface BridgeStateTransport {
    fun requestState(
        context: Context?,
        request: BridgeStateRequest,
        onReply: (BridgeStateReply?) -> Unit,
    )
}

/**
 * Single-flight, cooldown-bounded state machine for one-shot `GET_STATE` (`what = 2`)
 * Bridge reads. Separated from Android Binder transport so JVM tests can inject a
 * deterministic clock and transport.
 */
internal class BridgeRefresherCore(
    private val transport: BridgeStateTransport,
    private val elapsedRealtimeMs: () -> Long,
    private val requestIdFactory: () -> String = { UUID.randomUUID().toString() },
) {
    private val lock = Any()
    private var inFlight = false
    private val waiters = mutableListOf<(BridgeRefreshResult) -> Unit>()
    private var lastRefreshElapsedMs: Long = Long.MIN_VALUE

    fun refresh(context: Context?, onComplete: (BridgeRefreshResult) -> Unit) {
        val request: BridgeStateRequest? = synchronized(lock) {
            if (inFlight) {
                waiters.add(onComplete)
                return
            }
            val now = elapsedRealtimeMs()
            if (lastRefreshElapsedMs != Long.MIN_VALUE && now - lastRefreshElapsedMs < COOLDOWN_MS) {
                null
            } else {
                inFlight = true
                lastRefreshElapsedMs = now
                waiters.add(onComplete)
                BridgeStateRequest(
                    what = MSG_GET_STATE,
                    version = IPC_VERSION,
                    requestId = requestIdFactory(),
                    timeoutMs = TIMEOUT_MS,
                )
            }
        }
        if (request == null) {
            onComplete(BridgeRefreshResult(healthJson = null, battery = null))
            return
        }

        val dispatched = AtomicBoolean(false)
        val finishAll: (BridgeStateReply?) -> Unit = { reply ->
            if (dispatched.compareAndSet(false, true)) {
                val result = BridgeRefreshResult(
                    healthJson = extractHealthDashboardJson(reply, request.requestId),
                    battery = extractBatteryReading(reply, request.requestId),
                )
                val pendingWaiters: List<(BridgeRefreshResult) -> Unit>
                synchronized(lock) {
                    inFlight = false
                    lastRefreshElapsedMs = elapsedRealtimeMs()
                    pendingWaiters = waiters.toList()
                    waiters.clear()
                }
                for (waiter in pendingWaiters) {
                    try {
                        waiter(result)
                    } catch (_: Throwable) {
                        // Never allow one waiter failure to starve remaining waiters.
                    }
                }
            }
        }

        try {
            transport.requestState(context, request, onReply = finishAll)
        } catch (_: Throwable) {
            finishAll(null)
        }
    }

    companion object {
        internal const val MSG_GET_STATE = 2
        internal const val MSG_RESPONSE = 101
        internal const val IPC_VERSION = 1
        internal const val STATUS_OBSERVED = "OBSERVED"
        internal const val COOLDOWN_MS = 2_000L
        internal const val TIMEOUT_MS = 3_500L

        /** Shared fail-closed trust check for both domain extractors. */
        private fun isTrustedReply(reply: BridgeStateReply?, expectedRequestId: String): Boolean =
            reply != null &&
                reply.what == MSG_RESPONSE &&
                reply.version == IPC_VERSION &&
                reply.requestId == expectedRequestId &&
                reply.status == STATUS_OBSERVED &&
                reply.connected

        internal fun extractHealthDashboardJson(
            reply: BridgeStateReply?,
            expectedRequestId: String,
        ): String? {
            if (reply == null || !isTrustedReply(reply, expectedRequestId)) return null
            if (!reply.healthPresent) return null
            val raw = reply.healthDashboardJson ?: return null
            if (raw.isBlank() ||
                raw.length > ActivityRingsSnapshotCodec.MAX_JSON_BYTES ||
                raw.toByteArray(Charsets.UTF_8).size > ActivityRingsSnapshotCodec.MAX_JSON_BYTES
            ) {
                return null
            }
            return raw
        }

        internal fun extractBatteryReading(
            reply: BridgeStateReply?,
            expectedRequestId: String,
        ): WatchBatteryReading? {
            if (reply == null || !isTrustedReply(reply, expectedRequestId)) return null
            val level = reply.batteryLevel ?: return null
            if (level !in 0..WatchBatterySnapshotCodec.MAX_BATTERY_LEVEL) return null
            val charging = if (reply.chargingObserved) reply.isCharging else null
            return WatchBatteryReading(
                batteryLevel = level,
                isCharging = charging,
                observedAtMs = reply.batteryObservedAt,
            )
        }
    }
}

/**
 * Dedicated one-shot, signature-checked Binder requester for periodic widget
 * refreshes. Sends only `GET_STATE` (`what = 2`) — never `SUBSCRIBE` (`what = 1`) —
 * so it never consumes CompanionBridgeService's 4-client subscription cap and
 * unbinds immediately on reply, error, or timeout.
 */
internal object ActivityRingsBridgeRefresher {
    internal const val BRIDGE_PACKAGE = "dev.applewatchandroid.bridge"
    internal const val BRIDGE_SERVICE_CLASS = "$BRIDGE_PACKAGE.CompanionBridgeService"

    private val androidTransport = object : BridgeStateTransport {
        override fun requestState(
            context: Context?,
            request: BridgeStateRequest,
            onReply: (BridgeStateReply?) -> Unit,
        ) {
            val appContext = context?.applicationContext
            if (appContext == null) {
                onReply(null)
                return
            }
            val main = Handler(Looper.getMainLooper())
            val finished = AtomicBoolean(false)
            val bindLock = Any()
            var bound = false

            lateinit var connection: ServiceConnection
            lateinit var timeoutRunnable: Runnable

            fun safeUnbind() {
                val shouldUnbind = synchronized(bindLock) {
                    if (!bound) {
                        false
                    } else {
                        bound = false
                        true
                    }
                }
                if (shouldUnbind) {
                    try {
                        appContext.unbindService(connection)
                    } catch (_: IllegalArgumentException) {
                    }
                }
            }

            fun complete(reply: BridgeStateReply?) {
                if (!finished.compareAndSet(false, true)) return
                main.removeCallbacks(timeoutRunnable)
                safeUnbind()
                onReply(reply)
            }

            val replyMessenger = Messenger(object : Handler(Looper.getMainLooper()) {
                override fun handleMessage(message: Message) {
                    if (finished.get()) return
                    if (message.what != BridgeRefresherCore.MSG_RESPONSE) return
                    val data = message.data
                    val version = data.getInt("version", -1)
                    if (version != request.version) return
                    val requestId = data.getString("requestId") ?: return
                    if (requestId != request.requestId) return
                    complete(
                        BridgeStateReply(
                            what = message.what,
                            version = version,
                            requestId = requestId,
                            status = data.getString("status"),
                            connected = data.getBoolean("connected", false),
                            healthPresent = data.getBoolean("healthPresent", false),
                            healthDashboardJson = data.getString("healthDashboardJson"),
                            batteryLevel = if (data.containsKey("batteryLevel")) {
                                data.getInt("batteryLevel")
                            } else {
                                null
                            },
                            isCharging = if (data.containsKey("isCharging")) {
                                data.getBoolean("isCharging")
                            } else {
                                null
                            },
                            chargingObserved = data.getBoolean("chargingObserved", false),
                            batteryObservedAt = data.getLong("batteryObservedAt", 0L),
                        ),
                    )
                }
            })

            connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    if (finished.get()) {
                        safeUnbind()
                        return
                    }
                    if (name.packageName != BRIDGE_PACKAGE ||
                        appContext.packageManager.checkSignatures(
                            appContext.packageName,
                            BRIDGE_PACKAGE,
                        ) != PackageManager.SIGNATURE_MATCH
                    ) {
                        complete(null)
                        return
                    }
                    val args = Bundle().apply {
                        putInt("version", request.version)
                        putString("requestId", request.requestId)
                    }
                    val message = Message.obtain(null, request.what).apply {
                        data = args
                        replyTo = replyMessenger
                    }
                    try {
                        Messenger(binder).send(message)
                    } catch (_: RemoteException) {
                        complete(null)
                    } catch (_: RuntimeException) {
                        complete(null)
                    }
                }

                override fun onServiceDisconnected(name: ComponentName) {
                    complete(null)
                }

                override fun onNullBinding(name: ComponentName) {
                    complete(null)
                }

                override fun onBindingDied(name: ComponentName) {
                    complete(null)
                }
            }

            timeoutRunnable = Runnable { complete(null) }
            main.postDelayed(timeoutRunnable, request.timeoutMs)

            val intent = Intent().setComponent(ComponentName(BRIDGE_PACKAGE, BRIDGE_SERVICE_CLASS))
            try {
                val ok = appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                synchronized(bindLock) {
                    bound = true
                }
                if (!ok) {
                    complete(null)
                } else if (finished.get()) {
                    safeUnbind()
                }
            } catch (_: SecurityException) {
                complete(null)
            } catch (_: RuntimeException) {
                complete(null)
            }
        }
    }

    private val core = BridgeRefresherCore(
        transport = androidTransport,
        elapsedRealtimeMs = { SystemClock.elapsedRealtime() },
    )

    fun refresh(context: Context, onComplete: (BridgeRefreshResult) -> Unit) {
        core.refresh(context.applicationContext, onComplete)
    }
}

/**
 * Applies one trusted refresh result to both widget stores and redraws only
 * the widgets whose snapshot actually changed. Shared by both providers'
 * onUpdate callbacks so a single `GET_STATE` round trip keeps both widgets
 * current regardless of which provider wins the cooldown.
 */
internal object WidgetBridgeRefreshSink {
    fun apply(context: Context, result: BridgeRefreshResult) {
        applyActivityRings(context, result.healthJson)
        applyBattery(context, result.battery)
    }

    private fun applyActivityRings(context: Context, rawJson: String?) {
        val refreshed = rawJson?.let(ActivityRingsSnapshotCodec::fromHealthDashboardJson)
        if (refreshed == null || !refreshed.hasRingValues) return
        val nowMs = System.currentTimeMillis()
        val todayIso = ActivityRingsWidgetPolicy.todayIso(nowMs)
        val outcome = ActivityRingsWidgetStore.update(
            context = context,
            incoming = refreshed,
            allowOlder = false,
            todayIso = todayIso,
            nowMs = nowMs,
        )
        if (outcome.changed || outcome.dayRolloverRedrawNeeded) {
            ActivityRingsWidgetProvider.updateAll(context)
        }
    }

    private fun applyBattery(context: Context, reading: WatchBatteryReading?) {
        if (reading == null) return
        val outcome = WatchBatteryWidgetStore.update(
            context = context,
            incoming = reading.toSnapshot(),
            allowOlder = false,
            nowMs = System.currentTimeMillis(),
        )
        if (outcome.changed) {
            WatchBatteryWidgetProvider.updateAll(context)
        }
    }
}
