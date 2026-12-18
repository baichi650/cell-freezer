package com.freezer.mobile.ui.screen.login

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.freezer.mobile.R
import com.freezer.mobile.ui.component.SegmentedControl
import com.freezer.mobile.ui.component.LanguageSwitch
import com.freezer.mobile.ui.component.UnderlineField
import kotlinx.coroutines.launch
import com.freezer.mobile.ui.containerFactory
import com.freezer.mobile.ui.theme.FilledButton
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.liquidGlass
import com.freezer.mobile.ui.theme.LiquidGlassMaterials
import com.freezer.mobile.ui.theme.rememberGlassState
import com.freezer.mobile.ui.theme.glassSource
import com.freezer.mobile.ui.theme.GlassSourceBox
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import com.freezer.mobile.ui.theme.LocalGlassSettings
import com.freezer.mobile.ui.theme.TintedTextButton
/**
 * Sign-in screen over the cryostorage photograph.
 *
 * The photo is the Haze source and the credential card floats on it as a glass
 * pane, which is the one place in this app where a large glass surface is
 * justified: the content behind it is static, so there is no re-sampling cost
 * while scrolling. Password is never persisted; address and username are.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LoginScreen(
    onSignedIn: () -> Unit,
    viewModel: LoginViewModel = viewModel(factory = containerFactory { LoginViewModel(it) }),
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    // Language lives in DataStore, not in this view model: the SETTINGS screen edits the same
    // value, and two owners of one preference is how they drift apart.
    val container = com.freezer.mobile.FreezerApp.container(
        androidx.compose.ui.platform.LocalContext.current.applicationContext as android.app.Application,
    )
    val languageSetting by container.settings.language.collectAsStateWithLifecycle(
        initialValue = com.freezer.mobile.data.prefs.SettingsStore.LANG_SYSTEM,
    )
    val loginScope = androidx.compose.runtime.rememberCoroutineScope()
    val onLanguageChange: (String) -> Unit = { value ->
        loginScope.launch { container.settings.saveLanguage(value) }
    }
    val signedIn by viewModel.signedIn.collectAsStateWithLifecycle()
    val hazeState = rememberGlassState()
    val scrollState = rememberScrollState()
    // Keyboard opened -> bring the FIELDS into view.
    //
    // `imePadding` alone only guarantees the field the user tapped is visible; the card lays
    // the form out from the wordmark down, so on a 6" screen 密码 and 登录 stayed under the
    // keyboard and the user had to scroll blind. Scrolling to the end of the form when the IME
    // appears puts 用户名 / 密码 / 登录 above it in one move.
    val imeVisible = WindowInsets.isImeVisible
    LaunchedEffect(imeVisible) {
        if (imeVisible) {
            // The inset is applied on the next layout pass, so maxValue is still stale here.
            withFrameNanos { }
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }
    LaunchedEffect(signedIn) {
        if (signedIn) onSignedIn()
    }
    Box(modifier = Modifier.fillMaxSize()) {
        // Static background photo, sampled by the glass card.
        GlassSourceBox(state = hazeState, modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.fillMaxSize()) {
                Image(
                    painter = painterResource(R.drawable.login_background_cryostorage),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
                // Brand navy scrim keeps the white wordmark legible on any crop.
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(colors.brand.copy(alpha = 0.62f)),
                )
            }
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                // IME INSETS.
                //
                // The form is centred in a scrolling column, so with the keyboard up the
                // password field sat exactly where the IME is: edge-to-edge + `adjustResize`
                // does not shrink this window (SDK 35 enforces edge-to-edge), so the inset has
                // to be consumed here. `imePadding()` before `verticalScroll` shortens the
                // scroll viewport instead of the content, which is what lets the focused field
                // scroll clear of the keyboard.
                .imePadding()
                .verticalScroll(scrollState)
                .padding(horizontal = FreezerMetrics.gutter, vertical = 32.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 480.dp)
                    .align(Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                // Wordmark: the launcher mark in a glass tile, then the title.
                //
                // The tile draws `ic_launcher_card` - the same desktop artwork the launcher
                // icon uses. It used to show the OLD white line glyph, which is why the login
                // screen still looked like the previous brand after the icon changed. The card
                // is light artwork, so the glass tile behind it is a solid light plate: at
                // 18% white over a photo, a pale card on a pale plate disappeared.
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .background(Color.White, FreezerShapes.medium)
                            .border(1.dp, Color.White.copy(alpha = 0.38f), FreezerShapes.medium)
                            .padding(4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Image(
                            painter = painterResource(R.mipmap.ic_launcher_card),
                            contentDescription = "Freezer",
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit,
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(text = "Freezer", style = type.title, color = Color.White)
                        Text(
                            text = "实验室样本管理",
                            style = type.footnote,
                            color = Color.White.copy(alpha = 0.78f),
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    // Language switch, also reachable from 设置 → 显示. Here as well because a
                    // lab that mixes Chinese and English staff needs to pick the language BEFORE
                    // anyone signs in - otherwise the first user's choice is imposed on the next.
                    LanguageSwitch(
                        setting = languageSetting,
                        onChange = onLanguageChange,
                    )
                }
                // Glass credential card.
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .liquidGlass(
                            state = hazeState,
                            shape = FreezerShapes.xlarge,
                            material = LiquidGlassMaterials.panel(colors.surface, colors.isDark),
                            reduced = LocalGlassSettings.current.reduced,
                            fallbackColor = colors.glassFallback,
                            fallbackBorder = colors.border,
                        )
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(text = "连接样本库", style = type.title2, color = colors.ink)
                        Text(
                            text = "输入服务器地址和账号，开始读取库存。",
                            style = type.footnote,
                            color = colors.inkSecondary,
                        )
                    }
                    // ---- server address ------------------------------------------
                    // The scheme is a CHOICE, the text field only takes `host:port`.
                    //
                    // Typing the full URL means reaching the symbol page for `:`, `/`, `/` -
                    // three fiddly characters, and one of them wrong yields an address the app
                    // cannot parse. With the picker, the field holds digits, dots and a single
                    // colon, all available on the number row.
                    Text(
                        text = "服务器地址",
                        style = type.caption,
                        color = colors.inkSecondary,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                    SegmentedControl(
                        options = ServerAddress.schemes.map { it.removeSuffix("://") },
                        selectedIndex = ServerAddress.schemes
                            .indexOf(state.scheme)
                            .coerceAtLeast(0),
                        onSelect = { index ->
                            viewModel.onSchemeChanged(ServerAddress.schemes[index])
                        },
                    )
                    UnderlineField(
                        label = "",
                        value = state.host,
                        onValueChange = viewModel::onHostChanged,
                        placeholder = "192.168.1.50:8362",
                        // Uri keeps the `/` and `:` keys reachable for a paste, while the
                        // sanitiser strips them out; the common case never needs the symbol page.
                        keyboardType = KeyboardType.Uri,
                    )
                    if (state.isCleartext) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(colors.warning.copy(alpha = 0.12f), FreezerShapes.small)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(modifier = Modifier.size(6.dp).background(colors.warning, CircleShape))
                            Text(
                                text = "http 明文连接，仅建议在实验室内网使用",
                                style = type.caption,
                                color = colors.ink,
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        TintedTextButton(
                            text = if (state.testing) "测试中…" else "测试连接",
                            enabled = !state.testing,
                            onClick = viewModel::testConnection,
                        )
                        state.connectionMessage?.let { message ->
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .background(
                                            if (state.connectionOk == true) colors.success else colors.danger,
                                            CircleShape,
                                        ),
                                )
                                Text(
                                    text = message,
                                    style = type.caption,
                                    color = if (state.connectionOk == true) colors.inkSecondary else colors.danger,
                                )
                            }
                        }
                    }
                    UnderlineField(
                        label = "用户名",
                        value = state.username,
                        onValueChange = viewModel::onUsernameChanged,
                    )
                    UnderlineField(
                        label = "密码",
                        value = state.password,
                        onValueChange = viewModel::onPasswordChanged,
                        password = true,
                        keyboardType = KeyboardType.Password,
                    )
                    state.error?.let { message ->
                        Text(text = message, style = type.caption, color = colors.danger)
                    }
                    FilledButton(
                        text = if (state.busy) "登录中…" else "登录",
                        enabled = state.canSubmit,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = viewModel::submit,
                    )
                }
                Text(
                    text = "版本 1.0.0 · 服务端 deploy-package",
                    style = type.caption2,
                    color = Color.White.copy(alpha = 0.66f),
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }
        }
    }
}

