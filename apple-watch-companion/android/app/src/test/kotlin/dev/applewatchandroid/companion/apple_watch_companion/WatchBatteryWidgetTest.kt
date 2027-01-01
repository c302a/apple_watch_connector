package dev.applewatchandroid.companion.apple_watch_companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchBatteryWidgetTest {
    private val stamp = 1_800_000_000_000L

    // -------------------------------------------------------------------------
    // Snapshot Codec & Policy
    // -------------------------------------------------------------------------

    @Test
    fun channelUpdateParsesBatteryFieldsAndOptionalBooleanAllowOlder() {
        val baseMap = mapOf(
            "batteryLevel" to 42,
            "observedAtMs" to stamp,
        )

        val defaultUpdate = WatchBatterySnapshotCodec.fromChannelUpdate(baseMap)
        assertEquals(
            WatchBatterySnapshot(batteryLevel = 42, observedAtMs = stamp),
            defaultUpdate.snapshot,
        )
        assertFalse(defaultUpdate.allowOlder)

        val withCharging = WatchBatterySnapshotCodec.fromChannelUpdate(
            baseMap + ("isCharging" to true),
        )
        assertEquals(true, withCharging.snapshot.isCharging)

        val explicitTrue = WatchBatterySnapshotCodec.fromChannelUpdate(baseMap + ("allowOlder" to true))
        assertTrue(explicitTrue.allowOlder)

        val explicitFalse = WatchBatterySnapshotCodec.fromChannelUpdate(baseMap + ("allowOlder" to false))
        assertFalse(explicitFalse.allowOlder)

        // Rejects non-boolean allowOlder (including null) and unknown keys.
        for (badFlag in listOf(null, "true", 1, 0, listOf(true))) {
            assertThrows(IllegalArgumentException::class.java) {
                WatchBatterySnapshotCodec.fromChannelUpdate(baseMap + ("allowOlder" to badFlag))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            WatchBatterySnapshotCodec.fromChannelUpdate(baseMap + ("pairId" to "secret"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            WatchBatterySnapshotCodec.fromChannelMap(baseMap + ("allowOlder" to true))
        }
        assertThrows(IllegalArgumentException::class.java) {
            WatchBatterySnapshotCodec.fromChannelUpdate("not-a-map")
        }
    }

    @Test
    fun channelUpdateRejectsMalformedBatteryLevelAndTimestamps() {
        val baseMap = mapOf(
            "batteryLevel" to 42,
            "observedAtMs" to stamp,
        )

        // Levels outside 0..100, fractions, wrong types, and BigInteger fail closed.
        for (badLevel in listOf(-1, 101, 42.5, "42", true, 1_800_000_000_000L)) {
            assertThrows(IllegalArgumentException::class.java) {
                WatchBatterySnapshotCodec.fromChannelUpdate(baseMap + ("batteryLevel" to badLevel))
            }
        }
        // Level 0 is valid (fully depleted).
        assertEquals(
            0,
            WatchBatterySnapshotCodec.fromChannelUpdate(baseMap + ("batteryLevel" to 0)).snapshot.batteryLevel,
        )

        for (badStamp in listOf(-1L, 1.5, "123", true)) {
            assertThrows(IllegalArgumentException::class.java) {
                WatchBatterySnapshotCodec.fromChannelUpdate(
                    mapOf("batteryLevel" to 50, "observedAtMs" to badStamp),
                )
            }
        }
        for (badCharging in listOf("true", 1)) {
            assertThrows(IllegalArgumentException::class.java) {
                WatchBatterySnapshotCodec.fromChannelUpdate(baseMap + ("isCharging" to badCharging))
            }
        }
    }

    @Test
    fun snapshotCodecRoundTripsThroughJsonAndRejectsMalformedPayloads() {
        val snapshot = WatchBatterySnapshot(
            batteryLevel = 85,
            isCharging = true,
            observedAtMs = stamp,
            updatedAtMs = 123L,
        )
        val json = WatchBatterySnapshotCodec.toJson(snapshot)
        assertEquals(snapshot, WatchBatterySnapshotCodec.fromJson(json))

        // Missing batteryLevel yields a snapshot without a reading.
        val noLevel = WatchBatterySnapshotCodec.fromJson(
            """{"schemaVersion":1,"observedAtMs":$stamp,"updatedAtMs":123}""",
        )
        assertNotNull(noLevel)
        assertNull(noLevel!!.batteryLevel)
        assertFalse(noLevel.hasReading)

        // Charging flag may be absent (unobserved).
        val noCharging = WatchBatterySnapshotCodec.fromJson(
            """{"schemaVersion":1,"batteryLevel":50,"observedAtMs":$stamp,"updatedAtMs":123}""",
        )
        assertNull(noCharging!!.isCharging)

        // Unknown schema version, blank, oversized, garbage, and bad levels fail closed.
        assertNull(WatchBatterySnapshotCodec.fromJson("""{"schemaVersion":2,"batteryLevel":50}"""))
        assertNull(WatchBatterySnapshotCodec.fromJson(""))
        assertNull(WatchBatterySnapshotCodec.fromJson(null))
        assertNull(WatchBatterySnapshotCodec.fromJson("x".repeat(4097)))
        assertNull(WatchBatterySnapshotCodec.fromJson("not json"))
        for (badLevel in listOf("-1", "101", "42.5", "\"42\"")) {
            assertNull(
                WatchBatterySnapshotCodec.fromJson(
                    """{"schemaVersion":1,"batteryLevel":$badLevel,"observedAtMs":$stamp,"updatedAtMs":1}""",
                ),
            )
        }
    }

    @Test
    fun policyOrdersReadingsByObservedStampAndMarksStaleness() {
        val now = 10_000L
        val stored = WatchBatterySnapshot(
            batteryLevel = 50,
            isCharging = false,
            observedAtMs = 5_000L,
            updatedAtMs = now,
        )

        // Incoming without a reading never persists.
        assertNull(
            WatchBatteryWidgetPolicy.resolve(
                existing = stored,
                incoming = WatchBatterySnapshot(observedAtMs = now),
                allowOlder = true,
                nowMs = now,
            ),
        )

        // Identical content is a no-op even with allowOlder.
        assertNull(
            WatchBatteryWidgetPolicy.resolve(
                existing = stored,
                incoming = WatchBatterySnapshot(batteryLevel = 50, isCharging = false, observedAtMs = 5_000L),
                allowOlder = true,
                nowMs = now,
            ),
        )

        // Older reading rejected unless allowOlder.
        val older = WatchBatterySnapshot(batteryLevel = 40, observedAtMs = 4_000L)
        assertNull(
            WatchBatteryWidgetPolicy.resolve(
                existing = stored,
                incoming = older,
                allowOlder = false,
                nowMs = now,
            ),
        )
        val acceptedOlder = WatchBatteryWidgetPolicy.resolve(
            existing = stored,
            incoming = older,
            allowOlder = true,
            nowMs = now,
        )
        assertEquals(40, acceptedOlder?.batteryLevel)
        assertEquals(now, acceptedOlder?.updatedAtMs)

        // Newer reading always accepted; empty existing accepts anything.
        val newer = WatchBatteryWidgetPolicy.resolve(
            existing = stored,
            incoming = WatchBatterySnapshot(batteryLevel = 60, observedAtMs = 6_000L),
            allowOlder = false,
            nowMs = now,
        )
        assertEquals(60, newer?.batteryLevel)
        assertEquals(now, newer?.updatedAtMs)
        val fromEmpty = WatchBatteryWidgetPolicy.resolve(
            existing = null,
            incoming = WatchBatterySnapshot(batteryLevel = 70, observedAtMs = 1L),
            allowOlder = false,
            nowMs = now,
        )
        assertEquals(70, fromEmpty?.batteryLevel)

        // Existing with an unobserved stamp never blocks an incoming reading.
        val unobservedExisting = WatchBatterySnapshot(batteryLevel = 90, observedAtMs = 0L)
        val beatsUnobserved = WatchBatteryWidgetPolicy.resolve(
            existing = unobservedExisting,
            incoming = WatchBatterySnapshot(batteryLevel = 10, observedAtMs = 1L),
            allowOlder = false,
            nowMs = now,
        )
        assertEquals(10, beatsUnobserved?.batteryLevel)

        // Staleness: strictly older than 24h and only when both stamps are positive.
        val dayMs = 24L * 60L * 60L * 1000L
        val bigNow = stamp
        assertTrue(WatchBatterySnapshot(batteryLevel = 50, observedAtMs = bigNow - dayMs - 1).isStale(bigNow))
        assertFalse(WatchBatterySnapshot(batteryLevel = 50, observedAtMs = bigNow - dayMs + 1).isStale(bigNow))
        assertFalse(WatchBatterySnapshot(batteryLevel = 50, observedAtMs = 0L).isStale(bigNow))
        assertFalse(WatchBatterySnapshot(batteryLevel = 50, observedAtMs = bigNow).isStale(0L))
    }

    // -------------------------------------------------------------------------
    // BatteryGaugeGeometry
    // -------------------------------------------------------------------------

    @Test
    fun gaugeGeometryCoversFractionsThresholdsChargingAndBlend() {
        assertNull(BatteryGaugeGeometry.fillFraction(null))
        assertEquals(0f, BatteryGaugeGeometry.fillFraction(0)!!, 1e-6f)
        assertEquals(0.85f, BatteryGaugeGeometry.fillFraction(85)!!, 1e-6f)
        assertEquals(1f, BatteryGaugeGeometry.fillFraction(100)!!, 1e-6f)
        assertNull(BatteryGaugeGeometry.fillFraction(-1))
        assertNull(BatteryGaugeGeometry.fillFraction(101))

        val high = 0xFF30D158.toInt()
        val mid = 0xFFFFD60A.toInt()
        val low = 0xFFFF453A.toInt()
        fun color(level: Int?, charging: Boolean?) =
            BatteryGaugeGeometry.colorFor(level, charging, high, mid, low)

        // Thresholds: <20 low, 20..59 mid, >=60 high; unobserved level renders mid.
        assertEquals(low, color(0, false))
        assertEquals(low, color(19, false))
        assertEquals(mid, color(20, false))
        assertEquals(mid, color(59, false))
        assertEquals(high, color(60, false))
        assertEquals(high, color(100, false))
        assertEquals(mid, color(null, false))
        assertEquals(mid, color(null, null))

        // Charging readings always render green.
        assertEquals(high, color(5, true))
        assertEquals(high, color(99, true))
        assertEquals(high, color(null, true))

        // Blend endpoints, midpoint, and clamping.
        val black = 0xFF000000.toInt()
        val white = 0xFFFFFFFF.toInt()
        assertEquals(black, BatteryGaugeGeometry.blend(black, white, 0f))
        assertEquals(white, BatteryGaugeGeometry.blend(black, white, 1f))
        assertEquals(0xFF808080.toInt(), BatteryGaugeGeometry.blend(black, white, 0.5f))
        assertEquals(black, BatteryGaugeGeometry.blend(black, white, -2f))
        assertEquals(white, BatteryGaugeGeometry.blend(black, white, 3f))
    }

    // -------------------------------------------------------------------------
    // ActivityRingsBridgeRefresher battery extraction (shared GET_STATE reply)
    // -------------------------------------------------------------------------

    @Test
    fun refresherExtractsBatteryReadingFromTrustedReplyOnly() {
        fun trustedReply(
            batteryLevel: Int? = 85,
            isCharging: Boolean? = true,
            chargingObserved: Boolean = true,
            batteryObservedAt: Long = stamp,
        ) = BridgeStateReply(
            what = BridgeRefresherCore.MSG_RESPONSE,
            version = BridgeRefresherCore.IPC_VERSION,
            requestId = "req-1",
            status = BridgeRefresherCore.STATUS_OBSERVED,
            connected = true,
            healthPresent = false,
            healthDashboardJson = null,
            batteryLevel = batteryLevel,
            isCharging = isCharging,
            chargingObserved = chargingObserved,
            batteryObservedAt = batteryObservedAt,
        )

        val reading = BridgeRefresherCore.extractBatteryReading(trustedReply(), "req-1")
        assertNotNull(reading)
        assertEquals(85, reading!!.batteryLevel)
        assertEquals(true, reading.isCharging)
        assertEquals(stamp, reading.observedAtMs)
        assertEquals(
            WatchBatterySnapshot(batteryLevel = 85, isCharging = true, observedAtMs = stamp),
            reading.toSnapshot(),
        )

        // Bridge sends -1 for unknown level -> filtered before storage.
        assertNull(BridgeRefresherCore.extractBatteryReading(trustedReply(batteryLevel = -1), "req-1"))
        assertNull(BridgeRefresherCore.extractBatteryReading(trustedReply(batteryLevel = null), "req-1"))
        assertNull(BridgeRefresherCore.extractBatteryReading(trustedReply(batteryLevel = 101), "req-1"))
        assertEquals(100, BridgeRefresherCore.extractBatteryReading(trustedReply(batteryLevel = 100), "req-1")?.batteryLevel)

        // chargingObserved gates the charging flag; the reading itself still lands.
        val unobservedCharging = BridgeRefresherCore.extractBatteryReading(
            trustedReply(isCharging = true, chargingObserved = false),
            "req-1",
        )
        assertEquals(85, unobservedCharging?.batteryLevel)
        assertNull(unobservedCharging?.isCharging)

        // Untrusted replies fail closed.
        assertNull(BridgeRefresherCore.extractBatteryReading(trustedReply(), "req-2"))
        assertNull(BridgeRefresherCore.extractBatteryReading(null, "req-1"))
        assertNull(
            BridgeRefresherCore.extractBatteryReading(
                trustedReply().copy(what = 102),
                "req-1",
            ),
        )
        assertNull(
            BridgeRefresherCore.extractBatteryReading(
                trustedReply().copy(version = 2),
                "req-1",
            ),
        )
        assertNull(
            BridgeRefresherCore.extractBatteryReading(
                trustedReply().copy(status = "SUBSCRIBED"),
                "req-1",
            ),
        )
        assertNull(
            BridgeRefresherCore.extractBatteryReading(
                trustedReply().copy(connected = false),
                "req-1",
            ),
        )
    }

    // -------------------------------------------------------------------------
    // LayoutBucket SQUARE selection (2×2 entry) and landscape regression guard
    // -------------------------------------------------------------------------

    @Test
    fun layoutBucketSelectsSquareForNarrowWidgetsAndPreservesLandscapeBuckets() {
        // Square 2×2 range.
        assertEquals(LayoutBucket.SQUARE, LayoutBucket.select(110, 110))
        assertEquals(LayoutBucket.SQUARE, LayoutBucket.select(170, 170))
        assertEquals(LayoutBucket.SQUARE, LayoutBucket.select(249, 249))

        // Narrow but too tall for the square bucket falls back to COMPACT.
        assertEquals(LayoutBucket.COMPACT, LayoutBucket.select(140, 300))
        assertEquals(LayoutBucket.COMPACT, LayoutBucket.select(249, 250))

        // Landscape regression guard: the 4×2 entry's mappings must not shift.
        assertEquals(LayoutBucket.MEDIUM, LayoutBucket.select(0, 0))
        assertEquals(LayoutBucket.MEDIUM, LayoutBucket.select(260, 110))
        assertEquals(LayoutBucket.MEDIUM, LayoutBucket.select(300, 140))
        assertEquals(LayoutBucket.STANDARD, LayoutBucket.select(0, 140))
        assertEquals(LayoutBucket.STANDARD, LayoutBucket.select(320, 136))
        assertEquals(LayoutBucket.STANDARD, LayoutBucket.select(340, 140))
        assertEquals(LayoutBucket.COMPACT, LayoutBucket.select(250, 110))
        assertEquals(LayoutBucket.COMPACT, LayoutBucket.select(259, 140))
        assertEquals(LayoutBucket.COMPACT, LayoutBucket.select(320, 100))
        assertEquals(LayoutBucket.COMPACT, LayoutBucket.select(320, 109))

        // The square bucket carries the compact gauge size.
        assertEquals(WatchBatteryWidgetRenderer.SQUARE_SIZE_DP, LayoutBucket.SQUARE.ringSizeDp)
    }
}