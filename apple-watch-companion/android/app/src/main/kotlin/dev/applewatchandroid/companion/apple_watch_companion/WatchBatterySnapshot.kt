package dev.applewatchandroid.companion.apple_watch_companion

import org.json.JSONException
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import kotlin.math.floor

/**
 * Minimal battery reading needed by the home-screen widget.
 * Contains no pairing identifiers, serial numbers, or telemetry history.
 */
internal data class WatchBatterySnapshot(
    val batteryLevel: Int? = null, // 0..100
    val isCharging: Boolean? = null, // null = charging state unobserved
    val observedAtMs: Long = 0L, // Bridge about-observation stamp; orders and ages readings
    val updatedAtMs: Long = 0L, // Local persistence stamp
) {
    val hasReading: Boolean
        get() = batteryLevel != null

    fun sameContent(other: WatchBatterySnapshot): Boolean =
        batteryLevel == other.batteryLevel &&
            isCharging == other.isCharging &&
            observedAtMs == other.observedAtMs

    fun isStale(nowMs: Long): Boolean =
        observedAtMs > 0L &&
            nowMs > 0L &&
            nowMs - observedAtMs > WatchBatteryWidgetPolicy.STALE_AFTER_MS
}

internal data class WatchBatteryChannelUpdate(
    val snapshot: WatchBatterySnapshot,
    val allowOlder: Boolean,
)

/** Battery reading extracted from a one-shot Bridge `GET_STATE` reply. */
internal data class WatchBatteryReading(
    val batteryLevel: Int,
    val isCharging: Boolean?,
    val observedAtMs: Long,
) {
    fun toSnapshot(): WatchBatterySnapshot = WatchBatterySnapshot(
        batteryLevel = batteryLevel,
        isCharging = isCharging,
        observedAtMs = observedAtMs,
    )
}

internal object WatchBatteryWidgetPolicy {
    internal const val STALE_AFTER_MS = 24L * 60L * 60L * 1000L

    /**
     * Returns the snapshot to persist, or null when the incoming snapshot has
     * no observed reading, is identical in content, or is older than what is
     * already stored (when [allowOlder] is false).
     */
    fun resolve(
        existing: WatchBatterySnapshot?,
        incoming: WatchBatterySnapshot,
        allowOlder: Boolean,
        nowMs: Long,
    ): WatchBatterySnapshot? {
        if (!incoming.hasReading) return null
        if (existing != null) {
            if (incoming.sameContent(existing)) return null
            if (!allowOlder) {
                val incomingAt = incoming.observedAtMs
                val existingAt = existing.observedAtMs
                if (existingAt > 0L && (incomingAt <= 0L || incomingAt < existingAt)) return null
            }
        }
        return incoming.copy(updatedAtMs = nowMs)
    }
}

internal object WatchBatterySnapshotCodec {
    private const val SCHEMA_VERSION = 1
    internal const val MAX_BATTERY_LEVEL = 100
    private const val TWO_TO_63_DOUBLE = 9223372036854775808.0

    private val BIG_DECIMAL_MAX_LONG = BigDecimal.valueOf(Long.MAX_VALUE)

    private val SNAPSHOT_KEYS = setOf("batteryLevel", "isCharging", "observedAtMs")
    private val CHANNEL_UPDATE_KEYS = SNAPSHOT_KEYS + "allowOlder"

    fun fromChannelUpdate(raw: Any?): WatchBatteryChannelUpdate {
        val map = raw as? Map<*, *> ?: throw IllegalArgumentException("Expected a snapshot map")
        require(map.keys.all { it is String && it in CHANNEL_UPDATE_KEYS }) {
            "Unexpected channel update field"
        }
        val allowOlder = if (map.containsKey("allowOlder")) {
            val flag = map["allowOlder"]
            require(flag is Boolean) { "Invalid allowOlder" }
            flag
        } else {
            false
        }
        val snapshotMap = if (map.containsKey("allowOlder")) {
            map.filterKeys { it != "allowOlder" }
        } else {
            map
        }
        return WatchBatteryChannelUpdate(
            snapshot = fromChannelMap(snapshotMap),
            allowOlder = allowOlder,
        )
    }

    fun fromChannelMap(raw: Any?): WatchBatterySnapshot {
        val map = raw as? Map<*, *> ?: throw IllegalArgumentException("Expected a snapshot map")
        require(map.keys.all { it is String && it in SNAPSHOT_KEYS }) {
            "Unexpected snapshot field"
        }
        return WatchBatterySnapshot(
            batteryLevel = parseBatteryLevel(map["batteryLevel"]),
            isCharging = when (val value = map["isCharging"]) {
                null -> null
                is Boolean -> value
                else -> throw IllegalArgumentException("Invalid isCharging")
            },
            observedAtMs = parseNonNegativeLong(map["observedAtMs"], "observedAtMs") ?: 0L,
        )
    }

    fun toJson(snapshot: WatchBatterySnapshot): String = JSONObject().apply {
        put("schemaVersion", SCHEMA_VERSION)
        snapshot.batteryLevel?.let { put("batteryLevel", it) }
        snapshot.isCharging?.let { put("isCharging", it) }
        put("observedAtMs", snapshot.observedAtMs)
        put("updatedAtMs", snapshot.updatedAtMs)
    }.toString()

    fun fromJson(raw: String?): WatchBatterySnapshot? {
        if (raw.isNullOrBlank() || raw.length > 4096) return null
        return try {
            val root = JSONObject(raw)
            if (root.optInt("schemaVersion", -1) != SCHEMA_VERSION) return null
            WatchBatterySnapshot(
                batteryLevel = parseBatteryLevel(jsonValue(root, "batteryLevel")),
                isCharging = when (val value = jsonValue(root, "isCharging")) {
                    null -> null
                    is Boolean -> value
                    else -> throw IllegalArgumentException("Invalid isCharging")
                },
                observedAtMs = parseNonNegativeLong(jsonValue(root, "observedAtMs"), "observedAtMs") ?: 0L,
                updatedAtMs = parseNonNegativeLong(jsonValue(root, "updatedAtMs"), "updatedAtMs") ?: 0L,
            )
        } catch (_: JSONException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun resolve(
        existing: WatchBatterySnapshot?,
        incoming: WatchBatterySnapshot,
        allowOlder: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): WatchBatterySnapshot? = WatchBatteryWidgetPolicy.resolve(
        existing = existing,
        incoming = incoming,
        allowOlder = allowOlder,
        nowMs = nowMs,
    )

    private fun jsonValue(obj: JSONObject, key: String): Any? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val v = obj.opt(key)
        return if (v === JSONObject.NULL) null else v
    }

    /**
     * Required percentage parser: accepts only whole numbers in `0..100`
     * (wrong types, [BigInteger], non-finite values, fractions, and
     * out-of-range values fail closed). The Bridge sends `-1` for unknown,
     * which Flutter never pushes and the refresher filters before arrival.
     */
    private fun parseBatteryLevel(value: Any?): Int? {
        if (value == null) return null
        return when (value) {
            is Byte, is Short, is Int, is Long -> {
                val l = (value as Number).toLong()
                require(l in 0L..MAX_BATTERY_LEVEL.toLong()) { "Invalid batteryLevel" }
                l.toInt()
            }
            is BigInteger -> throw IllegalArgumentException("Invalid batteryLevel")
            is BigDecimal -> {
                require(
                    value.stripTrailingZeros().scale() <= 0 &&
                        value.compareTo(BigDecimal.ZERO) >= 0 &&
                        value.compareTo(BigDecimal.valueOf(MAX_BATTERY_LEVEL.toLong())) <= 0,
                ) { "Invalid batteryLevel" }
                value.intValueExact()
            }
            is Float, is Double -> {
                val d = (value as Number).toDouble()
                require(
                    d.isFinite() &&
                        d == floor(d) &&
                        d >= 0.0 &&
                        d <= MAX_BATTERY_LEVEL.toDouble(),
                ) { "Invalid batteryLevel" }
                d.toInt()
            }
            else -> throw IllegalArgumentException("Invalid batteryLevel")
        }
    }

    private fun parseNonNegativeLong(value: Any?, key: String): Long? {
        if (value == null) return null
        return when (value) {
            is Byte -> value.toLong().also { require(it >= 0L) { "Invalid $key" } }
            is Short -> value.toLong().also { require(it >= 0L) { "Invalid $key" } }
            is Int -> value.toLong().also { require(it >= 0L) { "Invalid $key" } }
            is Long -> value.also { require(it >= 0L) { "Invalid $key" } }
            is BigInteger -> throw IllegalArgumentException("Invalid $key")
            is BigDecimal -> {
                require(
                    value.signum() >= 0 &&
                        value.compareTo(BIG_DECIMAL_MAX_LONG) <= 0 &&
                        value.stripTrailingZeros().scale() <= 0,
                ) { "Invalid $key" }
                value.longValueExact()
            }
            is Float, is Double -> {
                val d = (value as Number).toDouble()
                require(
                    d.isFinite() &&
                        d >= 0.0 &&
                        d < TWO_TO_63_DOUBLE &&
                        d == floor(d),
                ) { "Invalid $key" }
                d.toLong()
            }
            else -> throw IllegalArgumentException("Invalid $key")
        }
    }
}