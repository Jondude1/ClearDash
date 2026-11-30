package com.jondude1.cleardash.companion

import com.jondude1.cleardash.data.DataHub
import com.jondude1.cleardash.data.FullSight
import com.jondude1.cleardash.data.Geo
import com.jondude1.cleardash.data.Net
import com.jondude1.cleardash.data.Prefs
import com.jondude1.cleardash.data.VehicleState
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

/**
 * v3.2 companion feature stores: place reminders (R2-1), voice capture
 * (R2-2), maintenance memory (R2-4), battery prophecy evaluation (R3-2),
 * and the sunrise/sunset math deer o'clock (R2-6) runs on.
 */

// ───────────────────────── place reminders ─────────────────────────

object PlaceReminders {
    data class Reminder(
        val id: Long, val text: String, val place: String,
        val lat: Double, val lon: Double, val repeating: Boolean,
    )

    fun all(): List<Reminder> {
        val out = mutableListOf<Reminder>()
        try {
            val arr = JSONArray(Prefs.placeRemindersJson)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out += Reminder(o.getLong("id"), o.getString("text"), o.getString("place"),
                    o.getDouble("lat"), o.getDouble("lon"), o.optBoolean("rep"))
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun save(list: List<Reminder>) {
        val arr = JSONArray()
        for (r in list) {
            arr.put(JSONObject().put("id", r.id).put("text", r.text).put("place", r.place)
                .put("lat", r.lat).put("lon", r.lon).put("rep", r.repeating))
        }
        Prefs.placeRemindersJson = arr.toString()
    }

    fun add(text: String, place: String, lat: Double, lon: Double, repeating: Boolean): Reminder {
        val r = Reminder(System.currentTimeMillis(), text, place, lat, lon, repeating)
        save(all() + r)
        return r
    }

    fun remove(id: Long) = save(all().filter { it.id != id })

    fun removeMatching(query: String): Reminder? {
        val q = query.lowercase()
        val hit = all().firstOrNull { it.place.lowercase().contains(q) || it.text.lowercase().contains(q) } ?: return null
        remove(hit.id)
        return hit
    }

    /** Resolves a place name via OpenStreetMap Nominatim. Blocking: IO thread. */
    fun resolve(place: String, nearLat: Double?, nearLon: Double?): Triple<Double, Double, String>? = try {
        val viewbox = if (nearLat != null && nearLon != null)
            "&viewbox=${nearLon - 1.5},${nearLat + 1.5},${nearLon + 1.5},${nearLat - 1.5}"
        else ""
        val url = "https://nominatim.openstreetmap.org/search?q=${Net.enc(place)}&format=json&limit=1$viewbox"
        val r = Net.request(url, timeoutMs = 10_000)
        if (r.code != 200) null else {
            val arr = JSONArray(r.body)
            if (arr.length() == 0) null else {
                val o = arr.getJSONObject(0)
                Triple(o.getDouble("lat"), o.getDouble("lon"), o.optString("display_name").substringBefore(","))
            }
        }
    } catch (_: Exception) {
        null
    }

    // approach tracking: distance at the previous check, per reminder id
    private val prevDist = HashMap<Long, Double>()

    /**
     * The reminder to fire right now, or null: within ~0.4 mi, moving, and
     * closing (not parked beside it all day). One-shot reminders are removed
     * by the caller after firing.
     */
    fun checkTrigger(s: VehicleState, firedThisDrive: Set<Long>): Reminder? {
        val lat = s.lat
        val lon = s.lon
        if (!s.gpsOk || lat == null || lon == null) return null
        val speed = s.bestSpeed ?: 0f
        for (r in all()) {
            val d = Geo.distanceM(lat, lon, r.lat, r.lon)
            val prev = prevDist[r.id]
            prevDist[r.id] = d
            if (r.id in firedThisDrive) continue
            if (d < 644 && speed > 5f && (prev == null || d < prev + 25)) return r
        }
        return null
    }
}

// ───────────────────────── voice capture ─────────────────────────

object Captures {
    data class Capture(val text: String, val at: Long, val place: String)

    fun pending(): List<Capture> {
        val out = mutableListOf<Capture>()
        try {
            val arr = JSONArray(Prefs.pendingCapturesJson)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out += Capture(o.getString("text"), o.getLong("at"), o.optString("place"))
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun save(list: List<Capture>) {
        val arr = JSONArray()
        for (cp in list) arr.put(JSONObject().put("text", cp.text).put("at", cp.at).put("place", cp.place))
        Prefs.pendingCapturesJson = arr.toString()
    }

    fun add(text: String, place: String) {
        save(pending() + Capture(text, System.currentTimeMillis(), place))
    }

    /**
     * Delivers queued captures to Hermes — memory of record, ALWAYS Hermes
     * regardless of the conversation-brain setting. Returns how many landed.
     * Blocking: IO thread.
     */
    fun deliverPending(): Int {
        var delivered = 0
        for (cp in pending()) {
            val when_ = java.text.SimpleDateFormat("EEEE h:mm a", java.util.Locale.US)
                .format(java.util.Date(cp.at))
            val reply = HermesClient.chatHermes(
                "You are Atlas's long-term memory ingest. Jon dictated a note from the car. " +
                    "Store it verbatim in memory with its timestamp and place, then reply with exactly SAVED.",
                emptyList(),
                "Remember this (said in the car, $when_${if (cp.place.isNotBlank()) ", near ${cp.place}" else ""}): ${cp.text}",
                recordDiagnostics = false,
            )
            if (reply == null) break // still offline — keep the rest queued
            save(pending().filter { it.at != cp.at || it.text != cp.text })
            Prefs.capturesDelivered = Prefs.capturesDelivered + 1
            delivered++
        }
        return delivered
    }
}

// ───────────────────────── maintenance memory ─────────────────────────

object Maintenance {
    fun milesSinceOil(): Int = (Prefs.drivenMiles - Prefs.oilResetMiles).roundToInt().coerceAtLeast(0)
    fun milesSinceRotation(): Int = (Prefs.drivenMiles - Prefs.rotationResetMiles).roundToInt().coerceAtLeast(0)

    /** One greeting-slot maintenance line, or null (weekly repeat cap per item). */
    fun evaluate(): String? {
        val now = System.currentTimeMillis()
        val week = 7 * 24 * 3600_000L

        // Inspection is time-bound, so it outranks the mileage counters.
        val month = Prefs.inspectionMonth
        if (month in 1..12 && now - Prefs.maintSpokenAt("insp") > week) {
            val cal = Calendar.getInstance()
            val due = Calendar.getInstance().apply {
                set(Calendar.MONTH, month - 1)
                set(Calendar.DAY_OF_MONTH, 1)
                set(Calendar.HOUR_OF_DAY, 0)
                if (before(cal)) add(Calendar.YEAR, 1)
            }
            val days = ((due.timeInMillis - now) / (24 * 3600_000L)).toInt()
            if (days in 0..30) {
                Prefs.stampMaintSpoken("insp", now)
                val monthName = java.text.SimpleDateFormat("MMMM", java.util.Locale.US).format(due.time)
                var line = "Your PA inspection is due in $monthName — ${if (days == 0) "that's now" else "about $days days"}."
                val hasP0043 = DataHub.state.value.obd.dtcs.any { it.code == "P0043" }
                if (hasP0043) line += " That oxygen sensor heater code can fail the emissions test, so it's worth sorting before you go."
                return line
            }
        }

        val oilLeft = Prefs.oilThresholdMi - milesSinceOil()
        if (oilLeft <= 200 && now - Prefs.maintSpokenAt("oil") > week) {
            Prefs.stampMaintSpoken("oil", now)
            return if (oilLeft > 0) "You're due for an oil change in about $oilLeft miles."
            else "You're ${-oilLeft} miles past due for an oil change."
        }

        val rotLeft = Prefs.rotationThresholdMi - milesSinceRotation()
        if (rotLeft <= 200 && now - Prefs.maintSpokenAt("rotation") > week) {
            Prefs.stampMaintSpoken("rotation", now)
            return if (rotLeft > 0) "Tire rotation's coming due — about $rotLeft miles out."
            else "Tire rotation's ${-rotLeft} miles past due."
        }
        return null
    }
}

// ───────────────────────── battery prophecy ─────────────────────────

object BatteryHealth {
    /** The greeting-slot warning, or null. Temperature-fair (spec R3-2). */
    fun evaluate(): String? {
        val hist = FullSight.crankHistory()
        if (hist.size < 5) return null
        val now = System.currentTimeMillis()
        if (now - Prefs.batteryWarnSpokenAt < 7 * 24 * 3600_000L) return null

        val warm = hist.filter { (it.tempF ?: 0f) >= 60f }.map { it.minV }
        val baseline = (if (warm.size >= 3) warm else hist.map { it.minV }).sorted().let { it[it.size / 2] }

        fun expected(c: FullSight.Crank): Float {
            val temp = c.tempF ?: 60f
            return baseline - maxOf(0f, 60f - temp) * 0.008f // cold cranks dip: ~0.08 V per 10 °F
        }

        val recent = hist.takeLast(10)
        val soft = recent.count { it.minV < expected(it) - 0.6f }
        val hardLow = hist.takeLast(2).count { it.minV < 9.6f }
        if ((recent.size >= 8 && soft >= 5) || hardLow == 2) {
            Prefs.batteryWarnSpokenAt = now
            return "Cranking's getting soft — this battery's in its last stretch."
        }
        return null
    }

    fun summaryLine(): String {
        val hist = FullSight.crankHistory()
        if (hist.isEmpty()) return "No cranks recorded yet"
        val warm = hist.filter { (it.tempF ?: 0f) >= 60f }.map { it.minV }
        val baseline = (if (warm.size >= 3) warm else hist.map { it.minV }).sorted().let { it[it.size / 2] }
        return "Last crank ${"%.1f".format(hist.last().minV)} V · warm baseline ${"%.1f".format(baseline)} V · ${hist.size} cranks"
    }
}

// ───────────────────────── solar math (deer o'clock) ─────────────────────────

object Solar {
    /** (sunrise, sunset) in minutes after local midnight for a date + position (NOAA approx). */
    fun sunTimes(lat: Double, lon: Double, cal: Calendar = Calendar.getInstance()): Pair<Int, Int>? {
        val n = cal.get(Calendar.DAY_OF_YEAR)
        val lngHour = lon / 15.0
        fun calc(isRise: Boolean, zenith: Double = 90.833): Int? {
            val t = n + ((if (isRise) 6.0 else 18.0) - lngHour) / 24.0
            val m = (0.9856 * t) - 3.289
            var l = m + 1.916 * sin(Math.toRadians(m)) + 0.020 * sin(Math.toRadians(2 * m)) + 282.634
            l = ((l % 360) + 360) % 360
            var ra = Math.toDegrees(kotlin.math.atan(0.91764 * tan(Math.toRadians(l))))
            ra = ((ra % 360) + 360) % 360
            ra += (Math.floor(l / 90) * 90 - Math.floor(ra / 90) * 90)
            ra /= 15.0
            val sinDec = 0.39782 * sin(Math.toRadians(l))
            val cosDec = cos(kotlin.math.asin(sinDec))
            val cosH = (cos(Math.toRadians(zenith)) - sinDec * sin(Math.toRadians(lat))) /
                (cosDec * cos(Math.toRadians(lat)))
            if (cosH > 1 || cosH < -1) return null
            var h = if (isRise) 360 - Math.toDegrees(acos(cosH)) else Math.toDegrees(acos(cosH))
            h /= 15.0
            val ut = h + ra - 0.06571 * t - 6.622
            val local = ut + (cal.get(Calendar.ZONE_OFFSET) + cal.get(Calendar.DST_OFFSET)) / 3600_000.0
            val mins = ((local * 60) % 1440 + 1440) % 1440
            return mins.toInt()
        }
        val rise = calc(true) ?: return null
        val set = calc(false) ?: return null
        return rise to set
    }
}
