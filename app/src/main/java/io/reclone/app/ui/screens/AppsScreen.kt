@file:OptIn(ExperimentalFoundationApi::class)

package io.reclone.app.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items as rowItems
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.reclone.app.R
import io.reclone.app.ui.components.AppIcon
import io.reclone.app.ui.components.ConfirmDialog
import io.reclone.app.ui.components.EmptyState
import io.reclone.app.ui.components.LoadingState
import io.reclone.app.ui.components.SearchField
import io.reclone.app.ui.components.StatusDot
import io.reclone.app.ui.theme.Spacing
import io.reclone.engine.api.VirtualAppInfo

/**
 * The app grid: search, adaptive tiles, long-press actions.
 *
 * The grid is `GridCells.Adaptive` instead of the old fixed 3 columns, so a phone in landscape
 * or a tablet gets more columns without a `sw600dp` integer resource. Long-press opens a
 * Material 3 bottom sheet instead of the old `PopupMenu`, which also makes every action
 * reachable on a device where long-press is hard to hit.
 */
@Composable
fun AppsScreen(
    apps: List<VirtualAppInfo>,
    loaded: Boolean,
    users: List<Int>,
    activeUserId: Int,
    onSelectUser: (Int) -> Unit,
    onAddUser: () -> Unit,
    onLaunch: (String) -> Unit,
    onStop: (String) -> Unit,
    onClearData: (String) -> Unit,
    onUninstall: (String) -> Unit,
    onAddApp: () -> Unit
) {
    var query by rememberSaveable { mutableStateOf("") }
    var actionsFor by remember { mutableStateOf<VirtualAppInfo?>(null) }
    var detailsFor by remember { mutableStateOf<VirtualAppInfo?>(null) }
    var uninstallTarget by remember { mutableStateOf<VirtualAppInfo?>(null) }

    val visible = remember(apps, query) { filterApps(apps, query) }

    Column(modifier = Modifier.fillMaxSize()) {
        UserSwitcher(
            users = users,
            activeUserId = activeUserId,
            onSelectUser = onSelectUser,
            onAddUser = onAddUser
        )
        SearchField(
            query = query,
            onQueryChange = { query = it },
            placeholder = stringResource(R.string.search_clones),
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)
        )
        when {
            !loaded -> LoadingState()
            apps.isEmpty() -> EmptyState(
                title = stringResource(R.string.no_apps_title),
                message = stringResource(R.string.no_apps_body),
                actionLabel = stringResource(R.string.add_app),
                onAction = onAddApp
            )

            visible.isEmpty() -> EmptyState(
                title = stringResource(R.string.no_results_title),
                message = stringResource(R.string.no_results_body, query.trim())
            )

            else -> AppGrid(
                apps = visible,
                onLaunch = onLaunch,
                onLongPress = { actionsFor = it }
            )
        }
    }

    val actionsApp = actionsFor
    if (actionsApp != null) {
        AppActionsSheet(
            app = actionsApp,
            onDismiss = { actionsFor = null },
            onLaunch = {
                actionsFor = null
                onLaunch(actionsApp.packageName)
            },
            onDetails = {
                actionsFor = null
                detailsFor = actionsApp
            },
            onStop = {
                actionsFor = null
                onStop(actionsApp.packageName)
            },
            onClearData = {
                actionsFor = null
                onClearData(actionsApp.packageName)
            },
            onUninstall = {
                actionsFor = null
                uninstallTarget = actionsApp
            }
        )
    }

    val detailsApp = detailsFor
    if (detailsApp != null) {
        AppDetailsSheet(
            app = detailsApp,
            onDismiss = { detailsFor = null },
            onLaunch = {
                detailsFor = null
                onLaunch(detailsApp.packageName)
            },
            onStop = { onStop(detailsApp.packageName) },
            onClearData = { onClearData(detailsApp.packageName) },
            onUninstall = {
                detailsFor = null
                uninstallTarget = detailsApp
            }
        )
    }

    val uninstallApp = uninstallTarget
    if (uninstallApp != null) {
        ConfirmDialog(
            title = stringResource(R.string.uninstall_title),
            message = stringResource(R.string.uninstall_message, uninstallApp.label),
            confirmLabel = stringResource(R.string.uninstall),
            destructive = true,
            onConfirm = {
                uninstallTarget = null
                onUninstall(uninstallApp.packageName)
            },
            onDismiss = { uninstallTarget = null }
        )
    }
}

/**
 * One chip per virtual user plus a "new user" action; the active user is highlighted.
 *
 * A device can host several independent virtual profiles, and each one owns its own copy of an
 * app's data and external storage, so the switcher is the only way to reach them.
 */
@Composable
private fun UserSwitcher(
    users: List<Int>,
    activeUserId: Int,
    onSelectUser: (Int) -> Unit,
    onAddUser: () -> Unit
) {
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = Spacing.md),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        rowItems(items = users, key = { it }) { userId ->
            FilterChip(
                selected = userId == activeUserId,
                onClick = { onSelectUser(userId) },
                label = { Text(stringResource(R.string.user_chip, userId)) }
            )
        }
        item {
            AssistChip(
                onClick = onAddUser,
                label = { Text(stringResource(R.string.add_user)) },
                leadingIcon = { Icon(Icons.Filled.Add, contentDescription = null) }
            )
        }
    }
}

@Composable
private fun AppGrid(
    apps: List<VirtualAppInfo>,
    onLaunch: (String) -> Unit,
    onLongPress: (VirtualAppInfo) -> Unit
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 88.dp),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Spacing.md,
            end = Spacing.md,
            top = Spacing.sm,
            // Clears the extended FAB so the last row is never covered by it.
            bottom = 112.dp
        ),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        items(items = apps, key = { it.packageName }) { app ->
            AppTile(
                app = app,
                onClick = { onLaunch(app.packageName) },
                onLongClick = { onLongPress(app) }
            )
        }
    }
}

@Composable
private fun AppTile(
    app: VirtualAppInfo,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .clip(MaterialTheme.shapes.medium)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(vertical = Spacing.sm, horizontal = Spacing.xs),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box {
            AppIcon(packageName = app.packageName, size = 56.dp)
            StatusDot(
                status = app.status,
                modifier = Modifier.align(Alignment.BottomEnd)
            )
        }
        Spacer(Modifier.height(Spacing.sm))
        Text(
            text = app.label,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

/** Label or package match, so searching for "com.example" works as well as the app name. */
private fun filterApps(apps: List<VirtualAppInfo>, query: String): List<VirtualAppInfo> {
    val needle = query.trim()
    if (needle.isEmpty()) return apps
    return apps.filter { app ->
        app.label.contains(needle, ignoreCase = true) ||
            app.packageName.contains(needle, ignoreCase = true)
    }
}
