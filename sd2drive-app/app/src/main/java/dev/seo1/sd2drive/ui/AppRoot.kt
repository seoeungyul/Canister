package dev.seo1.sd2drive.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.navArgument
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import dev.seo1.sd2drive.R
import dev.seo1.sd2drive.container
import dev.seo1.sd2drive.data.repo.Conn
import dev.seo1.sd2drive.ui.cardtools.CardToolsScreen
import dev.seo1.sd2drive.ui.components.CenterLoading
import dev.seo1.sd2drive.ui.components.StatusDot
import dev.seo1.sd2drive.ui.dashboard.DashboardScreen
import dev.seo1.sd2drive.ui.history.HistoryScreen
import dev.seo1.sd2drive.ui.history.JobDetailScreen
import dev.seo1.sd2drive.ui.home.HomeScreen
import dev.seo1.sd2drive.ui.pairing.PairingScreen
import dev.seo1.sd2drive.ui.preview.PreviewScreen
import dev.seo1.sd2drive.ui.settings.AppSettingsScreen
import dev.seo1.sd2drive.ui.settings.DriveScreen
import dev.seo1.sd2drive.ui.settings.LogsScreen
import dev.seo1.sd2drive.ui.settings.PiSettingsScreen
import dev.seo1.sd2drive.ui.settings.SettingsHomeScreen
import dev.seo1.sd2drive.ui.settings.SystemScreen
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

object Routes {
    const val HOME = "home"
    const val HISTORY = "history"
    const val TOOLS = "tools?device={device}"
    const val SETTINGS = "settings"
    const val PAIR = "pair"
    const val PREVIEW = "preview/{device}"
    const val JOB = "job/{id}"
    const val SET_PI = "settings/pi"
    const val SET_DRIVE = "settings/drive"
    const val SET_SYSTEM = "settings/system"
    const val SET_LOGS = "settings/logs"
    const val SET_APP = "settings/app"
    const val DASHBOARD = "dashboard"

    fun tools(device: String? = null) = if (device == null) "tools" else "tools?device=$device"
    fun preview(device: String) = "preview/$device"
    fun job(id: String) = "job/$id"
}

private data class Tab(val route: String, val nav: String, val label: Int, val icon: ImageVector)

private val TABS = listOf(
    Tab(Routes.HOME, Routes.HOME, R.string.tab_home, Icons.Filled.Home),
    Tab(Routes.HISTORY, Routes.HISTORY, R.string.tab_history, Icons.Filled.History),
    Tab(Routes.TOOLS, "tools", R.string.tab_tools, Icons.Filled.Build),
    Tab(Routes.SETTINGS, Routes.SETTINGS, R.string.tab_settings, Icons.Filled.Settings),
)

@Composable
fun AppRoot(pendingPair: String?, onPendingConsumed: () -> Unit) {
    val repo = LocalContext.current.container.repo
    val ready by repo.ready.collectAsState()
    val target by repo.target.collectAsState()
    val live by repo.live.collectAsState()

    when {
        !ready -> CenterLoading()
        target == null || live.conn == Conn.AUTH_FAILED -> Scaffold { pad ->
            PairingScreen(
                authFailed = live.conn == Conn.AUTH_FAILED,
                pendingUri = pendingPair,
                onPendingConsumed = onPendingConsumed,
                onDone = {},
                modifier = Modifier.padding(pad),
            )
        }
        else -> MainScaffold(pendingPair, onPendingConsumed)
    }
}

@Composable
private fun MainScaffold(pendingPair: String?, onPendingConsumed: () -> Unit) {
    val repo = LocalContext.current.container.repo
    val target by repo.target.collectAsState()
    val live by repo.live.collectAsState()
    val nav = rememberNavController()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    val showMessage: (String) -> Unit = { msg -> scope.launch { snackbar.showSnackbar(msg) } }

    LaunchedEffect(pendingPair) {
        if (pendingPair != null) nav.navigate(Routes.PAIR)
    }
    val store = LocalContext.current.container.store
    LaunchedEffect(Unit) {
        if (pendingPair == null && store.dashboardOnStart.first()) nav.navigate(Routes.DASHBOARD)
    }
    val dash = route == Routes.DASHBOARD

    val isTab = TABS.any { it.route == route }
    val dotColor = when (live.conn) {
        Conn.LIVE -> Color(0xFF2E7D32)
        Conn.POLLING, Conn.CONNECTING -> Color(0xFFF9A825)
        else -> Color(0xFFC62828)
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            if (!dash) TopAppBar(
                navigationIcon = {
                    if (!isTab && nav.previousBackStackEntry != null) {
                        IconButton(onClick = { nav.popBackStack() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                        }
                    }
                },
                title = {
                    if (isTab || route == null) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(target?.name ?: "", fontWeight = FontWeight.SemiBold)
                            StatusDot(dotColor)
                        }
                    } else {
                        Text(titleFor(route))
                    }
                },
                actions = {
                    if (route == Routes.HOME) {
                        IconButton(onClick = { nav.navigate(Routes.DASHBOARD) { launchSingleTop = true } }) {
                            Icon(Icons.Filled.Dashboard, stringResource(R.string.dash_open))
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (isTab) {
                NavigationBar {
                    TABS.forEach { t ->
                        NavigationBarItem(
                            selected = route == t.route,
                            onClick = { nav.goTab(t.nav) },
                            icon = { Icon(t.icon, null) },
                            label = { Text(stringResource(t.label)) },
                        )
                    }
                }
            }
        },
    ) { pad ->
        if (live.conn == Conn.OFFLINE && route != Routes.PAIR && !dash && !route.orEmpty().startsWith("settings/app")) {
            OfflineState(
                onRetry = { repo.restart() },
                onOther = { nav.navigate(Routes.PAIR) },
                modifier = Modifier.padding(pad),
            )
        } else {
            AppNavHost(nav, if (dash) Modifier else Modifier.padding(pad), showMessage, pendingPair, onPendingConsumed)
        }
    }
}

/**
 * 아래 탭 이동. 홈은 저장된 상태를 되살리지 않고 그냥 처음 화면까지 돌아간다.
 * (홈 상태를 저장·복원하면, 홈에서 열었던 화면이 같이 되살아나 홈으로 못 가는 문제가 있었다.)
 */
private fun NavHostController.goTab(route: String, restore: Boolean = true) {
    val start = graph.findStartDestination().id
    if (route == Routes.HOME) {
        if (!popBackStack(start, inclusive = false)) navigate(Routes.HOME)
        return
    }
    navigate(route) {
        popUpTo(start) { saveState = true }
        launchSingleTop = true
        restoreState = restore
    }
}

@Composable
private fun titleFor(route: String): String = stringResource(
    when (route) {
        Routes.PAIR -> R.string.title_pair
        Routes.PREVIEW -> R.string.upload_preview
        Routes.JOB -> R.string.title_job
        Routes.SET_PI -> R.string.set_pi
        Routes.SET_DRIVE -> R.string.set_drive
        Routes.SET_SYSTEM -> R.string.set_system
        Routes.SET_LOGS -> R.string.sys_logs
        Routes.SET_APP -> R.string.set_app
        else -> R.string.app_name
    },
)

@Composable
private fun AppNavHost(
    nav: NavHostController,
    modifier: Modifier,
    showMessage: (String) -> Unit,
    pendingPair: String?,
    onPendingConsumed: () -> Unit,
) {
    NavHost(nav, startDestination = Routes.HOME, modifier = modifier) {
        composable(Routes.HOME) {
            HomeScreen(
                onPreview = { nav.navigate(Routes.preview(it)) },
                onCardTools = { nav.goTab(Routes.tools(it), restore = false) },
                onJob = { nav.navigate(Routes.job(it)) },
                onDriveSettings = { nav.navigate(Routes.SET_DRIVE) },
                showMessage = showMessage,
            )
        }
        composable(Routes.HISTORY) { HistoryScreen(onJob = { nav.navigate(Routes.job(it)) }) }
        composable(
            Routes.TOOLS,
            arguments = listOf(navArgument("device") { type = NavType.StringType; nullable = true; defaultValue = null }),
        ) { e ->
            CardToolsScreen(
                initialDeviceId = e.arguments?.getString("device"),
                onGoUpload = { nav.navigate(Routes.preview(it)) },
                showMessage = showMessage,
            )
        }
        composable(Routes.SETTINGS) {
            SettingsHomeScreen(
                onPi = { nav.navigate(Routes.SET_PI) },
                onDrive = { nav.navigate(Routes.SET_DRIVE) },
                onSystem = { nav.navigate(Routes.SET_SYSTEM) },
                onApp = { nav.navigate(Routes.SET_APP) },
            )
        }
        composable(Routes.PREVIEW) { e ->
            PreviewScreen(
                deviceId = e.arguments?.getString("device") ?: "",
                onStarted = { nav.popBackStack(Routes.HOME, inclusive = false) },
                showMessage = showMessage,
            )
        }
        composable(Routes.JOB) { e ->
            JobDetailScreen(
                jobId = e.arguments?.getString("id") ?: "",
                onRetried = { nav.popBackStack(Routes.HOME, inclusive = false) },
                showMessage = showMessage,
            )
        }
        composable(Routes.PAIR) {
            PairingScreen(
                authFailed = false,
                pendingUri = pendingPair,
                onPendingConsumed = onPendingConsumed,
                onDone = { nav.popBackStack(Routes.HOME, inclusive = false) },
            )
        }
        composable(Routes.SET_PI) { PiSettingsScreen(showMessage) }
        composable(Routes.SET_DRIVE) { DriveScreen(showMessage) }
        composable(Routes.SET_SYSTEM) { SystemScreen(onLogs = { nav.navigate(Routes.SET_LOGS) }, showMessage = showMessage) }
        composable(Routes.SET_LOGS) { LogsScreen(showMessage) }
        composable(Routes.SET_APP) {
            AppSettingsScreen(
                onRepair = { nav.navigate(Routes.PAIR) },
                onDashboard = { nav.navigate(Routes.DASHBOARD) { launchSingleTop = true } },
            )
        }
        composable(Routes.DASHBOARD) {
            DashboardScreen(onExit = {
                if (!nav.popBackStack()) nav.navigate(Routes.HOME)
            })
        }
    }
}

@Composable
private fun OfflineState(onRetry: () -> Unit, onOther: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    ) {
        Icon(Icons.Filled.WifiOff, null, Modifier.size(72.dp), tint = MaterialTheme.colorScheme.error)
        Text(stringResource(R.string.offline_title), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(stringResource(R.string.offline_text), style = MaterialTheme.typography.bodyLarge)
        Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.retry)) }
        OutlinedButton(onClick = onOther, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.offline_other)) }
    }
}
