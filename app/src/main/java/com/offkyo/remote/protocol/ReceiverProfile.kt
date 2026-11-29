package com.offkyo.remote.protocol

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import kotlin.math.roundToInt

data class Zone(val id: Int, val name: String, val enabled: Boolean, val volMax: Int, val volStep: Float)

data class Selector(
    /** Uppercase 2-digit hex, ready to send as `SLI<id>`. */
    val id: String,
    val name: String,
    /** Main = 1, Zone2 = 2, Zone3 = 4, Zone4 = 8. */
    val zoneMask: Int,
)

data class Control(
    val id: String,
    val enabled: Boolean,
    val min: Int? = null,
    val max: Int? = null,
    val step: Int? = null,
    val code: String? = null,
)

data class Preset(val id: Int, val band: Int, val freq: String, val name: String)

/** Capability profile from `NRIQSTN`. See PROTOCOL.md §5 and §6. */
data class ReceiverProfile(
    val model: String,
    val year: Int,
    val zones: List<Zone>,
    val selectors: List<Selector>,
    val controls: Map<String, Control>,
    val presets: List<Preset>,
) {
    fun control(id: String): Control? = controls[id]?.takeIf { it.enabled }
    fun has(id: String) = control(id) != null

    /**
     * Highest raw `MVL` value. With `volstep="0.5"` the raw value is 2× the dB number
     * (PROTOCOL.md §4.2), so the raw range is volmax / volstep.
     */
    val mainVolumeMax: Int
        get() = zones.firstOrNull { it.id == 1 }?.takeIf { it.volMax > 0 }
            ?.let { z -> (z.volMax / (z.volStep.takeIf { it > 0f } ?: 1f)).roundToInt() } ?: 80
    val mainSelectors: List<Selector> get() = selectors.filter { it.zoneMask and 1 != 0 }

    companion object {
        /** Used until the NRI reply arrives, or if the receiver never answers it. */
        val Fallback = ReceiverProfile(
            model = "",
            year = 0,
            zones = listOf(Zone(1, "Main", true, 80, 1f)),
            selectors = listOf(
                Selector("10", "BD/DVD", 1), Selector("01", "CBL/SAT", 1), Selector("02", "GAME", 1),
                Selector("05", "PC", 1), Selector("03", "AUX", 1), Selector("23", "TV/CD", 1),
                Selector("24", "FM", 1), Selector("25", "AM", 1), Selector("2B", "NET", 1),
                Selector("29", "USB", 1),
            ),
            controls = listOf(
                Control("Bass", true, -10, 10, 2), Control("Treble", true, -10, 10, 2),
                Control("Center Level", true, -12, 12, 1), Control("Subwoofer Level", true, -15, 12, 1),
                Control("Phase Matching Bass", true), Control("Cursor", true), Control("Home", true),
                Control("Quick", true), Control("BD Control(CEC)", true), Control("TV Control(CEC)", true),
            ).associateBy { it.id },
            presets = emptyList(),
        )

        /** Parses the NRI reply parameter (`<?xml …><response status="ok"><device …>`). */
        fun parse(xml: String): ReceiverProfile? = runCatching { parseOrThrow(xml) }.getOrNull()

        private fun parseOrThrow(xml: String): ReceiverProfile? {
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            parser.setInput(StringReader(xml.substring(xml.indexOf('<').coerceAtLeast(0))))

            var model = ""
            var year = 0
            val zones = mutableListOf<Zone>()
            val selectors = LinkedHashMap<String, Selector>()
            val controls = LinkedHashMap<String, Control>()
            val presets = mutableListOf<Preset>()
            var status: String? = null

            fun attr(name: String): String? = parser.getAttributeValue(null, name)
            fun intAttr(name: String): Int? = attr(name)?.trim()?.toIntOrNull()
            fun hexAttr(name: String): Int? = attr(name)?.trim()?.toIntOrNull(16)

            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != XmlPullParser.START_TAG) continue
                when (parser.name) {
                    "response" -> status = attr("status")
                    "model" -> model = parser.nextText().trim()
                    "year" -> year = parser.nextText().trim().toIntOrNull() ?: 0
                    "zone" -> zones += Zone(
                        id = intAttr("id") ?: continue,
                        name = attr("name")?.trim().orEmpty(),
                        enabled = attr("value") == "1",
                        volMax = intAttr("volmax") ?: 0,
                        volStep = attr("volstep")?.toFloatOrNull() ?: 1f,
                    )
                    "selector" -> {
                        // Skip disabled and duplicate entries; names are space-padded; ids lowercase.
                        if (attr("value") != "1") continue
                        val id = attr("id")?.trim()?.uppercase()?.padStart(2, '0') ?: continue
                        if (id in selectors) continue
                        selectors[id] = Selector(
                            id = id,
                            name = attr("name")?.trim().orEmpty().ifEmpty { id },
                            zoneMask = (hexAttr("zone") ?: 0x0F) and 0x0F,
                        )
                    }
                    "control" -> {
                        val id = attr("id") ?: continue
                        controls[id] = Control(
                            id = id,
                            enabled = attr("value") == "1",
                            min = intAttr("min"),
                            max = intAttr("max"),
                            step = intAttr("step"),
                            code = attr("code"),
                        )
                    }
                    "preset" -> presets += Preset(
                        id = hexAttr("id") ?: continue,
                        band = intAttr("band") ?: 0,
                        freq = attr("freq")?.trim().orEmpty(),
                        name = attr("name")?.trim().orEmpty(),
                    )
                }
            }
            if (status != null && status != "ok") return null
            return ReceiverProfile(model, year, zones, selectors.values.toList(), controls, presets)
        }
    }
}
