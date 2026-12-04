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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.reclone.app.R
import io.reclone.app.ui.AppViewModel
import io.reclone.app.ui.LogSharing
import io.reclone.app.ui.theme.MonoTextStyle
import io.reclone.app.ui.theme.Spacing

/**
 * Debug tab: shows the engine log and lets the user get it off the device.
 *
 * The target setup has no adb, so copy/share is the only way to report a failure. The log is
 * re-read whenever the tab is resumed, because events keep happening while it is hidden.
 */
@Composable
fun DebugScreen(viewModel: AppViewModel) {
    val context = LocalContext.current
    var log by remember { mutableStateOf(viewModel.diagnostics()) }
    val scrollState = rememberScrollState()

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        log = viewModel.diagnostics()
    }

    // Newest entries are at the bottom; wait one frame so maxValue reflects the new text.
    LaunchedEffect(log) {
        withFrameNanos { }
        scrollState.animateScrollTo(scrollState.maxValue)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(Spacing.md)
    ) {
        Text(
            text = stringResource(
                R.string.debug_summary,
                log.lineSequence().count { it.isNotBlank() }
            ),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(Modifier.height(Spacing.sm))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            DebugAction(
                icon = painterResource(R.drawable.ic_copy),
                label = stringResource(R.string.debug_copy),
                onClick = {
                    val copied = LogSharing.copy(context, log)
                    viewModel.notify(
                        context.getString(
                            if (copied) R.string.debug_copied else R.string.debug_copy_failed
                        )
                    )
                },
                modifier = Modifier.weight(1f)
            )
            DebugAction(
                icon = rememberVectorPainter(Icons.Filled.Share),
                label = stringResource(R.string.debug_share),
                onClick = {
                    val shared = LogSharing.share(
                        context = context,
                        text = log,
                        subject = context.getString(R.string.debug_share_subject)
                    )
                    if (!shared) viewModel.notify(context.getString(R.string.debug_copy_failed))
                },
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(Modifier.height(Spacing.sm))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            DebugAction(
                icon = rememberVectorPainter(Icons.Filled.Refresh),
                label = stringResource(R.string.debug_refresh),
                onClick = { log = viewModel.diagnostics() },
                modifier = Modifier.weight(1f)
            )
            DebugAction(
                icon = rememberVectorPainter(Icons.Filled.Clear),
                label = stringResource(R.string.debug_clear),
                onClick = {
                    viewModel.clearDiagnostics()
                    log = viewModel.diagnostics()
                },
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(Modifier.height(Spacing.md))

        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            // Material3's Text has no textIsSelectable; SelectionContainer is the Compose
            // equivalent, and it keeps the log copyable for bug reports.
            SelectionContainer {
                Text(
                    text = log.ifBlank { stringResource(R.string.debug_empty) },
                    style = MonoTextStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(scrollState)
                        .padding(Spacing.md)
                )
            }
        }
    }
}

@Composable
private fun DebugAction(
    icon: Painter,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    OutlinedButton(onClick = onClick, modifier = modifier) {
        Icon(painter = icon, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(Spacing.sm))
        Text(text = label, style = MaterialTheme.typography.labelLarge)
    }
}
