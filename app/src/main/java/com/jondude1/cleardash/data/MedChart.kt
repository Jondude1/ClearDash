package com.jondude1.cleardash.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import kotlin.math.roundToInt

/**
 * The car's medical chart (F-4): slow time-series that turn single readings
 * into diagnoses — fuel-economy slope, warm-up duration slope, per-wheel leak
 * rates, misfire deltas, resting voltage. A trend SPEAKS only when its slope
 * is real (≥5 samples, plain-language threshold crossed), at most one item
 * per greeting, at most weekly per item, with confounds named out loud.
 */
object MedChart {

    private fun root(): JSONObject = try {
        JSONObject(Prefs.medChartJson)
    } catch (_: Exception) {
        JSONObject()
    }

    private fun save(r: JSONObject) {
        Prefs.medChartJson = r.toString()
    }

    private fun push(key: String, entry: JSONObject, cap: Int) {
        val r = root()
        val arr = r.optJSONArray(key) ?: JSONArray().also { r.put(key, it) }
        arr.put(entry)
        while (arr.length() > cap) arr.remove(0)
        save(r)
    }

    private fun series(key: String, field: String): List<Pair<Long, Float>> {
        val arr = root().optJSONArray(key) ?: return emptyList()
        val out = mutableListOf<Pair<Long, Float>>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out += o.getLong("at") to o.getDouble(field).toFloat()
        }
        return out
    }

    // ── recorders ──

    fun recordTripMpg(mpg: Float) {
        if (mpg in 5f..60f) push("mpg", JSONObject().put("at", System.currentTimeMillis()).put("v", mpg.toDouble()), 30)
    }

    fun recordWarmup(seconds: Int) {
        if (seconds in 20..3600) push("warmup", JSONObject().put("at", System.currentTimeMillis()).put("v", seconds), 20)
    }

    fun recordRestVoltage(v: Float) {
        if (v in 9f..15f) push("restV", JSONObject().put("at", System.currentTimeMillis()).put("v", v.toDouble()), 30)
    }

    /** One tire snapshot per drive (drive-start pressures), for leak rates. */
    fun snapshotTires(psi: Map<Wheel, Float>) {
        if (psi.size < 2) return
        val e = JSONObject().put("at", System.currentTimeMillis())
        for ((w, p) in psi) e.put(w.name, p.toDouble())
        push("tires", e, 40)
    }

    /** Misfire counter total at drive end; the delta vs last drive is the signal. */
    fun recordMisfireTotal(total: Int) {
        push("misfire", JSONObject().put("at", System.currentTimeMillis()).put("v", total), 20)
    }

    // ── evaluation ──

    private fun slopePerStep(values: List<Float>): Float {
        if (values.size < 2) return 0f
        val n = values.size
        val meanX = (n - 1) / 2f
        val meanY = values.average().toFloat()
        var num = 0f
        var den = 0f
        for (i in values.indices) {
            num += (i - meanX) * (values[i] - meanY)
            den += (i - meanX) * (i - meanX)
        }
        return if (den == 0f) 0f else num / den
    }

    private fun weeklyOk(key: String): Boolean =
        System.currentTimeMillis() - Prefs.trendSpokenAt(key) > 7 * 24 * 3600_000L

    /** One greeting-worthy trend line, or null. Priority: tires → mpg → warmup → misfire. */
    fun evaluate(): String? {
        val now = System.currentTimeMillis()

        // per-wheel leak rate
        val snaps = root().optJSONArray("tires")
        if (snaps != null && snaps.length() >= 2 && weeklyOk("leak")) {
            val first = snaps.getJSONObject(0)
            val last = snaps.getJSONObject(snaps.length() - 1)
            val weeks = (last.getLong("at") - first.getLong("at")) / (7 * 24 * 3600_000f)
            if (weeks >= 1.4f) {
                for (w in Wheel.entries) {
                    if (!first.has(w.name) || !last.has(w.name)) continue
                    val rate = (last.getDouble(w.name) - first.getDouble(w.name)).toFloat() / weeks
                    if (rate <= -1.0f) {
                        Prefs.stampTrendSpoken("leak", now)
                        return "Your ${w.label.lowercase()} tire is losing about ${"%.1f".format(-rate)} PSI a week — a slow leak. Worth a look before it becomes a flat morning."
                    }
                }
            }
        }

        // fuel economy slope
        val mpg = series("mpg", "v")
        if (mpg.size >= 5 && weeklyOk("mpg")) {
            val last10 = mpg.takeLast(10).map { it.second }
            val early = last10.take(5).average()
            val late = last10.takeLast(5).average()
            val drop = early - late
            if (drop >= 2.0) {
                Prefs.stampTrendSpoken("mpg", now)
                val month = Calendar.getInstance().get(Calendar.MONTH)
                val confound = if (month in 10..12 || month in 0..2) "could just be winter fuel, could be worth a look"
                    else "worth a look if it keeps sliding"
                return "Fuel economy's slid about ${drop.roundToInt()} mpg over the last ${last10.size} trips — $confound."
            }
        }

        // warm-up duration slope (lazy thermostat)
        val warm = series("warmup", "v")
        if (warm.size >= 5 && weeklyOk("warmup")) {
            val last10 = warm.takeLast(10).map { it.second }
            val early = last10.take(5).average()
            val late = last10.takeLast(5).average()
            if (early > 0 && late > early * 1.3 && late - early >= 60) {
                Prefs.stampTrendSpoken("warmup", now)
                return "The engine's taking noticeably longer to warm up than it used to — a thermostat going lazy does exactly that."
            }
        }

        // misfire deltas
        val mis = series("misfire", "v")
        if (mis.size >= 2 && weeklyOk("misfire")) {
            val delta = mis.last().second - mis[mis.size - 2].second
            if (delta >= 100f) {
                Prefs.stampTrendSpoken("misfire", now)
                return "The engine logged a batch of misfires on the last drive — if it felt rough at any point, that's why."
            }
        }
        return null
    }

    /** Plain lines for the Setup car page: current values + slopes. */
    fun chartLines(): List<String> {
        val out = mutableListOf<String>()
        val mpg = series("mpg", "v")
        if (mpg.isNotEmpty()) {
            val slope = if (mpg.size >= 5) slopePerStep(mpg.takeLast(10).map { it.second }) else 0f
            out += "Fuel economy: ${"%.1f".format(mpg.last().second)} mpg last trip" +
                if (mpg.size >= 5) " · trend ${if (slope < -0.05f) "sliding" else if (slope > 0.05f) "improving" else "steady"} (${mpg.size} trips)" else " (${mpg.size} trips)"
        }
        val warm = series("warmup", "v")
        if (warm.isNotEmpty()) out += "Warm-up: ${warm.last().second.roundToInt()} s last drive (${warm.size} samples)"
        val rest = series("restV", "v")
        if (rest.isNotEmpty()) out += "Resting battery: ${"%.1f".format(rest.last().second)} V (${rest.size} samples)"
        val snaps = root().optJSONArray("tires")
        if (snaps != null && snaps.length() >= 2) {
            val first = snaps.getJSONObject(0)
            val last = snaps.getJSONObject(snaps.length() - 1)
            val weeks = (last.getLong("at") - first.getLong("at")) / (7 * 24 * 3600_000f)
            if (weeks >= 0.5f) {
                val parts = Wheel.entries.mapNotNull { w ->
                    if (first.has(w.name) && last.has(w.name)) {
                        val rate = (last.getDouble(w.name) - first.getDouble(w.name)) / weeks
                        "${w.short} ${if (rate < 0) "" else "+"}${"%.1f".format(rate)}/wk"
                    } else null
                }
                if (parts.isNotEmpty()) out += "Tire leak rates: ${parts.joinToString(" · ")}"
            }
        }
        val mis = series("misfire", "v")
        if (mis.size >= 2) out += "Misfire counter delta last drive: ${(mis.last().second - mis[mis.size - 2].second).roundToInt()}"
        return out
    }
}
