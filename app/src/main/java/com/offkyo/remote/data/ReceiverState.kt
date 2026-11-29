package com.offkyo.remote.data

import com.offkyo.remote.protocol.AudioInfo
import com.offkyo.remote.protocol.Codec
import com.offkyo.remote.protocol.IscpMessage
import com.offkyo.remote.protocol.ReceiverProfile

enum class ConnectionStatus { Idle, Connecting, Connected, Reconnecting }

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
) {
    val connected get() = status == ConnectionStatus.Connected
    val effectiveProfile get() = profile ?: ReceiverProfile.Fallback
    val formatKey get() = audioInfo?.formatKey ?: ""
    fun isModeRejected(code: String) = code in rejectedModes[formatKey].orEmpty()
}

private fun bool(p: String): Boolean? = when (p) {
    "01" -> true
    "00" -> false
    else -> null
}

/** Applies one inbound message. Unknown commands and `N/A` leave state unchanged. */
fun ReceiverState.apply(msg: IscpMessage): ReceiverState {
    val p = msg.param
    // Audio info going N/A means "no format to report now"; don't keep showing a stale one.
    if (p == Codec.NA) return if (msg.cmd == "IFA") copy(audioInfo = null) else this
    return when (msg.cmd) {
        "PWR" -> copy(power = bool(p) ?: power)
        "MVL" -> copy(volume = Codec.parseHex(p) ?: volume)
        "AMT" -> copy(muted = bool(p) ?: muted)
        "SLI" -> copy(input = p.uppercase())
        "LMD" -> copy(listeningMode = p.uppercase())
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
