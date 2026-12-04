package io.reclone.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.reclone.app.R
import io.reclone.app.ui.components.AppIcon
import io.reclone.app.ui.components.InfoRow
import io.reclone.app.ui.components.SectionCard
import io.reclone.app.ui.components.StatusPill
import io.reclone.app.ui.theme.MonoTextStyle
import io.reclone.app.ui.theme.Spacing
import io.reclone.engine.api.VirtualAppInfo

/**
 * Long-press menu for one app. Every entry delegates to a callback: the sheet never calls the
 * engine, so a dismissed sheet cannot leave a pending action behind.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppActionsSheet(
    app: VirtualAppInfo,
    onDismiss: () -> Unit,
    onLaunch: () -> Unit,
    onDetails: () -> Unit,
    onStop: () -> Unit,
    onClearData: () -> Unit,
    onUninstall: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = Spacing.sm)
        ) {
            SheetHeader(app)
            Spacer(Modifier.height(Spacing.sm))
            SheetAction(
                icon = Icons.Filled.PlayArrow,
                label = stringResource(R.string.launch),
                onClick = onLaunch
            )
            SheetAction(
                icon = Icons.Filled.Info,
                label = stringResource(R.string.details),
                onClick = onDetails
            )
            SheetAction(
                icon = Icons.Filled.Close,
                label = stringResource(R.string.stop),
                onClick = onStop
            )
            SheetAction(
                icon = Icons.Filled.Delete,
                label = stringResource(R.string.clear_data),
                onClick = onClearData
            )
            SheetAction(
                icon = Icons.Filled.Warning,
                label = stringResource(R.string.uninstall),
                onClick = onUninstall,
                destructive = true
            )
        }
    }
}

/**
 * Details for one app. Replaces the old `AppDetailsDialogFragment`, and shows the engine
 * fields (slot, permission counts) the dialog never surfaced.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppDetailsSheet(
    app: VirtualAppInfo,
    onDismiss: () -> Unit,
    onLaunch: () -> Unit,
    onStop: () -> Unit,
    onClearData: () -> Unit,
    onUninstall: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(bottom = Spacing.lg)
        ) {
            SheetHeader(app)
            Spacer(Modifier.height(Spacing.lg))

            SectionCard(
                title = stringResource(R.string.application_section),
                modifier = Modifier.padding(horizontal = Spacing.md)
            ) {
                InfoRow(
                    label = stringResource(R.string.version_field),
                    value = stringResource(
                        R.string.version_value,
                        app.versionName,
                        app.versionCode
                    )
                )
                InfoRow(
                    label = stringResource(R.string.source_field),
                    value = app.sourcePath,
                    monospace = true
                )
            }

            Spacer(Modifier.height(Spacing.md))

            SectionCard(
                title = stringResource(R.string.engine_section),
                modifier = Modifier.padding(horizontal = Spacing.md)
            ) {
                InfoRow(
                    label = stringResource(R.string.slot_field),
                    value = if (app.slot == VirtualAppInfo.NO_SLOT) {
                        stringResource(R.string.not_assigned)
                    } else {
                        app.slot.toString()
                    }
                )
                InfoRow(
                    label = stringResource(R.string.permissions_field),
                    value = stringResource(
                        R.string.permissions_value,
                        app.grantedPermissions.size,
                        app.requestedPermissions.size
                    )
                )
            }

            Spacer(Modifier.height(Spacing.lg))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.md),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                Button(onClick = onLaunch, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.launch))
                }
                OutlinedButton(onClick = onStop, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.stop))
                }
            }
            Spacer(Modifier.height(Spacing.xs))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.md),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                TextButton(onClick = onClearData, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.clear_data))
                }
                TextButton(onClick = onUninstall, modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.uninstall),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

@Composable
private fun SheetHeader(app: VirtualAppInfo) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AppIcon(packageName = app.packageName, size = 56.dp)
        Spacer(Modifier.width(Spacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = app.label,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = app.packageName,
                style = MonoTextStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(Spacing.sm))
        StatusPill(status = app.status)
    }
}

@Composable
private fun SheetAction(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    destructive: Boolean = false
) {
    val color = if (destructive) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.lg, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = color)
        Spacer(Modifier.width(Spacing.md))
        Text(text = label, style = MaterialTheme.typography.bodyLarge, color = color)
    }
}
