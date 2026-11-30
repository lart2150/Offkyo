package com.offkyo.remote.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.offkyo.remote.data.ConnectionStatus
import com.offkyo.remote.data.ReceiverState
import com.offkyo.remote.protocol.ListeningModes
import com.offkyo.remote.ui.MainViewModel
import com.offkyo.remote.ui.components.CenteredMessage
import com.offkyo.remote.ui.components.LevelSlider
import com.offkyo.remote.ui.components.SectionCard

@Composable
fun SoundScreen(state: ReceiverState, vm: MainViewModel) {
    val profile = state.effectiveProfile
    val active = state.showControls && state.power == true

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!active) {
            CenteredMessage(if (state.showControls) "The receiver is in standby." else if (state.status == ConnectionStatus.NotResponding) "The receiver isn't responding." else "Not connected.")
            return@Column
        }

        val toneNote = if ("TFR" in state.unavailableControls) {
            "Not available in the current listening mode or setup."
        } else {
            null
        }
        val bass = profile.control("Bass")
        val treble = profile.control("Treble")
        if (bass != null || treble != null) {
            SectionCard("Front tone") {
                if (state.listeningMode in ListeningModes.toneBypassing) {
                    Text(
                        "${ListeningModes.name(state.listeningMode)} bypasses tone controls. Changes are stored but not heard.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                bass?.let { c ->
                    LevelSlider(
                        "Bass", state.bass, c.min ?: -10, c.max ?: 10, c.step ?: 2, vm::setBass, unit = " dB",
                        unavailableNote = toneNote, onRetry = { vm.retryControl("TFR") },
                    )
                }
                treble?.let { c ->
                    LevelSlider(
                        "Treble", state.treble, c.min ?: -10, c.max ?: 10, c.step ?: 2, vm::setTreble, unit = " dB",
                        unavailableNote = toneNote, onRetry = { vm.retryControl("TFR") },
                    )
                }
            }
        }

        val center = profile.control("Center Level")
        val sub = profile.control("Subwoofer Level")
        if (center != null || sub != null) {
            SectionCard("Speaker levels") {
                center?.let { c ->
                    LevelSlider(
                        "Center", state.center, c.min ?: -12, c.max ?: 12, c.step ?: 1, vm::setCenter, unit = " dB",
                        unavailableNote = if ("CTL" in state.unavailableControls) {
                            "Not available. The center speaker may be off in the receiver's speaker setup."
                        } else {
                            null
                        },
                        onRetry = { vm.retryControl("CTL") },
                    )
                }
                sub?.let { c ->
                    LevelSlider(
                        "Subwoofer", state.subwoofer, c.min ?: -15, c.max ?: 12, c.step ?: 1, vm::setSubwoofer, unit = " dB",
                        unavailableNote = if ("SWL" in state.unavailableControls) {
                            "Not available. The subwoofer may be off in the receiver's speaker setup."
                        } else {
                            null
                        },
                        onRetry = { vm.retryControl("SWL") },
                    )
                }
            }
        }

        // Show a toggle if the profile lists it or the receiver answered its query.
        val showPmb = profile.has("Phase Matching Bass") || state.phaseMatchingBass != null
        val showMot = profile.has("Music Optimizer") || state.musicOptimizer != null
        if (showPmb || showMot) {
            SectionCard("Enhancements") {
                if (showPmb) {
                    ToggleRow("Phase Matching Bass", "Keeps mid-bass tight at low volume", state.phaseMatchingBass, vm::setPhaseMatchingBass)
                }
                if (showMot) {
                    ToggleRow("Music Optimizer", "Restores detail in compressed audio", state.musicOptimizer, vm::setMusicOptimizer)
                }
            }
        }
    }
}

@Composable
private fun ToggleRow(title: String, subtitle: String, value: Boolean?, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = value == true, onCheckedChange = onChange, enabled = value != null)
    }
}
