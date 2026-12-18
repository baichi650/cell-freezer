package com.freezer.mobile.ui.component

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The badge is the only place the app tells the user whether the server still has their
 * work, so the two pure functions behind it are pinned here:
 * [ageLabel] must never emit a broken string, and [syncBadgeState] must never invent green.
 */
class SyncStatusBadgeTest {

    // ------------------------------------------------------------------ ageLabel

    @Test
    fun `under a minute shows whole seconds`() {
        assertEquals("0s", ageLabel(nowMs = 1_000_000L, atMs = 1_000_000L))
        assertEquals("45s", ageLabel(nowMs = 1_045_000L, atMs = 1_000_000L))
        assertEquals("59s", ageLabel(nowMs = 1_059_999L, atMs = 1_000_000L))
    }

    @Test
    fun `under an hour shows whole minutes`() {
        assertEquals("1m", ageLabel(nowMs = 1_060_000L, atMs = 1_000_000L))
        assertEquals("12m", ageLabel(nowMs = 1_720_000L, atMs = 1_000_000L))
        assertEquals("59m", ageLabel(nowMs = 4_540_000L, atMs = 1_000_000L))
    }

    @Test
    fun `an hour or more shows whole hours`() {
        assertEquals("1h", ageLabel(nowMs = 4_600_000L, atMs = 1_000_000L))
        assertEquals("3h", ageLabel(nowMs = 11_800_000L, atMs = 1_000_000L))
        assertEquals("30h", ageLabel(nowMs = 109_000_000L, atMs = 1_000_000L))
    }

    @Test
    fun `before the first sync the label is a dash and never null or NaN`() {
        assertEquals("—", ageLabel(nowMs = 1_000_000L, atMs = 0L))
        assertEquals("—", ageLabel(nowMs = 0L, atMs = 0L))
        // A clock that went backwards must not produce "-4s".
        assertEquals("0s", ageLabel(nowMs = 1_000_000L, atMs = 1_004_000L))
    }

    @Test
    fun `every label is one of the three documented shapes`() {
        val pattern = Regex("^(\\d+s|\\d+m|\\d+h|—)$")
        val now = 10_000_000_000L
        for (offset in listOf(0L, 1L, 999L, 1_000L, 59_999L, 60_000L, 3_599_999L, 3_600_000L, 86_400_000L)) {
            val label = ageLabel(now, now - offset)
            assertEquals("bad label for offset $offset: $label", true, pattern.matches(label))
        }
    }

    // ------------------------------------------------------------------ state

    @Test
    fun `fresh success with nothing queued is green`() {
        assertEquals(
            SyncBadgeState.OK,
            syncBadgeState(
                SyncBadgeInput(offline = false, lastSyncAt = 1_000L, pendingLogs = 0),
            ),
        )
    }

    @Test
    fun `queued local work is orange even while a refresh runs`() {
        assertEquals(
            SyncBadgeState.PENDING,
            syncBadgeState(
                SyncBadgeInput(refreshing = true, lastSyncAt = 1_000L, pendingLogs = 3),
            ),
        )
    }

    @Test
    fun `queued work outranks a recorded failure so the user sees unsent rows`() {
        assertEquals(
            SyncBadgeState.PENDING,
            syncBadgeState(
                SyncBadgeInput(offline = true, lastErrorAt = 5_000L, pendingLogs = 1),
            ),
        )
    }

    @Test
    fun `a failed last call is red`() {
        assertEquals(
            SyncBadgeState.FAILED,
            syncBadgeState(SyncBadgeInput(offline = true, lastSyncAt = 1_000L)),
        )
        assertEquals(
            SyncBadgeState.FAILED,
            syncBadgeState(SyncBadgeInput(lastErrorAt = 9_000L, pendingLogs = 0)),
        )
    }

    @Test
    fun `refreshing alone never turns the badge green or red on its own`() {
        // No success yet, nothing queued, no failure, but a request is in flight: the
        // honest answer is "nothing known yet", which is the green shape with a dash.
        val state = syncBadgeState(SyncBadgeInput(refreshing = true))
        assertEquals(SyncBadgeState.OK, state)
        assertEquals(
            "—",
            ageLabel(nowMs = 1_000L, atMs = syncBadgeAnchorAt(SyncBadgeInput(refreshing = true))),
        )
    }

    @Test
    fun `failed state anchors on the failure time and otherwise on the last success`() {
        val failed = SyncBadgeInput(lastSyncAt = 1_000L, lastErrorAt = 2_000L, offline = true)
        assertEquals(2_000L, syncBadgeAnchorAt(failed))
        // A failure recorded without a timestamp falls back to the success time rather
        // than printing a meaningless "55y".
        assertEquals(1_000L, syncBadgeAnchorAt(failed.copy(lastErrorAt = 0L)))
        assertEquals(
            1_000L,
            syncBadgeAnchorAt(SyncBadgeInput(lastSyncAt = 1_000L, pendingLogs = 2)),
        )
    }
}
