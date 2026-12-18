package com.freezer.mobile.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.composable
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import androidx.navigation.NavType
import com.freezer.mobile.data.prefs.SafeAreaOffset
import com.freezer.mobile.ui.nav.Routes
import com.freezer.mobile.ui.screen.account.AccountScreen
import com.freezer.mobile.ui.screen.account.AdminBackupScreen
import com.freezer.mobile.ui.screen.account.AdminPermissionsScreen
import com.freezer.mobile.ui.screen.account.AdminUsersScreen
import com.freezer.mobile.ui.screen.box.BoxDetailScreen
import com.freezer.mobile.ui.screen.folder.FolderScreen
import com.freezer.mobile.ui.screen.home.HomeScreen
import com.freezer.mobile.ui.screen.login.LoginScreen
import com.freezer.mobile.ui.screen.search.SearchScreen
import com.freezer.mobile.ui.screen.settings.SettingsScreen
import com.freezer.mobile.ui.screen.home.FolderTreeDrawer
import com.freezer.mobile.ui.screen.home.HomeViewModel
import com.freezer.mobile.ui.screen.home.CreateDialog
import com.freezer.mobile.ui.screen.home.CreateTarget
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.activity.compose.BackHandler
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.rememberGlassState
import com.freezer.mobile.ui.theme.glassSource
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalGlassSource
import com.freezer.mobile.ui.component.AppIcon
import com.freezer.mobile.ui.component.AppIcons
import androidx.compose.runtime.CompositionLocalProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext









/**
 * App navigation.
 *
 * The start destination is decided once from the stored session: a token plus a
 * server address means straight to Home, otherwise Login. A `401` anywhere pops
 * back to Login; drafts survive because they live in Room, not in the screen.
 */
@Composable
fun AppNav(container: com.freezer.mobile.AppContainer) {
    val colors = LocalFreezerColors.current
    val navController = rememberNavController()
    var startRoute by remember { mutableStateOf<String?>(null) }
    // A 401 anywhere drops the token; this is what actually returns the UI to the
    // login screen. Without observing it the app sits on Home retrying against an
    // empty token forever, which reads to the user as a hang or a crash.
    val sessionExpired by container.sessionExpired.collectAsStateWithLifecycle()

    LaunchedEffect(sessionExpired) {
        if (sessionExpired && startRoute != null) {
            navController.navigate(Routes.LOGIN) {
                popUpTo(0) { inclusive = true }
            }
            container.acknowledgeSessionExpired()
        }
    }

    LaunchedEffect(Unit) {
        // `restore()` reads the Keystore and DataStore; either can fail on a device
        // whose keystore is unavailable. Treat any failure as "not signed in".
        val restored = runCatching { container.auth.restore() }.getOrNull()
        if (restored?.signedIn == true) {
            // Cold start with a stored token: nothing goes through LoginViewModel, so
            // the per-account database has to be opened here or every view model that
            // asks for catalog()/writer() would crash immediately.
            //
            // `build()` touches the filesystem, so keep it off the main thread. A
            // failure here (corrupt db file, no space) must fall back to the login
            // screen rather than take the process down: re-authenticating recreates
            // the cache from scratch.
            val opened = withContext(Dispatchers.IO) {
                runCatching { container.ensureDatabase(restored) }.isSuccess
            }
            startRoute = if (opened) Routes.HOME else Routes.LOGIN
        } else {
            startRoute = Routes.LOGIN
        }
    }

    val route = startRoute
    if (route == null) {
        // One frame of canvas while the token is read from Keystore.
        Box(modifier = Modifier.fillMaxSize().background(colors.canvas))
        return
    }

    // System-bar insets are applied once here, around the whole NavHost, so every
    // route (including the pushed box/folder screens) clears the status bar. Adding
    // it inside MainScaffold only fixed the home tab and left the detail screens
    // drawing under the clock.
    //
    // The USER's 屏幕安全区域 compensation is added on top of the system inset, never instead
    // of it (`final = system + offset`, see SafeAreaOffset). One place, so a phone whose notch
    // the OEM under-reports is fixed for every screen at once - and so the setting cannot drift
    // per screen.
    val safeAreaOffset by container.settings.safeAreaOffset
        .collectAsStateWithLifecycle(initialValue = SafeAreaOffset())
    NavHost(
        navController = navController,
        startDestination = route,
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.systemBars)
            .safeAreaCompensation(safeAreaOffset),
    ) {
        composable(Routes.LOGIN) {
            LoginScreen(onSignedIn = {
                navController.navigate(Routes.HOME) {
                    popUpTo(Routes.LOGIN) { inclusive = true }
                }
            })
        }

        composable(Routes.HOME) {
            MainScaffold(
                translationRepository = container.translations,
                onOpenSearch = { navController.navigate(Routes.SEARCH) },
                onOpenFolder = { navController.navigate(Routes.folder(it)) },
                onOpenBox = { boxId, pos ->
                    navController.navigate(if (pos == null) Routes.box(boxId) else Routes.box(boxId, pos))
                },
                onOpenAccount = { navController.navigate(Routes.ACCOUNT) },
            )
        }

        composable(Routes.SEARCH) {
            ScreenWithBack(onBack = { navController.popBackStack() }) {
                SearchScreen(onOpenBox = { boxId, pos -> navController.navigate(Routes.box(boxId, pos)) })
            }
        }

        // The account and admin routes draw their OWN title bar (with the back affordance), so
        // they are NOT wrapped in ScreenWithBack - that would stack two back bars.
        composable(Routes.ACCOUNT) {
            AccountScreen(
                onBack = { navController.popBackStack() },
                onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                onOpenAdminUsers = { navController.navigate(Routes.ADMIN_USERS) },
                onOpenAdminPermissions = { navController.navigate(Routes.ADMIN_PERMISSIONS) },
                onOpenBackup = { navController.navigate(Routes.ADMIN_BACKUP) },
                onSignedOut = {
                    navController.navigate(Routes.LOGIN) {
                        popUpTo(0) { inclusive = true }
                    }
                },
            )
        }

        composable(Routes.SETTINGS) {
            ScreenWithBack(onBack = { navController.popBackStack() }) {
                SettingsScreen()
            }
        }

        composable(Routes.ADMIN_USERS) {
            AdminUsersScreen(onBack = { navController.popBackStack() })
        }

        composable(Routes.ADMIN_PERMISSIONS) {
            AdminPermissionsScreen(onBack = { navController.popBackStack() })
        }

        composable(Routes.ADMIN_BACKUP) {
            AdminBackupScreen(onBack = { navController.popBackStack() })
        }

        composable(
            route = Routes.FOLDER,
            arguments = listOf(navArgument("folderId") { type = NavType.StringType }),
        ) { entry ->
            val folderId = entry.arguments?.getString("folderId").orEmpty()
            FolderScreen(
                folderId = folderId,
                onBack = { navController.popBackStack() },
                onOpenFolder = { navController.navigate(Routes.folder(it)) },
                onOpenBox = { navController.navigate(Routes.box(it)) },
            )
        }

        composable(
            route = Routes.BOX,
            arguments = listOf(
                navArgument("boxId") { type = NavType.StringType },
                navArgument("pos") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { entry ->
            BoxDetailScreen(
                boxId = entry.arguments?.getString("boxId").orEmpty(),
                highlightPos = entry.arguments?.getString("pos"),
                onBack = { navController.popBackStack() },
            )
        }
    }
}

/**
 * Home + three tabs (浏览 / 搜索 / 设置).
 *
 * The tab bar is a floating glass capsule inset from the screen edge, with an
 * opaque selection puck that slides between segments - the Cupertino treatment
 * the reference uses, instead of Material's bottom navigation with an indicator.
 */
@Composable
private fun MainScaffold(
    /** Supplies the server-side translator for names shown in the drawer. */
    translationRepository: com.freezer.mobile.data.repo.TranslationRepository,
    onOpenSearch: () -> Unit,
    onOpenFolder: (String) -> Unit,
    onOpenBox: (boxId: String, pos: String?) -> Unit,
    onOpenAccount: () -> Unit,
) {
    val colors = LocalFreezerColors.current

    // No tab bar any more: the workspace is the whole screen, and search / the account screen
    // are reached from it (bottom bar, avatar in the header). That frees the bottom edge for
    // the fridge visualisation.
    //
    // The drawer is mounted OUTSIDE the recorded layer: it is chrome, and a glass pane
    // inside a layer containing itself makes RenderThread recurse until it dies.
    val pageGlass = rememberGlassState()
    CompositionLocalProvider(LocalGlassSource provides pageGlass) {
    Box(modifier = Modifier.fillMaxSize().background(colors.canvas)) {
        val drawerState = rememberDrawerState(DrawerValue.Closed)
        val scope = rememberCoroutineScope()

        val homeViewModel: HomeViewModel = viewModel(
            factory = containerFactory { HomeViewModel(it) },
        )
        val homeState by homeViewModel.state.collectAsStateWithLifecycle()

        // Which create dialog is open, if any. Null keeps it closed.
        var createTarget by remember { mutableStateOf<CreateTarget?>(null) }
        // Folder mutations (rename / move / visibility) share the create busy flag: they
        // all post the whole state, so only one may run at a time.
        val managingFolder by homeViewModel.creating.collectAsStateWithLifecycle()
        val manageError by homeViewModel.createError.collectAsStateWithLifecycle()

        // System back must close the drawer, not leave the app. Material3's
        // ModalNavigationDrawer does NOT install its own back handler, so without this the
        // first BACK with the drawer open popped the activity to the launcher.
        BackHandler(enabled = drawerState.isOpen) {
            scope.launch { drawerState.close() }
        }

        ModalNavigationDrawer(
            drawerState = drawerState,
            // REQUIREMENT: no left-edge swipe-to-OPEN, and closing is a LEFTWARD swipe - the
            // panel is pushed out the way it came in from.
            //
            // `gesturesEnabled` is left OFF because the built-in handler is anchored the other
            // way round for our needs: Material3 anchors the drawer at `Closed = -maxWidth` /
            // `Open = 0` and only drives it with its own short drag, which fought the custom
            // offset below (two mechanisms on one pointer stream). The leftward drag is
            // implemented on the sheet here instead.
            gesturesEnabled = false,
            drawerContent = {
                // Live LEFTWARD offset of the sheet, in px (0 = open, negative = pushed out).
                // A plain float state (not an Animatable) so the drag handler updates it
                // synchronously - launching a coroutine per drag event made the sheet lag one
                // frame behind the finger.
                var dragOffsetX by remember { mutableFloatStateOf(0f) }
                val density = LocalDensity.current
                val sheetWidthPx = with(density) { DRAWER_WIDTH.toPx() }

                // Any close that did NOT come from the drag (scrim tap, BACK, opening a
                // container) must also clear the offset, otherwise the next open would start
                // from a shifted position.
                LaunchedEffect(drawerState.isOpen) {
                    if (!drawerState.isOpen) dragOffsetX = 0f
                }

                // Two nodes on purpose.
                //
                // `detectHorizontalDragGestures` reports deltas in the NODE'S OWN coordinate
                // space, and `graphicsLayer { translationX }` transforms that space. Putting
                // both on the sheet therefore made the movement cancel itself out: the finger
                // moved 650px right, the sheet followed by 650px, and the next event's local
                // delta read as ~0 (this is why the first attempt on device moved nothing).
                //
                // So the pointer handler sits on this FIXED outer box - which never
                // translates, so its local deltas are true screen deltas - and only the inner
                // sheet moves. The gesture stays captured by the outer node once it starts
                // (standard Compose behaviour when a pointer leaves bounds), so the finger may
                // travel past the sheet's right edge.
                Box(
                    modifier = Modifier
                        .width(DRAWER_WIDTH)
                        .pointerInput(sheetWidthPx) {
                            detectHorizontalDragGestures(
                                // Only the LEFTWARD component is accepted: pushing the panel
                                // left is "put it away". A rightward drag would move it back
                                // past its open position into empty space.
                                onHorizontalDrag = { change, dragAmount ->
                                    if (dragAmount < 0f || dragOffsetX < 0f) {
                                        change.consume()
                                        dragOffsetX = drawerDragOffset(
                                            current = dragOffsetX,
                                            dragAmount = dragAmount,
                                            widthPx = sheetWidthPx,
                                        )
                                    }
                                },
                                onDragEnd = {
                                    if (shouldDismissDrawer(dragOffsetX, sheetWidthPx)) {
                                        // Hand the RELEASE POSITION to the close animation
                                        // instead of zeroing it first.
                                        //
                                        // It used to do `dragOffsetX = 0f` and then close: the
                                        // sheet snapped back to fully open for one frame and
                                        // only then started sliding out - the "flash" reported
                                        // when swiping left to dismiss. Now the offset decays
                                        // from where the finger let go, so the motion is one
                                        // continuous push-out.
                                        val from = dragOffsetX
                                        scope.launch {
                                            // Ease the remaining distance out in the same
                                            // direction, then close from off-screen. Closing
                                            // only after the offset reaches -width means the
                                            // drawer's own animation has nothing left to move.
                                            if (from < 0f) {
                                                animate(
                                                    initialValue = from,
                                                    targetValue = -sheetWidthPx,
                                                    animationSpec = tween(DISMISS_MS),
                                                ) { value, _ -> dragOffsetX = value }
                                            }
                                            drawerState.close()
                                            // The close is already invisible (the sheet is
                                            // fully off-screen); reset for the next open.
                                            dragOffsetX = 0f
                                        }
                                    } else {
                                        // Below the threshold: glide back to fully open rather
                                        // than snapping, so a half-hearted swipe does not look
                                        // like a dropped frame.
                                        val from = dragOffsetX
                                        if (from < 0f) {
                                            scope.launch {
                                                animate(
                                                    initialValue = from,
                                                    targetValue = 0f,
                                                    animationSpec = tween(SNAP_BACK_MS),
                                                ) { value, _ -> dragOffsetX = value }
                                            }
                                        }
                                    }
                                },
                                onDragCancel = {
                                    val from = dragOffsetX
                                    if (from < 0f) {
                                        scope.launch {
                                            animate(
                                                initialValue = from,
                                                targetValue = 0f,
                                                animationSpec = tween(SNAP_BACK_MS),
                                            ) { value, _ -> dragOffsetX = value }
                                        }
                                    }
                                },
                            )
                        },
                ) {
                    ModalDrawerSheet(
                        drawerContainerColor = colors.surface,
                        // The moving node: draw-time translation only, with the pointer
                        // handler deliberately NOT attached here.
                        modifier = Modifier.graphicsLayer { translationX = dragOffsetX },
                    ) {
                        FolderTreeDrawer(
                            state = homeState,
                            // Selecting a folder keeps the drawer OPEN: the user is browsing
                            // locations and wants to see the workspace change behind it. Only
                            // opening a container closes the drawer.
                            onSelectFolder = { id -> homeViewModel.selectFolder(id) },
                            onToggleExpand = homeViewModel::toggleExpanded,
            onToggleFolder = homeViewModel::toggleFolder,
                            translationRepository = translationRepository,
                            onOpenBox = { boxId ->
                                scope.launch { drawerState.close() }
                                onOpenBox(boxId, null)
                            },
                            onClose = { scope.launch { drawerState.close() } },
                            onCreateFolder = {
                                homeViewModel.clearCreateError()
                                createTarget = CreateTarget.Folder(homeState.effectiveSelection)
                            },
                            // New containers need a concrete folder, so this is only offered
                            // once one is selected (the icon is greyed out otherwise).
                            onCreateBox = {
                                val folderId = homeState.effectiveSelection
                                if (folderId != null) {
                                    homeViewModel.clearCreateError()
                                    val name = homeState.folders
                                        .firstOrNull { it.id == folderId }?.name ?: folderId
                                    createTarget = CreateTarget.Box(folderId, name)
                                }
                            },
                            hasCurrentFolder = homeState.effectiveSelection != null,
                            onRenameFolder = { id, name -> homeViewModel.renameFolder(id, name) },
                            onMoveFolder = { id, parent -> homeViewModel.moveFolder(id, parent) },
                            onSetFolderVisibility = { id, priv ->
                                homeViewModel.setFolderVisibility(id, priv)
                            },
                            onRenameBox = { id, name -> homeViewModel.renameBox(id, name) },
                            onMoveBox = { id, folderId -> homeViewModel.moveBox(id, folderId) },
                            onSetBoxVisibility = { id, priv ->
                                homeViewModel.setBoxVisibility(id, priv)
                            },
                            managing = managingFolder,
                            manageError = manageError,
                            onClearManageError = { homeViewModel.clearCreateError() },
                        )
                    }
                }
            },
        ) {
            // No `glassSource` here: HomeScreen records its own scrolling body into
            // `pageGlass`. Recording again at this level nests two `layerBackdrop`s on the
            // same layer and throws "Recording currently in progress".
            HomeScreen(
                onOpenFolder = onOpenFolder,
                onOpenBox = { id, pos -> onOpenBox(id, pos) },
                onOpenAccount = onOpenAccount,
                onOpenTree = { scope.launch { drawerState.open() } },
                // Search is a real route: BACK pops it, so the sheet can never trap the user.
                onOpenSearch = onOpenSearch,
                // The fridge pager must not swipe while the drawer is open - otherwise a
                // horizontal drag behind the open drawer would both close the drawer and
                // change fridges.
                drawerOpen = drawerState.isOpen,
                viewModel = homeViewModel,
            )
        }

        // ---- create dialog ------------------------------------------------
        val target = createTarget
        if (target != null) {
            val busy by homeViewModel.creating.collectAsStateWithLifecycle()
            val createError by homeViewModel.createError.collectAsStateWithLifecycle()
            CreateDialog(
                target = target,
                busy = busy,
                error = createError,
                onDismiss = { createTarget = null },
                onConfirmFolder = { name, isPrivate ->
                    scope.launch {
                        val ok = homeViewModel.createFolder(
                            parentId = (target as? CreateTarget.Folder)?.parentId,
                            name = name,
                            isPrivate = isPrivate,
                        )
                        if (ok) {
                            createTarget = null
                            drawerState.open()
                        }
                    }
                },
                onConfirmBox = { name, rows, cols, isPrivate ->
                    scope.launch {
                        val folderId = (target as? CreateTarget.Box)?.folderId
                        val ok = folderId != null &&
                            homeViewModel.createBox(folderId, name, rows, cols, isPrivate)
                        if (ok) createTarget = null
                    }
                },
            )
        }
    }
    }
}

/**
 * Drawer geometry for the LEFT-swipe-to-dismiss gesture.
 *
 * A left drawer sits at `x = 0..width`. Closing therefore means pushing it further LEFT, i.e.
 * a negative translation, which is also the direction the user reaches for when they want the
 * panel out of the way. (An earlier revision had this backwards: rightward dragged the panel
 * off the RIGHT edge, so the natural "flick it away" motion did nothing.)
 */
private val DRAWER_WIDTH = 304.dp

/** How long a sub-threshold drag takes to spring back to fully open. */
private const val SNAP_BACK_MS = 180

/**
 * How long the remaining distance takes to finish after a dismissing release.
 *
 * Shorter than [SNAP_BACK_MS] because it usually covers less ground (the threshold is a third
 * of the width) and because a dismissal that lingers feels like a dropped gesture.
 */
private const val DISMISS_MS = 140

/**
 * New leftward offset for one drag delta.
 *
 * Split out as a pure function so the clamp rules are unit-testable without a Compose host:
 *  - only the LEFTWARD component (a negative delta) is accumulated; a rightward drag cannot
 *    push the offset back past its open position at 0, because that is the drawer's own anchor;
 *  - the result is clamped to `-width..0`, so the sheet can neither slide right of open nor be
 *    dragged further out than its own width.
 */
internal fun drawerDragOffset(current: Float, dragAmount: Float, widthPx: Float): Float =
    (current + dragAmount).coerceIn(-widthPx, 0f)

/**
 * True when the accumulated drag has crossed the dismiss threshold, as a fraction of width.
 *
 * Kept separate from [drawerDragOffset] so the "did the user mean it" rule is testable and
 * readable, rather than buried in an `onDragEnd` lambda.
 */
internal fun shouldDismissDrawer(offset: Float, widthPx: Float, threshold: Float = 0.33f): Boolean =
    widthPx > 0f && -offset > widthPx * threshold

/** Back affordance for pushed full-screen routes. */
@Composable
private fun ScreenWithBack(onBack: () -> Unit, content: @Composable () -> Unit) {
    val colors = LocalFreezerColors.current
    // The bar has a BACKGROUND now. It used to be transparent, so the band above the pushed
    // screen's own content showed the window background - a black strip exactly one bar tall
    // above search. Painting the canvas here closes that seam for every wrapped route.
    Column(modifier = Modifier.fillMaxSize().background(colors.canvas)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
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
        }
        // The screen composables below use fillMaxSize(); inside this Column that
        // would fight the bar for space, so give them a bounded, weighted slot.
        Box(modifier = Modifier.weight(1f)) { content() }
    }
}
