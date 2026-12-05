package com.miforge.mitool.ui.navigation

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.*
import com.miforge.mitool.viewmodel.MiToolViewModel
import com.miforge.mitool.ui.screens.*

sealed class Route(val path: String, val label: String, val icon: ImageVector) {
    data object Dashboard : Route("dashboard", "Home", Icons.Rounded.SpaceDashboard)
    data object Unlock : Route("unlock", "Unlock", Icons.Rounded.LockOpen)
    data object Flash : Route("flash", "Flash", Icons.Rounded.FlashOn)
    data object Settings : Route("settings", "Settings", Icons.Rounded.Tune)
    data object Assistant : Route("assistant", "Mi Assistant", Icons.Rounded.SystemUpdate)
    data object Community : Route("community", "Mi Apply", Icons.Rounded.VerifiedUser)
    data object Extractor : Route("extractor", "Extractor", Icons.Rounded.CloudDownload)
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

    val topLevelTabs = listOf(Route.Dashboard, Route.Unlock, Route.Flash, Route.Settings)
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            if (currentRoute in topLevelTabs.map { it.path }) {
                NavigationBar {
                    topLevelTabs.forEach { tab ->
                        NavigationBarItem(
                            selected = currentRoute == tab.path,
                            onClick = {
                                navController.navigate(tab.path) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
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
                    onOpenUnlock = { navController.navigate(Route.Unlock.path) },
                    onOpenFlash = { navController.navigate(Route.Flash.path) },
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
                    onSignIn = viewModel::signInMiAccount,
                    onSignOut = viewModel::signOutMiAccount,
                    onScanUsb = viewModel::scanUsbDevices,
                    onFetchToken = viewModel::fetchUnlockTokenAndVerify
                )
            }

            composable(Route.Flash.path) {
                FlashScreen(
                    device = device,
                    state = flashState,
                    onRomSelected = viewModel::selectFastbootRom,
                    onModeChanged = viewModel::setFlashMode,
                    onStartFlash = viewModel::startFastbootFlash
                )
            }

            composable(Route.Assistant.path) {
                AssistantScreen(
                    device = device,
                    state = assistantState,
                    onRomSelected = viewModel::selectRecoveryRom,
                    onStartSideload = viewModel::startAssistantSideload,
                    onBack = { navController.popBackStack() }
                )
            }

            composable(Route.Community.path) {
                CommunityApplyScreen(
                    state = communityState,
                    onCookieChange = viewModel::updateCommunityCookie,
                    onAutoSubmitChange = viewModel::setCommunityAutoSubmit,
                    onOffsetChange = viewModel::setCommunityOffset,
                    onSubmit = viewModel::submitCommunityRequest,
                    onBack = { navController.popBackStack() }
                )
            }

            composable(Route.Extractor.path) {
                ExtractorScreen(
                    state = extractorState,
                    onUrlChange = viewModel::updateExtractorUrl,
                    onSearchChange = viewModel::updateExtractorSearch,
                    onInspect = viewModel::inspectRemoteZip,
                    onToggleEntry = viewModel::toggleRemoteEntrySelection,
                    onExtractToUri = viewModel::extractSelectedToUri,
                    onBack = { navController.popBackStack() }
                )
            }

            composable(Route.Settings.path) {
                SettingsScreen(
                    themeMode = themeMode,
                    account = account,
                    onThemeChange = viewModel::setThemeMode,
                    onRegionChange = viewModel::updateRegion,
                    onSignOut = viewModel::signOutMiAccount
                )
            }
        }
    }
}
