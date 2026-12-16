package com.maheshtechnicals.mitoolplus.ui.navigation

import androidx.compose.foundation.layout.*
import androidx.compose.ui.Alignment
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import com.maheshtechnicals.mitoolplus.ui.theme.Dimens
import com.maheshtechnicals.mitoolplus.ui.components.MiSnackbarHost
import com.maheshtechnicals.mitoolplus.ui.components.MiAlertDialog
import com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger
import com.maheshtechnicals.mitoolplus.usb.UsbHub
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.*
import com.maheshtechnicals.mitoolplus.ui.screens.*
import com.maheshtechnicals.mitoolplus.universal.ui.UniversalHostScreen
import com.maheshtechnicals.mitoolplus.viewmodel.MiToolViewModel
import androidx.compose.ui.res.stringResource
import com.maheshtechnicals.mitoolplus.R

@Composable
private fun topLevelLabel(tab: Route): String = stringResource(
    when (tab) {
        Route.Dashboard -> R.string.nav_home
        Route.Unlock -> R.string.nav_unlock
        Route.Flash -> R.string.nav_flash
        Route.Universal -> R.string.nav_universal
        Route.Settings -> R.string.nav_settings
        else -> R.string.app_name
    }
)

sealed class Route(val path: String, val label: String, val icon: ImageVector) {
    data object Dashboard : Route("dashboard", "Home", Icons.Rounded.SpaceDashboard)
    data object Unlock : Route("unlock", "Unlock", Icons.Rounded.LockOpen)
    data object Flash : Route("flash", "Flash", Icons.Rounded.FlashOn)
    data object Universal : Route("universal", "Universal", Icons.Rounded.DeveloperBoard)
    data object Settings : Route("settings", "Settings", Icons.Rounded.Tune)
    data object Assistant : Route("assistant", "Mi Assistant", Icons.Rounded.SystemUpdate)
    data object Community : Route("community", "Mi Apply", Icons.Rounded.VerifiedUser)
    data object Extractor : Route("extractor", "Extractor", Icons.Rounded.CloudDownload)
    data object DownloadHub : Route("download_hub", "Download Hub", Icons.Rounded.CloudDownload)
    data object AllDownloads : Route("all_downloads", "My Downloads", Icons.Rounded.CloudDownload)
    data object RecoveryDownload : Route("recovery_download", "Custom Recovery", Icons.Rounded.CloudDownload)
    data object ModulesDownload : Route("modules_download", "Modules", Icons.Rounded.CloudDownload)
    data object RootDownload : Route("root_download", "Root Managers", Icons.Rounded.CloudDownload)
    data object RomDownload : Route("rom_download/{method}", "Download ROM", Icons.Rounded.CloudDownload) {
        fun go(method: String) = "rom_download/$method"
    }
    data object XiaomiLogin : Route("xiaomi_login", "Xiaomi Sign In", Icons.AutoMirrored.Rounded.Login)
}

@Composable
fun MiToolApp(viewModel: MiToolViewModel) {
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }

    val device by viewModel.deviceState.collectAsState()
    val account by viewModel.account.collectAsState()
    val unlockState by viewModel.unlockState.collectAsState()
    val flashState by viewModel.flashState.collectAsState()
    val assistantState by viewModel.assistantState.collectAsState()
    val communityState by viewModel.communityState.collectAsState()
    val extractorState by viewModel.extractorState.collectAsState()
    val themeMode by viewModel.themeMode.collectAsState()
    val snackbarMsg by viewModel.snackbarMessage.collectAsState()

    LaunchedEffect(Unit) { com.maheshtechnicals.mitoolplus.core.AppUpdater.check(silent = true) }
    com.maheshtechnicals.mitoolplus.ui.components.UpdateDialogHost()

    LaunchedEffect(snackbarMsg) {
        if (snackbarMsg != null) {
            snackbarHostState.showSnackbar(snackbarMsg!!)
            viewModel.clearSnackbar()
        }
    }

    val topLevelTabs = listOf(Route.Dashboard, Route.Unlock, Route.Flash, Route.Universal, Route.Settings)
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route

    val navigateToTab: (String) -> Unit = { routePath ->
        navController.navigate(routePath) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    val openXiaomiLogin: () -> Unit = {
        navController.navigate(Route.XiaomiLogin.path) {
            launchSingleTop = true
        }
    }

    val romHandoff: (android.net.Uri, String, com.maheshtechnicals.mitoolplus.core.DlKind) -> Unit = { uri, name, kind ->
                    // Consumption-time guard: only a file that passed its checksum may reach the flasher/Assistant.
                    val ok = com.maheshtechnicals.mitoolplus.core.RomDownloader.tasks.value.any { it.file.name == name && it.usable }
                    if (ok) if (kind == com.maheshtechnicals.mitoolplus.core.DlKind.RECOVERY_ROM) {
                        viewModel.selectRecoveryRom(uri, name)
                        navController.popBackStack()
                        if (navController.currentDestination?.route != Route.Assistant.path) navController.navigate(Route.Assistant.path) { launchSingleTop = true }
                    } else {
                        viewModel.selectFastbootRom(uri, name, false)
                        navController.popBackStack()
                        if (navController.currentDestination?.route != Route.Flash.path) navigateToTab(Route.Flash.path)
                    }
                }

    val isWide = LocalConfiguration.current.screenWidthDp >= 720
    val activity = LocalActivity.current
    val usbBusy by UsbHub.isBusy.collectAsState()
    var showExitDialog by remember { mutableStateOf(false) }
    BackHandler(enabled = currentRoute == Route.Dashboard.path) { showExitDialog = true }
    if (showExitDialog) {
        MiAlertDialog(
            onDismissRequest = { showExitDialog = false },
            accent = if (usbBusy) StatusDanger else MaterialTheme.colorScheme.primary,
            icon = {
                Icon(
                    if (usbBusy) Icons.Rounded.WarningAmber else Icons.Rounded.ExitToApp,
                    contentDescription = null,
                    tint = if (usbBusy) StatusDanger else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
            },
            title = { Text(if (usbBusy) "Operation in progress" else "Exit Mi Tool Plus?") },
            text = {
                Text(
                    if (usbBusy) "A USB flash or sideload is still running. Leaving now may interrupt it and leave your device in an unstable state."
                    else "Make sure your device is safely disconnected before you close the app."
                )
            },
            dismissButton = { TextButton(onClick = { showExitDialog = false }) { Text("Stay") } },
            confirmButton = {
                Button(
                    onClick = { showExitDialog = false; activity?.finish() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (usbBusy) StatusDanger else MaterialTheme.colorScheme.primary,
                        contentColor = androidx.compose.ui.graphics.Color.White
                    )
                ) { Text(if (usbBusy) "Exit anyway" else "Exit") }
            }
        )
    }
    val showNav = currentRoute in topLevelTabs.map { it.path }

    Scaffold(
        snackbarHost = { MiSnackbarHost(snackbarHostState) },
        bottomBar = {
            if (showNav && !isWide) {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 0.dp,
                    border = androidx.compose.foundation.BorderStroke(
                        1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .windowInsetsPadding(NavigationBarDefaults.windowInsets)
                            .fillMaxWidth()
                            .height(60.dp)
                            .selectableGroup(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        topLevelTabs.forEach { tab ->
                            NavigationBarItem(
                                selected = currentRoute == tab.path,
                                onClick = { navigateToTab(tab.path) },
                                icon = { Icon(tab.icon, contentDescription = topLevelLabel(tab), modifier = Modifier.size(22.dp)) },
                                label = { Text(topLevelLabel(tab), style = MaterialTheme.typography.labelMedium, maxLines = 1) },
                                alwaysShowLabel = true,
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.primary,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            )
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
      Row(Modifier.padding(innerPadding).fillMaxSize()) {
        if (showNav && isWide) {
            NavigationRail(
                containerColor = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxHeight().verticalScroll(rememberScrollState())
            ) {
                topLevelTabs.forEach { tab ->
                    NavigationRailItem(
                        selected = currentRoute == tab.path,
                        onClick = { navigateToTab(tab.path) },
                        icon = { Icon(tab.icon, contentDescription = topLevelLabel(tab), modifier = Modifier.size(22.dp)) },
                        label = { Text(topLevelLabel(tab), style = MaterialTheme.typography.labelMedium, maxLines = 1) },
                        alwaysShowLabel = false,
                        colors = NavigationRailItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.primary,
                            selectedTextColor = MaterialTheme.colorScheme.primary,
                            indicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                        )
                    )
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
        NavHost(
            navController = navController,
            startDestination = Route.Dashboard.path,
            modifier = Modifier.widthIn(max = Dimens.MaxContentWidth).fillMaxSize()
        ) {
            composable(Route.Dashboard.path) {
                DashboardScreen(
                    device = device,
                    account = account,
                    onScanUsb = viewModel::scanUsbDevices,
                    onRebootSystem = { viewModel.rebootDevice("") },
                    onRebootFastboot = { viewModel.rebootDevice("bootloader") },
                    onOpenWebLogin = openXiaomiLogin,
                    onOpenUnlock = { navigateToTab(Route.Unlock.path) },
                    onOpenFlash = { navigateToTab(Route.Flash.path) },
                    onOpenUniversal = { navigateToTab(Route.Universal.path) },
                    onOpenAssistant = { navController.navigate(Route.Assistant.path) },
                    onOpenCommunity = { navController.navigate(Route.Community.path) },
                    onOpenExtractor = { navController.navigate(Route.Extractor.path) },
                    onOpenDownloadHub = { navController.navigate(Route.DownloadHub.path) { launchSingleTop = true } }
                )
            }

            composable(Route.Unlock.path) {
                UnlockScreen(
                    device = device,
                    account = account,
                    state = unlockState,
                    onOpenWebLogin = openXiaomiLogin,
                    onRefreshUnlockSession = viewModel::refreshUnlockSession,
                    onRegionChange = viewModel::updateRegion,
                    onSignOut = viewModel::signOutMiAccount,
                    onScanUsb = viewModel::scanUsbDevices,
                    onFetchTokenAndUnlock = viewModel::fetchUnlockTokenAndVerify,
                    onTokenCopied = { viewModel.showMessage("Unlock token copied to clipboard") }
                )
            }

            composable(Route.Flash.path) {
                FlashScreen(
                    device = device,
                    state = flashState,
                    onRomSelected = viewModel::selectFastbootRom,
                    onModeChanged = viewModel::setFlashMode,
                    onAutoRebootChanged = viewModel::setAutoReboot,
                    onSinglePartitionChanged = viewModel::setSinglePartitionName,
                    onOpenAssistantForRecoveryRom = {
                        viewModel.handoffSelectedRomToAssistant()
                        navController.navigate(Route.Assistant.path)
                    },
                    onOpenUniversalFlasher = { navigateToTab(Route.Universal.path) },
                    onOpenRomDownload = { navController.navigate(Route.RomDownload.go("Fastboot")) { launchSingleTop = true } },
                    onStartFlash = viewModel::startFastbootFlash,
                    onPauseFlash = viewModel::pauseFastbootFlash,
                    onResumeFlash = viewModel::resumeFastbootFlash,
                    onCancelFlash = viewModel::cancelFastbootFlash
                )
            }

            composable(
                Route.RomDownload.path,
                arguments = listOf(androidx.navigation.navArgument("method") { type = androidx.navigation.NavType.StringType })
            ) { entry ->
                RomDownloadScreen(
                    initialQuery = device.codename.takeIf { it.isNotBlank() && it != "—" }.orEmpty(),
                    initialMethod = entry.arguments?.getString("method").orEmpty(),
                    onBack = { navController.popBackStack() },
                    onUseRom = romHandoff
                )
            }

            composable(Route.DownloadHub.path) {
                com.maheshtechnicals.mitoolplus.ui.screens.DownloadHubScreen(
                    onBack = { navController.popBackStack() },
                    onOpenFastboot = { navController.navigate(Route.RomDownload.go("Fastboot")) { launchSingleTop = true } },
                    onOpenRecoveryRom = { navController.navigate(Route.RomDownload.go("Recovery")) { launchSingleTop = true } },
                    onOpenCustomRecovery = { navController.navigate(Route.RecoveryDownload.path) { launchSingleTop = true } },
                    onOpenRoot = { navController.navigate(Route.RootDownload.path) { launchSingleTop = true } },
                    onOpenModules = { navController.navigate(Route.ModulesDownload.path) { launchSingleTop = true } },
                    onOpenDownloads = { navController.navigate(Route.AllDownloads.path) { launchSingleTop = true } }
                )
            }
            composable(Route.AllDownloads.path) {
                com.maheshtechnicals.mitoolplus.ui.screens.AllDownloadsScreen(
                    onBack = { navController.popBackStack() },
                    onUseRom = romHandoff
                )
            }
            composable(Route.RecoveryDownload.path) {
                com.maheshtechnicals.mitoolplus.ui.screens.RecoveryDownloadScreen(
                    initialQuery = device.codename.takeIf { it.isNotBlank() && it != "—" }.orEmpty(),
                    onBack = { navController.popBackStack() }
                )
            }
            composable(Route.ModulesDownload.path) {
                com.maheshtechnicals.mitoolplus.ui.screens.ModulesDownloadScreen(onBack = { navController.popBackStack() })
            }
            composable(Route.RootDownload.path) {
                com.maheshtechnicals.mitoolplus.ui.screens.RootManagerScreen(onBack = { navController.popBackStack() })
            }

            composable(Route.Universal.path) {
                UniversalHostScreen(
                    onOpenMiAssistant = { navController.navigate(Route.Assistant.path) },
                    onMessage = viewModel::showMessage
                )
            }

            composable(Route.Assistant.path) {
                AssistantScreen(
                    device = device,
                    state = assistantState,
                    onScanUsb = viewModel::scanUsbDevices,
                    onReadDeviceInfo = viewModel::readAssistantDeviceInfo,
                    onCheckAllowedRoms = viewModel::checkAllowedOfficialRoms,
                    onSideloadModeChange = viewModel::setAssistantSideloadMode,
                    onRomSelected = viewModel::selectRecoveryRom,
                    onStartSideload = viewModel::startAssistantSideload,
                    onCancelSideload = viewModel::cancelAssistantSideload,
                    onResolveErase = viewModel::resolveAssistantErase,
                    onOpenRomDownload = { navController.navigate(Route.RomDownload.go("Recovery")) { launchSingleTop = true } },
                    onRunUtilityCommand = viewModel::runAssistantUtilityCommand,
                    onShowMessage = viewModel::showMessage,
                    onBack = { navController.popBackStack() }
                )
            }

            composable(Route.Community.path) {
                CommunityApplyScreen(
                    state = communityState,
                    account = account,
                    currentBeijingMsProvider = viewModel::currentBeijingMs,
                    onOpenWebLogin = openXiaomiLogin,
                    onCookieChange = viewModel::updateCommunityCookie,
                    onRevealPress = viewModel::revealTokenTemporarily,
                    onRevealRelease = viewModel::hideRevealedToken,
                    onClearToken = viewModel::signOutMiAccount,
                    onCheckStatus = viewModel::checkCommunityStatus,
                    onSyncNtp = viewModel::syncNtpClock,
                    onConfirmDeviceClockFallback = viewModel::confirmDeviceClockFallback,
                    onMeasureLatency = viewModel::measureApiLatency,
                    onProfileSelect = viewModel::setTimingProfile,
                    onCustomTimingsSave = viewModel::setCustomTimings,
                    onNtpServerSelect = viewModel::setNtpServer,
                    onBurstCountChange = viewModel::setBurstCount,
                    onBurstIntervalChange = viewModel::setBurstIntervalMs,
                    onToggle12Hour = viewModel::setUse12HourClock,
                    onToggleMillis = viewModel::setShowMilliseconds,
                    onToggleKeepScreenOn = viewModel::setKeepScreenOn,
                    onSubmitNow = viewModel::submitCommunityRequest,
                    onArmBurst = viewModel::armApplyBurst,
                    onCancelRun = viewModel::cancelArmedAutoSubmit,
                    onDismissResult = viewModel::dismissApplyResult,
                    onStartUnlockWait = viewModel::startUnlockWait,
                    onClearUnlockWait = viewModel::clearUnlockWait,
                    onDeleteHistoryRun = viewModel::deleteHistoryRun,
                    onCopyLogs = viewModel::copyRedactedApplyLogs,
                    onClearLogs = viewModel::clearApplyLogs,
                    onShowMessage = viewModel::showMessage,
                    onBack = { navController.popBackStack() }
                )
            }

            composable(Route.Extractor.path) {
                ExtractorScreen(
                    state = extractorState,
                    onUrlChange = viewModel::updateExtractorUrl,
                    onSearchChange = viewModel::updateExtractorSearch,
                    onFilterChange = viewModel::updateExtractorFilter,
                    onTabSelect = viewModel::selectExtractorTab,
                    onInspect = viewModel::inspectRemoteZip,
                    onCancel = viewModel::cancelExtractorOperation,
                    onSelectEntry = viewModel::selectRemoteEntry,
                    onSelectPartition = viewModel::selectPayloadPartition,
                    onExtractToUri = viewModel::extractSelectedToUri,
                    onShowMessage = viewModel::showMessage,
                    onBack = { navController.popBackStack() }
                )
            }

            composable(Route.Settings.path) {
                SettingsScreen(
                    themeMode = themeMode,
                    appLanguage = viewModel.appLanguage.collectAsState().value,
                    account = account,
                    onThemeChange = viewModel::setThemeMode,
                    onLanguageChange = viewModel::setAppLanguage,
                    onRegionChange = viewModel::updateRegion,
                    onOpenWebLogin = openXiaomiLogin,
                    onSignOut = viewModel::signOutMiAccount
                )
            }

            composable(Route.XiaomiLogin.path) {
                XiaomiLoginScreen(
                    onLoginSuccess = viewModel::completeWebViewLogin,
                    onBack = { navController.popBackStack() }
                )
            }
        }
        }
      }
    }
}
