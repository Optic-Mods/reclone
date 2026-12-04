package io.reclone.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.reclone.app.R
import io.reclone.app.ui.components.InfoRow
import io.reclone.app.ui.components.LoadingState
import io.reclone.app.ui.components.SectionCard
import io.reclone.app.ui.theme.MonoTextStyle
import io.reclone.app.ui.theme.Spacing
import io.reclone.engine.api.Capability
import io.reclone.engine.api.EngineInfo
import io.reclone.engine.api.EngineState

/**
 * Engine diagnostics.
 *
 * The capability list used to be one `TextView` joined with blank lines; here every capability
 * is a row with an explicit available/unavailable icon, so a degraded engine is obvious at a
 * glance instead of hidden inside a paragraph.
 */
@Composable
fun EngineScreen(
    info: EngineInfo?,
    appCount: Int
) {
    if (info == null) {
        LoadingState()
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        EngineHeroCard(info)

        SectionCard(title = stringResource(R.string.engine_section)) {
            InfoRow(
                label = stringResource(R.string.engine_version_field),
                value = info.versionName,
                monospace = true
            )
            InfoRow(
                label = stringResource(R.string.sdk_field),
                value = stringResource(
                    R.string.sdk_value,
                    info.currentSdk,
                    info.minSupportedSdk,
                    info.targetSdk
                ),
                monospace = true
            )
            InfoRow(
                label = stringResource(R.string.process_field),
                value = info.processName ?: stringResource(R.string.unknown),
                monospace = true
            )
            InfoRow(
                label = stringResource(R.string.apps_field),
                value = appCount.toString(),
                monospace = true
            )
        }

        SectionCard(title = stringResource(R.string.compatibility)) {
            if (info.capabilities.isEmpty()) {
                InfoRow(
                    label = stringResource(R.string.compatibility),
                    value = stringResource(R.string.unknown)
                )
            } else {
                info.capabilities.forEach { capability -> CapabilityRow(capability) }
            }
        }
    }
}

@Composable
private fun EngineHeroCard(info: EngineInfo) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(Spacing.lg)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.engine_status),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                EngineStatePill(state = info.state)
            }
            Spacer(Modifier.height(Spacing.md))
            Text(
                text = info.versionName,
                style = MaterialTheme.typography.headlineMedium
            )
            Spacer(Modifier.height(Spacing.xs))
            Text(
                text = info.processName ?: stringResource(R.string.unknown),
                style = MonoTextStyle
            )
        }
    }
}

@Composable
private fun EngineStatePill(state: EngineState) {
    val labelRes = when (state) {
        EngineState.READY -> R.string.engine_state_ready
        EngineState.INITIALIZING -> R.string.engine_state_initializing
        EngineState.UNINITIALIZED -> R.string.engine_state_uninitialized
        EngineState.FAILED -> R.string.engine_state_failed
    }
    val container = when (state) {
        EngineState.READY -> MaterialTheme.colorScheme.primary
        EngineState.INITIALIZING -> MaterialTheme.colorScheme.tertiary
        EngineState.UNINITIALIZED -> MaterialTheme.colorScheme.secondary
        EngineState.FAILED -> MaterialTheme.colorScheme.error
    }
    Surface(color = container, shape = MaterialTheme.shapes.small) {
        Text(
            text = stringResource(labelRes),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.xs)
        )
    }
}

@Composable
private fun CapabilityRow(capability: Capability) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.md, vertical = 10.dp),
        verticalAlignment = Alignment.Top
    ) {
        Icon(
            imageVector = if (capability.available) Icons.Filled.CheckCircle else Icons.Filled.Warning,
            contentDescription = null,
            tint = if (capability.available) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.error
            },
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(Spacing.sm))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = capability.name,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(Modifier.width(Spacing.sm))
                Text(
                    text = stringResource(
                        if (capability.available) {
                            R.string.capability_used
                        } else {
                            R.string.capability_unused
                        }
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (capability.detail.isNotBlank()) {
                Text(
                    text = capability.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
