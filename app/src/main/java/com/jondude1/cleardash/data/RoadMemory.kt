package com.jondude1.cleardash.data

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Rough-road memory (R3-1): the car learns where the bad spots are.
 *
 * A sharp jolt above 15 mph marks a CANDIDATE spot. Spots within 30 m merge.
 * Two hits (any drives) promote a spot to KNOWN — one hit could be a dropped
 * phone. Known spots warn once per drive when the car closes within ~0.15 mi.
 * Spots not re-hit for 90 days age out (roads get patched).
 */
object RoadMemory {
    private const val TAG = "RoadMemory"

    data class Spot(
        val lat: Double, val lon: Double,
        var hits: Int, var lastHitAt: Long,
    ) {
        val known: Boolean get() = hits >= 2
    }

    private val lock = Any()
    private var loaded = false
    private val spots = mutableListOf<Spot>()
    private var lastRecordedJoltAt = 0L

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        try {
            val arr = JSONArray(Prefs.roughSpotsJson)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                spots += Spot(o.getDouble("lat"), o.getDouble("lon"), o.getInt("hits"), o.getLong("at"))
            }
        } catch (e: Exception) {
            Log.d(TAG, "spots load failed: ${e.message}")
        }
    }

    private fun save() {
        try {
            val arr = JSONArray()
            for (s in spots) {
                arr.put(JSONObject().put("lat", s.lat).put("lon", s.lon).put("hits", s.hits).put("at", s.lastHitAt))
            }
            Prefs.roughSpotsJson = arr.toString()
        } catch (_: Exception) {
        }
    }

    /** Feed the hub state each tick: consumes new jolt events into spots. */
    fun onTick(s: VehicleState) {
        synchronized(lock) {
            ensureLoaded()
            if (s.lastJoltAt == 0L || s.lastJoltAt == lastRecordedJoltAt) return
            lastRecordedJoltAt = s.lastJoltAt
            val speed = s.bestSpeed ?: 0f
            val lat = s.lat
            val lon = s.lon
            if (!s.gpsOk || lat == null || lon == null || speed <= 15f) return
            val now = System.currentTimeMillis()
            val near = spots.minByOrNull { Geo.distanceM(lat, lon, it.lat, it.lon) }
            if (near != null && Geo.distanceM(lat, lon, near.lat, near.lon) < 30) {
                near.hits++
                near.lastHitAt = now
            } else {
                spots += Spot(lat, lon, 1, now)
            }
            // age-out: 90 days without a re-hit
            spots.removeAll { now - it.lastHitAt > 90 * 24 * 3600_000L }
            save()
        }
    }

    fun knownCount(): Int = synchronized(lock) {
        ensureLoaded()
        spots.count { it.known }
    }

    /**
     * The known spot the car is approaching (within [withinM] and closing),
     * or null. Caller owns once-per-drive-per-spot bookkeeping.
     */
    fun approaching(s: VehicleState, withinM: Double = 241.0): Spot? {
        val lat = s.lat
        val lon = s.lon
        if (!s.gpsOk || lat == null || lon == null) return null
        synchronized(lock) {
            ensureLoaded()
            return spots.filter { it.known }
                .map { it to Geo.distanceM(lat, lon, it.lat, it.lon) }
                .filter { it.second <= withinM }
                .minByOrNull { it.second }?.first
        }
    }

    /** "Forget that pothole": deletes the nearest known spot within 120 m. */
    fun forgetNearest(s: VehicleState): Boolean {
        val lat = s.lat
        val lon = s.lon
        if (lat == null || lon == null) return false
        synchronized(lock) {
            ensureLoaded()
            val near = spots.minByOrNull { Geo.distanceM(lat, lon, it.lat, it.lon) } ?: return false
            if (Geo.distanceM(lat, lon, near.lat, near.lon) > 120) return false
            spots.remove(near)
            save()
            return true
        }
    }

    /** Stable key for a spot (for once-per-drive warning bookkeeping). */
    fun keyOf(spot: Spot): String = "${(spot.lat * 10000).toInt()}:${(spot.lon * 10000).toInt()}"
}
