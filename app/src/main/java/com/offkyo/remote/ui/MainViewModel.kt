package com.offkyo.remote.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.offkyo.remote.data.ConnectionStatus
import com.offkyo.remote.data.ReceiverClient
import com.offkyo.remote.data.ReceiverState
import com.offkyo.remote.data.SavedReceiver
import com.offkyo.remote.data.SavedReceiverStore
import com.offkyo.remote.protocol.Codec
import com.offkyo.remote.protocol.DiscoveredReceiver
import com.offkyo.remote.protocol.Discovery
import com.offkyo.remote.protocol.Iscp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Remote keys sent as `<prefix><key>`: receiver OSD, Blu-ray (CEC), TV (CEC). */
enum class RemoteTarget(val prefix: String) { Receiver("OSD"), Player("CDV"), Tv("CTV") }

data class DiscoveryState(val scanning: Boolean = false, val found: List<DiscoveredReceiver> = emptyList())

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val client = ReceiverClient(viewModelScope)
    private val discovery = Discovery(app)
    private val store = SavedReceiverStore(app)

    val state: StateFlow<ReceiverState> = client.state

    /** `null` until DataStore has loaded, then the saved receiver or `Unset`. */
    val saved: StateFlow<SavedSlot?> = MutableStateFlow<SavedSlot?>(null).also { flow ->
        viewModelScope.launch { store.saved.collect { flow.value = SavedSlot(it) } }
    }.asStateFlow()

    private val _discovery = MutableStateFlow(DiscoveryState())
    val discoveryState: StateFlow<DiscoveryState> = _discovery.asStateFlow()
    private var scanJob: Job? = null
    private var started = false

    // ---- lifecycle ------------------------------------------------------------------------

    /** Called when the UI becomes visible. Reconnects to the saved receiver. */
    fun onStart() {
        started = true
        viewModelScope.launch {
            val r = store.saved.first() ?: return@launch
            val s = state.value
            if (started && (s.host != r.host || s.status == ConnectionStatus.Idle)) client.connect(r.host, r.port)
        }
    }

    /** The official app disconnects in the background too; it keeps the receiver's socket free. */
    fun onStop() {
        started = false
        client.disconnect()
    }

    // ---- receiver selection ---------------------------------------------------------------

    fun scan() {
        scanJob?.cancel()
        _discovery.value = DiscoveryState(scanning = true)
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                discovery.scan().collect { r -> _discovery.update { it.copy(found = it.found + r) } }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // No Wi-Fi or socket error: leave the list as is; manual IP still works.
            } finally {
                // A cancelled scan must not clear the flag of the scan that replaced it.
                if (scanJob === coroutineContext[Job]) _discovery.update { it.copy(scanning = false) }
            }
        }
        scanJob = job
        job.start()
    }

    fun choose(r: DiscoveredReceiver) = choose(SavedReceiver(r.host, r.port, r.model, r.identifier))

    fun chooseManual(host: String, port: Int = Iscp.DEFAULT_PORT) = choose(SavedReceiver(host.trim(), port, "", ""))

    private fun choose(r: SavedReceiver) {
        scanJob?.cancel()
        viewModelScope.launch { store.save(r) }
        client.connect(r.host, r.port)
    }

    fun forgetReceiver() {
        client.disconnect()
        viewModelScope.launch { store.clear() }
    }

    // ---- commands -------------------------------------------------------------------------

    fun setPower(on: Boolean) = client.send(if (on) "PWR01" else "PWR00", "PWR")
    fun volumeUp() = client.send("MVLUP")
    fun volumeDown() = client.send("MVLDOWN")
    fun setVolume(v: Int) = client.send("MVL" + Codec.hex2(v.coerceIn(0, state.value.effectiveProfile.mainVolumeMax)), "MVL")
    fun toggleMute() = client.send(if (state.value.muted == true) "AMT00" else "AMT01", "AMT")
    fun selectInput(id: String) = client.send("SLI$id", "SLI")

    fun selectListeningMode(code: String) = client.selectListeningMode(code)

    fun setBass(v: Int) = client.send("TFRB" + Codec.signedLevel(v), "TFRB")
    fun setTreble(v: Int) = client.send("TFRT" + Codec.signedLevel(v), "TFRT")
    fun setCenter(v: Int) = client.send("CTL" + Codec.signedLevel(v), "CTL")
    fun setSubwoofer(v: Int) = client.send("SWL" + Codec.signedLevel(v), "SWL")
    fun setPhaseMatchingBass(on: Boolean) = client.send(if (on) "PMB01" else "PMB00", "PMB")
    fun setMusicOptimizer(on: Boolean) = client.send(if (on) "MOT01" else "MOT00", "MOT")

    fun remote(target: RemoteTarget, key: String) = client.send(target.prefix + key)
    fun display() = client.send("DIFTG")
    fun dimmer() = client.send("DIMDIM")
    fun enableCec() = client.send("CEC01", "CEC")
}

/** Wrapper so "loaded, nothing saved" differs from "not loaded yet". */
data class SavedSlot(val receiver: SavedReceiver?)
