package com.maheshtechnicals.mitoolplus.ui.navigation

import androidx.compose.foundation.layout.padding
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

sealed class Route(val path: String, val label: String, val icon: ImageVector) {
    data object Dashboard : Route("dashboard", "Home", Icons.Rounded.SpaceDashboard)
    data object Unlock : Route("unlock", "Unlock", Icons.Rounded.LockOpen)
    data object Flash : Route("flash", "Flash", Icons.Rounded.FlashOn)
    data object Universal : Route("universal", "Universal", Icons.Rounded.DeveloperBoard)
    data object Settings : Route("settings", "Settings", Icons.Rounded.Tune)
    data object Assistant : Route("assistant", "Mi Assistant", Icons.Rounded.SystemUpdate)
    data object Community : Route("community", "Mi Apply", Icons.Rounded.VerifiedUser)
    data object Extractor : Route("extractor", "Extractor", Icons.Rounded.CloudDownload)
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

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            if (currentRoute in topLevelTabs.map { it.path }) {
                NavigationBar {
                    topLevelTabs.forEach { tab ->
                        NavigationBarItem(
                            selected = currentRoute == tab.path,
                            onClick = { navigateToTab(tab.path) },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label) }
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Route.Dashboard.path,
            modifier = Modifier.padding(innerPadding)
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
                    onOpenExtractor = { navController.navigate(Route.Extractor.path) }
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
                    onStartFlash = viewModel::startFastbootFlash,
                    onPauseFlash = viewModel::pauseFastbootFlash,
                    onResumeFlash = viewModel::resumeFastbootFlash,
                    onCancelFlash = viewModel::cancelFastbootFlash
                )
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
                    account = account,
                    onThemeChange = viewModel::setThemeMode,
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
