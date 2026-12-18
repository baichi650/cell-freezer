package com.freezer.mobile.ui.screen.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.freezer.mobile.data.api.BackupEntryDto
import com.freezer.mobile.ui.component.AppIcon
import com.freezer.mobile.ui.component.AppIcons
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType

/**
 * Backup management card for the settings screen.
 *
 * Deliberately narrow in scope: create / list / delete server-side backups, plus the
 * schedule. Uploading to the Quark drive is a SERVER feature - the phone has no cookie
 * handling, so this card only reports whether the server has it configured.
 */
@Composable
fun BackupSettingsCard(
    state: BackupUiState,
    viewModel: BackupViewModel,
    modifier: Modifier = Modifier,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val config = state.config

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.surface, FreezerShapes.large)
            .padding(FreezerMetrics.rowInset),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // ---- header ---------------------------------------------------------
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "数据库备份",
                style = type.title3,
                color = colors.ink,
                modifier = Modifier.weight(1f),
            )
            if (state.refreshing || state.busy) {
                Text(text = "处理中…", style = type.caption, color = colors.inkTertiary)
            }
        }

        if (state.forbidden) {
            Text(
                text = "需要管理员权限才能管理备份。",
                style = type.footnote,
                color = colors.warning,
            )
            return@Column
        }

        // ---- last run --------------------------------------------------------
        if (config != null && config.lastRunAt.isNotBlank()) {
            val failed = config.lastStatus.equals("error", ignoreCase = true) ||
                config.lastStatus.equals("failed", ignoreCase = true)
            Text(
                text = "上次备份：${config.lastRunAt}" +
                    if (failed) " · 失败" else " · 成功",
                style = type.caption,
                color = if (failed) colors.warning else colors.inkSecondary,
            )
            if (failed && config.lastMessage.isNotBlank()) {
                Text(
                    text = config.lastMessage,
                    style = type.caption,
                    color = colors.warning,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (config != null && !config.backupDirAvailable && config.backupDirError.isNotBlank()) {
            Text(
                text = "备份目录不可用：${config.backupDirError}",
                style = type.caption,
                color = colors.warning,
            )
        }

        // ---- actions ---------------------------------------------------------
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ActionChip(
                text = if (state.running) "备份中…" else "立即备份",
                primary = true,
                enabled = !state.running && !state.busy,
                onClick = viewModel::runNow,
            )
            ActionChip(
                text = "刷新",
                primary = false,
                enabled = !state.running && !state.busy,
                onClick = { viewModel.refresh(showSpinner = true) },
            )
        }

        // ---- schedule --------------------------------------------------------
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = FreezerMetrics.compactRow),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = "自动备份", style = type.body, color = colors.ink)
                Text(
                    // "每 24 小时一次" became "每 12 小时 一次" once the interval is editable;
                    // the label helper keeps both phrasings the same as the desktop's.
                    text = if (config?.enabled == true) {
                        "每 " + intervalLabel(config.intervalHours) + " 备份 · 保留 ${config.retentionCount} 份"
                    } else {
                        "已关闭"
                    },
                    style = type.caption,
                    color = colors.inkTertiary,
                )
            }
            Switch(
                checked = config?.enabled == true,
                onCheckedChange = viewModel::setEnabled,
                enabled = !state.busy && config != null,
            )
        }

        // Retention: a small segmented row beats a dialog for four fixed choices.
        if (config?.enabled == true) {
            // SEQUENCE, then retention. The interval was previously read-only - the card
            // printed "每 24 小时一次" and offered no way to change it, even though
            // `BackupViewModel.setInterval` and the server's `intervalHours` both accepted a
            // value. The options are the desktop client's `db-backup-interval` list verbatim
            // (1 / 6 / 12 / 24 / 72 / 168 hours), so the two surfaces schedule the same way.
            Text(text = "备份周期", style = type.caption, color = colors.inkTertiary)
            // FlowRow, not Row: six chips overflow a phone width, and the overflow was drawn by
            // squeezing "每周" onto its own line MID-ROW (it looked like a rendering bug).
            // A wrapping flow puts the remainder on a proper second line.
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(1, 6, 12, 24, 72, 168).forEach { hours ->
                    SelectChip(
                        text = intervalLabel(hours),
                        selected = config.intervalHours == hours,
                        enabled = !state.busy,
                        onClick = { viewModel.setInterval(hours) },
                    )
                }
            }
            Text(text = "保留份数", style = type.caption, color = colors.inkTertiary)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(7, 14, 30, 60).forEach { count ->
                    SelectChip(
                        text = "$count",
                        selected = config.retentionCount == count,
                        enabled = !state.busy,
                        onClick = { viewModel.setRetention(count) },
                    )
                }
            }
        }

        // ---- file list -------------------------------------------------------
        InsetRule()
        Text(
            text = "已有备份 · ${state.backups.size}",
            style = type.caption.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.W600),
            color = colors.inkTertiary,
        )

        if (state.loading) {
            Text(text = "正在读取…", style = type.caption, color = colors.inkTertiary)
        } else if (state.backups.isEmpty()) {
            Text(
                text = "还没有备份文件。",
                style = type.caption,
                color = colors.inkTertiary,
            )
        } else {
            // Only the newest few are shown: the full list belongs on the server console,
            // and a long tail of stale files is noise on a phone.
            state.backups.take(6).forEach { entry ->
                BackupRow(
                    entry = entry,
                    sizeText = viewModel.formatSize(entry.size),
                    enabled = !state.busy,
                    onDelete = { viewModel.askDelete(entry.name) },
                    // Per-file upload, so the user picks WHICH backup goes to the drive
                    // instead of only being able to mirror the newest one automatically.
                    canUpload = state.quark?.hasCookie == true,
                    uploading = state.uploadingToQuark == entry.name,
                    uploadResult = state.quarkResults[entry.name],
                    onUpload = { viewModel.uploadToQuark(entry.name) },
                )
            }
            if (state.backups.size > 6) {
                Text(
                    text = "还有 ${state.backups.size - 6} 个较早的备份",
                    style = type.caption,
                    color = colors.inkTertiary,
                )
            }
        }

        // ---- notices ---------------------------------------------------------
        if (state.error != null) {
            Text(text = state.error, style = type.caption, color = colors.warning)
        } else if (state.message != null) {
            Text(text = state.message, style = type.caption, color = colors.accent)
        }

        // ---- Quark drive ----------------------------------------------------
        InsetRule()
        QuarkPanel(state = state, viewModel = viewModel)
    }

    // ---- delete confirmation -------------------------------------------------
    val pending = state.pendingDelete
    if (pending != null) {
        AlertDialog(
            onDismissRequest = viewModel::cancelDelete,
            containerColor = colors.surface,
            title = { Text(text = "删除备份？", style = type.title3, color = colors.ink) },
            text = {
                Text(
                    text = "$pending\n删除后无法恢复。",
                    style = type.footnote,
                    color = colors.inkSecondary,
                )
            },
            confirmButton = {
                TextButton(onClick = viewModel::confirmDelete, enabled = !state.busy) {
                    Text(text = "删除", color = colors.warning)
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::cancelDelete, enabled = !state.busy) {
                    Text(text = "取消", color = colors.inkSecondary)
                }
            },
        )
    }
}

@Composable
private fun BackupRow(
    entry: BackupEntryDto,
    sizeText: String,
    enabled: Boolean,
    onDelete: () -> Unit,
    canUpload: Boolean = false,
    uploading: Boolean = false,
    /** Outcome text for THIS file, shown under the row once an upload finished. */
    uploadResult: String? = null,
    onUpload: () -> Unit = {},
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = FreezerMetrics.compactRow),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .background(colors.accent.copy(alpha = 0.12f), FreezerShapes.small),
            contentAlignment = Alignment.Center,
        ) {
            AppIcon(AppIcons.Box, contentDescription = null, tint = colors.accent, size = 16.dp)
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.name,
                style = type.caption,
                color = colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${entry.createdAt} · $sizeText",
                style = type.caption,
                color = colors.inkTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (uploadResult != null) {
                // Per-file, not a global banner: with several files on screen the user needs
                // to know WHICH one failed.
                Text(
                    text = uploadResult,
                    style = type.caption,
                    color = colors.accent,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (canUpload) {
            Box(
                modifier = Modifier
                    .size(FreezerMetrics.touchTarget)
                    .clickable(enabled = enabled && !uploading, onClick = onUpload),
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(
                    icon = AppIcons.Upload,
                    contentDescription = if (uploading) "正在上传到网盘" else "上传到网盘",
                    tint = if (enabled && !uploading) colors.accent else colors.inkTertiary.copy(alpha = 0.4f),
                    size = 18.dp,
                )
            }
        }
        Box(
            modifier = Modifier
                .size(FreezerMetrics.touchTarget)
                .clickable(enabled = enabled, onClick = onDelete),
            contentAlignment = Alignment.Center,
        ) {
            AppIcon(
                icon = AppIcons.Close,
                contentDescription = "删除备份",
                tint = if (enabled) colors.inkTertiary else colors.inkTertiary.copy(alpha = 0.4f),
                size = 18.dp,
            )
        }
    }
}

@Composable
private fun ActionChip(
    text: String,
    primary: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    Text(
        text = text,
        style = type.footnote,
        color = when {
            !enabled -> colors.inkTertiary
            primary -> colors.canvas
            else -> colors.accent
        },
        modifier = Modifier
            .heightIn(min = 36.dp)
            .background(
                if (primary && enabled) colors.accent else colors.surfaceHover,
                FreezerShapes.pill,
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun SelectChip(
    text: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    Text(
        text = text,
        style = type.caption,
        color = when {
            !enabled -> colors.inkTertiary
            selected -> Color.White
            else -> colors.inkSecondary
        },
        modifier = Modifier
            .heightIn(min = 32.dp)
            .background(
                if (selected) colors.accent else colors.surfaceHover,
                FreezerShapes.pill,
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp),
    )
}

@Composable
private fun InsetRule() {
    val colors = LocalFreezerColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(0.5.dp)
            .background(colors.border),
    )
}

/**
 * "1 小时" / "每天" / "每周" for the interval chips and the summary line.
 *
 * The desktop client's `<option>` labels are 1小时 / 6小时 / 12小时 / 每天 / 每3天 / 每周;
 * keeping the same wording means a value set on one surface reads the same on the other.
 */
private fun intervalLabel(hours: Int): String = when (hours) {
    1 -> "1 小时"
    6 -> "6 小时"
    12 -> "12 小时"
    24 -> "每天"
    72 -> "每 3 天"
    168 -> "每周"
    else -> "$hours 小时"
}

/**
 * 夸克网盘 panel.
 *
 * What it exposes is exactly what the phone can legitimately drive: switch auto-upload on, set
 * the remote folder, ask the SERVER to verify the cookie it already holds, and upload one
 * chosen file. It does NOT offer a login form: the cookie is produced by a browser automation
 * job on the host, the server never hands it out, and this client has no code path that could
 * store one - so "sign in from the phone" is a boundary, not a missing screen.
 *
 * The panel therefore leads with WHAT THE SERVER SAYS about the credential (`hasCookie`,
 * `connectionVerified`, `needsRelogin`) so the user knows whether an upload can even work
 * before pressing it.
 */
@Composable
private fun QuarkPanel(state: BackupUiState, viewModel: BackupViewModel) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val cfg = state.quark

    Text(
        text = "夸克网盘",
        style = type.body.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.W600),
        color = colors.ink,
    )

    if (!state.quarkAvailable) {
        Text(
            text = "服务器未加载 quark_drive 模块，网盘功能不可用。",
            style = type.caption,
            color = colors.inkTertiary,
        )
        return
    }
    if (cfg == null) {
        Text(text = "正在读取网盘设置…", style = type.caption, color = colors.inkTertiary)
        return
    }

    // Credential status first: it decides whether any button below can succeed.
    Text(
        text = when {
            cfg.needsRelogin -> "登录已失效：需要在服务器端重新扫码登录"
            !cfg.hasCookie -> "未配置登录：需要在服务器端扫码登录（手机端无法获取 Cookie）"
            cfg.connectionVerified -> "已连接 · 验证于 ${cfg.connectionVerifiedAt}"
            else -> "已配置登录（${cfg.cookieFields}/${cfg.cookieFieldsTotal} 个字段）· 尚未验证"
        },
        style = type.caption,
        color = if (cfg.hasCookie && !cfg.needsRelogin) colors.inkTertiary else colors.warning,
    )

    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = FreezerMetrics.compactRow),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = "启用网盘", style = type.body, color = colors.ink)
            Text(
                text = "关闭后不会自动上传，手动上传仍可用",
                style = type.caption,
                color = colors.inkTertiary,
            )
        }
        Switch(
            checked = cfg.enabled,
            onCheckedChange = viewModel::setQuarkEnabled,
            enabled = !state.busy,
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = FreezerMetrics.compactRow),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = "备份后自动上传", style = type.body, color = colors.ink)
            Text(
                text = "每次定时/手动备份完成后自动传到网盘",
                style = type.caption,
                color = colors.inkTertiary,
            )
        }
        Switch(
            checked = cfg.autoUpload,
            onCheckedChange = viewModel::setQuarkAutoUpload,
            enabled = !state.busy,
        )
    }

    Text(text = "网盘目录", style = type.caption, color = colors.inkTertiary)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        // A few presets instead of a text field: the server accepts any name, but typing a
        // path on a phone while wearing gloves is the kind of input this app avoids.
        listOf("FreezerBackup", "FreezerBackup/自动", "FreezerBackup/手动").forEach { dir ->
            SelectChip(
                text = dir.substringAfterLast('/'),
                selected = cfg.rootDir == dir,
                enabled = !state.busy,
                onClick = { viewModel.setQuarkRootDir(dir) },
            )
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SelectChip(
            text = "验证连接",
            selected = false,
            enabled = !state.busy && cfg.hasCookie,
            onClick = viewModel::probeQuark,
        )
        if (cfg.lastUploadAt.isNotBlank()) {
            Text(
                text = "上次上传：${cfg.lastUploadAt}",
                style = type.caption,
                color = colors.inkTertiary,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
        }
    }
    if (cfg.lastUploadStatus.isNotBlank()) {
        Text(
            text = "上次结果：${cfg.lastUploadStatus}" +
                if (cfg.lastUploadMessage.isNotBlank()) " · ${cfg.lastUploadMessage}" else "",
            style = type.caption,
            color = colors.inkTertiary,
        )
    }
}
