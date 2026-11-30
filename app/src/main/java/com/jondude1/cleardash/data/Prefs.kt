package com.jondude1.cleardash.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** All user settings. Changes bump [version] so running sources can react. */
object Prefs {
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
    /** Base URL of the Hermes gateway (OpenAI-compatible). Default: Athena over the tailnet. */
    var hermesUrl: String
        get() = sp.getString("hermes_url", null)?.takeIf { it.isNotBlank() } ?: "http://100.67.98.121:8642/v1"
        set(v) = edit { putString("hermes_url", v.trim().trimEnd('/').ifEmpty { "http://100.67.98.121:8642/v1" }) }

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
}
