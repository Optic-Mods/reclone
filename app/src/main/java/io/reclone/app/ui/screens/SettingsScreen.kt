package io.reclone.app.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.reclone.app.R
import io.reclone.app.ui.components.SectionCard
import io.reclone.app.ui.theme.Spacing
import io.reclone.engine.api.EngineConfiguration

/**
 * Isolation options exposed by the engine; no engine internals here.
 *
 * Every row is stateless: the checked value comes from the engine snapshot and a toggle writes
 * the whole configuration back. That single source of truth is what replaces the old
 * `applyingState` guard, which existed only because the View switches echoed programmatic
 * updates back into the save path.
 */
@Composable
fun SettingsScreen(
    configuration: EngineConfiguration,
    onUpdate: (EngineConfiguration) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        RestartBanner()

        SectionCard(title = stringResource(R.string.settings_isolation)) {
            SettingSwitchRow(
                titleRes = R.string.isolated_processes,
                descriptionRes = R.string.isolation_desc,
                checked = configuration.isolatedProcesses,
                onCheckedChange = { onUpdate(configuration.copy(isolatedProcesses = it)) }
            )
            SettingSwitchRow(
                titleRes = R.string.hide_root,
                descriptionRes = R.string.hide_root_desc,
                checked = configuration.hideRoot,
                onCheckedChange = { onUpdate(configuration.copy(hideRoot = it)) }
            )
        }

        SectionCard(title = stringResource(R.string.settings_network)) {
            SettingSwitchRow(
                titleRes = R.string.vpn_mode,
                descriptionRes = R.string.vpn_desc,
                checked = configuration.vpnNetworkMode,
                onCheckedChange = { onUpdate(configuration.copy(vpnNetworkMode = it)) }
            )
            SettingSwitchRow(
                titleRes = R.string.daemon,
                descriptionRes = R.string.daemon_desc,
                checked = configuration.daemonEnabled,
                onCheckedChange = { onUpdate(configuration.copy(daemonEnabled = it)) }
            )
        }

        SectionCard(title = stringResource(R.string.settings_privacy)) {
            SettingSwitchRow(
                titleRes = R.string.allow_screenshots,
                descriptionRes = R.string.screenshots_desc,
                checked = configuration.allowScreenshots,
                onCheckedChange = { onUpdate(configuration.copy(allowScreenshots = it)) }
            )
        }

        Text(
            text = stringResource(R.string.settings_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.sm)
        )
    }
}

@Composable
private fun RestartBanner() {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(imageVector = Icons.Filled.Refresh, contentDescription = null)
            Spacer(Modifier.width(Spacing.sm))
            Text(
                text = stringResource(R.string.restart_banner),
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}

@Composable
private fun SettingSwitchRow(
    @StringRes titleRes: Int,
    @StringRes descriptionRes: Int,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = Spacing.md, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(titleRes),
                style = MaterialTheme.typography.bodyLarge
            )
            Text(
                text = stringResource(descriptionRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(Spacing.md))
        // The switch consumes its own clicks, so tapping the row and tapping the thumb never
        // both fire for one gesture.
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
