package com.offkyo.remote.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.SettingsRemote
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.offkyo.remote.data.ConnectionStatus
import com.offkyo.remote.data.ReceiverState
import com.offkyo.remote.ui.screens.ConnectScreen
import com.offkyo.remote.ui.screens.HomeScreen
import com.offkyo.remote.ui.screens.RemoteScreen
import com.offkyo.remote.ui.screens.SoundScreen

private enum class Tab(val label: String, val icon: ImageVector) {
    Home("Home", Icons.Filled.Home),
    Sound("Sound", Icons.Filled.GraphicEq),
    Remote("Remote", Icons.Filled.SettingsRemote),
}

@Composable
fun OffkyoApp(vm: MainViewModel) {
    val saved by vm.saved.collectAsStateWithLifecycle()
    val slot = saved
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        when {
            slot == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            slot.receiver == null -> ConnectScreen(vm)
            else -> RemoteShell(vm, slot.receiver.model)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RemoteShell(vm: MainViewModel, savedModel: String) {
    val state by vm.state.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableStateOf(Tab.Home) }
    var menu by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(state.profile?.model?.ifEmpty { null } ?: savedModel.ifEmpty { "Offkyo" }) },
                actions = {
                    StatusChip(state)
                    IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Change receiver") }, onClick = { menu = false; vm.forgetReceiver() })
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t,
                        onClick = { tab = t },
                        icon = { Icon(t.icon, null) },
                        label = { Text(t.label) },
                    )
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding)) {
            when (tab) {
                Tab.Home -> HomeScreen(state, vm)
                Tab.Sound -> SoundScreen(state, vm)
                Tab.Remote -> RemoteScreen(state, vm)
            }
        }
    }
}

@Composable
private fun StatusChip(state: ReceiverState) {
    val (label, color) = when (state.status) {
        ConnectionStatus.Connected -> when (state.power) {
            true -> "On" to MaterialTheme.colorScheme.primary
            false -> "Standby" to MaterialTheme.colorScheme.outline
            null -> "Connected" to MaterialTheme.colorScheme.primary
        }
        ConnectionStatus.Connecting -> "Connecting…" to MaterialTheme.colorScheme.tertiary
        ConnectionStatus.Reconnecting -> "Reconnecting…" to MaterialTheme.colorScheme.error
        ConnectionStatus.NotResponding -> "Not responding" to MaterialTheme.colorScheme.error
        ConnectionStatus.Idle -> "Offline" to MaterialTheme.colorScheme.outline
    }
    AssistChip(
        onClick = {},
        label = { Text(label) },
        colors = AssistChipDefaults.assistChipColors(labelColor = color),
    )
}
