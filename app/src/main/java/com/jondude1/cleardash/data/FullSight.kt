package com.jondude1.cleardash.data

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Full-sight car model (spec F): the census of everything this CX-5 offers,
 * Mazda extended-PID candidates with plausibility gating, fault depth
 * (pending/permanent codes, freeze frames, I/M readiness), and the crank
 * history behind battery prophecy. Read-only forever: nothing here sends
 * mode 04 or writes anything to the car.
 *
 * Persistence is Prefs JSON. Live decoded values for VERIFIED streams are
 * published into the hub state by ObdSource.
 */
object FullSight {
    private const val TAG = "FullSight"

    // ── extended-PID candidates (Mode 22, public SkyActiv community sets) ──
    // A candidate is a HYPOTHESIS. It is probed read-only, sampled while
    // driving, and promoted to "verified" only after repeated in-range,
    // sensibly-varying values. Anything else is recorded absent and never
    // shown to Jon as data.
    class Candidate(
        val name: String,
        val pid: String, // 4 hex chars, e.g. "1E1C"
        val fast: Boolean,
        val range: ClosedFloatingPointRange<Float>,
        val unit: String,
        val decode: (IntArray) -> Float?,
    )

    private fun u8(b: IntArray) = if (b.isNotEmpty()) b[0].toFloat() else null
    private fun s16(b: IntArray) = if (b.size >= 2) {
        val v = (b[0] shl 8) or b[1]
        (if (v >= 0x8000) v - 0x10000 else v).toFloat()
    } else null

    val CANDIDATES: List<Candidate> = listOf(
        Candidate("Transmission temp", "1E1C", false, -20f..150f, "°F") { b -> u8(b)?.let { (it - 40f) * 9f / 5f + 32f } },
        Candidate("Gear position", "1E12", false, 0f..8f, "") { b -> u8(b) },
        Candidate("Steering angle", "0C05", true, -540f..540f, "°") { b -> s16(b)?.let { it / 10f } },
        Candidate("Yaw rate", "0C06", true, -75f..75f, "°/s") { b -> s16(b)?.let { it / 100f } },
        Candidate("Lateral accel", "0C07", true, -2f..2f, "g") { b -> s16(b)?.let { it / 1000f } },
        Candidate("Wheel speed FL", "0C10", true, 0f..240f, "km/h") { b -> s16(b)?.let { kotlin.math.abs(it) / 100f } },
        Candidate("Wheel speed FR", "0C11", true, 0f..240f, "km/h") { b -> s16(b)?.let { kotlin.math.abs(it) / 100f } },
        Candidate("Wheel speed RL", "0C12", true, 0f..240f, "km/h") { b -> s16(b)?.let { kotlin.math.abs(it) / 100f } },
        Candidate("Wheel speed RR", "0C13", true, 0f..240f, "km/h") { b -> s16(b)?.let { kotlin.math.abs(it) / 100f } },
        Candidate("AWD coupling", "1E30", false, 0f..100f, "%") { b -> u8(b)?.let { it * 100f / 255f } },
        Candidate("Brake pedal", "0C20", false, 0f..255f, "") { b -> u8(b) },
    )

    // ── capability map ──

    private var mapCache: JSONObject? = null

    private fun map(): JSONObject {
        mapCache?.let { return it }
        val m = try {
            if (Prefs.capabilityMapJson.isBlank()) JSONObject() else JSONObject(Prefs.capabilityMapJson)
        } catch (_: Exception) {
            JSONObject()
        }
        mapCache = m
        return m
    }

    private fun saveMap() {
        mapCache?.let { Prefs.capabilityMapJson = it.toString() }
    }

    fun censusNeeded(): Boolean = map().optJSONArray("std") == null

    fun capabilityCount(): Int {
        val m = map()
        val std = m.optJSONArray("std")?.length() ?: 0
        val cand = m.optJSONObject("cand") ?: return std
        var verified = 0
        val keys = cand.keys()
        while (keys.hasNext()) {
            if (cand.getJSONObject(keys.next()).optString("st") == "verified") verified++
        }
        return std + verified
    }

    fun saveStandardPids(pids: Collection<Int>) {
        val arr = JSONArray()
        for (p in pids.sorted()) arr.put(p)
        map().put("std", arr)
        map().put("at", System.currentTimeMillis())
        Prefs.censusAt = System.currentTimeMillis()
        saveMap()
    }

    fun standardPids(): Set<Int> {
        val arr = map().optJSONArray("std") ?: return emptySet()
        return (0 until arr.length()).map { arr.getInt(it) }.toSet()
    }

    // ── candidate lifecycle ──

    private data class CandState(var status: String, var samples: Int, val values: MutableSet<Float>)

    private val candState = HashMap<String, CandState>()
    private val candLoaded = HashMap<String, Boolean>()

    private fun stateFor(name: String): CandState {
        candState[name]?.let { return it }
        val cand = map().optJSONObject("cand")
        val e = cand?.optJSONObject(name)
        val st = if (e != null) CandState(e.optString("st", "unknown"), e.optInt("n"), mutableSetOf())
            else CandState("unknown", 0, mutableSetOf())
        candState[name] = st
        return st
    }

    private fun persistCand(name: String) {
        val st = candState[name] ?: return
        val m = map()
        val cand = m.optJSONObject("cand") ?: JSONObject().also { m.put("cand", it) }
        cand.put(name, JSONObject().put("st", st.status).put("n", st.samples))
        saveMap()
    }

    /** Census probe result: the ECU answered (or didn't) for this candidate. */
    fun recordProbe(name: String, answered: Boolean) {
        val st = stateFor(name)
        if (st.status == "verified") return
        st.status = if (answered) "candidate" else "absent"
        persistCand(name)
    }

    fun candidateStatus(name: String): String = stateFor(name).status

    fun verifiedCandidates(): List<Candidate> = CANDIDATES.filter { stateFor(it.name).status == "verified" }

    /**
     * One driving sample for a candidate. Returns the decoded value when the
     * stream is verified (caller publishes it), else null.
     */
    fun sampleCandidate(c: Candidate, data: IntArray): Float? {
        val v = try { c.decode(data) } catch (_: Exception) { null } ?: return null
        val st = stateFor(c.name)
        if (v !in c.range) {
            // out-of-range noise doesn't count for or against — just ignore it
            return if (st.status == "verified") null else null
        }
        st.samples++
        st.values += (v * 10).roundToInt() / 10f
        if (st.status != "verified") {
            // Promotion: repeated in-range samples that actually vary — or, for
            // slow quantities (temps, gear), enough consistent samples.
            if (st.samples >= 4 && (st.values.size >= 2 || st.samples >= 8)) {
                st.status = "verified"
                persistCand(c.name)
                Log.i(TAG, "Candidate verified: ${c.name}")
            } else if (st.samples % 4 == 0) {
                persistCand(c.name)
            }
            return null
        }
        return v
    }

    /** Display formatting for a verified value. */
    fun formatValue(c: Candidate, v: Float): String = when {
        c.name == "Transmission temp" -> "${v.roundToInt()}°F"
        c.name == "Gear position" -> when (v.roundToInt()) { 0 -> "N"; else -> "${v.roundToInt()}" }
        c.name == "Brake pedal" -> if (v > 0f) "Pressed" else "Released"
        c.unit == "°" || c.unit == "°/s" -> "${(v * 10).roundToInt() / 10f}${c.unit}"
        c.unit == "%" -> "${v.roundToInt()}%"
        c.unit == "km/h" -> "${v.roundToInt()} km/h"
        else -> "${(v * 100).roundToInt() / 100f}${c.unit}"
    }

    // ── I/M readiness + inspection verdict (F-3) ──

    /** Monitor name → complete? (true = ready). Insertion-ordered for display. */
    @Volatile var readiness: Map<String, Boolean> = emptyMap()
        private set
    @Volatile var milOn: Boolean = false
        private set

    private val MONITOR_BITS = listOf(
        // PID 01 bytes C/D bit positions (spark-ignition): name, byte index (0=C,1=D), bit
        Triple("Catalyst", 0, 0), Triple("Heated catalyst", 0, 1),
        Triple("Evaporative system", 0, 2), Triple("Secondary air", 0, 3),
        Triple("Oxygen sensor", 0, 5), Triple("Oxygen sensor heater", 0, 6),
        Triple("EGR / VVT", 0, 7),
    )

    /** Parses Mode 01 PID 01 (+ PID 41 when present) into the readiness map. */
    fun recordReadiness(pid01: IntArray, pid41: IntArray?) {
        if (pid01.size < 4) return
        milOn = (pid01[0] and 0x80) != 0
        val out = LinkedHashMap<String, Boolean>()
        // continuous monitors (byte B): bit set = SUPPORTED, and completion is in
        // PID 41 byte B (bit set = NOT complete). Without PID 41 we can only say
        // the once-per-trip set from PID 01 bytes C (support) + D (complete).
        val support = pid01[2]
        val complete = pid01[3]
        for ((name, _, bit) in MONITOR_BITS) {
            if ((support shr bit) and 1 == 1) {
                out[name] = (complete shr bit) and 1 == 0 // D bit 0 = complete
            }
        }
        if (pid41 != null && pid41.size >= 4) {
            // PID 41 byte D mirrors completion since last clear; prefer it.
            val complete41 = pid41[3]
            for ((name, _, bit) in MONITOR_BITS) {
                if (out.containsKey(name)) out[name] = (complete41 shr bit) and 1 == 0
            }
        }
        val prev = readiness
        readiness = out
        // Regression: a monitor that was complete and now isn't gets a note.
        for ((name, done) in out) {
            if (prev[name] == true && !done) {
                addPendingNote("The $name monitor went back to not-ready — worth knowing before inspection.")
            }
        }
    }

    /** "likely" / "at risk" / "no" — an estimate from the car's own monitors. */
    fun inspectionVerdict(storedCodes: Int, pendingCodes: Int): String = when {
        milOn || storedCodes > 0 -> "no"
        pendingCodes > 0 || readiness.isEmpty() || readiness.values.any { !it } -> "at risk"
        else -> "likely"
    }

    /** (ready, total) monitor counts for display, or null before the first read. */
    fun readinessSummary(): Pair<Int, Int>? =
        if (readiness.isEmpty()) null else readiness.values.count { it } to readiness.size

    /** The most recent freeze frame as (code, summary), for the census page. */
    fun lastFreezeFrame(): Pair<String, String>? = try {
        val arr = JSONArray(Prefs.freezeFramesJson)
        if (arr.length() == 0) null else {
            val e = arr.getJSONObject(arr.length() - 1)
            e.optString("code") to e.optString("summary")
        }
    } catch (_: Exception) {
        null
    }

    // ── freeze frames + pending-code notes (F-3) ──

    fun recordFreezeFrame(code: String, summary: String) {
        try {
            val arr = JSONArray(Prefs.freezeFramesJson)
            val e = JSONObject().put("code", code).put("at", System.currentTimeMillis()).put("summary", summary)
            arr.put(e)
            while (arr.length() > 10) arr.remove(0)
            Prefs.freezeFramesJson = arr.toString()
        } catch (_: Exception) {
        }
    }

    fun freezeFrameCount(): Int = try { JSONArray(Prefs.freezeFramesJson).length() } catch (_: Exception) { 0 }

    fun addPendingNote(note: String) {
        try {
            val arr = JSONArray(Prefs.pendingCodeNotesJson)
            for (i in 0 until arr.length()) if (arr.getString(i) == note) return
            arr.put(note)
            Prefs.pendingCodeNotesJson = arr.toString()
        } catch (_: Exception) {
        }
    }

    fun drainPendingNotes(): List<String> {
        val out = mutableListOf<String>()
        try {
            val arr = JSONArray(Prefs.pendingCodeNotesJson)
            for (i in 0 until arr.length()) out += arr.getString(i)
            Prefs.pendingCodeNotesJson = "[]"
        } catch (_: Exception) {
        }
        return out
    }

    // ── crank history (R3-2 data) ──

    data class Crank(val at: Long, val minV: Float, val tempF: Float?)

    fun recordCrank(minV: Float, tempF: Float?) {
        try {
            val arr = JSONArray(Prefs.crankHistoryJson)
            arr.put(JSONObject().put("at", System.currentTimeMillis()).put("v", minV.toDouble()).put("t", tempF?.toDouble() ?: -999.0))
            while (arr.length() > 60) arr.remove(0)
            Prefs.crankHistoryJson = arr.toString()
        } catch (_: Exception) {
        }
    }

    fun crankHistory(): List<Crank> {
        val out = mutableListOf<Crank>()
        try {
            val arr = JSONArray(Prefs.crankHistoryJson)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val t = o.optDouble("t", -999.0)
                out += Crank(o.getLong("at"), o.getDouble("v").toFloat(), if (t <= -900) null else t.toFloat())
            }
        } catch (_: Exception) {
        }
        return out
    }

    // ── digest for Hermes (F-5) ──

    fun digestText(): String {
        val m = map()
        val std = m.optJSONArray("std")?.length() ?: 0
        val verified = verifiedCandidates().joinToString(", ") { it.name }
        val sb = StringBuilder()
        sb.append("Car digest for the ${"CX-5"}: census found $std standard data points")
        if (verified.isNotBlank()) sb.append(" plus verified extended streams: $verified")
        sb.append(". Readiness: ")
        sb.append(if (readiness.isEmpty()) "not read yet" else readiness.entries.joinToString(", ") { "${it.key}=${if (it.value) "ready" else "not ready"}" })
        sb.append(". Cranks recorded: ${crankHistory().size}. Freeze frames stored: ${freezeFrameCount()}.")
        return sb.toString()
    }
}
