package com.jondude1.cleardash.companion

import com.jondude1.cleardash.data.Geo
import com.jondude1.cleardash.data.VehicleState
import kotlin.math.roundToInt

/**
 * Trip debrief, companion form (v3.1 — the holo generation had a debrief; this is
 * the same idea in the companion's voice). Fed a VehicleState tick every ~2 s by
 * Companion; a trip starts when the car first moves (>5 mph), accumulates GPS
 * distance / duration / top speed / fuel delta / fault codes seen, and ends when
 * the engine link drops or the car sits still for 5 minutes after moving.
 *
 * Moving the car in the driveway is not a trip: under 0.5 mi or under 2 minutes
 * the tracker ends silently. A real trip fires [onTripEnd] exactly once.
 */
object TripTracker {
    /** (headline, sub, one-line summary) — spoken line + Setup record derive from these. */
    var onTripEnd: ((headline: String, sub: String, summary: String) -> Unit)? = null

    private var active = false
    private var startMs = 0L
    private var distM = 0.0
    private var maxSpeed = 0f
    private var startFuel: Int? = null
    private var lastLat: Double? = null
    private var lastLon: Double? = null
    private var stillSince = 0L
    private var wasObdConnected = false
    private val dtcs = LinkedHashMap<String, String>()

    fun reset() {
        active = false
        distM = 0.0
        maxSpeed = 0f
        startFuel = null
        lastLat = null
        lastLon = null
        stillSince = 0L
        dtcs.clear()
    }

    fun onTick(s: VehicleState) {
        val now = System.currentTimeMillis()
        val speed = s.bestSpeed ?: 0f

        if (!active) {
            if (speed > 5f) {
                active = true
                startMs = now
                distM = 0.0
                maxSpeed = speed
                startFuel = s.obd.fuelPct
                dtcs.clear()
                stillSince = 0L
                lastLat = s.lat
                lastLon = s.lon
            }
            wasObdConnected = s.obd.connected
            return
        }

        // accumulate
        if (speed > maxSpeed) maxSpeed = speed
        if (s.gpsOk && s.lat != null && s.lon != null) {
            val pLat = lastLat
            val pLon = lastLon
            if (pLat != null && pLon != null) {
                val seg = Geo.distanceM(s.lat, s.lon, pLat, pLon)
                // Count real movement only: ignore GPS jitter (<3 m) and fix
                // teleports (>500 m between 2 s ticks is not driving).
                if (seg in 3.0..500.0) distM += seg
            }
            lastLat = s.lat
            lastLon = s.lon
        }
        for (d in s.obd.dtcs) dtcs[d.code] = d.description

        // end conditions
        val obdDropped = wasObdConnected && !s.obd.connected
        wasObdConnected = s.obd.connected
        if (speed < 0.5f) {
            if (stillSince == 0L) stillSince = now
        } else {
            stillSince = 0L
        }
        val parked = stillSince != 0L && now - stillSince >= 5 * 60_000L
        if (obdDropped || parked) finish(now, s)
    }

    private fun finish(now: Long, s: VehicleState) {
        active = false
        val durationMs = now - startMs
        if (distM < 804.0 || durationMs < 120_000L) return // driveway shuffle, not a trip

        val miles = distM / 1609.34
        val totalMin = (durationMs / 60_000L).toInt()
        val durText = if (totalMin >= 60) "${totalMin / 60} h ${totalMin % 60} min" else "$totalMin min"
        val headline = "$durText · ${"%.1f".format(miles)} mi"

        val parts = mutableListOf<String>()
        val endFuel = s.obd.fuelPct
        if (startFuel != null && endFuel != null && startFuel != endFuel) {
            parts += "Fuel $startFuel% → $endFuel%"
        }
        if (maxSpeed >= 1f) parts += "top speed ${maxSpeed.roundToInt()}"
        if (dtcs.isNotEmpty()) {
            val (code, desc) = dtcs.entries.first()
            parts += if (dtcs.size > 1) "$code — $desc (+${dtcs.size - 1} more)"
            else "$code — $desc"
        }
        val sub = parts.joinToString(" · ")
        val summary = if (sub.isEmpty()) headline else "$headline — $sub"
        onTripEnd?.invoke(headline, sub, summary)
    }
}
