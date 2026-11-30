package com.offkyo.remote.data

import com.offkyo.remote.protocol.AudioInfo
import com.offkyo.remote.protocol.Codec
import com.offkyo.remote.protocol.IscpMessage
import com.offkyo.remote.protocol.ReceiverProfile

/**
 * [Connected] means the receiver is actually answering, not just that TCP connected: a wedged
 * TX-NR525 accepts connections and then never replies. That case is [NotResponding].
 */
enum class ConnectionStatus { Idle, Connecting, Connected, Reconnecting, NotResponding }

/**
 * Everything the app knows about the receiver. Built only from what the receiver reports:
 * every inbound message is applied as state, whether it's an echo of our own command, a
 * reply to a query, or an unsolicited push from the knob or the IR remote.
 */
data class ReceiverState(
    val status: ConnectionStatus = ConnectionStatus.Idle,
    val host: String? = null,
    val lastError: String? = null,
    val profile: ReceiverProfile? = null,

    val power: Boolean? = null,
    val volume: Int? = null,
    val muted: Boolean? = null,
    val input: String? = null,
    val listeningMode: String? = null,
    val audioInfo: AudioInfo? = null,

    val bass: Int? = null,
    val treble: Int? = null,
    val center: Int? = null,
    val subwoofer: Int? = null,
    val phaseMatchingBass: Boolean? = null,
    val musicOptimizer: Boolean? = null,

    val cecEnabled: Boolean? = null,
    val dimmer: Int? = null,
    val tunerFrequency: String? = null,
    val zone2Power: Boolean? = null,

    /** Listening modes the receiver rejected, keyed by [AudioInfo.formatKey]. */
    val rejectedModes: Map<String, Set<String>> = emptyMap(),

    /**
     * Level commands (`TFR`, `CTL`, `SWL`) the receiver answered with `N/A`, e.g. center level
     * while the center speaker is off. Queries still return the stored value, so a later
     * value doesn't clear this; only a retry or a new connection does.
     */
    val unavailableControls: Set<String> = emptySet(),

    /**
     * The receiver kept accepting connections without answering, so automatic retries stopped
     * to give it a rest. Only the user (Retry now, or returning to the app) restarts them.
     */
    val retryPaused: Boolean = false,
) {
    val connected get() = status == ConnectionStatus.Connected

    /**
     * Show the normal screens: connected, or briefly reconnecting with values from before.
     * Reconnects happen in the background; only "not responding" (and the very first connect,
     * when there's nothing to show) take over the screen.
     */
    val showControls: Boolean
        get() = connected || (status != ConnectionStatus.NotResponding && (profile != null || power != null))
    val effectiveProfile get() = profile ?: ReceiverProfile.Fallback
    val formatKey get() = audioInfo?.formatKey ?: ""
    fun isModeRejected(code: String) = code in rejectedModes[formatKey].orEmpty()
}

private fun bool(p: String): Boolean? = when (p) {
    "01" -> true
    "00" -> false
    else -> null
}

/** Level commands whose `N/A` reply means the receiver refuses that control right now. */
val LEVEL_COMMANDS = setOf("TFR", "CTL", "SWL")

/**
 * Applies one inbound message. Unknown commands leave state unchanged. `N/A` keeps the last
 * value, except that it clears audio info and marks level controls unavailable.
 */
fun ReceiverState.apply(msg: IscpMessage): ReceiverState {
    val p = msg.param
    if (p == Codec.NA) {
        return when (msg.cmd) {
            // Audio info going N/A means "no format to report now"; don't keep a stale one.
            "IFA" -> copy(audioInfo = null)
            in LEVEL_COMMANDS -> copy(unavailableControls = unavailableControls + msg.cmd)
            else -> this
        }
    }
    return when (msg.cmd) {
        "PWR" -> copy(power = bool(p) ?: power)
        "MVL" -> copy(volume = Codec.parseHex(p) ?: volume)
        "AMT" -> copy(muted = bool(p) ?: muted)
        "SLI" -> p.uppercase().let { new ->
            // A new input means a new signal; the old format is wrong until IFA is re-read.
            copy(input = new, audioInfo = if (input != null && new != input) null else audioInfo)
        }
        "LMD" -> p.uppercase().let { new ->
            // Tone can be refused in one mode and allowed in another.
            copy(listeningMode = new, unavailableControls = if (new != listeningMode) unavailableControls - "TFR" else unavailableControls)
        }
        "IFA" -> copy(audioInfo = AudioInfo.parse(p) ?: audioInfo)
        "TFR" -> Codec.parseTone(p).let { (b, t) -> copy(bass = b ?: bass, treble = t ?: treble) }
        "CTL" -> copy(center = Codec.parseSignedLevel(p) ?: center)
        "SWL" -> copy(subwoofer = Codec.parseSignedLevel(p) ?: subwoofer)
        "PMB" -> copy(phaseMatchingBass = bool(p) ?: phaseMatchingBass)
        "MOT" -> copy(musicOptimizer = bool(p) ?: musicOptimizer)
        "CEC" -> copy(cecEnabled = bool(p) ?: cecEnabled)
        "DIM" -> copy(dimmer = p.toIntOrNull(16) ?: dimmer)
        "TUN" -> copy(tunerFrequency = p)
        "ZPW" -> copy(zone2Power = bool(p) ?: zone2Power)
        "NRI" -> ReceiverProfile.parse(p)?.let { copy(profile = it) } ?: this
        else -> this
    }
}
