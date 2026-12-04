package com.jondude1.cleardash.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** All user settings. Changes bump [version] so running sources can react. */
object Prefs {
    /** How many past-drive conversation summaries the rolling memory keeps. */
    private const val MAX_RECENT_SUMMARIES = 3

    private lateinit var sp: SharedPreferences
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version

    fun init(context: Context) {
        sp = context.getSharedPreferences("cleardash", Context.MODE_PRIVATE)
    }

    private fun edit(block: SharedPreferences.Editor.() -> Unit) {
        sp.edit().apply(block).apply()
        _version.value++
    }

    // OBD adapter
    var obdAddress: String?
        get() = sp.getString("obd_addr", null)
        set(v) = edit { putString("obd_addr", v) }
    var obdName: String?
        get() = sp.getString("obd_name", null)
        set(v) = edit { putString("obd_name", v) }
    var obdBle: Boolean
        get() = sp.getBoolean("obd_ble", false)
        set(v) = edit { putBoolean("obd_ble", v) }
    /** True when the saved adapter was found + ELM-verified by the auto-selector (not hand-picked). */
    var obdAutoSelected: Boolean
        get() = sp.getBoolean("obd_auto", false)
        set(v) = edit { putBoolean("obd_auto", v) }

    // Tires
    fun tireId(w: Wheel): String? = sp.getString("tire_${w.name}", null)
    fun setTireId(w: Wheel, id: String?) = edit {
        // a sensor can only live on one wheel
        if (id != null) Wheel.entries.forEach { o -> if (sp.getString("tire_${o.name}", null) == id) remove("tire_${o.name}") }
        if (id == null) remove("tire_${w.name}") else putString("tire_${w.name}", id)
    }
    fun wheelFor(id: String): Wheel? = Wheel.entries.firstOrNull { tireId(it) == id }

    /**
     * Reassigns caps between wheels (tire rotation). [newToOld] maps each NEW wheel to the
     * OLD wheel whose sensor moves to it. All current ids are read before any are written.
     */
    fun remapTires(newToOld: Map<Wheel, Wheel>) = edit {
        val current = Wheel.entries.associateWith { sp.getString("tire_${it.name}", null) }
        for ((newWheel, oldWheel) in newToOld) {
            val id = current[oldWheel]
            if (id == null) remove("tire_${newWheel.name}") else putString("tire_${newWheel.name}", id)
        }
        // A remap happens because the tires were rotated (R2-4): reset the
        // rotation counter too — the CarSightCard shows it took effect.
        putFloat("rotation_reset_miles", drivenMiles)
    }

    var tireLowPsi: Int
        get() = sp.getInt("tire_low", 32)
        set(v) = edit { putInt("tire_low", v) }
    var tireHighPsi: Int
        get() = sp.getInt("tire_high", 42)
        set(v) = edit { putInt("tire_high", v) }

    // Vehicle (defaults: 2018 Mazda CX-5 — 36 PSI door placard, 14.8 gal FWD tank)
    var carName: String
        get() = sp.getString("car_name", "Mazda CX-5") ?: "Mazda CX-5"
        set(v) = edit { putString("car_name", v.trim().ifEmpty { "Mazda CX-5" }) }
    var targetPsi: Int
        get() = sp.getInt("target_psi", 36)
        set(v) = edit { putInt("target_psi", v) }
    var tankGal: Float
        get() = sp.getFloat("tank_gal", 14.8f)
        set(v) = edit { putFloat("tank_gal", v) }

    // Auto-selector results
    /** Addresses of the tire caps that passed the auto-selector's stability/plausibility check. */
    var tpmsAutoSet: List<String>
        get() = (sp.getString("tpms_auto_set", "") ?: "").split(',').filter { it.isNotBlank() }
        set(v) = edit { putString("tpms_auto_set", v.distinct().joinToString(",")) }
    var autoSelectLastRun: Long
        get() = sp.getLong("auto_sel_last", 0L)
        set(v) = edit { putLong("auto_sel_last", v) }

    var lastUpdateCheck: Long
        get() = sp.getLong("upd_check", 0L)
        set(v) { sp.edit().putLong("upd_check", v).apply() }

    // Atlas Companion (v3)
    /**
     * Base URL for ALL Hermes traffic. Since v3.2.2 this is the car-brain
     * passthrough on Athena — Hermes' API server enforces an API key the app
     * must never hold (the repo is public), so the proxy injects the key
     * server-side and forwards chat/completions verbatim. Stored under a v2
     * key: values saved by older builds pointed straight at the gateway and
     * were rejected 401 forever, so the old key is deliberately abandoned.
     */
    var hermesUrl: String
        get() = sp.getString("hermes_url_v2", null)?.takeIf { it.isNotBlank() } ?: "http://100.67.98.121:8643/hermes/v1"
        set(v) = edit { putString("hermes_url_v2", v.trim().trimEnd('/').ifEmpty { "http://100.67.98.121:8643/hermes/v1" }) }

    /** When Atlas last gave the startup greeting (ms). The greeting fires at most once an hour. */
    var lastGreetingAt: Long
        get() = sp.getLong("last_greeting_at", 0L)
        set(v) { sp.edit().putLong("last_greeting_at", v).apply() }

    /** Synchronous stamp — the greeting gate must be durable before the greeting is spoken. */
    fun stampGreeting(now: Long) {
        sp.edit().putLong("last_greeting_at", now).commit()
        _version.value++
    }

    // Atlas Companion (v3.1)
    /**
     * Kokoro TTS endpoint on Atlas Desk (Nexus, tailnet): POST {"input": text} → MP3.
     * Blank = local Android TTS only. Speech NEVER changes any volume level (Jon's
     * rule) — Kokoro audio plays on the media stream at the car's current volume.
     */
    var ttsUrl: String
        get() = sp.getString("tts_url", null)?.takeIf { it.isNotBlank() } ?: "http://100.65.202.81:3001/api/tts"
        set(v) = edit { putString("tts_url", v.trim().trimEnd('/')) }

    /** Wake-word sensitivity: "Low" / "Medium" / "High" (default Medium). */
    var wakeSensitivity: String
        get() = sp.getString("wake_sens", null) ?: "Medium"
        set(v) = edit { putString("wake_sens", v) }

    /** sherpa KWS threshold for the chosen sensitivity. Higher = LESS sensitive. */
    val wakeThreshold: Float
        get() = when (wakeSensitivity) {
            "Low" -> 0.30f
            "High" -> 0.08f
            else -> 0.18f
        }

    /** Keywords asset matching the chosen sensitivity (per-keyword #threshold baked in). */
    val wakeKeywordsFile: String
        get() = when (wakeSensitivity) {
            "Low" -> "kws/kw_low.txt"
            "High" -> "kws/kw_high.txt"
            else -> "kws/kw_med.txt"
        }

    /** When the wake word last fired (ms), persisted for the Setup diagnostics. */
    var lastWakeAt: Long
        get() = sp.getLong("last_wake_at", 0L)
        set(v) { sp.edit().putLong("last_wake_at", v).apply() }

    /** Last completed trip's debrief line + when it ended (Setup diagnostics). */
    var lastTripSummary: String
        get() = sp.getString("last_trip", "") ?: ""
        set(v) = edit { putString("last_trip", v) }
    var lastTripAt: Long
        get() = sp.getLong("last_trip_at", 0L)
        set(v) = edit { putLong("last_trip_at", v) }

    // ───────────────────────── v3.2 ─────────────────────────

    /**
     * Conversation brain (Jon, 2026-11-30): "claude" = the lean car-brain proxy on
     * Athena (Claude subscription, compact prompt, fast turns) — the DEFAULT.
     * "hermes" = the Hermes gateway. Memory/action traffic (remember-this, digests,
     * home status, sends) always goes to Hermes regardless of this setting.
     */
    var brainMode: String
        get() = sp.getString("brain_mode", null) ?: "claude"
        set(v) = edit { putString("brain_mode", v) }

    /** Base URL of the car-brain proxy (no path prefix — it serves /chat, /chat/stream). */
    var carBrainUrl: String
        get() = sp.getString("carbrain_url", null)?.takeIf { it.isNotBlank() } ?: "http://100.67.98.121:8643"
        set(v) = edit { putString("carbrain_url", v.trim().trimEnd('/')) }

    /** Total GPS miles ClearDash has accumulated across all drives (maintenance odometer). */
    var drivenMiles: Float
        get() = sp.getFloat("driven_miles", 0f)
        set(v) { sp.edit().putFloat("driven_miles", v).apply() }

    /** drivenMiles at the last oil change / tire rotation (miles-since = driven − baseline). */
    var oilResetMiles: Float
        get() = sp.getFloat("oil_reset_miles", 0f)
        set(v) = edit { putFloat("oil_reset_miles", v) }
    var rotationResetMiles: Float
        get() = sp.getFloat("rotation_reset_miles", 0f)
        set(v) = edit { putFloat("rotation_reset_miles", v) }
    var oilThresholdMi: Int
        get() = sp.getInt("oil_threshold", 5_000)
        set(v) = edit { putInt("oil_threshold", v) }
    var rotationThresholdMi: Int
        get() = sp.getInt("rotation_threshold", 7_500)
        set(v) = edit { putInt("rotation_threshold", v) }
    /** PA inspection due month, 1–12; 0 = not set. */
    var inspectionMonth: Int
        get() = sp.getInt("inspection_month", 0)
        set(v) = edit { putInt("inspection_month", v) }
    /** Last time each maintenance item was spoken in a greeting (weekly repeat cap). */
    fun maintSpokenAt(key: String): Long = sp.getLong("maint_spoken_$key", 0L)
    fun stampMaintSpoken(key: String, now: Long) { sp.edit().putLong("maint_spoken_$key", now).apply() }

    /** Place reminders (R2-1), JSON array — see companion/PlaceReminders. */
    var placeRemindersJson: String
        get() = sp.getString("place_reminders", "[]") ?: "[]"
        set(v) = edit { putString("place_reminders", v) }

    /** Voice captures waiting for Hermes delivery (R2-2), JSON array. */
    var pendingCapturesJson: String
        get() = sp.getString("pending_captures", "[]") ?: "[]"
        set(v) = edit { putString("pending_captures", v) }
    var capturesDelivered: Int
        get() = sp.getInt("captures_delivered", 0)
        set(v) = edit { putInt("captures_delivered", v) }

    /** Rough-road spots (R3-1), JSON array — see data/RoadMemory. */
    var roughSpotsJson: String
        get() = sp.getString("rough_spots", "[]") ?: "[]"
        set(v) = edit { putString("rough_spots", v) }

    /** Crank-voltage history (R3-2), JSON array of {at, minV, tempF}. */
    var crankHistoryJson: String
        get() = sp.getString("crank_history", "[]") ?: "[]"
        set(v) = edit { putString("crank_history", v) }
    var batteryWarnSpokenAt: Long
        get() = sp.getLong("battery_warn_at", 0L)
        set(v) = edit { putLong("battery_warn_at", v) }

    /** Full-sight census (F-1): persisted capability map JSON + when it ran. */
    var capabilityMapJson: String
        get() = sp.getString("capability_map", "") ?: ""
        set(v) = edit { putString("capability_map", v) }
    var censusAt: Long
        get() = sp.getLong("census_at", 0L)
        set(v) = edit { putLong("census_at", v) }
    /** Setup's "Re-scan the car" button sets this; ObdSource consumes it on connect. */
    var censusRequested: Boolean
        get() = sp.getBoolean("census_requested", false)
        set(v) = edit { putBoolean("census_requested", v) }

    /** Freeze frames captured when codes first appeared (F-3), JSON array. */
    var freezeFramesJson: String
        get() = sp.getString("freeze_frames", "[]") ?: "[]"
        set(v) = edit { putString("freeze_frames", v) }
    /** Pending-code notes waiting for the next greeting slot (F-3), JSON array of strings. */
    var pendingCodeNotesJson: String
        get() = sp.getString("pending_code_notes", "[]") ?: "[]"
        set(v) = edit { putString("pending_code_notes", v) }

    /** Medical-chart trend samples (F-4), one JSON object — see data/MedChart. */
    var medChartJson: String
        get() = sp.getString("med_chart", "{}") ?: "{}"
        set(v) = edit { putString("med_chart", v) }
    fun trendSpokenAt(key: String): Long = sp.getLong("trend_spoken_$key", 0L)
    fun stampTrendSpoken(key: String, now: Long) { sp.edit().putLong("trend_spoken_$key", now).apply() }

    /** Speed-limit corridor cache (G-1), JSON object keyed by ~110 m grid cell. */
    var limitCacheJson: String
        get() = sp.getString("limit_cache", "{}") ?: "{}"
        set(v) = edit { putString("limit_cache", v) }

    // ── F6: plain-English code explanations, told once ──
    /** Codes whose ONE plain-English explanation has been delivered to Jon. */
    var codesTold: Set<String>
        get() = sp.getStringSet("codes_told", emptySet())?.toSet() ?: emptySet()
        set(v) = edit { putStringSet("codes_told", v) }
    /** Code → brain-written plain-English explanation (JSON object). Presence
     *  of a code here means it has been explained BY THE BRAIN; delivery of the
     *  SAE fallback counts as told (codesTold) without landing here. */
    var codeExplanationsJson: String
        get() = sp.getString("codes_explain", "{}") ?: "{}"
        set(v) = edit { putString("codes_explain", v) }

    // ───────────────────────── v4.0 — the car Ghost ─────────────────────────

    /** Snap controls (Desk Ghost vocabulary on the car mic): one snap shushes,
     *  two snaps start listening. Default ON; Setup can turn them off. */
    var snapsEnabled: Boolean
        get() = sp.getBoolean("snaps_enabled", true)
        set(v) = edit { putBoolean("snaps_enabled", v) }

    /**
     * Android Auto session behavior (v4.2, Jon): "Greet on start, quiet when
     * the drive ends." Default ON. ON: an AA session start re-arms the
     * startup greeting (still under the once-per-60-min cap), and at AA
     * session end all proactive speech stops — pending chatter/greeting is
     * cancelled and a late trip debrief is card + summary only, never
     * spoken into an empty car. OFF: pre-v4.2 behavior (no session binding).
     */
    var aaSessionBehavior: Boolean
        get() = sp.getBoolean("aa_session_behavior", true)
        set(v) = edit { putBoolean("aa_session_behavior", v) }

    /** Post-conversation summaries waiting for Hermes delivery (JSON array —
     *  see companion/ConversationSummaries). Same offline-queue discipline
     *  as pendingCaptures: they wait, they retry, they are never lost. */
    var pendingSummariesJson: String
        get() = sp.getString("pending_summaries", "[]") ?: "[]"
        set(v) = edit { putString("pending_summaries", v) }
    var summariesDelivered: Int
        get() = sp.getInt("summaries_delivered", 0)
        set(v) = edit { putInt("summaries_delivered", v) }

    /** The most recent conversation summary's text — the callback material
     *  for Atlas's proactive conversation openers ("earlier you were
     *  saying…"), kept across drives until a newer summary replaces it. */
    var lastSummaryText: String
        get() = sp.getString("last_summary_text", "") ?: ""
        set(v) = edit { putString("last_summary_text", v) }

    /**
     * One remembered drive conversation (v4.2): the summary text, WHEN it
     * happened (epoch ms — 0 = unknown, for entries migrated from the
     * v4.1 plain-string format), and a short drive label ("evening commute
     * home", "morning drive", …). The timestamp is the point of v4.2's
     * temporal grounding: v4.1 fed summaries into the prompt with no dates,
     * so Atlas spoke as if yesterday's talk had happened seconds ago.
     */
    data class SummaryEntry(val atMs: Long, val label: String, val text: String)

    /**
     * The rolling memory — the last few conversation summaries, oldest
     * first, as a JSON array. v4.1 stored plain strings; v4.2 stores
     * objects {at, label, text}. Parsing accepts BOTH: a bare string
     * element migrates to an entry with atMs = 0 / label = "" (age
     * unknown, rendered without a date rather than with a wrong one).
     * [lastSummaryText] stays as the newest entry's text for the existing
     * callback-chatter path.
     */
    var recentSummariesJson: String
        get() = sp.getString("recent_summaries", "[]") ?: "[]"
        set(v) = edit { putString("recent_summaries", v) }

    /** Parsed [recentSummariesJson], oldest first; empty on any corruption. */
    fun recentSummaries(): List<SummaryEntry> = try {
        val arr = org.json.JSONArray(recentSummariesJson)
        (0 until arr.length()).mapNotNull { i ->
            when (val el = arr.opt(i)) {
                is String -> el.trim().takeIf { it.isNotBlank() }?.let { SummaryEntry(0L, "", it) }
                is org.json.JSONObject -> {
                    val text = el.optString("text", "").trim()
                    if (text.isBlank()) null
                    else SummaryEntry(el.optLong("at", 0L), el.optString("label", "").trim(), text)
                }
                else -> null
            }
        }
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * Appends a fresh summary, stamped NOW (or [atMs] when given) with a
     * drive [label], keeping only the newest [MAX_RECENT_SUMMARIES].
     */
    fun pushRecentSummary(text: String, label: String = "", atMs: Long = System.currentTimeMillis()) {
        val clean = text.trim()
        if (clean.isBlank()) return
        val list = (recentSummaries() + SummaryEntry(atMs, label.trim(), clean)).takeLast(MAX_RECENT_SUMMARIES)
        val arr = org.json.JSONArray()
        list.forEach { e ->
            arr.put(org.json.JSONObject().put("at", e.atMs).put("label", e.label).put("text", e.text))
        }
        recentSummariesJson = arr.toString()
        lastSummaryText = clean
    }

    /**
     * Snap sensitivity (v4.2) — Jon tunes this in Setup instead of waiting
     * for an app update: "Gentle" / "Standard" / "Eager". SnapDetector maps
     * the one value onto its level bars (absolute floor + floor multiplier,
     * idle and speaking variants together). Default "Eager" — one notch
     * MORE sensitive than v4.1's shipped bars (which are "Standard" here),
     * because Jon's snaps never registered at all on v4.1.
     */
    var snapSensitivity: String
        get() = sp.getString("snap_sensitivity", null) ?: "Eager"
        set(v) = edit { putString("snap_sensitivity", v) }

    /**
     * v4.1 (Fix 4): the in-app GPS switch. Default ON. When OFF, DataHub
     * stops LocationSource updates entirely and the companion's context
     * says location is unavailable instead of coasting on a stale fix —
     * Jon's position comes from the car's own phone GPS, quickly, or not
     * at all. (Home Assistant was never a location source; this toggle is
     * purely about the app's own GPS.)
     */
    var gpsEnabled: Boolean
        get() = sp.getBoolean("gps_enabled", true)
        set(v) = edit { putBoolean("gps_enabled", v) }

    /**
     * KNOWN CODES = BASELINE (Jon, 2026-12-02): codes this car carries
     * persistently (P0043 + friends) become baseline noise once they've been
     * seen through a completed trip — recorded in MedChart/Setup, zero
     * salience: never surfaced (not even if urgent-family), never in the
     * brain's context, no face reaction. A code joins the baseline at trip
     * end; a code NOT in the baseline that's in an urgent family is the one
     * elevator out of the OBD silence rule.
     */
    var baselineCodes: Set<String>
        get() = sp.getStringSet("codes_baseline", emptySet())?.toSet() ?: emptySet()
        set(v) = edit { putStringSet("codes_baseline", v) }
}
