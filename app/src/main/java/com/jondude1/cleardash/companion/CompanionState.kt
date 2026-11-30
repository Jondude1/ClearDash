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
