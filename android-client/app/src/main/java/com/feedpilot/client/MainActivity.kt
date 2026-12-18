package com.feedpilot.client

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.res.painterResource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.feedpilot.client.data.repository.ThemeMode
import com.feedpilot.client.feature.accounts.AddAccountScreen
import com.feedpilot.client.feature.connect.VerifyCodeScreen
import com.feedpilot.client.feature.followers.FollowersScreen
import com.feedpilot.client.feature.handles.HandleScreen
import com.feedpilot.client.feature.history.HistoryScreen
import com.feedpilot.client.feature.leaderboard.LeaderboardScreen
import com.feedpilot.client.feature.login.AccountLoginScreen
import com.feedpilot.client.feature.more.MoreScreen
import com.feedpilot.client.feature.orders.OrdersScreen
import com.feedpilot.client.feature.posts.PostsScreen
import com.feedpilot.client.feature.settings.SettingsScreen
import com.feedpilot.client.feature.splash.SplashScreen
import com.feedpilot.client.feature.tasks.TasksScreen
import com.feedpilot.client.feature.upgrade.UpgradeScreen
import com.feedpilot.client.feature.wallet.TransferScreen
import com.feedpilot.client.feature.wallet.WithdrawScreen
import com.feedpilot.client.ui.navigation.BottomTab
import com.feedpilot.client.ui.navigation.Routes
import com.feedpilot.client.ui.theme.AppTheme
import com.feedpilot.client.ui.theme.FeedPilotTheme
import dagger.hilt.android.AndroidEntryPoint

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.toArgb
import com.feedpilot.client.feature.start.StartScreen
import com.feedpilot.client.feature.guard.AppGuardBannerDialog
import com.feedpilot.client.feature.updates.LaunchUpdateDialog
import com.feedpilot.client.service.CsvAccountImportService
import kotlin.math.abs
import kotlinx.coroutines.delay

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val launchDestination = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        captureLaunchDestination(intent)
        enableEdgeToEdge()
        requestBatteryOptimizationExemption()
        setContent {
            FeedPilotRoot(
                launchDestination = launchDestination.value,
                onLaunchDestinationConsumed = { launchDestination.value = null }
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureLaunchDestination(intent)
    }

    private fun captureLaunchDestination(intent: Intent?) {
        launchDestination.value = when (intent?.action) {
            com.feedpilot.client.bridge.BridgeJobNotifier.ACTION_OPEN_LOGS -> Routes.BRIDGE_LOGS
            CsvAccountImportService.ACTION_OPEN_CSV_IMPORT_STATUS -> Routes.CSV_IMPORT_STATUS
            else -> null
        }
    }

    private fun requestBatteryOptimizationExemption() {
        val powerManager = getSystemService(PowerManager::class.java)
        if (powerManager?.isIgnoringBatteryOptimizations(packageName) == true) return

        val prefs = getSharedPreferences("bridge_runtime", MODE_PRIVATE)
        if (prefs.getBoolean("battery_prompt_shown", false)) return
        prefs.edit().putBoolean("battery_prompt_shown", true).apply()

        runCatching {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
            )
        }
    }
}

@Composable
private fun FeedPilotRoot(
    launchDestination: String?,
    onLaunchDestinationConsumed: () -> Unit,
    rootViewModel: RootViewModel = hiltViewModel()
) {
    val themeMode by rootViewModel.themeMode.collectAsStateWithLifecycle()
    val bridgeEnabled by rootViewModel.bridgeEnabled.collectAsStateWithLifecycle()

    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    val gate by rootViewModel.gate.collectAsStateWithLifecycle()
    val hasAccounts by rootViewModel.hasAccounts.collectAsStateWithLifecycle()

    FeedPilotTheme(darkTheme = darkTheme) {
        val context = LocalContext.current
        val notificationPermission = androidx.activity.compose.rememberLauncherForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
        ) { }
        var needsA11y by remember { mutableStateOf(false) }
        var a11ySkipped by rememberSaveable { mutableStateOf(false) }
        val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
        androidx.compose.runtime.DisposableEffect(lifecycleOwner, bridgeEnabled, gate) {
            fun refreshA11y() {
                needsA11y = gate == AuthGate.Ready && bridgeEnabled &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    !com.feedpilot.client.service.FeedPilotAccessibilityService.isServiceEnabled(context)
            }
            refreshA11y()
            val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                    refreshA11y()
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
        LaunchedEffect(bridgeEnabled, gate) {
            if (bridgeEnabled && Build.VERSION.SDK_INT >= 33 &&
                androidx.core.content.ContextCompat.checkSelfPermission(context,
                    android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                val preferences = context.getSharedPreferences("bridge_runtime", android.content.Context.MODE_PRIVATE)
                if (!preferences.getBoolean("notification_permission_requested", false)) {
                    preferences.edit().putBoolean("notification_permission_requested", true).apply()
                    notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }
        if (needsA11y && !a11ySkipped) {
            val (deviceGuideTitle, deviceGuideSteps) = remember { accessibilityGuideForDevice() }
            AlertDialog(
                onDismissRequest = { a11ySkipped = true },
                title = { Text("Enable Background Aliveness") },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            "For background aliveness on lock screen, enable FeedPilot in Accessibility Settings.",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = deviceGuideTitle,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                deviceGuideSteps.forEach { step ->
                                    Text(
                                        text = step,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { a11ySkipped = true }) {
                        Text("Skip")
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        }
                    }) {
                        Text("Open Settings")
                    }
                }
            )
        }
        val background = MaterialTheme.colorScheme.background
        LaunchedEffect(darkTheme, background) {
            val window = (context as? android.app.Activity)?.window ?: return@LaunchedEffect
            if (Build.VERSION.SDK_INT < 35) {
                @Suppress("DEPRECATION")
                window.statusBarColor = android.graphics.Color.TRANSPARENT
                @Suppress("DEPRECATION")
                window.navigationBarColor = background.toArgb()
            }
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = !darkTheme
                isAppearanceLightNavigationBars = !darkTheme
            }
        }
        LaunchUpdateDialog()
        AppGuardBannerDialog()
        when (gate) {
            AuthGate.Ready -> MainScreenLayout(
                hasAccounts = hasAccounts,
                bridgeEnabled = bridgeEnabled,
                launchDestination = launchDestination,
                onLaunchDestinationConsumed = onLaunchDestinationConsumed
            )
            AuthGate.Checking -> AuthCheckingScreen()
            AuthGate.Offline -> AuthOfflineScreen(onRetry = rootViewModel::authenticate)
        }
    }
}

@Composable
private fun AuthCheckingScreen() {
    Box(
        Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        MaterialTheme.colorScheme.background,
                        MaterialTheme.colorScheme.surface
                    )
                )
            )
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(24.dp)
    ) {
        // Middle Section: Glassy Card + App Emblem + App Name in Premium Typography + Glassy Ring Loader
        Column(
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            // Glassy Container with 3D App Icon
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                border = androidx.compose.foundation.BorderStroke(
                    1.5.dp,
                    AppTheme.brand.orange.copy(alpha = 0.4f)
                ),
                shadowElevation = 8.dp
            ) {
                Box(
                    modifier = Modifier.padding(20.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_launcher_foreground),
                        contentDescription = "FeedPilot Logo",
                        modifier = Modifier.size(80.dp)
                    )
                }
            }

            Spacer(Modifier.height(24.dp))

            // App Name in Premium Font & Typography
            Text(
                text = "FeedPilot",
                fontWeight = FontWeight.Black,
                fontSize = 32.sp,
                color = MaterialTheme.colorScheme.onBackground,
                letterSpacing = 1.5.sp
            )

            Spacer(Modifier.height(24.dp))

            // Glassy Loader Ring Container
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.75f),
                border = androidx.compose.foundation.BorderStroke(1.dp, AppTheme.brand.orange.copy(alpha = 0.35f)),
                shadowElevation = 3.dp
            ) {
                Box(
                    modifier = Modifier.padding(12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    androidx.compose.material3.CircularProgressIndicator(
                        modifier = Modifier.size(32.dp),
                        color = AppTheme.brand.orange,
                        strokeWidth = 3.5.dp
                    )
                }
            }
        }

        // Bottom Section: Printed Version Badge (Red Box Location)
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                border = androidx.compose.foundation.BorderStroke(0.8.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
            ) {
                Text(
                    text = "v${BuildConfig.VERSION_NAME}",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                )
            }
        }
    }
}

@Composable
private fun AuthOfflineScreen(onRetry: () -> Unit) {
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(15_000)
            onRetry()
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("FeedPilot is opening", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = MaterialTheme.colorScheme.onBackground)
            Text(
                "Server connection is unavailable right now. You can retry, or the app will reconnect automatically.",
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Box(
                Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(AppTheme.brand.orange)
                    .clickable(onClick = onRetry)
                    .padding(horizontal = 32.dp, vertical = 12.dp)
            ) {
                Text("Retry", fontWeight = FontWeight.Bold, color = androidx.compose.ui.graphics.Color.Black)
            }
        }
    }
}

/** Screens that are part of linking an account, so an empty account list must not redirect off them. */
private val LOGIN_ROUTES = setOf(
    Routes.SPLASH,
    Routes.START,
    Routes.ADD_ACCOUNT,
    Routes.ADD_ACCOUNT_CSV_IMPORT,
    Routes.ACCOUNT_LOGIN,
    Routes.WEB_LOGIN,
    Routes.VERIFY_CODE
)

@Composable
private fun MainScreenLayout(
    hasAccounts: Boolean?,
    bridgeEnabled: Boolean,
    launchDestination: String?,
    onLaunchDestinationConsumed: () -> Unit
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination

    val tabs = BottomTab.entries.filter { it != BottomTab.Bridge || bridgeEnabled }
    LaunchedEffect(bridgeEnabled, currentRoute?.route) {
        if (!bridgeEnabled && currentRoute?.route == Routes.BRIDGE_LOGS) {
            navController.navigate(Routes.TASKS) { popUpTo(Routes.TASKS); launchSingleTop = true }
        }
    }
    val onTab = currentRoute?.hierarchy?.any { dest ->
        tabs.any { it.route == dest.route }
    } == true

    LaunchedEffect(hasAccounts, currentRoute?.route) {
        val route = currentRoute?.route ?: return@LaunchedEffect
        when {
            // Only a list that has been read and is empty means "no account". While it is still
            // null nothing is known yet, and redirecting on that threw signed-in users out.
            hasAccounts == false && route !in LOGIN_ROUTES ->
                navController.navigate(Routes.START) { popUpTo(0) { inclusive = true } }

            // The account can also show up after the splash already handed off to Start � the
            // rows are read off disk asynchronously. Move on instead of stranding the user on a
            // login screen for an account that is linked.
            hasAccounts == true && route == Routes.START ->
                navController.navigate(Routes.TASKS) { popUpTo(0) { inclusive = true } }
        }
    }

    LaunchedEffect(launchDestination, bridgeEnabled) {
        when (launchDestination) {
            Routes.BRIDGE_LOGS -> {
                if (bridgeEnabled) {
                    navController.navigate(Routes.BRIDGE_LOGS) { launchSingleTop = true }
                    onLaunchDestinationConsumed()
                }
            }
            Routes.CSV_IMPORT_STATUS -> {
                navController.navigate(Routes.ADD_ACCOUNT_CSV_IMPORT) {
                    launchSingleTop = true
                }
                onLaunchDestinationConsumed()
            }
        }
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        if (onTab) com.feedpilot.client.ui.components.BridgeModeBadge()
        Box(
            Modifier
                .weight(1f)
                .then(if (onTab) Modifier.consumeWindowInsets(WindowInsets.statusBars) else Modifier)
                .swipeBetweenBottomTabs(navController, currentRoute?.route, tabs)
        ) {
            NavHost(navController = navController, startDestination = Routes.SPLASH) {
                composable(Routes.SPLASH) {
                    var splashComplete by remember { mutableStateOf(false) }

                    // Hold the splash until the account list is actually known, otherwise the
                    // hand-off races the disk read and sends a signed-in user to Start. If the
                    // read stalls, fall through to Start rather than sitting here forever � the
                    // effect re-runs the moment the real value lands.
                    LaunchedEffect(splashComplete, hasAccounts) {
                        if (!splashComplete) return@LaunchedEffect
                        if (hasAccounts == null) {
                            delay(1_500)
                            navController.navigate(Routes.START) {
                                popUpTo(Routes.SPLASH) { inclusive = true }
                            }
                            return@LaunchedEffect
                        }
                        val target = if (hasAccounts == true) Routes.TASKS else Routes.START
                        navController.navigate(target) {
                            popUpTo(Routes.SPLASH) { inclusive = true }
                        }
                    }

                    SplashScreen(onSplashComplete = { splashComplete = true })
                }
                composable(Routes.START) {
                    StartScreen(
                        onNavigateToLogin = {
                            navController.navigate(Routes.ADD_ACCOUNT)
                        }
                    )
                }
                composable(Routes.TASKS) {
                    TasksScreen(
                        onSettings = { navController.navigate(Routes.SETTINGS) },
                        onUpgrade = { navController.navigate(Routes.UPGRADE) },
                        onAddAccount = { navController.navigate(Routes.ADD_ACCOUNT) },
                        onLeaderboard = { navController.navigate(Routes.LEADERBOARD) },
                        onWithdraw = { navController.navigate(Routes.WITHDRAW) },
                        onOpenSession = { accountId -> navController.navigate(Routes.sessionViewer(accountId)) }
                    )
                }
                composable(
                    Routes.SESSION_VIEWER,
                    arguments = listOf(androidx.navigation.navArgument("accountId") {
                        type = androidx.navigation.NavType.StringType
                    })
                ) { backStackEntry ->
                    val accountId = backStackEntry.arguments?.getString("accountId").orEmpty()
                    com.feedpilot.client.feature.accounts.SessionViewerScreen(
                        accountId = accountId,
                        onBack = { navController.popBackStack() }
                    )
                }
                composable(Routes.FOLLOWERS) {
                    FollowersScreen(
                        onSettings = { navController.navigate(Routes.SETTINGS) },
                        onWithdraw = { navController.navigate(Routes.WITHDRAW) }
                    )
                }
                composable(Routes.POSTS) {
                    PostsScreen(
                        onSettings = { navController.navigate(Routes.SETTINGS) },
                        onWithdraw = { navController.navigate(Routes.WITHDRAW) }
                    )
                }
                composable(Routes.HANDLES) {
                    HandleScreen(
                        onSettings = { navController.navigate(Routes.SETTINGS) },
                        onWithdraw = { navController.navigate(Routes.WITHDRAW) }
                    )
                }
                composable(Routes.ORDERS) {
                    OrdersScreen(
                        onSettings = { navController.navigate(Routes.SETTINGS) },
                        onHistory = { navController.navigate(Routes.HISTORY) },
                        onWithdraw = { navController.navigate(Routes.WITHDRAW) }
                    )
                }
                composable(Routes.MORE) {
                    MoreScreen(
                        onSettings = { navController.navigate(Routes.SETTINGS) },
                        onWithdraw = { navController.navigate(Routes.WITHDRAW) },
                        onReferral = { navController.navigate(Routes.REFERRAL) }
                    )
                }
                composable(Routes.REFERRAL) {
                    com.feedpilot.client.feature.referral.ReferralScreen(
                        onBack = { navController.popBackStack() }
                    )
                }
                composable(Routes.WITHDRAW) {
                    WithdrawScreen(
                        onBack = { navController.popBackStack() },
                        onTransfer = { navController.navigate(Routes.TRANSFER) }
                    )
                }
                composable(Routes.TRANSFER) {
                    TransferScreen(onBack = { navController.popBackStack() })
                }
                composable(Routes.BRIDGE_LOGS) {
                    if (bridgeEnabled) com.feedpilot.client.feature.bridge.BridgeLogsScreen()
                }
                composable(Routes.DEVICES) {
                    com.feedpilot.client.feature.devices.DevicesScreen(
                        onSettings = { navController.navigate(Routes.SETTINGS) }
                    )
                }
                composable(Routes.SETTINGS) {
                    SettingsScreen(
                        onBack = { navController.popBackStack() },
                        onLogin = { navController.navigate(Routes.ADD_ACCOUNT) },
                        onHistory = { navController.navigate(Routes.HISTORY) },
                        onTransfer = { navController.navigate(Routes.TRANSFER) },
                        onReferral = { navController.navigate(Routes.REFERRAL) }
                    )
                }
                composable(Routes.HISTORY) {
                    HistoryScreen(onBack = { navController.popBackStack() })
                }
                composable(Routes.LEADERBOARD) {
                    LeaderboardScreen(onBack = { navController.popBackStack() })
                }
                composable(Routes.UPGRADE) {
                    UpgradeScreen(onBack = { navController.popBackStack() })
                }
                composable(Routes.ADD_ACCOUNT) {
                    AddAccountScreen(
                        onBack = { navController.popBackStack() },
                        onWebLogin = { twoFactorSecret ->
                            navController.currentBackStackEntry
                                ?.savedStateHandle
                                ?.set("web_login_totp_secret", twoFactorSecret)
                            navController.navigate(Routes.WEB_LOGIN)
                        },
                        onAccountAdded = {
                            navController.navigate(Routes.TASKS) {
                                popUpTo(Routes.START) { inclusive = true }
                            }
                        }
                    )
                }
                composable(Routes.ADD_ACCOUNT_CSV_IMPORT) {
                    AddAccountScreen(
                        openLoginTab = true,
                        onBack = { navController.popBackStack() },
                        onWebLogin = { twoFactorSecret ->
                            navController.currentBackStackEntry
                                ?.savedStateHandle
                                ?.set("web_login_totp_secret", twoFactorSecret)
                            navController.navigate(Routes.WEB_LOGIN)
                        },
                        onAccountAdded = {
                            navController.navigate(Routes.TASKS) {
                                popUpTo(Routes.START) { inclusive = true }
                            }
                        }
                    )
                }
                composable(Routes.WEB_LOGIN) {
                    val addAccountViewModel: com.feedpilot.client.feature.accounts.AddAccountViewModel = hiltViewModel()
                    val addState by addAccountViewModel.state.collectAsStateWithLifecycle()
                    val webLoginTotpSecret = navController.previousBackStackEntry
                        ?.savedStateHandle
                        ?.get<String>("web_login_totp_secret")
                        .orEmpty()

                    // Only leave the screen once the account is actually stored. Navigating as
                    // soon as the session arrived meant a failed link still landed on Tasks with
                    // no account and no explanation.
                    LaunchedEffect(addState.saved) {
                        if (addState.saved) {
                            navController.navigate(Routes.TASKS) {
                                popUpTo(Routes.START) { inclusive = true }
                            }
                        }
                    }

                    com.feedpilot.client.feature.login.WebLoginScreen(
                        onBack = { navController.popBackStack() },
                        onSessionCaptured = { username, cookies ->
                            addAccountViewModel.saveWebSession(cookies, username)
                        },
                        twoFactorSecret = webLoginTotpSecret,
                        errorMessage = addState.error
                    )
                }
                composable(Routes.ACCOUNT_LOGIN) {
                    AccountLoginScreen(
                        onBack = { navController.popBackStack() },
                        onContinueToVerify = { navController.navigate(Routes.VERIFY_CODE) }
                    )
                }
                composable(Routes.VERIFY_CODE) {
                    VerifyCodeScreen(
                        destination = "your email",
                        onBack = { navController.popBackStack() },
                        onVerified = { navController.popBackStack() }
                    )
                }
            }
        }

        if (onTab) {
            BottomNavBar(navController, currentRoute?.route, tabs)
        }
    }
}

@Composable
private fun BottomNavBar(navController: NavHostController, currentRoute: String?, tabs: List<BottomTab>) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
            .background(AppTheme.brand.navBar)
            .navigationBarsPadding()
            .padding(vertical = 10.dp)
    ) {
        tabs.forEach { tab ->
            val selected = currentRoute == tab.route
            val color = if (selected) AppTheme.brand.onNavSelected else AppTheme.brand.onNavUnselected
            Column(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .clickableTab {
                        if (!selected) {
                            navController.navigate(tab.route) {
                                // The graph's *technical* start destination is Splash, but Splash
                                // is removed from the back stack (popUpTo(SPLASH){inclusive=true})
                                // the moment it hands off. Once that happens, popUpTo(startDestination)
                                // references a destination that no longer exists on the stack �
                                // Navigation Compose treats that as a no-op rather than an error, so
                                // every tab switch was just appending to the stack forever instead of
                                // trimming it. That's what made back navigation walk through the
                                // entire tab-switch history (and every pushed screen along the way)
                                // instead of just exiting once back at the home tab. Tasks is the
                                // real, permanent home for the bottom nav � it's never removed once
                                // reached, so anchoring here actually works.
                                popUpTo(Routes.TASKS) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        }
                    }
                    .padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(tab.icon, contentDescription = tab.label, tint = color)
                Spacer(Modifier.height(2.dp))
                Text(
                    tab.label,
                    color = color,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                )
            }
        }
    }
}

private fun Modifier.clickableTab(onClick: () -> Unit): Modifier =
    this.clickable(onClick = onClick)

private fun Modifier.swipeBetweenBottomTabs(
    navController: NavHostController,
    currentRoute: String?,
    tabs: List<BottomTab>
): Modifier {
    val tabIndex = tabs.indexOfFirst { it.route == currentRoute }
    if (tabIndex == -1) return this

    return this.pointerInput(currentRoute, tabs) {
        var totalDrag = 0f
        detectHorizontalDragGestures(
            onDragStart = { totalDrag = 0f },
            onHorizontalDrag = { change, dragAmount ->
                totalDrag += dragAmount
                change.consume()
            },
            onDragEnd = {
                val threshold = size.width * 0.18f
                if (abs(totalDrag) <= threshold) return@detectHorizontalDragGestures

                val targetIndex = if (totalDrag < 0f) tabIndex + 1 else tabIndex - 1
                tabs.getOrNull(targetIndex)?.let { tab ->
                    navController.navigate(tab.route) {
                        popUpTo(Routes.TASKS) { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                }
            },
            onDragCancel = { totalDrag = 0f }
        )
    }
}

private fun accessibilityGuideForDevice(): Pair<String, List<String>> {
    val manufacturer = Build.MANUFACTURER.orEmpty().trim()
    val brand = Build.BRAND.orEmpty().trim()
    val model = Build.MODEL.orEmpty().trim()
    val vendor = "$manufacturer $brand".lowercase()
    val deviceTitle = listOf(manufacturer, model).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "This Device" }

    val steps = when {
        vendor.contains("xiaomi") || vendor.contains("redmi") || vendor.contains("poco") -> listOf(
            "1. Tap \"Open Settings\" below.",
            "2. Open \"Downloaded apps\" (or \"More downloaded services\").",
            "3. Tap \"FeedPilot\" and turn ON \"Use FeedPilot\".",
            "4. If blocked by Restricted Settings: open Settings → Apps → Manage apps → FeedPilot → ⋮ (top-right) → \"Allow restricted settings\", then repeat steps 1–3."
        )
        vendor.contains("samsung") -> listOf(
            "1. Tap \"Open Settings\" below.",
            "2. Tap \"Installed apps\" (or \"Installed services\").",
            "3. Select \"FeedPilot\", toggle it ON, and tap \"Allow\".",
            "4. If greyed out: open Settings → Apps → FeedPilot → ⋮ (top-right) → \"Allow restricted settings\", then repeat steps 1–3."
        )
        vendor.contains("oppo") || vendor.contains("realme") -> listOf(
            "1. Tap \"Open Settings\" below.",
            "2. Go to \"Downloaded apps\" (or Accessibility → \"Downloaded services\").",
            "3. Select \"FeedPilot\", turn it ON, and tap \"Allow\".",
            "4. If restricted: open Settings → Apps → App management → FeedPilot → ⋮ (top-right) → \"Allow restricted settings\"."
        )
        vendor.contains("oneplus") -> listOf(
            "1. Tap \"Open Settings\" below.",
            "2. Open \"Downloaded apps\" under Accessibility.",
            "3. Tap \"FeedPilot\", toggle ON, and confirm \"Allow\".",
            "4. If restricted: open Settings → Apps → App management → FeedPilot → ⋮ → \"Allow restricted settings\"."
        )
        vendor.contains("vivo") || vendor.contains("iqoo") -> listOf(
            "1. Tap \"Open Settings\" below.",
            "2. Scroll to \"Downloaded services\" or \"Installed services\".",
            "3. Select \"FeedPilot\", toggle ON, and tap \"Allow\".",
            "4. If restricted: open Settings → Apps → See all apps → FeedPilot → ⋮ → \"Allow restricted settings\"."
        )
        else -> listOf(
            "1. Tap \"Open Settings\" below.",
            "2. Scroll to \"Downloaded apps\" and select \"FeedPilot\".",
            "3. Turn ON \"Use FeedPilot\" and tap \"Allow\".",
            "4. If restricted on Android 13+: open Settings → Apps → FeedPilot → ⋮ (top-right) → \"Allow restricted settings\", then repeat steps 1–3."
        )
    }
    return "How to enable on $deviceTitle" to steps
}