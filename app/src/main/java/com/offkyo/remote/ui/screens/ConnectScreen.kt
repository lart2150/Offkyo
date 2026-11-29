package com.offkyo.remote.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.offkyo.remote.ui.MainViewModel
import com.offkyo.remote.ui.components.SectionCard

private fun isIpv4(s: String): Boolean {
    val parts = s.trim().split('.')
    return parts.size == 4 && parts.all { p -> p.length in 1..3 && p.all(Char::isDigit) && p.toInt() in 0..255 }
}

@Composable
fun ConnectScreen(vm: MainViewModel) {
    val discovery by vm.discoveryState.collectAsStateWithLifecycle()
    var manualIp by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(Unit) { vm.scan() }

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Offkyo", style = MaterialTheme.typography.displaySmall)
        Text(
            "Find your Onkyo receiver on this Wi-Fi network.",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        SectionCard("On this network") {
            if (discovery.found.isEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (discovery.scanning) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(if (discovery.scanning) "Searching…" else "No receivers answered.")
                }
            }
            discovery.found.forEach { r ->
                ListItem(
                    headlineContent = { Text(r.model, maxLines = 1) },
                    supportingContent = { Text(r.host, maxLines = 1) },
                    leadingContent = { Icon(Icons.Filled.Speaker, null) },
                    modifier = Modifier.fillMaxWidth(),
                    trailingContent = { Button(onClick = { vm.choose(r) }) { Text("Connect") } },
                )
            }
            OutlinedButton(onClick = vm::scan, enabled = !discovery.scanning) { Text("Search again") }
        }

        SectionCard("Enter IP address") {
            val valid = isIpv4(manualIp)
            OutlinedTextField(
                value = manualIp,
                onValueChange = { manualIp = it },
                label = { Text("Receiver IP") },
                placeholder = { Text("192.168.1.189") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { if (valid) vm.chooseManual(manualIp) }),
                modifier = Modifier.fillMaxWidth(),
            )
            Button(onClick = { vm.chooseManual(manualIp) }, enabled = valid) { Text("Connect") }
        }
    }
}
