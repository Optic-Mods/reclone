package io.reclone.app.ui.navigation

import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import io.reclone.app.ui.AppViewModel
import io.reclone.app.ui.UiState
import io.reclone.app.ui.screens.AppsScreen
import io.reclone.app.ui.screens.DebugScreen
import io.reclone.app.ui.screens.EngineScreen
import io.reclone.app.ui.screens.SettingsScreen

/**
 * The four destinations.
 *
 * Transitions are a short fade plus a small horizontal offset: enough to make the tab change
 * read as movement, small enough that it never feels like the app is animating at the user.
 * Only transform/alpha are animated, so the whole thing stays on the compositor.
 */
@Composable
fun ReCloneNavHost(
    navController: NavHostController,
    viewModel: AppViewModel,
    state: UiState,
    onAddApp: () -> Unit,
    modifier: Modifier = Modifier
) {
    NavHost(
        navController = navController,
        startDestination = ReCloneDestination.Apps.route,
        modifier = modifier,
        enterTransition = {
            fadeIn(animationSpec = tween(180)) +
                slideInHorizontally(animationSpec = tween(220), initialOffsetX = { it / 16 })
        },
        exitTransition = { fadeOut(animationSpec = tween(90)) },
        popEnterTransition = { fadeIn(animationSpec = tween(180)) },
        popExitTransition = {
            fadeOut(animationSpec = tween(90)) +
                slideOutHorizontally(animationSpec = tween(220), targetOffsetX = { it / 16 })
        }
    ) {
        composable(ReCloneDestination.Apps.route) {
            AppsScreen(
                apps = state.apps,
                loaded = state.loaded,
                users = state.users,
                activeUserId = state.activeUserId,
                onSelectUser = viewModel::switchUser,
                onAddUser = viewModel::addUser,
                onLaunch = viewModel::launch,
                onStop = viewModel::stop,
                onClearData = viewModel::clearData,
                onUninstall = viewModel::remove,
                onAddApp = onAddApp
            )
        }

        composable(ReCloneDestination.Engine.route) {
            EngineScreen(info = state.info, appCount = state.apps.size)
        }

        composable(ReCloneDestination.Debug.route) {
            DebugScreen(viewModel = viewModel)
        }

        composable(ReCloneDestination.Settings.route) {
            SettingsScreen(
                configuration = state.configuration,
                onUpdate = viewModel::updateConfiguration
            )
        }
    }
}
