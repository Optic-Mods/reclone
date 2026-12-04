package io.reclone.app.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import io.reclone.app.R
import io.reclone.app.ui.navigation.ReCloneDestination
import io.reclone.app.ui.navigation.ReCloneNavHost

/**
 * The whole screen graph: one scaffold, four tabs, one snackbar host.
 *
 * The activity-scoped [AppViewModel] is passed down instead of being obtained per destination,
 * because every tab reads the same engine snapshot and a per-destination ViewModel would
 * re-subscribe the engine callback on each tab switch.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReCloneApp(
    viewModel: AppViewModel,
    onAddApp: () -> Unit
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val destination = ReCloneDestination.fromRoute(backStackEntry?.destination?.route)
    val snackbarHostState = remember { SnackbarHostState() }
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(viewModel, snackbarHostState) {
        viewModel.messages.collect { message -> snackbarHostState.showSnackbar(message) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(destination.labelRes)) },
                actions = {
                    if (destination == ReCloneDestination.Engine) {
                        IconButton(onClick = viewModel::refresh) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = stringResource(R.string.refresh)
                            )
                        }
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                ReCloneDestination.entries.forEach { item ->
                    NavigationBarItem(
                        selected = item == destination,
                        onClick = { navController.switchTab(item) },
                        icon = {
                            Icon(
                                painter = painterResource(item.iconRes),
                                contentDescription = null
                            )
                        },
                        label = { Text(stringResource(item.labelRes)) }
                    )
                }
            }
        },
        floatingActionButton = {
            if (destination == ReCloneDestination.Apps) {
                ExtendedFloatingActionButton(
                    onClick = onAddApp,
                    icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                    text = { Text(stringResource(R.string.add_app)) }
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        ReCloneNavHost(
            navController = navController,
            viewModel = viewModel,
            state = state,
            onAddApp = onAddApp,
            modifier = Modifier.padding(padding)
        )
    }
}

/**
 * Tab switch that keeps each tab's state: `saveState`/`restoreState` preserves scroll
 * position and search text when the user comes back, and `popUpTo(start)` keeps the back
 * stack from growing with every tap.
 */
private fun NavHostController.switchTab(destination: ReCloneDestination) {
    navigate(destination.route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}
