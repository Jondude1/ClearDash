package com.jondude1.cleardash.companion

import com.jondude1.cleardash.data.Geo
import com.jondude1.cleardash.data.Net
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Stage weather for the car Ghost: current conditions AT THE GPS POSITION.
 *
 * Ported from Desk Ghost's weather stack (DeskCards.kt), with Desk Ghost's
 * one change of circumstance: the desk is stationary, so its coordinates
 * are hardwired; the car moves, so everything keys off the live GPS fix.
 *
 * Source selection is Desk Ghost v1.0.1's: the keyless Open-Meteo fetch is
 * primary; when it fails for ANY reason, Hermes is asked for the same facts
 * in plain sentences and the reply is parsed back into a snapshot. When both
 * fail there is no snapshot — the stage furniture stays honestly blank.
 *
 * Refresh policy: a snapshot is fresh for ~15 minutes; a new fetch happens
 * when the snapshot is stale AND the car has moved ~3 km from the last
 * fetch point (or has no snapshot at all). [onSnapshot] fires only when the
 * new snapshot materially differs (glyph change or ≥2 °F) — that's what the
 * face's glance-up keys off.
 */
object CarWeather {

    enum class Glyph { SUNNY, CLOUDY, RAIN, STORM, SNOW }

    data class Snapshot(
        val tempF: Int,
        val highF: Int?,
        val lowF: Int?,
        val precipPct: Int?,
        val windMph: Int?,
        val condition: String,
        val glyph: Glyph,
    ) {
        /** Detail lines for the weather ask-card (Desk grammar: max 3). */
        fun cardLines(): List<String> {
            val line1 = buildString {
                append(condition.replaceFirstChar { it.uppercase() })
                if (windMph != null && windMph > 0) {
                    append(if (windMph <= 10) ", light breeze" else ", wind $windMph mph")
                }
            }
            val line2 = if (highF != null && lowF != null) "High $highF°  ·  Low $lowF°"
                else if (highF != null) "High $highF°" else ""
            val line3 = buildString {
                if (precipPct != null) append("$precipPct% rain chance")
                if (windMph != null && windMph > 10) {
                    if (isNotEmpty()) append(" · ")
                    append("Wind $windMph mph")
                }
            }
            return listOf(line1, line2, line3).filter { it.isNotBlank() }.take(3)
        }

        /** One spoken summary line for the weather intent. */
        fun spoken(): String {
            val parts = mutableListOf("It's $tempF degrees and $condition")
            if (highF != null && lowF != null) parts += "high $highF, low $lowF"
            if (precipPct != null && precipPct >= 20) parts += "$precipPct percent chance of rain"
            return parts.joinToString(", ") + "."
        }
    }

    @Volatile var current: Snapshot? = null
        private set
    @Volatile private var fetchedAt = 0L
    @Volatile private var fetchedLat = 0.0
    @Volatile private var fetchedLon = 0.0
    @Volatile private var inFlight = false

    /** Fired (on the fetch thread) when a materially new snapshot lands. */
    @Volatile var onSnapshot: ((Snapshot) -> Unit)? = null

    private const val FRESH_MS = 15 * 60_000L
    private const val MOVED_M = 3_000.0

    /**
     * Called periodically by the companion. Returns true when a fetch was
     * started (the caller needn't wait — results publish to CompanionState).
     */
    fun maybeFetch(lat: Double?, lon: Double?, roadName: String?): Boolean {
        if (lat == null || lon == null || inFlight) return false
        val now = System.currentTimeMillis()
        val snap = current
        if (snap != null && now - fetchedAt < FRESH_MS) return false
        if (snap != null && Geo.distanceM(lat, lon, fetchedLat, fetchedLon) < MOVED_M) return false
        inFlight = true
        Thread {
            try {
                val fresh = fetch(lat, lon) ?: hermesFallback(lat, lon, roadName)
                if (fresh != null) {
                    val old = current
                    current = fresh
                    fetchedAt = System.currentTimeMillis()
                    fetchedLat = lat
                    fetchedLon = lon
                    publish(fresh)
                    val material = old == null || old.glyph != fresh.glyph ||
                        kotlin.math.abs(old.tempF - fresh.tempF) >= 2
                    if (material) onSnapshot?.invoke(fresh)
                }
            } catch (_: Exception) {
            } finally {
                inFlight = false
            }
        }.apply { isDaemon = true; name = "cleardash-weather" }.start()
        return true
    }

    private fun publish(wx: Snapshot) {
        CompanionState.weatherTempF = wx.tempF
        CompanionState.weatherGlyph = wx.glyph.name
        CompanionState.weatherCondition = wx.condition
        CompanionState.weatherHighF = wx.highF
        CompanionState.weatherLowF = wx.lowF
        CompanionState.weatherPrecipPct = wx.precipPct
        CompanionState.weatherWindMph = wx.windMph
        CompanionState.weatherAt = System.currentTimeMillis()
        CompanionState.bump()
    }

    // ── Open-Meteo (primary) ──

    private fun forecastUrl(lat: Double, lon: Double): String =
        "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,weather_code,wind_speed_10m" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
            "&temperature_unit=fahrenheit&wind_speed_unit=mph&forecast_days=1&timezone=auto"

    private fun fetch(lat: Double, lon: Double): Snapshot? = try {
        val r = Net.request(forecastUrl(lat, lon), timeoutMs = 8_000)
        if (r.code in 200..299) parseOpenMeteo(r.body) else null
    } catch (_: Exception) {
        null
    }

    /** WMO weather code → (description, glyph). DeskCards' table, verbatim. */
    fun classifyWmoCode(code: Int): Pair<String, Glyph> = when (code) {
        0 -> "clear" to Glyph.SUNNY
        1 -> "mostly clear" to Glyph.SUNNY
        2 -> "partly cloudy" to Glyph.CLOUDY
        3 -> "overcast" to Glyph.CLOUDY
        45, 48 -> "foggy" to Glyph.CLOUDY
        51, 53, 55 -> "drizzle" to Glyph.RAIN
        61 -> "light rain" to Glyph.RAIN
        63, 65, 66, 67, 80, 81, 82 -> "rain" to Glyph.RAIN
        71, 73, 75, 77, 85, 86 -> "snow" to Glyph.SNOW
        95, 96, 99 -> "thunderstorms" to Glyph.STORM
        else -> "mixed skies" to Glyph.CLOUDY
    }

    fun parseOpenMeteo(body: String): Snapshot? = try {
        val o = JSONObject(body)
        val cur = o.getJSONObject("current")
        val day = o.optJSONObject("daily")
        val (desc, glyph) = classifyWmoCode(cur.optInt("weather_code", 0))
        val temp = cur.optDouble("temperature_2m", Double.NaN)
        if (temp.isNaN()) null
        else Snapshot(
            tempF = temp.roundToInt(),
            highF = day?.optJSONArray("temperature_2m_max")?.optDouble(0, Double.NaN)
                ?.takeIf { !it.isNaN() }?.roundToInt(),
            lowF = day?.optJSONArray("temperature_2m_min")?.optDouble(0, Double.NaN)
                ?.takeIf { !it.isNaN() }?.roundToInt(),
            precipPct = day?.optJSONArray("precipitation_probability_max")?.optInt(0, -1)
                ?.takeIf { it >= 0 },
            windMph = cur.optDouble("wind_speed_10m", Double.NaN)
                .takeIf { !it.isNaN() }?.roundToInt(),
            condition = desc,
            glyph = glyph,
        )
    } catch (_: Exception) {
        null
    }

    // ── Hermes fallback (Desk Ghost v1.0.1 pattern) ──

    private val tempRe = Regex("(-?\\d{1,3})\\s*(?:°|degrees?)\\b", RegexOption.IGNORE_CASE)
    private val highRe = Regex("\\bhigh\\s*(?:of\\s*)?(-?\\d{1,3})", RegexOption.IGNORE_CASE)
    private val lowRe = Regex("\\blow\\s*(?:of\\s*)?(-?\\d{1,3})", RegexOption.IGNORE_CASE)
    private val rainPctRe = Regex("(\\d{1,3})\\s*(?:%|percent)\\s*(?:chance\\s+of\\s+)?(?:rain|precip|precipitation|snow)", RegexOption.IGNORE_CASE)

    /** Extracts a snapshot from a plain-language weather reply, or null. */
    fun extractFromReply(replyText: String): Snapshot? {
        val temp = tempRe.find(replyText)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val high = highRe.find(replyText)?.groupValues?.get(1)?.toIntOrNull()
        val low = lowRe.find(replyText)?.groupValues?.get(1)?.toIntOrNull()
        val rain = rainPctRe.find(replyText)?.groupValues?.get(1)?.toIntOrNull()
        val primary = replyText.replace(rainPctRe, "").lowercase(Locale.US)
        val (cond, glyph) = when {
            primary.contains("thunder") || primary.contains("storm") -> "thunderstorms" to Glyph.STORM
            primary.contains("snow") || primary.contains("flurr") -> "snow" to Glyph.SNOW
            primary.contains("rain") || primary.contains("shower") || primary.contains("drizzle") -> "rain" to Glyph.RAIN
            primary.contains("sun") || primary.contains("clear") -> "mostly sunny" to Glyph.SUNNY
            primary.contains("cloud") || primary.contains("overcast") || primary.contains("fog") -> "cloudy" to Glyph.CLOUDY
            (rain ?: 0) >= 50 -> "rain" to Glyph.RAIN
            else -> "clear" to Glyph.SUNNY
        }
        return Snapshot(temp, high, low, rain, null, cond, glyph)
    }

    private fun hermesFallback(lat: Double, lon: Double, roadName: String?): Snapshot? {
        val where = "latitude ${"%.2f".format(lat)}, longitude ${"%.2f".format(lon)}" +
            (roadName?.let { " (on $it)" } ?: "")
        val reply = HermesClient.chatHermes(
            "You are Atlas, answering a weather lookup for the car's dashboard. Answer in plain " +
                "sentences only, and include: the current temperature, today's high and low, the " +
                "current conditions (for example sunny, cloudy, or rain), and the percent chance " +
                "of rain. No preamble, no markdown. Use this shape: \"It's 64 degrees and mostly " +
                "sunny. High of 71, low of 52, with a 15 percent chance of rain.\" If you genuinely " +
                "do not know the weather there, reply with exactly UNKNOWN.",
            emptyList(),
            "What is the current weather at $where?",
            recordDiagnostics = false,
        ) ?: return null
        if (reply.trim().equals("UNKNOWN", ignoreCase = true)) return null
        return extractFromReply(reply)
    }
}
