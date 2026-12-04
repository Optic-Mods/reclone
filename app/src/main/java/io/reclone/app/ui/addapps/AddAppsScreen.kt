@file:OptIn(ExperimentalMaterial3Api::class)

package io.reclone.app.ui.addapps

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.reclone.app.R
import io.reclone.app.data.HostAppInfo
import io.reclone.app.data.HostAppRepository
import io.reclone.app.ui.components.EmptyState
import io.reclone.app.ui.components.LoadingState
import io.reclone.app.ui.components.SearchField
import io.reclone.app.ui.components.rememberDrawableIcon
import io.reclone.app.ui.theme.MonoTextStyle
import io.reclone.app.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Host app picker. Selecting an app only returns its package name; the engine installs it, so
 * nothing here can half-install a clone.
 */
@Composable
fun AddAppsScreen(
    onBack: () -> Unit,
    onPickApk: () -> Unit,
    onSelect: (String) -> Unit
) {
    val context = LocalContext.current
    val repository = remember(context) { HostAppRepository(context) }
    var query by rememberSaveable { mutableStateOf("") }

    // PackageManager enumeration walks every installed package, so it runs off the main thread.
    val apps by produceState<List<HostAppInfo>?>(initialValue = null) {
        value = withContext(Dispatchers.IO) { repository.launchableApps() }
    }

    val visible = remember(apps, query) {
        val loaded = apps.orEmpty()
        val needle = query.trim()
        if (needle.isEmpty()) {
            loaded
        } else {
            loaded.filter { app ->
                app.label.contains(needle, ignoreCase = true) ||
                    app.packageName.contains(needle, ignoreCase = true)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.add_apps_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cancel)
                        )
                    }
                },
                actions = {
                    TextButton(onClick = onPickApk) {
                        Text(stringResource(R.string.choose_apk))
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            SearchField(
                query = query,
                onQueryChange = { query = it },
                placeholder = stringResource(R.string.search_apps),
                modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)
            )
            when {
                apps == null -> LoadingState()
                visible.isEmpty() -> EmptyState(
                    title = stringResource(R.string.no_results_title),
                    message = stringResource(R.string.no_host_apps)
                )

                else -> LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(items = visible, key = { it.packageName }) { app ->
                        HostAppRow(app = app, onClick = { onSelect(app.packageName) })
                    }
                }
            }
        }
    }
}

@Composable
private fun HostAppRow(app: HostAppInfo, onClick: () -> Unit) {
    ListItem(
        headlineContent = {
            Text(
                text = app.label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        supportingContent = {
            Text(
                text = app.packageName,
                style = MonoTextStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        leadingContent = {
            Image(
                painter = rememberDrawableIcon(app.icon),
                contentDescription = null,
                modifier = Modifier
                    .size(40.dp)
                    .clip(MaterialTheme.shapes.small)
            )
        },
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    )
}
