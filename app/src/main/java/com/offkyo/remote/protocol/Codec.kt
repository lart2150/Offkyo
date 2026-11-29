package com.offkyo.remote.protocol

import kotlin.math.abs

/** Parameter encodings used by the main-zone commands. See PROTOCOL.md §4 and §8.1. */
object Codec {
    const val NA = "N/A"

    /** 2-digit uppercase hex: volume (`MVL28`), selector (`SLI10`), listening mode (`LMD80`). */
    fun hex2(n: Int): String = "%02X".format(n)

    fun parseHex(s: String): Int? = s.trim().toIntOrNull(16)

    /** Pre-2016 signed level: `-A`..`00`..`+A` (tone, center, subwoofer). */
    fun signedLevel(n: Int): String =
        if (n == 0) "00" else (if (n > 0) "+" else "-") + abs(n).toString(16).uppercase()

    fun parseSignedLevel(s: String): Int? {
        val t = s.trim()
        if (t.isEmpty() || t == NA) return null
        return when (t[0]) {
            '+' -> t.substring(1).toIntOrNull(16)
            '-' -> t.substring(1).toIntOrNull(16)?.let { -it }
            else -> t.toIntOrNull(16)
        }
    }

    private val bassRe = Regex("B([+-]?[0-9A-Fa-f]{1,2})")
    private val trebleRe = Regex("T([+-]?[0-9A-Fa-f]{1,2})")

    /** `TFRB+4T-2` reply parameter → (bass, treble). */
    fun parseTone(param: String): Pair<Int?, Int?> =
        bassRe.find(param)?.groupValues?.get(1)?.let(::parseSignedLevel) to
            trebleRe.find(param)?.groupValues?.get(1)?.let(::parseSignedLevel)
}

/** Parsed `IFA` reply: `HDMI 1,PCM,48 kHz,2.0 ch,Direct,2.0 ch,` */
data class AudioInfo(
    val input: String,
    val format: String,
    val sampleRate: String,
    val inputChannels: String,
    val listeningMode: String,
    val outputChannels: String,
) {
    /**
     * Key for caching which listening modes this signal format accepts. Digital signals have a
     * format (`PCM 2.0 ch`); analog ones report only the input (`Analog,,,,…`), so use that.
     */
    val formatKey: String
        get() = if (format.isNotBlank()) "$format $inputChannels".trim() else input.trim()

    companion object {
        fun parse(param: String): AudioInfo? {
            if (param == Codec.NA) return null
            val f = param.split(',').map { it.trim() }
            fun at(i: Int) = f.getOrElse(i) { "" }
            return AudioInfo(at(0), at(1), at(2), at(3), at(4), at(5))
        }
    }
}
