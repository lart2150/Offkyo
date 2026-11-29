package com.offkyo.remote.ui

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.offkyo.remote.data.ConnectionStatus
import com.offkyo.remote.data.ReceiverClient
import com.offkyo.remote.data.ReceiverState
import com.offkyo.remote.data.SavedReceiver
import com.offkyo.remote.data.SavedReceiverStore
import com.offkyo.remote.data.ToggleIntent
import com.offkyo.remote.protocol.Commands
import com.offkyo.remote.protocol.DiscoveredReceiver
import com.offkyo.remote.protocol.Discovery
import com.offkyo.remote.protocol.Iscp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
        client.enterForeground() // cancels a pending grace-period disconnect
        viewModelScope.launch {
            val r = store.saved.first() ?: return@launch
            val s = state.value
            if (started && (s.host != r.host || s.status == ConnectionStatus.Idle)) client.connect(r.host, r.port)
        }
    }

    /**
     * Leaving the screen frees the receiver's socket after a 30 s grace period (like the official
     * app, which disconnects in the background), so quick app switches don't reconnect. A
     * rotation also stops the Activity, but the ViewModel survives it, so nothing changes.
     */
    fun onStop(changingConfigurations: Boolean) {
        if (changingConfigurations) return
        started = false
        client.enterBackground()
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

    private val profile get() = state.value.effectiveProfile

    fun setPower(on: Boolean) = client.send(Commands.power(on), "PWR")
    fun volumeUp() = client.step(Commands.VOLUME_UP)
    fun volumeDown() = client.step(Commands.VOLUME_DOWN)
    fun setVolume(v: Int) = client.send(Commands.volume(v, profile.mainVolumeMax), "MVL")

    private val muteIntent = ToggleIntent { SystemClock.elapsedRealtime() }

    init {
        // Any new mute report (our echo, the IR remote, another app) is fresher than our intent.
        viewModelScope.launch { state.map { it.muted }.distinctUntilChanged().collect { muteIntent.forget() } }
    }

    /** Same coalesce key, so a quick second tap replaces the first: net "no change". */
    fun toggleMute() {
        val target = muteIntent.next(state.value.muted)
        if (!client.send(Commands.mute(target), "AMT")) muteIntent.forget()
    }
    fun selectInput(id: String) = client.send(Commands.input(id), "SLI")

    fun selectListeningMode(code: String) = client.selectListeningMode(code)

    fun setBass(v: Int) = client.send(Commands.bass(v, profile.control("Bass")), "TFRB")
    fun setTreble(v: Int) = client.send(Commands.treble(v, profile.control("Treble")), "TFRT")
    fun setCenter(v: Int) = client.send(Commands.center(v, profile.control("Center Level")), "CTL")
    fun setSubwoofer(v: Int) = client.send(Commands.subwoofer(v, profile.control("Subwoofer Level")), "SWL")
    fun retryControl(cmd: String) = client.retryControl(cmd)
    fun retryConnection() = client.retryNow()
    fun setPhaseMatchingBass(on: Boolean) = client.send(Commands.phaseMatchingBass(on), "PMB")
    fun setMusicOptimizer(on: Boolean) = client.send(Commands.musicOptimizer(on), "MOT")

    fun remote(target: RemoteTarget, key: String) = client.send(target.prefix + key)
    fun display() = client.send(Commands.DISPLAY)
    fun dimmer() = client.send(Commands.DIMMER)
    fun enableCec() = client.send(Commands.CEC_ON, "CEC")
}

/** Wrapper so "loaded, nothing saved" differs from "not loaded yet". */
data class SavedSlot(val receiver: SavedReceiver?)
