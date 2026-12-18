package com.freezer.mobile.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.freezer.mobile.core.TimeText
import com.freezer.mobile.ui.theme.InsetDivider
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import kotlinx.coroutines.delay

/**
 * The three states of the top-bar sync badge.
 *
 * They are derived from real values only - see [syncBadgeState] - so the badge can never
 * claim "green" on its own timer.
 */
enum class SyncBadgeState {
    /** Last communication succeeded and nothing is queued: green, shows ✓. */
    OK,

    /** Local changes are waiting to be pushed: orange, shows the age of the last sync. */
    PENDING,

    /** The last communication failed: red, shows the age of the failure. */
    FAILED,
}

/** What the badge needs to decide, already flattened out of the home state. */
data class SyncBadgeInput(
    /** A cache exists but the last refresh failed (offline / server unreachable). */
    val offline: Boolean = false,
    /** A refresh is running right now. */
    val refreshing: Boolean = false,
    /** Millis of the last SUCCESSFUL sync; 0 = never. */
    val lastSyncAt: Long = 0L,
    /** Millis of the last FAILED request; 0 = no failure recorded. */
    val lastErrorAt: Long = 0L,
    /** Audit rows parked locally and not yet reported. */
    val pendingLogs: Int = 0,
)

/**
 * State derivation, deliberately ordered:
 *
 * 1. a queued local change is the most actionable fact, so PENDING wins even while
 *    offline - the user has work that is not on the server yet;
 * 2. otherwise a recorded failure is FAILED (red);
 * 3. otherwise OK.
 *
 * `refreshing` does NOT produce a fourth state: an in-flight request has not failed yet,
 * so flipping the badge on every 15 s poll would just make it strobe.
 */
fun syncBadgeState(input: SyncBadgeInput): SyncBadgeState = when {
    input.pendingLogs > 0 -> SyncBadgeState.PENDING
    input.offline || input.lastErrorAt > 0L -> SyncBadgeState.FAILED
    else -> SyncBadgeState.OK
}

/**
 * The timestamp the label counts from: the last failure for red, the last success otherwise.
 *
 * Returning 0 (not a negative or NaN-producing value) is what lets the caller render `—`
 * before the first sync instead of a broken number.
 */
fun syncBadgeAnchorAt(input: SyncBadgeInput): Long = when (syncBadgeState(input)) {
    SyncBadgeState.OK -> input.lastSyncAt
    SyncBadgeState.PENDING -> input.lastSyncAt
    SyncBadgeState.FAILED ->
        if (input.lastErrorAt > 0L) input.lastErrorAt else input.lastSyncAt
}

/**
 * Very short elapsed label: `45s` / `12m` / `3h`. `—` when there is no anchor yet.
 *
 * Pure and defensive on purpose: a clock skew (anchor in the future) or a missing value
 * must produce a readable string, never `null`, `NaN` or `-3s`.
 */
fun ageLabel(nowMs: Long, atMs: Long): String {
    if (atMs <= 0L || nowMs <= 0L) return "—"
    val elapsedMs = nowMs - atMs
    if (elapsedMs < 0L) return "0s"
    val seconds = elapsedMs / 1000L
    return when {
        seconds < 60L -> "${seconds}s"
        seconds < 60L * 60L -> "${seconds / 60L}m"
        else -> "${seconds / 3600L}h"
    }
}

/** Green / orange / red, exactly the hues the requirement names. */
private val BADGE_GREEN = Color(0xFF2FD07F)
private val BADGE_ORANGE = Color(0xFFF5A623)
private val BADGE_RED = Color(0xFFEF4444)

private fun SyncBadgeState.color(): Color = when (this) {
    SyncBadgeState.OK -> BADGE_GREEN
    SyncBadgeState.PENDING -> BADGE_ORANGE
    SyncBadgeState.FAILED -> BADGE_RED
}

private fun SyncBadgeState.text(): String = when (this) {
    SyncBadgeState.OK -> "✓"
    SyncBadgeState.PENDING -> "待同步"
    SyncBadgeState.FAILED -> "同步失败"
}

/**
 * Compact server/sync badge for the top bar.
 *
 * A ~22dp circle: green with ✓ when everything is pushed, orange with the elapsed time when
 * local changes are waiting, red with the elapsed time when the last call failed. Tapping it
 * opens the detail dialog (status / last success / queued ops / 重试).
 *
 * The 15 s ticker lives here, not in the view model: it only re-renders the label, so it
 * cannot trigger a network call or a recomposition of the fridge body.
 */
@Composable
fun SyncStatusBadge(
    input: SyncBadgeInput,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    /** Injected in tests/previews; the default is the real clock. */
    nowProvider: () -> Long = { System.currentTimeMillis() },
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current

    val state = syncBadgeState(input)
    val anchor = syncBadgeAnchorAt(input)

    // NOTHING is drawn when the sync is healthy.
    //
    // A permanent green dot in a 68dp header is pure noise: it never tells the user anything
    // they can act on, and it competes with the inventory figure next to it. The badge is a
    // warning light, so it only exists while there is something to warn about (queued
    // changes or a failed call). Returning before the ticker also means no timer runs on the
    // happy path.
    if (state == SyncBadgeState.OK) return

    // Re-read the clock every 15 s so "45s" becomes "1m" while the screen stays put. The
    // effect restarts whenever the anchor changes (new sync / new failure / new queued row),
    // so the first reading after a sync is immediate rather than up to 15 s stale.
    var now by remember { mutableLongStateOf(nowProvider()) }
    LaunchedEffect(input.lastSyncAt, input.lastErrorAt, input.pendingLogs) {
        now = nowProvider()
        while (true) {
            delay(SYNC_TICK_MS)
            now = nowProvider()
        }
    }

    var dialogOpen by remember { mutableStateOf(false) }
    val elapsed = ageLabel(now, anchor)
    val tint = state.color()

    // The visual circle is 22dp, but the tap target is 34dp: a 22dp target is hostile on a
    // phone handled with gloves, and growing the target (not the dot) keeps the bar compact.
    Box(
        modifier = modifier
            .size(34.dp)
            .clickable(role = Role.Button) { dialogOpen = true }
            .semantics {
                contentDescription = "${state.text()}，$elapsed，点击查看同步详情"
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .background(tint, CircleShape)
                .border(0.5.dp, Color.White.copy(alpha = 0.35f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (state == SyncBadgeState.OK) {
                Text(
                    text = "✓",
                    style = type.caption2.copy(fontSize = 12.sp),
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                )
            } else {
                // The elapsed time is the widest thing the circle ever has to hold ("12m").
                Text(
                    text = elapsed,
                    style = type.caption2.copy(fontSize = 9.sp),
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    maxLines = 1,
                )
            }
        }
    }

    if (dialogOpen) {
        val statusText = when (state) {
            SyncBadgeState.OK -> "已同步"
            SyncBadgeState.PENDING -> "有 ${input.pendingLogs} 个待上报操作"
            SyncBadgeState.FAILED -> "同步失败"
        }
        AlertDialog(
            onDismissRequest = { dialogOpen = false },
            containerColor = colors.surface,
            title = { Text(text = "同步状态", style = type.title3, color = colors.ink) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    DetailRow(label = "状态", value = statusText)
                    InsetDivider(startInset = 0.dp)
                    DetailRow(
                        label = "最近成功同步",
                        value = if (input.lastSyncAt > 0L) {
                            TimeText.relative(input.lastSyncAt, now)
                        } else {
                            "从未同步"
                        },
                    )
                    InsetDivider(startInset = 0.dp)
                    DetailRow(label = "待上报操作", value = "${input.pendingLogs} 条")
                    if (state == SyncBadgeState.FAILED) {
                        InsetDivider(startInset = 0.dp)
                        DetailRow(
                            label = "最近失败",
                            value = if (input.lastErrorAt > 0L) {
                                TimeText.relative(input.lastErrorAt, now)
                            } else {
                                "刚刚"
                            },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    dialogOpen = false
                    onRetry()
                }) {
                    Text(text = "重试", color = colors.accent)
                }
            },
            dismissButton = {
                TextButton(onClick = { dialogOpen = false }) {
                    Text(text = "关闭", color = colors.accent)
                }
            },
        )
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = type.footnote,
            color = colors.inkSecondary,
            modifier = Modifier.widthIn(min = 96.dp),
        )
        Text(
            text = value,
            style = type.subheadline,
            color = colors.ink,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // `weight` (not `fillMaxWidth`) so a long value cannot push the label out of the
            // dialog; RowScope's weight makes the two texts share the row.
            modifier = Modifier.weight(1f),
        )
    }
}

/** One ticker interval: fast enough for "45s" -> "1m", slow enough to be free. */
const val SYNC_TICK_MS = 15_000L
