package com.jondude1.cleardash.companion

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What the orb is doing right now. Colors/behaviour per state live in the OrbRenderer. */
enum class OrbState { IDLE, LISTENING, THINKING, SPEAKING, OFFLINE }

enum class CardKind { INFO, ALERT, GREETING, WEATHER, NAV }

/** One announcement card for the Companion view's right column. */
data class CompCard(
    val category: String,
    val headline: String,
    val sub: String,
    val kind: CardKind = CardKind.INFO,
    /** Sticky cards (safety alerts) stay until replaced; others age out in the renderer. */
    val sticky: Boolean = false,
    val at: Long = System.currentTimeMillis(),
    /** v4: ghost-card body lines under the headline (Desk LinesCard grammar:
     *  headline is the lead, these are the body). */
    val lines: List<String> = emptyList(),
    /** v4: key–value rows for ask-cards (gauges, tires, everything) — the
     *  Desk RowsCard shape: requested detail beside the face, not a page. */
    val rows: List<Pair<String, String>> = emptyList(),
) {
    /** Ghost reading-hold: how long this card stays before it ages out. */
    val holdMs: Long get() = CarCards.holdMsFor(this)
}

/**
 * Live companion state, read directly by the car renderer every frame and observed
 * (via [version]) by the phone Setup screen. Plain volatiles on purpose: the renderer
 * polls at 25 fps and must never block on a flow.
 *
 * [quietDrive] is in-memory ONLY — Quiet is per-drive by design (Jon, 2026-11-29):
 * it dies with the process/service and never persists across drives.
 */
object CompanionState {
    @Volatile var orbState: OrbState = OrbState.IDLE
    @Volatile var quietDrive: Boolean = false
    @Volatile var currentCard: CompCard? = null
    @Volatile var lastUserLine: String = ""
    @Volatile var lastAtlasLine: String = ""
    @Volatile var hermesUp: Boolean = true

    // ── v3.1 diagnostics (Setup's evidence channel; in-memory except where noted) ──
    /** ≤3-word home status for the Companion view's HOME orbit satellite. */
    @Volatile var homeStatus: String = "—"
    @Volatile var lastWakeAt: Long = 0L
    @Volatile var lastWakeKeyword: String = ""
    @Volatile var wakesThisDrive: Int = 0
    /** Wakes followed by no recognized speech — the false-wake evidence counter. */
    @Volatile var emptyWakesThisDrive: Int = 0
    /** v3.2.2 (F3): first listens that heard nothing and were retried with a fresh capture. */
    @Volatile var emptyWakeRetriesThisDrive: Int = 0
    /** v3.2.2 (F3): outcome of the last empty first listen — "retried, still empty" / "retried, heard". */
    @Volatile var lastEmptyWakeNote: String = ""
    /** v3.2.2 (F4): last Kokoro probe/fetch result, shown next to "Local TTS" in diagnostics. */
    @Volatile var kokoroStatus: String = ""
    @Volatile var lastHermesLatencyMs: Long = -1L
    @Volatile var lastHermesError: String = ""
    /** "Local ASR" (on-device sherpa — the v4.1 default ear) or "Online"
     *  (platform SpeechRecognizer, fallback only). */
    @Volatile var recognizerMode: String = "Local ASR"
    /** v4.1 (Fix 1): local captures whose peak level was ~0 — the mic opened
     *  but heard digital silence (the silent-capture failure). Counted so a
     *  bad mic handoff is measurable in Setup, not guessed at. */
    @Volatile var silentCapturesThisDrive: Int = 0
    /** v4.1 (Fix 5): brain replies the error-speech guard kept OFF the
     *  speakers (they matched error signatures — HTTP phrasing, exception
     *  text, provider error JSON). The full text of the most recent one is
     *  kept here for Setup diagnostics instead of being read aloud. */
    @Volatile var guardedErrorsThisDrive: Int = 0
    @Volatile var lastGuardedErrorText: String = ""
    /** "Kokoro" or "Local TTS" — the engine that spoke the most recent line. */
    @Volatile var voiceEngine: String = "Local TTS"

    // ── v3.2 ──
    /** Active conversation brain for diagnostics: "Claude direct",
     *  "Claude direct (Hermes fallback active)" or "Hermes". */
    @Volatile var brainLabel: String = "Claude direct"
    /** Road-trip mode (R3-3): explicit voice toggle; dies with the drive. */
    @Volatile var roadTripMode: Boolean = false
    /** When this drive (service run) began — long-drive face/drowsiness cues. */
    @Volatile var driveStartedAt: Long = System.currentTimeMillis()

    // ── v4.0 — the car Ghost ──
    /** Stage weather furniture (top-right): current conditions at the GPS
     *  position, from CarWeather (Open-Meteo direct, Hermes fallback).
     *  All null/blank until the first successful fetch — honest blank. */
    @Volatile var weatherTempF: Int? = null
    @Volatile var weatherGlyph: String = ""   // SUNNY/CLOUDY/RAIN/STORM/SNOW
    @Volatile var weatherCondition: String = ""
    @Volatile var weatherHighF: Int? = null
    @Volatile var weatherLowF: Int? = null
    @Volatile var weatherPrecipPct: Int? = null
    @Volatile var weatherWindMph: Int? = null
    @Volatile var weatherAt: Long = 0L

    /** Snap-control diagnostics: accepted snaps this drive, raw transient
     *  candidates the detector rejected, and the last snap event in words —
     *  the false-positive evidence channel, like the wake counters. */
    @Volatile var snapsThisDrive: Int = 0
    @Volatile var snapCandidatesThisDrive: Int = 0
    @Volatile var lastSnapNote: String = ""
    /** v4.1 (Fix 2): sub-bar near-misses — transient peaks that reached
     *  50–100% of the snap level bar but never crossed it. If snaps "never
     *  fire" this counter (and the last peak vs bar) shows whether the bar
     *  is simply too high, instead of the old featureless 0/0. */
    @Volatile var snapNearMissesThisDrive: Int = 0
    @Volatile var lastSnapNearMiss: String = ""

    /** Conversation duck state (DUCK, DON'T PAUSE): off / held / delayed /
     *  denied / lost — shown in Setup Voice diagnostics. */
    @Volatile var audioDuck: String = "off"

    private val _version = MutableStateFlow(0)
    /** Bumped on every visible change so Compose screens can re-read the volatiles. */
    val version: StateFlow<Int> = _version

    fun bump() { _version.value++ }

    fun setOrb(s: OrbState) {
        if (orbState != s) { orbState = s; bump() }
    }

    fun setCard(card: CompCard?) {
        currentCard = card
        bump()
    }

    fun setQuiet(q: Boolean) {
        if (quietDrive != q) { quietDrive = q; bump() }
    }

    /** The pill text for the header: "ATLAS · AT REST" etc. Quiet wins over AT REST. */
    fun pillLabel(): String = when {
        quietDrive && orbState == OrbState.IDLE -> "ATLAS · QUIET"
        else -> "ATLAS · " + when (orbState) {
            OrbState.IDLE -> "AT REST"
            OrbState.LISTENING -> "LISTENING"
            OrbState.THINKING -> "THINKING"
            OrbState.SPEAKING -> "SPEAKING"
            OrbState.OFFLINE -> "OFFLINE"
        }
    }
}
