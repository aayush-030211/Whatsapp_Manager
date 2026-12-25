package com.synapse.wa.ui.navigation

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.synapse.wa.brain.BrainScreen
import com.synapse.wa.brain.BrainViewModel
import com.synapse.wa.crypto.ui.CryptoStatusScreen
import com.synapse.wa.crypto.ui.CryptoStatusViewModel
import com.synapse.wa.styletwin.ui.screen.StyleTwinHubScreen
import com.synapse.wa.styletwin.ui.screen.StyleTwinHubViewModel
import com.synapse.wa.ui.components.TopUtilityStrip
import com.synapse.wa.ui.screen.cleanup.CleanupDockScreen
import com.synapse.wa.ui.screen.cleanup.CleanupDockViewModel
import com.synapse.wa.ui.screen.dashboard.DashboardScreen
import com.synapse.wa.ui.screen.dashboard.DashboardViewModel
import com.synapse.wa.ui.screen.files.GroupFilesScreen
import com.synapse.wa.ui.screen.files.GroupFilesViewModel
import com.synapse.wa.ui.screen.onboarding.OnboardingScreen
import com.synapse.wa.ui.screen.onboarding.OnboardingViewModel
import com.synapse.wa.ui.screen.rules.RulesScreen
import com.synapse.wa.ui.screen.rules.RulesViewModel
import com.synapse.wa.ui.screen.runlog.RunLogScreen
import com.synapse.wa.ui.screen.runlog.RunLogViewModel
import com.synapse.wa.ui.theme.LocalReducedMotion
import com.synapse.wa.ui.theme.SynapseColors

/** Navigation route constants for Synapse.WA screens. */
object SynapseRoutes {
    const val BRAIN = "brain"
    const val DASHBOARD = "dashboard"
    const val CLEANUP = "cleanup"
    const val RULES = "rules"
    const val FILES = "files"
    const val RUN_LOG = "runlog"
    const val ONBOARDING = "onboarding"
    const val STYLE_TWIN = "twin"
    const val CRYPTO_STATUS = "crypto"
}

@Composable
fun SynapseAppShell(openStyleTwin: Boolean = false) {
    val reducedMotion = LocalReducedMotion.current
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: SynapseRoutes.DASHBOARD

    val topTabs =
        listOf(
            SynapseRoutes.DASHBOARD to "DASH",
            SynapseRoutes.BRAIN to "BRAIN",
            SynapseRoutes.CLEANUP to "DOCK",
            SynapseRoutes.RULES to "RULES",
            SynapseRoutes.FILES to "FILES",
            SynapseRoutes.STYLE_TWIN to "TWIN",
            SynapseRoutes.CRYPTO_STATUS to "CRYPTO",
            SynapseRoutes.RUN_LOG to "LOGS",
        )

    Scaffold(
        containerColor = SynapseColors.PitchBlack,
        topBar = {
            TopUtilityStrip(
                currentRoute = currentRoute,
                items = topTabs,
                onNavigate = { target ->
                    navController.navigate(target) {
                        launchSingleTop = true
                        restoreState = true
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(SynapseColors.PitchBlack)
                    .padding(innerPadding),
        ) {
            NavHost(
                navController = navController,
                startDestination =
                    if (openStyleTwin) SynapseRoutes.STYLE_TWIN else SynapseRoutes.DASHBOARD,
                enterTransition = {
                    if (reducedMotion) {
                        EnterTransition.None
                    } else {
                        fadeIn(tween(200, easing = FastOutSlowInEasing)) +
                            slideInHorizontally(tween(200, easing = FastOutSlowInEasing)) { it / 10 }
                    }
                },
                exitTransition = {
                    if (reducedMotion) {
                        ExitTransition.None
                    } else {
                        fadeOut(tween(160, easing = FastOutSlowInEasing)) +
                            slideOutHorizontally(tween(160, easing = FastOutSlowInEasing)) { -it / 10 }
                    }
                },
                popEnterTransition = {
                    if (reducedMotion) {
                        EnterTransition.None
                    } else {
                        fadeIn(tween(200, easing = FastOutSlowInEasing)) +
                            slideInHorizontally(tween(200, easing = FastOutSlowInEasing)) { -it / 10 }
                    }
                },
                popExitTransition = {
                    if (reducedMotion) {
                        ExitTransition.None
                    } else {
                        fadeOut(tween(160, easing = FastOutSlowInEasing)) +
                            slideOutHorizontally(tween(160, easing = FastOutSlowInEasing)) { it / 10 }
                    }
                },
            ) {
                composable(SynapseRoutes.BRAIN) {
                    val vm: BrainViewModel = hiltViewModel()
                    val state by vm.uiState.collectAsStateWithLifecycle()
                    BrainScreen(
                        state = state,
                        onEvent = vm::onEvent,
                        onNavigateCleanupDock = { navController.navigate(SynapseRoutes.CLEANUP) },
                    )
                }
                composable(SynapseRoutes.DASHBOARD) {
                    val vm: DashboardViewModel = hiltViewModel()
                    val state by vm.uiState.collectAsStateWithLifecycle()
                    DashboardScreen(
                        state = state,
                        onEvent = vm::onEvent,
                        onNavigateCleanup = { navController.navigate(SynapseRoutes.CLEANUP) },
                        onNavigateFiles = { navController.navigate(SynapseRoutes.FILES) },
                        onNavigateOnboarding = { navController.navigate(SynapseRoutes.ONBOARDING) },
                        onNavigateRunLog = { navController.navigate(SynapseRoutes.RUN_LOG) },
                        onNavigateStyleTwin = { navController.navigate(SynapseRoutes.STYLE_TWIN) },
                        onNavigateCryptoStatus = {
                            navController.navigate(SynapseRoutes.CRYPTO_STATUS)
                        },
                    )
                }
                composable(SynapseRoutes.CLEANUP) {
                    val vm: CleanupDockViewModel = hiltViewModel()
                    val state by vm.uiState.collectAsStateWithLifecycle()
                    CleanupDockScreen(state = state, onEvent = vm::onEvent)
                }
                composable(SynapseRoutes.RULES) {
                    val vm: RulesViewModel = hiltViewModel()
                    val state by vm.uiState.collectAsStateWithLifecycle()
                    RulesScreen(state = state, onEvent = vm::onEvent)
                }
                composable(SynapseRoutes.FILES) {
                    val vm: GroupFilesViewModel = hiltViewModel()
                    val state by vm.uiState.collectAsStateWithLifecycle()
                    GroupFilesScreen(state = state, onEvent = vm::onEvent)
                }
                composable(SynapseRoutes.RUN_LOG) {
                    val vm: RunLogViewModel = hiltViewModel()
                    val runs by vm.runs.collectAsStateWithLifecycle()
                    RunLogScreen(
                        runs = runs,
                        onNavigateCleanup = { navController.navigate(SynapseRoutes.CLEANUP) },
                    )
                }
                composable(SynapseRoutes.ONBOARDING) {
                    val vm: OnboardingViewModel = hiltViewModel()
                    val snapshot by vm.permissionSnapshot.collectAsStateWithLifecycle()
                    OnboardingScreen(
                        snapshot = snapshot,
                        permissionManager = vm.permissionManager,
                        onRefresh = vm::refreshPermissions,
                        onSafTreeSelected = vm::saveSafTreeUri,
                    )
                }
                composable(SynapseRoutes.STYLE_TWIN) {
                    val vm: StyleTwinHubViewModel = hiltViewModel()
                    val state by vm.uiState.collectAsStateWithLifecycle()
                    StyleTwinHubScreen(state = state, viewModel = vm)
                }
                composable(SynapseRoutes.CRYPTO_STATUS) {
                    val vm: CryptoStatusViewModel = hiltViewModel()
                    val state by vm.uiState.collectAsStateWithLifecycle()
                    CryptoStatusScreen(state = state, onEvent = vm::onEvent)
                }
            }
        }
    }
}
