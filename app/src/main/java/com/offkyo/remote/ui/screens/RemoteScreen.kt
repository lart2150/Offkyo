package com.offkyo.remote.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.offkyo.remote.data.ConnectionStatus
import com.offkyo.remote.data.ReceiverState
import com.offkyo.remote.ui.MainViewModel
import com.offkyo.remote.ui.RemoteTarget
import com.offkyo.remote.ui.components.CenteredMessage
import com.offkyo.remote.ui.components.DPad
import com.offkyo.remote.ui.components.KeyButton
import com.offkyo.remote.ui.components.RepeatIconButton
import com.offkyo.remote.ui.components.SectionCard
import com.offkyo.remote.ui.components.rememberTap

private val remoteLabels = mapOf(RemoteTarget.Receiver to "Receiver", RemoteTarget.Player to "Blu-ray", RemoteTarget.Tv to "TV")

@Composable
fun RemoteScreen(state: ReceiverState, vm: MainViewModel) {
    var selected by rememberSaveable { mutableStateOf(RemoteTarget.Receiver) }
    val profile = state.effectiveProfile
    val targets = buildList {
        add(RemoteTarget.Receiver)
        if (profile.has("BD Control(CEC)")) add(RemoteTarget.Player)
        if (profile.has("TV Control(CEC)")) add(RemoteTarget.Tv)
    }
    // The profile can arrive after a selection and drop that remote.
    val target = if (selected in targets) selected else RemoteTarget.Receiver

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!state.showControls) {
            CenteredMessage(if (state.status == ConnectionStatus.NotResponding) "The receiver isn't responding." else "Not connected.")
            return@Column
        }
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            targets.forEachIndexed { i, t ->
                SegmentedButton(
                    selected = target == t,
                    onClick = { selected = t },
                    shape = SegmentedButtonDefaults.itemShape(i, targets.size),
                    // No checkmark: the filled background already marks the selection, and the
                    // check would steal room from the label on narrow screens or large fonts.
                    icon = {},
                ) { Text(remoteLabels.getValue(t), maxLines = 1, softWrap = false) }
            }
        }
        val key: (String) -> Unit = { vm.remote(target, it) }
        when (target) {
            RemoteTarget.Receiver -> ReceiverRemote(state, vm, key)
            RemoteTarget.Player -> PlayerRemote(state, vm, key)
            RemoteTarget.Tv -> TvRemote(state, vm, key)
        }
    }
}

/**
 * Power on the left, two keys at their natural width on the right. Labels are never squeezed;
 * at extreme font sizes the keys wrap onto the next line instead.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TopKeys(power: () -> Unit, first: Pair<String, () -> Unit>, second: Pair<String, () -> Unit>) {
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        PowerKey(power)
        Spacer(Modifier.weight(1f))
        KeyButton(first.first, first.second)
        KeyButton(second.first, second.second)
    }
}

/**
 * Equal-width keys in one row when the widest label fits, otherwise in balanced rows
 * (4 keys → 2×2, 3 → 2 + 1), so narrow phones, Fold cover screens and large fonts neither clip
 * labels nor strand one key on its own line.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KeyGrid(keys: List<Pair<String, () -> Unit>>) {
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelLarge // what FilledTonalButton uses for its label
    val density = LocalDensity.current
    val gap = 8.dp
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val widestKey = with(density) {
            keys.maxOf { (label, _) ->
                val text = measurer.measure(label, style, maxLines = 1, softWrap = false).size.width.toDp()
                maxOf(ButtonDefaults.MinWidth, text + KEY_SIDE_PADDING * 2 + 4.dp)
            }
        }
        val fitsOneRow = widestKey * keys.size + gap * (keys.size - 1) <= maxWidth
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalArrangement = Arrangement.spacedBy(gap),
            maxItemsInEachRow = if (fitsOneRow) keys.size else (keys.size + 1) / 2,
        ) {
            keys.forEach { (label, onClick) -> KeyButton(label, onClick, Modifier.weight(1f)) }
        }
    }
}

/** Matches KeyButton's horizontal content padding. */
private val KEY_SIDE_PADDING = 4.dp

/**
 * A row of keys that wraps onto another line when the labels don't fit (narrow phones, Fold
 * cover screens, large font or screen zoom) instead of clipping them.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KeyRow(content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
private fun FlowRowScope.Key(label: String, onClick: () -> Unit) = KeyButton(label, onClick, Modifier.weight(1f))

@Composable
private fun ReceiverRemote(state: ReceiverState, vm: MainViewModel, key: (String) -> Unit) {
    val profile = state.effectiveProfile
    SectionCard(null) {
        KeyGrid(
            buildList {
                if (profile.has("Home")) add("Home" to { key("HOME") })
                if (profile.has("Quick")) add("Quick" to { key("QUICK") })
                // NRI reports Menu disabled, but the physical remote's Setup key is OSDMENU.
                add("Setup" to { key("MENU") })
            },
        )
        DPad(onKey = key, modifier = Modifier.fillMaxWidth())
        KeyGrid(listOf("Return" to { key("EXIT") }, "Audio" to { key("AUDIO") }, "Video" to { key("VIDEO") }))
        KeyGrid(listOf("Display" to { vm.display() }, "Dimmer" to { vm.dimmer() }))
    }
    if (state.power == true) VolumeStrip(state, vm)
}

@Composable
private fun CecNotice(state: ReceiverState, vm: MainViewModel) {
    if (state.cecEnabled == false) {
        SectionCard("HDMI-CEC is off") {
            Text("Player and TV keys travel over HDMI-CEC, which is disabled on the receiver.")
            Button(onClick = vm::enableCec) { Text("Turn on HDMI-CEC") }
        }
    }
}

@Composable
private fun PlayerRemote(state: ReceiverState, vm: MainViewModel, key: (String) -> Unit) {
    CecNotice(state, vm)
    if (state.power == true && state.input != null && state.input != "10") {
        SectionCard(null) {
            Text(
                "Player keys go to the device on the current input.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = { vm.selectInput("10") }) { Text("Switch to BD/DVD") }
        }
    }
    SectionCard(null) {
        TopKeys(power = { key("POWER") }, "Top menu" to { key("TOPMENU") }, "Menu" to { key("MENU") })
        TransportRow(key)
        DPad(onKey = key, modifier = Modifier.fillMaxWidth())
        KeyGrid(
            listOf(
                "Return" to { key("RETURN") }, "Setup" to { key("SETUP") },
                "Display" to { key("DISP") }, "Clear" to { key("CLEAR") },
            ),
        )
        ColorKeys(key)
    }
    NumberPad(key)
}

@Composable
private fun TvRemote(state: ReceiverState, vm: MainViewModel, key: (String) -> Unit) {
    CecNotice(state, vm)
    SectionCard(null) {
        TopKeys(power = { key("POWER") }, "Input" to { key("INPUT") }, "Guide" to { key("GUIDE") })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            RockerColumn("Vol", Icons.Filled.Add, Icons.Filled.Remove, { key("VLUP") }, { key("VLDN") })
            FilledTonalIconButton(onClick = { key("MUTE") }, Modifier.size(56.dp)) {
                Icon(Icons.AutoMirrored.Filled.VolumeOff, "TV mute")
            }
            RockerColumn("Ch", Icons.Filled.KeyboardArrowUp, Icons.Filled.KeyboardArrowDown, { key("CHUP") }, { key("CHDN") })
        }
        DPad(onKey = key, modifier = Modifier.fillMaxWidth())
        KeyGrid(
            listOf(
                "Return" to { key("RETURN") }, "Setup" to { key("SETUP") },
                "Info" to { key("DISP") }, "Last ch" to { key("PREV") }, // previous channel
            ),
        )
        ColorKeys(key)
    }
    NumberPad(key)
}

@Composable
private fun RockerColumn(label: String, up: ImageVector, down: ImageVector, onUp: () -> Unit, onDown: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        RepeatIconButton(up, "$label up", onUp)
        Text(label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(4.dp))
        RepeatIconButton(down, "$label down", onDown)
    }
}

@Composable
private fun PowerKey(onClick: () -> Unit) {
    val tap = rememberTap()
    FilledTonalIconButton(onClick = { tap(onClick) }, Modifier.size(48.dp)) {
        Icon(Icons.Filled.PowerSettingsNew, "Power", tint = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun TransportRow(key: (String) -> Unit) {
    val tap = rememberTap()
    val keys: List<Pair<ImageVector, String>> = listOf(
        Icons.Filled.SkipPrevious to "SKIP.R", Icons.Filled.FastRewind to "REW",
        Icons.Filled.FastForward to "FF", Icons.Filled.SkipNext to "SKIP.F",
        Icons.Filled.PlayArrow to "PLAY", Icons.Filled.Pause to "PAUSE", Icons.Filled.Stop to "STOP",
    )
    // Two rows: seven 48 dp touch targets don't fit across most phones.
    val (seek, play) = keys.partition { it.second in setOf("SKIP.R", "REW", "FF", "SKIP.F") }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            seek.forEach { (icon, k) ->
                FilledTonalIconButton(onClick = { tap { key(k) } }) { Icon(icon, k) }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally)) {
            play.forEach { (icon, k) ->
                FilledTonalIconButton(onClick = { tap { key(k) } }, Modifier.size(56.dp)) { Icon(icon, k, Modifier.size(28.dp)) }
            }
        }
    }
}

/** CEC color keys A–D. North America: A red, B green, C blue, D yellow (PROTOCOL.md §7). */
@Composable
private fun ColorKeys(key: (String) -> Unit) {
    val tap = rememberTap()
    val colors = listOf("A" to Color(0xFFE53935), "B" to Color(0xFF43A047), "C" to Color(0xFF1E88E5), "D" to Color(0xFFFDD835))
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
        colors.forEach { (k, c) ->
            TextButton(onClick = { tap { key(k) } }) {
                Box(Modifier.size(width = 36.dp, height = 12.dp).background(c, CircleShape))
            }
        }
    }
}

@Composable
private fun NumberPad(key: (String) -> Unit) {
    SectionCard("Numbers") {
        listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9")).forEach { row ->
            KeyRow { row.forEach { n -> Key(n) { key(n) } } }
        }
        KeyRow {
            Spacer(Modifier.weight(1f))
            Key("0") { key("0") }
            Spacer(Modifier.weight(1f))
        }
        Spacer(Modifier.height(4.dp))
    }
}

/** Receiver volume and mute, kept on the receiver remote so you don't need to switch tabs. */
@Composable
private fun VolumeStrip(state: ReceiverState, vm: MainViewModel) {
    SectionCard(null) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            RepeatIconButton(Icons.Filled.Remove, "Volume down", vm::volumeDown)
            Text(
                "Volume ${state.volume ?: "—"}" + if (state.muted == true) " (muted)" else "",
                style = MaterialTheme.typography.titleMedium,
            )
            RepeatIconButton(Icons.Filled.Add, "Volume up", vm::volumeUp)
        }
        TextButton(onClick = vm::toggleMute, modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Text(if (state.muted == true) "Unmute" else "Mute")
        }
    }
}
