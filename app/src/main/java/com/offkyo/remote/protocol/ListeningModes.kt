package com.offkyo.remote.protocol

data class ListeningMode(val code: String, val name: String)

data class ModeGroup(val title: String, val modes: List<ListeningMode>)

/**
 * Direct `LMD<hex>` listening modes, shown as a selector list instead of the official
 * app's MOVIE/MUSIC/GAME cycle buttons. See PROTOCOL.md §8.2.
 *
 * Probed on the TX-NR525 with an analog 2.0 signal (PROTOCOL.md §6.1): everything below is
 * accepted except `07` Mono Movie, `40` Straight Decode and `90` PLIIz Height, which answer
 * `N/A`. Those are kept because they may work with Dolby/DTS input or other speaker setups.
 * The app marks rejected modes per signal format at runtime.
 */
object ListeningModes {
    private fun m(code: String, name: String) = ListeningMode(code, name)

    val groups: List<ModeGroup> = listOf(
        ModeGroup(
            "Basic",
            listOf(m("00", "Stereo"), m("01", "Direct"), m("0C", "All Ch Stereo"), m("0F", "Mono"), m("13", "Full Mono")),
        ),
        // `02` Surround is left out: the TX-NR525 answers it with `80` (PLII Movie).
        ModeGroup(
            "Decode",
            listOf(m("40", "Straight Decode")),
        ),
        ModeGroup(
            "Movie",
            listOf(
                m("80", "Dolby PLII Movie"), m("82", "DTS Neo:6 Cinema"), m("90", "Dolby PLIIz Height"),
                m("0D", "Theater-Dimensional"), m("03", "Film"), m("05", "Action"), m("07", "Mono Movie"),
                m("0B", "TV Logic"),
            ),
        ),
        ModeGroup(
            "Music",
            listOf(
                m("81", "Dolby PLII Music"), m("83", "DTS Neo:6 Music"), m("06", "Musical"),
                m("08", "Orchestra"), m("09", "Unplugged"), m("0A", "Studio-Mix"),
            ),
        ),
        ModeGroup(
            "Game",
            listOf(m("86", "Dolby PLII Game"), m("0E", "Game-Sports")),
        ),
    )

    /** Display names for every code the receiver might report, including ones not offered above. */
    private val names: Map<String, String> = buildMap {
        groups.flatMap { it.modes }.forEach { put(it.code, it.name) }
        putAll(
            mapOf(
                "04" to "THX", "11" to "Pure Audio", "12" to "Multiplex", "14" to "Dolby Virtual",
                "15" to "DTS Surround Sensation", "16" to "Audyssey DSX", "1F" to "Whole House",
                "23" to "Stage", "25" to "Action", "26" to "Music", "2E" to "Sports",
                "41" to "Dolby EX", "42" to "THX Cinema", "43" to "THX Surround EX", "44" to "THX Music",
                "45" to "THX Games", "84" to "PLII THX Cinema", "85" to "Neo:6 THX Cinema",
                "87" to "Neural Surround", "88" to "Neural THX", "89" to "PLII THX Games",
                "91" to "Neo:6 Cinema + DTS SS", "92" to "Neo:6 Music + DTS SS",
                "93" to "Neural Digital Music", "FF" to "Auto Surround",
            ),
        )
    }

    fun name(code: String?): String = when (code) {
        null -> "—"
        else -> names[code.uppercase()] ?: "Mode $code"
    }

    /** Modes that bypass tone controls. */
    val toneBypassing = setOf("01", "11")
}
