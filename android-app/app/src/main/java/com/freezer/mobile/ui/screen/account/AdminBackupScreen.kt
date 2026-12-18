package com.freezer.mobile.ui.screen.account

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.freezer.mobile.ui.component.AppIcon
import com.freezer.mobile.ui.component.AppIcons
import com.freezer.mobile.ui.containerFactory
import com.freezer.mobile.ui.screen.settings.BackupSettingsCard
import com.freezer.mobile.ui.screen.settings.BackupViewModel
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.LocalContentPadding
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import com.freezer.mobile.ui.theme.LocalGlassSource
import com.freezer.mobile.ui.theme.glassSource
import com.freezer.mobile.ui.theme.rememberGlassState

/**
 * 备份选项 - the existing [BackupSettingsCard] on its own route.
 *
 * The card and [BackupViewModel] already talk to the server's database-backup endpoints, so
 * nothing is reimplemented here: this screen only supplies the chrome (back bar, scroll body,
 * glass).
 *
 * Reached ONLY from the admin-gated row on the account screen: all five backup handlers start
 * with `_require_admin()`, so a non-admin would just collect 403s. The card still has its own
 * forbidden state as a second line of defence.
 */
@Composable
fun AdminBackupScreen(
    onBack: () -> Unit,
    backupViewModel: BackupViewModel = viewModel(factory = containerFactory { BackupViewModel(it) }),
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val state by backupViewModel.state.collectAsStateWithLifecycle()

    val inheritedState = LocalGlassSource.current
    val ownState = rememberGlassState()
    val hazeState = inheritedState ?: ownState

    Box(modifier = Modifier.fillMaxSize().background(colors.canvas)) {
        Box(modifier = Modifier.fillMaxSize().glassSource(hazeState)) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(
                        top = 72.dp + LocalContentPadding.current,
                        bottom = 40.dp + LocalContentPadding.current,
                    ),
            ) {
                BackupSettingsCard(
                    state = state,
                    viewModel = backupViewModel,
                    modifier = Modifier.padding(horizontal = FreezerMetrics.gutter),
                )
                Text(
                    text = "上传到夸克网盘等云端目标由服务器端配置，手机端只负责创建、下载与删除备份文件。",
                    style = type.caption,
                    color = colors.inkTertiary,
                    modifier = Modifier.padding(
                        horizontal = FreezerMetrics.gutter,
                        vertical = 12.dp,
                    ),
                )
                Spacer(Modifier.height(24.dp))
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 12.dp, top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(FreezerMetrics.touchTarget)
                    .clickable(onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(AppIcons.Back, contentDescription = "返回", tint = colors.accent)
            }
            Text(
                text = "备份选项",
                style = type.title2,
                color = colors.ink,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
    }
}
