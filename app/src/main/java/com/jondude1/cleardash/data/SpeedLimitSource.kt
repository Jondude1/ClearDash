package com.jondude1.cleardash.data

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Speed limits from OpenStreetMap `maxspeed` tags (spec G) — the limit of the
 * road SEGMENT the car is actually on, or nothing. Never a guess: where OSM
 * carries no tag, the state stays null and the dash shows no limit.
 *
 * Why v3.1 never found any (diagnosed 2026-11-30):
 *  1. Its Overpass query used `way(around:22,…)` — for ways, `around` matches on
 *     the way's NODES falling inside the radius. Rural Crawford County roads are
 *     long straight segments whose nodes can sit 100 m+ apart, so the car could
 *     be directly on the segment with no node within 22 m → zero elements.
 *  2. `[timeout:6]` + a 7 s client timeout: the public Overpass instance
 *     routinely answers slower than that; every slow answer counted as a miss.
 *  3. `out tags 3` returned at most 3 ways in arbitrary order and the code took
 *     the first maxspeed among them — often a side street's, or none.
 *  4. No cache: dead zones guaranteed misses, and 3 misses cleared good data.
 *
 * The fix: fetch ways WITH geometry out to 80 m, map-match on-device (nearest
 * polyline wins — that's the segment we're on), take that way's maxspeed, and
 * cache results per ~110 m corridor cell in Prefs so driven corridors keep
 * working with no signal at all.
 */
object SpeedLimitSource {
    private const val TAG = "SpeedLimit"
    private const val ENDPOINT = "https://overpass-api.de/api/interpreter"
    private const val CACHE_MAX = 400
    private const val NO_TAG_TTL_MS = 7 * 24 * 3600_000L

    private data class Segment(val limit: Int?, val road: String?, val wayId: Long?)

    private var lastCell = ""
    private var lastQueryAt = 0L
    private var backoffUntil = 0L
    private var current: Segment? = null

    suspend fun run() {
        while (true) {
            val s = DataHub.state.value
            val lat = s.lat
            val lon = s.lon
            if (s.gpsOk && lat != null && lon != null) {
                val cell = cellOf(lat, lon)
                val cached = cacheRead(cell)
                if (cached != null && cell != lastCell) {
                    apply(cached)
                }
                val now = System.currentTimeMillis()
                if ((cell != lastCell || now - lastQueryAt > 60_000) && now >= backoffUntil) {
                    lastCell = cell
                    lastQueryAt = now
                    val found = withContext(Dispatchers.IO) { lookup(lat, lon) }
                    if (found != null) {
                        backoffUntil = 0L
                        cacheWrite(cell, found)
                        apply(found)
                    } else {
                        // network trouble or nothing mapped nearby: keep whatever
                        // the cache/current segment says; retry in a minute
                        backoffUntil = now + 60_000
                        if (cached == null && current != null && !stillNear(lat, lon)) {
                            current = null
                            DataHub.update { it.copy(speedLimitMph = null, speedLimitWayId = null) }
                        }
                    }
                }
            }
            delay(2_000)
        }
    }

    @Volatile private var lastMatchedLat = 0.0
    @Volatile private var lastMatchedLon = 0.0
    private fun stillNear(lat: Double, lon: Double): Boolean =
        Geo.distanceM(lat, lon, lastMatchedLat, lastMatchedLon) < 150

    private fun apply(seg: Segment) {
        current = seg
        val s = DataHub.state.value
        if (s.speedLimitMph != seg.limit || s.speedLimitWayId != seg.wayId || (seg.road != null && s.roadName != seg.road)) {
            DataHub.update {
                it.copy(
                    speedLimitMph = seg.limit,
                    speedLimitWayId = seg.wayId,
                    roadName = seg.road ?: it.roadName,
                )
            }
        }
    }

    // ── corridor cache (Prefs JSON, bounded) ──

    private fun cellOf(lat: Double, lon: Double): String =
        "${(lat * 1000).roundToInt()}:${(lon * 1000).roundToInt()}"

    private fun cacheRead(cell: String): Segment? = try {
        val root = JSONObject(Prefs.limitCacheJson)
        val e = root.optJSONObject(cell) ?: return null
        val at = e.optLong("at")
        val limit = if (e.has("limit")) e.getInt("limit") else null
        if (limit == null && System.currentTimeMillis() - at > NO_TAG_TTL_MS) null
        else Segment(limit, e.optString("road").takeIf { it.isNotBlank() }, e.optLong("way").takeIf { e.has("way") })
    } catch (_: Exception) {
        null
    }

    private fun cacheWrite(cell: String, seg: Segment) {
        try {
            val root = JSONObject(Prefs.limitCacheJson)
            val e = JSONObject()
            if (seg.limit != null) e.put("limit", seg.limit)
            if (seg.road != null) e.put("road", seg.road)
            if (seg.wayId != null) e.put("way", seg.wayId)
            e.put("at", System.currentTimeMillis())
            root.put(cell, e)
            if (root.length() > CACHE_MAX) {
                // evict the oldest entries
                val keys = root.keys().asSequence().toList()
                    .sortedBy { root.getJSONObject(it).optLong("at") }
                for (k in keys.take(root.length() - CACHE_MAX)) root.remove(k)
            }
            Prefs.limitCacheJson = root.toString()
        } catch (e: Exception) {
            Log.d(TAG, "cache write failed: ${e.message}")
        }
    }

    // ── Overpass lookup with on-device map-matching ──

    private class WayCand(val id: Long, val limit: Int?, val road: String?, val distM: Double)

    private fun lookup(lat: Double, lon: Double): Segment? = try {
        val q = "[out:json][timeout:15];way(around:80,$lat,$lon)[highway];out tags geom 40;"
        val r = Net.request(
            ENDPOINT, method = "POST",
            headers = mapOf("Content-Type" to "application/x-www-form-urlencoded"),
            body = "data=${Net.enc(q)}",
            timeoutMs = 18_000,
        )
        if (r.code != 200) {
            Log.d(TAG, "Overpass HTTP ${r.code}")
            null
        } else {
            val els = JSONObject(r.body).optJSONArray("elements")
            var best: WayCand? = null
            if (els != null) {
                for (i in 0 until els.length()) {
                    val el = els.getJSONObject(i)
                    val geom = el.optJSONArray("geometry") ?: continue
                    if (geom.length() < 2) continue
                    var dMin = Double.MAX_VALUE
                    var prevLat = geom.getJSONObject(0).getDouble("lat")
                    var prevLon = geom.getJSONObject(0).getDouble("lon")
                    for (j in 1 until geom.length()) {
                        val g = geom.getJSONObject(j)
                        val la = g.getDouble("lat")
                        val lo = g.getDouble("lon")
                        val d = pointSegmentM(lat, lon, prevLat, prevLon, la, lo)
                        if (d < dMin) dMin = d
                        prevLat = la; prevLon = lo
                    }
                    val tags = el.optJSONObject("tags")
                    val cand = WayCand(
                        id = el.optLong("id"),
                        limit = tags?.optString("maxspeed")?.let { parse(it) },
                        road = tags?.optString("name")?.takeIf { it.isNotBlank() }
                            ?: tags?.optString("ref")?.takeIf { it.isNotBlank() },
                        distM = dMin,
                    )
                    val b = best
                    if (b == null || cand.distM < b.distM) best = cand
                }
            }
            val b = best
            if (b == null || b.distM > 40) {
                null // not on (or near) any mapped way — say nothing
            } else {
                lastMatchedLat = lat
                lastMatchedLon = lon
                Segment(b.limit, b.road, b.id)
            }
        }
    } catch (e: Exception) {
        Log.d(TAG, "lookup failed: ${e.message}")
        null
    }

    /** Distance in meters from a point to a segment, equirectangular local projection. */
    private fun pointSegmentM(plat: Double, plon: Double, alat: Double, alon: Double, blat: Double, blon: Double): Double {
        val kx = 111_320.0 * cos(Math.toRadians(plat))
        val ky = 110_540.0
        val px = plon * kx; val py = plat * ky
        val ax = alon * kx; val ay = alat * ky
        val bx = blon * kx; val by = blat * ky
        val dx = bx - ax; val dy = by - ay
        val len2 = dx * dx + dy * dy
        val t = if (len2 == 0.0) 0.0 else (((px - ax) * dx + (py - ay) * dy) / len2).coerceIn(0.0, 1.0)
        val cx = ax + t * dx; val cy = ay + t * dy
        return sqrt((px - cx) * (px - cx) + (py - cy) * (py - cy))
    }

    /** "45 mph" -> 45, "70" (km/h) -> 45 */
    fun parse(raw: String): Int? {
        val t = raw.trim().lowercase()
        val num = Regex("""(\d+)""").find(t)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return if (t.contains("mph")) num else ((num * 0.621371) / 5.0).roundToInt() * 5
    }
}
