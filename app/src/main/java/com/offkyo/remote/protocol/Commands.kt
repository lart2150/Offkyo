package com.offkyo.remote.protocol

/**
 * Builds outgoing commands. Kept free of Android types so the exact strings can be tested.
 * Ranges come from the receiver's profile (PROTOCOL.md §8.1); values are clamped to them.
 */
object Commands {
    fun power(on: Boolean) = if (on) "PWR01" else "PWR00"

    const val VOLUME_UP = "MVLUP"
    const val VOLUME_DOWN = "MVLDOWN"

    /** Absolute volume as 2-digit hex, clamped to 0..[max] (the profile's raw volume range). */
    fun volume(value: Int, max: Int) = "MVL" + Codec.hex2(value.coerceIn(0, max.coerceIn(0, 0xFF)))

    /** Toggle based on what the receiver last reported; unknown counts as not muted. */
    fun toggleMute(currentlyMuted: Boolean?) = if (currentlyMuted == true) "AMT00" else "AMT01"

    fun input(selectorId: String) = "SLI" + selectorId.trim().uppercase().padStart(2, '0')

    fun listeningMode(code: String) = "LMD" + code.trim().uppercase().padStart(2, '0')

    fun bass(value: Int, control: Control?) = "TFRB" + Codec.signedLevel(clamp(value, control, -10, 10))
    fun treble(value: Int, control: Control?) = "TFRT" + Codec.signedLevel(clamp(value, control, -10, 10))
    fun center(value: Int, control: Control?) = "CTL" + Codec.signedLevel(clamp(value, control, -12, 12))
    fun subwoofer(value: Int, control: Control?) = "SWL" + Codec.signedLevel(clamp(value, control, -15, 12))

    fun phaseMatchingBass(on: Boolean) = if (on) "PMB01" else "PMB00"
    fun musicOptimizer(on: Boolean) = if (on) "MOT01" else "MOT00"

    const val DISPLAY = "DIFTG"
    const val DIMMER = "DIMDIM"
    const val CEC_ON = "CEC01"

    /** Pre-2016 signed levels are one hex digit, so ±15 is the most the format can carry. */
    private fun clamp(value: Int, control: Control?, defaultMin: Int, defaultMax: Int): Int {
        val min = (control?.min ?: defaultMin).coerceAtLeast(-15)
        val max = (control?.max ?: defaultMax).coerceAtMost(15)
        return value.coerceIn(min, max)
    }
}
