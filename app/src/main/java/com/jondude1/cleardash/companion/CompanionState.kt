package com.jondude1.cleardash.companion

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What the orb is doing right now. Colors/behaviour per state live in the OrbRenderer. */
enum class OrbState { IDLE, LISTENING, THINKING, SPEAKING, OFFLINE }

enum class CardKind { INFO, ALERT, GREETING }

/** One announcement card for the Companion view's right column. */
data class CompCard(
    val category: String,
    val headline: String,
    val sub: String,
    val kind: CardKind = CardKind.INFO,
    /** Sticky cards (safety alerts) stay until replaced; others age out in the renderer. */
    val sticky: Boolean = false,
    val at: Long = System.currentTimeMillis(),
)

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
    /** "Online" (platform SpeechRecognizer) or "Local ASR" (on-device sherpa). */
    @Volatile var recognizerMode: String = "Online"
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
