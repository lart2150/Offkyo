package com.offkyo.remote.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.offkyo.remote.data.ConnectionStatus
import com.offkyo.remote.data.ReceiverState
import com.offkyo.remote.protocol.ListeningModes
import com.offkyo.remote.ui.MainViewModel
import com.offkyo.remote.ui.components.RepeatIconButton
import com.offkyo.remote.ui.components.SectionCard
import com.offkyo.remote.ui.components.ReceiverSlider
import com.offkyo.remote.ui.components.rememberSliderHold
import com.offkyo.remote.ui.components.rememberTap
import kotlin.math.roundToInt

@Composable
fun HomeScreen(state: ReceiverState, vm: MainViewModel) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!state.showControls) {
            ConnectionCard(state, vm::retryConnection)
            return@Column
        }
        PowerCard(state, vm)
        if (state.power == true) {
            VolumeCard(state, vm)
            InputCard(state, vm)
            ListeningModeCard(state, vm)
        }
    }
}

@Composable
private fun ConnectionCard(state: ReceiverState, onRetry: () -> Unit) {
    if (state.status == ConnectionStatus.NotResponding) {
        SectionCard(null) {
            Text("${state.profile?.model ?: "The receiver"} isn't responding", style = MaterialTheme.typography.titleMedium)
            Text(
                "It accepts the connection but doesn't answer. Older receivers' network control " +
                    "can get stuck like this. Unplug the receiver for about 30 seconds and plug it back in.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                if (state.retryPaused) {
                    "Offkyo stopped retrying to give the receiver a rest. Tap Retry now when it's back."
                } else {
                    "Offkyo retries a few times, waiting longer each time."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = onRetry) { Text("Retry now") }
        }
        return
    }
    SectionCard(null) {
        Text(
            if (state.lastError != null) "Can't reach ${state.host}" else "Connecting to ${state.host ?: "receiver"}…",
            style = MaterialTheme.typography.titleMedium,
        )
        state.lastError?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                "Retrying. Check that the phone is on the same Wi-Fi and the receiver has Network Standby on.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun PowerCard(state: ReceiverState, vm: MainViewModel) {
    val tap = rememberTap()
    SectionCard(null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    when (state.power) { true -> "On"; false -> "Standby"; null -> "…" },
                    style = MaterialTheme.typography.headlineSmall,
                )
            }
            if (state.power == true) {
                OutlinedButton(onClick = { tap { vm.setPower(false) } }) {
                    Icon(Icons.Filled.PowerSettingsNew, null, Modifier.size(18.dp))
                    Text("  Off")
                }
            } else {
                Button(onClick = { tap { vm.setPower(true) } }, enabled = state.power != null) {
                    Icon(Icons.Filled.PowerSettingsNew, null, Modifier.size(18.dp))
                    Text("  Power on")
                }
            }
        }
        // Full card width (not beside the button) so the lines fit on narrow phones.
        state.audioInfo?.takeIf { state.power == true }?.let { a ->
            val style = MaterialTheme.typography.bodySmall
            val color = MaterialTheme.colorScheme.onSurfaceVariant
            fun line(vararg parts: String) = parts.filter { it.isNotBlank() }.joinToString(" · ")
            Text("In   " + line(a.input, a.format, a.sampleRate, a.inputChannels), style = style, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("Out  " + line(a.listeningMode, a.outputChannels), style = style, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun VolumeCard(state: ReceiverState, vm: MainViewModel) {
    val max = state.effectiveProfile.mainVolumeMax
    val slider = rememberSliderHold(state.volume)
    val shown = slider.dragging?.roundToInt() ?: slider.held ?: state.volume
    val muted = state.muted == true

    SectionCard("Volume") {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RepeatIconButton(Icons.Filled.Remove, "Volume down", { slider.held = null; vm.volumeDown() })
            Text(
                shown?.toString() ?: "—",
                style = MaterialTheme.typography.displayMedium,
                fontWeight = FontWeight.Medium,
                textDecoration = if (muted) TextDecoration.LineThrough else null,
                color = if (muted) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            RepeatIconButton(Icons.Filled.Add, "Volume up", { slider.held = null; vm.volumeUp() })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            ReceiverSlider(
                value = slider.dragging ?: (slider.held ?: state.volume ?: 0).toFloat(),
                onValueChange = {
                    val old = slider.dragging?.roundToInt()
                    slider.dragging = it
                    if (it.roundToInt() != old) vm.setVolume(it.roundToInt())
                },
                onValueChangeFinished = { slider.release { it.roundToInt() } },
                valueRange = 0f..max.toFloat(),
                enabled = state.volume != null,
                modifier = Modifier.weight(1f),
            )
            FilledTonalIconToggleButton(checked = muted, onCheckedChange = { vm.toggleMute() }) {
                Icon(if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp, "Mute")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InputCard(state: ReceiverState, vm: MainViewModel) {
    val tap = rememberTap()
    SectionCard("Input") {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            state.effectiveProfile.mainSelectors.forEach { sel ->
                FilterChip(
                    selected = state.input == sel.id,
                    onClick = { tap { vm.selectInput(sel.id) } },
                    label = { Text(sel.name) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ListeningModeCard(state: ReceiverState, vm: MainViewModel) {
    val tap = rememberTap()
    SectionCard("Listening mode") {
        Text(
            ListeningModes.name(state.listeningMode),
            style = MaterialTheme.typography.titleLarge,
        )
        ListeningModes.groups.forEach { group ->
            Text(group.title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                group.modes.forEach { mode ->
                    val rejected = state.isModeRejected(mode.code)
                    FilterChip(
                        selected = state.listeningMode == mode.code,
                        onClick = { tap { vm.selectListeningMode(mode.code) } },
                        label = {
                            Text(
                                mode.name,
                                textDecoration = if (rejected) TextDecoration.LineThrough else null,
                            )
                        },
                        colors = if (rejected) {
                            FilterChipDefaults.filterChipColors(labelColor = MaterialTheme.colorScheme.outline)
                        } else {
                            FilterChipDefaults.filterChipColors()
                        },
                    )
                }
            }
        }
        if (state.rejectedModes[state.formatKey].orEmpty().isNotEmpty()) {
            Text(
                "Crossed-out modes are Not Available for the current signal (${state.formatKey.ifEmpty { "unknown" }}). Tap to retry.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
