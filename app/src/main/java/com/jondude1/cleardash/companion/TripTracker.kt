package com.jondude1.cleardash.companion

import com.jondude1.cleardash.data.Geo
import com.jondude1.cleardash.data.Prefs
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
    /** (headline, sub, one-line summary, highlights) — the highlights feed the
     *  road-trip mode long-form debrief (R3-3): roads travelled, facts told, stops. */
    var onTripEnd: ((headline: String, sub: String, summary: String, highlights: List<String>) -> Unit)? = null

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

    // road-trip story accumulation (R3-3)
    private val roadsSeen = LinkedHashSet<String>()
    private var factsTold = 0
    private var stops = 0
    private var stillEpisodeStart = 0L
    private var stillCounted = false

    /** Miles driven so far in the active trip (0 when no trip is running). */
    val activeMiles: Double get() = if (active) distM / 1609.34 else 0.0
    /** Minutes the active trip has been running (0 when idle). */
    val activeMinutes: Long get() = if (active) (System.currentTimeMillis() - startMs) / 60_000L else 0L
    val isActive: Boolean get() = active

    /** Companion calls this whenever idle chatter lands a fact. */
    fun noteFact() { factsTold++ }

    /** Fault codes seen during the current/last trip, as Dtc objects (F6:
     *  Companion delivers their one-time plain-English explanations at the
     *  debrief and forgets codes a whole trip didn't see). */
    fun codesSeenThisTrip(): List<com.jondude1.cleardash.data.Dtc> =
        dtcs.map { (code, desc) -> com.jondude1.cleardash.data.Dtc(code, desc, pending = false) }

    /** Fuel economy of the most recently finished trip, when it could be
     *  computed honestly (fuel-% delta over ≥5 miles) — feeds MedChart (F-4). */
    @Volatile var lastTripMpg: Float? = null
        private set

    fun reset() {
        active = false
        distM = 0.0
        maxSpeed = 0f
        startFuel = null
        lastLat = null
        lastLon = null
        stillSince = 0L
        dtcs.clear()
        roadsSeen.clear()
        factsTold = 0
        stops = 0
        stillEpisodeStart = 0L
        stillCounted = false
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
                roadsSeen.clear()
                factsTold = 0
                stops = 0
                stillSince = 0L
                stillEpisodeStart = 0L
                stillCounted = false
                lastLat = s.lat
                lastLon = s.lon
            }
            wasObdConnected = s.obd.connected
            return
        }

        // story accumulation: roads travelled + real stops (≥2 min still, then moving again)
        s.roadName?.takeIf { it.isNotBlank() }?.let { roadsSeen += it }
        if (speed < 0.5f) {
            if (stillEpisodeStart == 0L) stillEpisodeStart = now
            if (!stillCounted && now - stillEpisodeStart >= 120_000L) {
                stillCounted = true
            }
        } else {
            if (stillCounted) stops++
            stillEpisodeStart = 0L
            stillCounted = false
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
        // Honest MPG: only from a real fuel-% drop over a real distance.
        val sf = startFuel
        lastTripMpg = if (sf != null && endFuel != null && sf - endFuel >= 3 && miles >= 5.0) {
            val gallons = (sf - endFuel) / 100.0 * Prefs.tankGal
            if (gallons > 0.2) (miles / gallons).toFloat() else null
        } else null
        if (maxSpeed >= 1f) parts += "top speed ${maxSpeed.roundToInt()}"
        // NO fault-code clause here (F5/F6): the debrief text keeps its trip
        // stats only — Companion appends the one-time plain-English code
        // explanations (urgent and otherwise) itself, and raw code strings
        // never appear in a debrief.
        val sub = parts.joinToString(" · ")
        val summary = if (sub.isEmpty()) headline else "$headline — $sub"

        val highlights = mutableListOf<String>()
        if (roadsSeen.isNotEmpty()) highlights += "Roads: " + roadsSeen.take(5).joinToString(", ")
        if (factsTold > 0) highlights += "$factsTold things Atlas pointed out along the way"
        if (stops > 0) highlights += "$stops stop${if (stops > 1) "s" else ""}"
        onTripEnd?.invoke(headline, sub, summary, highlights)
    }
}
