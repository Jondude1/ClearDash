package com.jondude1.cleardash.companion

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.jondude1.cleardash.data.CarAlert
import com.jondude1.cleardash.data.DataHub
import com.jondude1.cleardash.data.Dtcs
import com.jondude1.cleardash.data.FullSight
import com.jondude1.cleardash.data.Geo
import com.jondude1.cleardash.data.MedChart
import com.jondude1.cleardash.data.MediaSource
import com.jondude1.cleardash.data.Net
import com.jondude1.cleardash.data.Prefs
import com.jondude1.cleardash.data.RoadMemory
import com.jondude1.cleardash.data.Severity
import com.jondude1.cleardash.data.VehicleState
import com.jondude1.cleardash.data.Wheel
import org.json.JSONObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Atlas, the car companion — the controller behind the Companion view.
 *
 * Started by DataService and by the car session/screen directly (the loop
 * must survive foreground-service lifecycle failures), stopped with the
 * service. Owns: the startup greeting (real telemetry,
 * at most once an hour), voice conversations (local car commands first, everything else
 * to Hermes), proactive alert speech (Quiet-for-this-drive suppresses all but safety),
 * and the offline retry loop. The dash itself never depends on any of this.
 */
object Companion {
    private const val TAG = "Companion"
    const val ACTION_WAKE = "com.jondude1.cleardash.action.WAKE"

    /** EXCHANGE = Jon started this exchange (always spoken). PROACTIVE = Atlas speaking
     *  up on its own (silenced by Quiet). SAFETY = breaks through Quiet. */
    private enum class SpeechKind { EXCHANGE, PROACTIVE, SAFETY }

    private var appCtx: Context? = null
    private var scope: CoroutineScope? = null
    @Volatile private var started = false

    // ── v4.2 AA session binding (Prefs.aaSessionBehavior) ────────────────
    // [aaSessionLive] is true between DashSession create and destroy.
    // [aaSilence] latches at session end (toggle ON): no proactive speech
    // initiates while it stands — the car is empty. It clears at the next
    // session start, and in startInternal (a fresh companion run is a new
    // get-in context). Neither is touched by stop(): a trip debrief that
    // fires after the service tore down must still see the silence.
    @Volatile private var aaSessionLive = false
    @Volatile private var aaSilence = false
    /** Kind of the utterance currently on the speakers, for session-end cancel. */
    @Volatile private var currentUtteranceKind: SpeechKind? = null

    // per-drive state — reset in start()
    private val history = ArrayDeque<HermesClient.Turn>()
    private val seenAlertKeys = HashSet<String>()
    private var greetedThisRun = false
    private var fuelSpoken = false

    // IdleChatter per-drive state — reset in start()
    private var lastChatterAt = 0L
    private var lastChatterLat: Double? = null
    private var lastChatterLon: Double? = null
    private var lastChatterRoad: String? = null
    private val usedChatterSubjects = HashSet<String>()
    @Volatile private var chatterInFlight = false

    @Volatile private var conversationActive = false
    private val utteranceSeq = AtomicInteger(0)
    @Volatile private var currentUtterance: String? = null
    @Volatile private var currentUtteranceFollowUp = false

    // v3.1: streaming reply bookkeeping. Each spoken chunk registers a deferred
    // here; onSpoken completes it instead of running the follow-up logic (the
    // stream consumer owns the conversation while a reply is streaming).
    private val utteranceWaiters = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    @Volatile private var replyJob: Job? = null
    /** True when the live conversation began with the wake word (empty-wake evidence). */
    @Volatile private var conversationFromWake = false
    @Volatile private var heardUtterance = false

    private var retryJob: Job? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    // ── v3.2 per-drive state — reset in start() ──
    private val firedReminderIds = HashSet<Long>()
    private val warnedSpotKeys = HashSet<String>()
    private var deerSpoken = false
    private var fuelOfferDone = false
    @Volatile private var fuelOfferInFlight = false
    private var overSince = 0L
    private var overSegment = ""
    private val overSpokenSegments = HashSet<String>()
    private var lastJoltSeen = 0L
    private var speedTrail = ArrayDeque<Pair<Long, Float>>()
    private var lastTurnGazeKey = ""
    private var lastMilesLat: Double? = null
    private var lastMilesLon: Double? = null
    private var tireSnapshotDone = false
    private var weatherSpokenCount = 0
    private var weatherLastCheckAt = 0L
    private var weatherLastSignature = ""
    private var lastRestOfferAt = 0L
    private var lastCaptureTryAt = 0L
    @Volatile private var capturesInFlight = false
    private var lastDigestAt = 0L
    @Volatile private var digestInFlight = false

    // ── v4 conversation summaries — reset in start() ──
    /** Conversation lines not yet summarized ("Jon: …" / "Atlas: …"),
     *  the raw material for post-conversation summaries to Hermes. */
    private val unflushedTalk = ArrayDeque<String>()
    @Volatile private var summaryInFlight = false
    @Volatile private var summariesInFlight = false
    private var lastSummaryTryAt = 0L
    /** When the last real conversation closed — the follow-up chatter mode
     *  only picks up a thread while it's still warm. */
    @Volatile private var lastConversationEndAt = 0L
    /** Rotates the proactive-conversation modes (opener / fact / callback /
     *  follow-up) so one drive doesn't harp on a single register. */
    private var chatterModeIdx = 0

    // ── v4.1 (Fix 3) commute model state — reset in start() ──
    /** Where this drive's trip began (first fix after the trip started) —
     *  the anchor the commute classification is measured from. */
    @Volatile private var driveStartLat: Double? = null
    @Volatile private var driveStartLon: Double? = null
    /** The live commute classification, refreshed on the trip tick;
     *  null = unclassified (stays neutral). */
    @Volatile private var commute: CommuteModel.Classification? = null

    // ── v4.1 (Fix 5) outage announcement budget — reset in start() ──
    /** Outage and recovery are each announced AT MOST once per drive, so a
     *  flapping connection can't keep interrupting the music to report itself. */
    private var outageSpokenThisDrive = false
    private var recoverySpokenThisDrive = false

    // ── v4 DUCK, DON'T PAUSE — conversation-session audio focus ──
    // During a conversation JON initiated (wake word or two snaps) the app
    // holds AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK for the WHOLE session:
    // AA media (Spotify / Audible / Audiobookshelf) lowers to a soft
    // background level and KEEPS PLAYING under Atlas's speech AND the
    // listening phases. Focus is released exactly when the conversation
    // closes (endConversation / stop). A snap-shush of one utterance does
    // NOT end the session, so it does NOT release the duck. Proactive
    // speech never requests focus — its media gate is unchanged.
    private var duckRequest: AudioFocusRequest? = null
    @Volatile private var duckHeld = false
    private val duckListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                duckHeld = false
                CompanionState.audioDuck = "lost"
                CompanionState.bump()
                Log.i(TAG, "Conversation duck focus lost ($change)")
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                duckHeld = true
                CompanionState.audioDuck = "held"
                CompanionState.bump()
                Log.i(TAG, "Conversation duck focus gained")
            }
        }
    }

    private fun acquireConversationDuck() {
        if (duckHeld) return
        val ctx = appCtx ?: return
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(false)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(duckListener)
            .build()
        duckRequest = req
        when (am.requestAudioFocus(req)) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                duckHeld = true
                CompanionState.audioDuck = "held"
                Log.i(TAG, "Conversation duck focus held — media ducks, keeps playing")
            }
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                CompanionState.audioDuck = "delayed"
                Log.i(TAG, "Conversation duck focus delayed")
            }
            else -> {
                // Focus denied (e.g. an active call holds it): the
                // conversation proceeds unducked — nothing breaks.
                CompanionState.audioDuck = "denied"
                Log.w(TAG, "Conversation duck focus DENIED — proceeding unducked")
            }
        }
        CompanionState.bump()
    }

    /** Bumped on every standalone utterance; a pending duck release only
     *  fires if no newer utterance has taken the duck over. */
    @Volatile private var duckUtteranceSeq = 0

    /** Proactive/standalone speech ducks too (Jon's correction, 2026-12-02):
     *  whenever Atlas speaks — invited or not — the media ducks softly. */
    private fun duckForStandaloneUtterance() {
        duckUtteranceSeq++
        acquireConversationDuck()
    }

    private fun scheduleUtteranceDuckRelease() {
        val token = duckUtteranceSeq
        mainHandler.postDelayed({
            if (duckUtteranceSeq == token && !conversationActive) releaseConversationDuck()
        }, 700)
    }

    private fun releaseConversationDuck() {
        val req = duckRequest
        duckRequest = null
        duckHeld = false
        if (req != null) {
            val am = appCtx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null) runCatching { am.abandonAudioFocusRequest(req) }
        }
        if (CompanionState.audioDuck != "off") {
            CompanionState.audioDuck = "off"
            CompanionState.bump()
        }
    }

    // ── v4 per-drive state — reset in start() ──
    private var obdCuriousDone = false
    private var prevFuelPct: Int? = null
    private var prevSpeedForFace = 0f
    private var prevLimitCrossSpeed = 0f
    private var steadyCruiseSince = 0L
    private var highSpeedSince = 0L
    private var lastHeadingDeg: Float? = null
    private var lastHeadingAt = 0L

    /** A composed ETA draft on the card, awaiting Jon's acknowledgment.
     *  Compose-and-show only — Atlas cannot send texts (no Hermes send channel). */
    private data class PendingEta(val name: String, val text: String, val at: Long)
    @Volatile private var pendingEta: PendingEta? = null

    // ── v4 navigation state — reset in start() ──
    /** A resolved destination awaiting Jon's spoken confirmation. */
    private data class PendingNav(val name: String, val query: String, val lat: Double?, val lon: Double?)
    @Volatile private var pendingNav: PendingNav? = null
    /** Several known places matched — Jon picks by name or ordinal. */
    @Volatile private var pendingNavOptions: List<PendingNav> = emptyList()
    /** The lane asked a clarifying question; the next utterance refines the query. */
    @Volatile private var navClarifyQuery: String? = null
    /** Destination of the route Atlas started (for cards/debrief), if any. */
    @Volatile private var activeNavName: String? = null
    /** When Atlas launched a route and started waiting for the guidance stream. */
    private var awaitingNavSince = 0L
    private var awaitingNavSpoke = false
    /** Nav watcher bookkeeping: last instruction/distance seen, the prompt
     *  thresholds already spoken for the current instruction, reroute watch. */
    private var lastNavInstruction: String = ""
    private var lastNavDistanceMi: Double? = null
    private val navSpokenThresholds = HashSet<Double>()
    private var lastNavCardKey: String = ""
    private var lastNavCardSetAt = 0L
    private var navArrivalHandled = false
    @Volatile private var navArrivedName: String? = null
    @Volatile private var navArrivedAt = 0L

    /** True while the last spoken reply ended on a question awaiting an answer. */
    @Volatile private var questionExpectant = false

    /** Late-night manners window (R2-8): 22:00–05:00 local. */
    fun lateNight(): Boolean {
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return h >= 22 || h < 5
    }

    // Media etiquette history: the v3 rule (unprompted speech never talks
    // over Jon's audio; gated lines parked up to 60 s) was REPLACED by
    // DUCK, DON'T PAUSE (Jon, 2026-12-02): media playing never blocks or
    // defers any speech — Atlas speaks with the media ducked softly.

    // ───────────────────────── lifecycle ─────────────────────────

    /** Voice only (Setup's test button can work before the service runs). Idempotent. */
    fun ensureVoice(context: Context) {
        appCtx = context.applicationContext
        Voice.init(context.applicationContext)
        Voice.onUtteranceDone = { id -> onSpoken(id) }
    }

    /**
     * Full start: voice + wake word + watchers. Idempotent. Called from
     * DataService.onCreate AND directly from the car session/screen: the
     * companion's functional loop must not depend solely on the foreground
     * service surviving platform start restrictions or session destroy
     * races (2026-11-30 car session: service never ran, companion was dead
     * for the whole drive while the dash rendered fine). A failed start
     * never latches: [started] is set only after the body completes, and a
     * failure leaves it false so the next caller retries.
     */
    fun start(context: Context) {
        if (started) return
        try {
            startInternal(context)
            started = true
        } catch (e: Exception) {
            Log.e(TAG, "Companion start failed; will retry on next start call", e)
            started = false
            scope?.cancel()
            scope = null
        }
    }

    private fun startInternal(context: Context) {
        ensureVoice(context)
        // The wake word lives in ClearDash itself: spotter runs for the whole car
        // session (it self-pauses during conversations and without mic permission).
        WakeSpotter.start(context)
        // a new service run is a new drive: Quiet, history and once-per-drive flags reset
        CompanionState.setQuiet(false)
        CompanionState.setOrb(OrbState.IDLE)
        CompanionState.hermesUp = true
        history.clear()
        seenAlertKeys.clear()
        greetedThisRun = false
        // v4.2: a fresh companion run is a new get-in context — any latched
        // session silence from a previous run does not carry into it. (If an
        // AA session is live, DashSession re-latches state via its hooks.)
        aaSilence = false
        fuelSpoken = false
        lastChatterAt = 0L
        lastChatterLat = null
        lastChatterLon = null
        lastChatterRoad = null
        usedChatterSubjects.clear()
        chatterInFlight = false
        // v3.1 per-drive diagnostics + trip tracker reset
        CompanionState.wakesThisDrive = 0
        CompanionState.emptyWakesThisDrive = 0
        CompanionState.emptyWakeRetriesThisDrive = 0
        CompanionState.lastEmptyWakeNote = ""
        // F4: probe Kokoro for real at drive start and keep re-probing while
        // latched to local — one bad tailnet minute must not mute it all drive.
        Voice.beginKokoroProbing()
        CompanionState.lastWakeAt = Prefs.lastWakeAt
        CompanionState.lastWakeKeyword = ""
        CompanionState.homeStatus = "—"
        conversationFromWake = false
        heardUtterance = false
        TripTracker.reset()
        TripTracker.onTripEnd = { headline, sub, summary, highlights -> onTripDebrief(headline, sub, summary, highlights) }
        // v3.2 per-drive resets
        HermesClient.resetDriveBrain()
        CodeExplanations.resetDrive()
        FaceEngine.resetDrive()
        CompanionState.roadTripMode = false
        CompanionState.driveStartedAt = System.currentTimeMillis()
        firedReminderIds.clear()
        warnedSpotKeys.clear()
        deerSpoken = false
        fuelOfferDone = false
        fuelOfferInFlight = false
        overSince = 0L
        overSegment = ""
        overSpokenSegments.clear()
        lastJoltSeen = 0L
        speedTrail.clear()
        lastTurnGazeKey = ""
        lastMilesLat = null
        lastMilesLon = null
        tireSnapshotDone = false
        weatherSpokenCount = 0
        weatherLastCheckAt = 0L
        weatherLastSignature = ""
        lastRestOfferAt = 0L
        lastCaptureTryAt = 0L
        capturesInFlight = false
        lastDigestAt = 0L
        digestInFlight = false
        pendingEta = null
        // v4 navigation resets
        pendingNav = null
        pendingNavOptions = emptyList()
        navClarifyQuery = null
        activeNavName = null
        awaitingNavSince = 0L
        awaitingNavSpoke = false
        lastNavInstruction = ""
        lastNavDistanceMi = null
        navSpokenThresholds.clear()
        lastNavCardKey = ""
        lastNavCardSetAt = 0L
        navArrivalHandled = false
        navArrivedName = null
        navArrivedAt = 0L
        // v4 per-drive resets
        obdCuriousDone = false
        prevFuelPct = null
        prevSpeedForFace = 0f
        prevLimitCrossSpeed = 0f
        steadyCruiseSince = 0L
        highSpeedSince = 0L
        lastHeadingDeg = null
        lastHeadingAt = 0L
        CompanionState.snapsThisDrive = 0
        CompanionState.snapCandidatesThisDrive = 0
        CompanionState.lastSnapNote = ""
        // v4.1 per-drive diagnostics + model state
        CompanionState.snapNearMissesThisDrive = 0
        CompanionState.lastSnapNearMiss = ""
        CompanionState.silentCapturesThisDrive = 0
        CompanionState.guardedErrorsThisDrive = 0
        CompanionState.lastGuardedErrorText = ""
        driveStartLat = null
        driveStartLon = null
        commute = null
        outageSpokenThisDrive = false
        recoverySpokenThisDrive = false
        unflushedTalk.clear()
        releaseConversationDuck()
        summaryInFlight = false
        summariesInFlight = false
        lastSummaryTryAt = 0L
        lastConversationEndAt = 0L
        chatterModeIdx = 0

        // v4: snap controls (Desk Ghost vocabulary) + stage weather.
        SnapDetector.onSnap = { count -> onSnap(count) }
        SnapDetector.start(context.applicationContext)
        CarWeather.onSnapshot = {
            // A materially new snapshot: the face glances up at the render.
            FaceEngine.react(FaceEngine.Reaction.GLANCE_UP)
        }

        val sc = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = sc
        // Greeting: first OBD connect of the run, once the telemetry has had a
        // moment to settle, and only if the last greeting was over an hour ago.
        sc.launch {
            var wasConnected = false
            while (isActive) {
                val connected = DataHub.state.value.obd.connected
                if (connected && !wasConnected) {
                    // v4 quirks at the start of a drive (face only — no card,
                    // no words): a stretch as the car wakes, a shiver if the
                    // engine is stone cold, and a curious look once the
                    // silent start-of-drive OBD read has had time to land.
                    FaceEngine.react(FaceEngine.Reaction.STRETCH)
                    val coolant = DataHub.state.value.obd.coolantF
                    if (coolant != null && coolant < 60f) {
                        delay(1_800)
                        FaceEngine.react(FaceEngine.Reaction.SHIVER)
                    }
                    if (!obdCuriousDone) {
                        obdCuriousDone = true
                        delay(3_500)
                        FaceEngine.react(FaceEngine.Reaction.CURIOUS)
                    }
                }
                if (connected && !wasConnected && !greetedThisRun) {
                    greetedThisRun = true
                    delay(4_000)
                    // give TTS a few seconds to come up before composing
                    var waited = 0L
                    while (!Voice.ttsReady && waited < 5_000) { delay(500); waited += 500 }
                    maybeGreet()
                }
                wasConnected = connected
                delay(1_000)
            }
        }
        // Proactive alert speech + cards (AlertEngine decides what's an alert;
        // Companion decides whether it gets said out loud).
        sc.launch {
            DataHub.alerts.collect { onNewAlert(it) }
        }
        // Idle chatter: while cruising with nothing else to say, Atlas occasionally
        // offers one interesting fact about where Jon actually is — keyed to the
        // car's own GPS fix, never any other location source.
        sc.launch {
            while (isActive) {
                delay(5_000)
                maybeChatter()
            }
        }
        // Trip tracker: fed a state tick every 2 s; a finished trip debriefs once.
        sc.launch {
            while (isActive) {
                val st = DataHub.state.value
                // v4.1 (Fix 3): keep the commute classification live — latch
                // the trip's start anchor on the first fix of the trip, then
                // re-classify from live progress on every tick.
                if (TripTracker.isActive) {
                    if (driveStartLat == null && st.gpsOk && st.lat != null && st.lon != null) {
                        driveStartLat = st.lat
                        driveStartLon = st.lon
                    }
                    commute = CommuteModel.classify(driveStartLat, driveStartLon, st.lat, st.lon)
                } else if (driveStartLat != null) {
                    driveStartLat = null
                    driveStartLon = null
                    commute = null
                }
                TripTracker.onTick(st)
                delay(2_000)
            }
        }
        // HOME orbit satellite: a lightweight Hermes poll every 5 minutes for a
        // ≤3-word home status. Deliberately NOT part of the conversation — it
        // never enters history and is skipped while Hermes is down.
        sc.launch {
            delay(45_000)
            while (isActive) {
                pollHomeStatus()
                delay(300_000)
            }
        }
        // v3.2 slow loop: the watchful co-pilot — miles accumulation, place
        // reminders, rough-road warnings, overspeed, deer o'clock, fuel-stop
        // offers, route weather, rest stops, face reactions, memory delivery.
        sc.launch {
            while (isActive) {
                try {
                    slowTick()
                } catch (e: Exception) {
                    Log.w(TAG, "slowTick: ${e.message}")
                }
                delay(2_000)
            }
        }
        // v4 stage weather: keep the top-right furniture fresh — CarWeather
        // itself decides (15-min freshness, ~3 km moved) whether to fetch.
        sc.launch {
            while (isActive) {
                val st = DataHub.state.value
                if (st.gpsOk) CarWeather.maybeFetch(st.lat, st.lon, st.roadName)
                delay(45_000)
            }
        }
        // v4 navigation watcher: 1-second — guidance card, spoken prompts,
        // reroute relay, arrival, face focus. Owns the nav surface.
        sc.launch {
            while (isActive) {
                try {
                    navWatchTick()
                } catch (e: Exception) {
                    Log.w(TAG, "navWatch: ${e.message}")
                }
                delay(1_000)
            }
        }
        // Low-fuel line: once per drive at the ≤15% crossing (re-arms after a refuel).
        sc.launch {
            while (isActive) {
                val fuel = DataHub.state.value.obd.fuelPct
                if (fuel != null) {
                    if (fuel <= 15 && !fuelSpoken) {
                        fuelSpoken = true
                        CompanionState.setCard(
                            CompCard("FUEL", "Fuel's at $fuel%", "Worth a stop when you see a station.", CardKind.INFO)
                        )
                        speak(SpeechKind.PROACTIVE, "Fuel's at $fuel percent — worth a stop when you see a station.")
                    } else if (fuel > 20) {
                        fuelSpoken = false
                        fuelOfferDone = false
                    }
                }
                delay(2_000)
            }
        }
    }

    fun stop() {
        started = false
        conversationActive = false
        releaseConversationDuck()
        replyJob?.cancel()
        replyJob = null
        TripTracker.onTripEnd = null
        SnapDetector.stop()
        WakeSpotter.stop()
        retryJob?.cancel()
        retryJob = null
        scope?.cancel()
        scope = null
        Voice.destroy()
    }

    /**
     * v4.2: an Android Auto session started (DashSession lifecycle onCreate,
     * right after start()). GREET ON GET-IN: with the session behavior ON,
     * the startup greeting is re-armed for this get-in — if the companion
     * was already running (phone UI, a previous session), greetedThisRun
     * may already be spent, and a fresh session is exactly when the
     * greeting belongs. maybeGreet()'s once-per-60-min cap still applies,
     * so errand hops don't get a greeting each. Toggle OFF: no-op beyond
     * the liveness flag (pre-v4.2 behavior).
     */
    fun onAaSessionStart() {
        aaSessionLive = true
        aaSilence = false
        if (Prefs.aaSessionBehavior) {
            greetedThisRun = false
            Log.i(TAG, "AA session start — greeting re-armed for this get-in (60-min cap still applies)")
        }
    }

    /**
     * v4.2: the Android Auto session ended (DashSession lifecycle
     * onDestroy, before the service tears down). SILENCE AFTER THE DRIVE
     * STOPS (toggle ON): latch [aaSilence] — the speak gate then refuses
     * all new PROACTIVE speech, chatter stands down, and a trip debrief
     * that fires from here on is card + conversation-summary only. An
     * in-flight PROACTIVE utterance is stopped (same safe ordering as the
     * snap shush); an EXCHANGE Jon is mid-way through is left alone.
     * Toggle OFF: only the liveness flag moves (pre-v4.2 behavior).
     */
    fun onAaSessionEnd() {
        aaSessionLive = false
        if (!Prefs.aaSessionBehavior) return
        aaSilence = true
        if (!conversationActive && currentUtterance != null && currentUtteranceKind == SpeechKind.PROACTIVE) {
            Log.i(TAG, "AA session end — stopping in-flight proactive speech")
            currentUtterance = null // before stopSpeaking: its callback must see it retired
            Voice.stopSpeaking()
            if (CompanionState.orbState == OrbState.SPEAKING) {
                CompanionState.setOrb(if (CompanionState.hermesUp) OrbState.IDLE else OrbState.OFFLINE)
            }
        }
        Log.i(TAG, "AA session end — proactive silence latched until the next get-in")
    }

    // ───────────────────────── conversation entry points ─────────────────────────

    /** Knob press on the Companion view, the WAKE broadcast, or Setup's test button. */
    fun startConversation(context: Context? = null, fromWake: Boolean = false) {
        if (context != null) ensureVoice(context)
        // Pressing talk while Atlas is speaking is a barge-in, not a fresh start.
        if (CompanionState.orbState == OrbState.SPEAKING) {
            bargeIn()
            return
        }
        val ctx = appCtx ?: return
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            CompanionState.setCard(
                CompCard("ATLAS", "Mic permission needed", "Open ClearDash Setup on the phone and allow the microphone.", CardKind.INFO)
            )
            return
        }
        if (!Voice.canListen) {
            CompanionState.setCard(
                CompCard("ATLAS", "No voice recognition on this phone", "Atlas can still greet and announce — it just can't hear you.", CardKind.INFO)
            )
            return
        }
        conversationFromWake = fromWake
        heardUtterance = false
        conversationActive = true
        acquireConversationDuck()
        Voice.stopSpeaking()
        currentUtterance = null
        CompanionState.lastUserLine = ""
        CompanionState.bump()
        CompanionState.setOrb(OrbState.LISTENING)
        listen(followUp = false)
    }

    /**
     * Barge-in (v3.1): Jon talks over Atlas — knob press or a strict "Hey Atlas"
     * from the barge spotter while SPEAKING. Speech stops immediately (local TTS,
     * Kokoro playback and any in-flight stream), and the ears open.
     */
    fun bargeIn() {
        if (CompanionState.orbState != OrbState.SPEAKING) {
            startConversation()
            return
        }
        Log.i(TAG, "Barge-in — cutting speech, listening")
        replyJob?.cancel()
        replyJob = null
        utteranceWaiters.clear()
        Voice.stopSpeaking()
        currentUtterance = null
        conversationFromWake = false
        heardUtterance = false
        conversationActive = true
        acquireConversationDuck() // already held in a live session — idempotent
        CompanionState.lastUserLine = ""
        CompanionState.bump()
        CompanionState.setOrb(OrbState.LISTENING)
        listen(followUp = false)
    }

    // ───────────────────────── v4 snap controls ─────────────────────────

    /**
     * Snap events from SnapDetector (Desk Ghost vocabulary, car rules):
     * ONE snap is context — its headline job is the SHUSH: stop current
     * speech immediately, mid-utterance. Not speaking: dismiss the card;
     * nothing up: a small perk of attention. TWO snaps are "hey Atlas" —
     * the wake-word flow without the word. (3+ never reaches here; the
     * detector ignores those clusters in the car.)
     */
    fun onSnap(count: Int) {
        mainHandler.post {
            when (count) {
                1 -> {
                    if (CompanionState.orbState == OrbState.SPEAKING) {
                        shush()
                    } else if (CompanionState.currentCard != null) {
                        CompanionState.setCard(null)
                    } else {
                        FaceEngine.react(FaceEngine.Reaction.CURIOUS)
                    }
                }
                2 -> {
                    if (!conversationActive && CompanionState.orbState != OrbState.SPEAKING) {
                        startConversation()
                    } else if (CompanionState.orbState == OrbState.SPEAKING) {
                        bargeIn()
                    }
                }
            }
        }
    }

    /**
     * The shush: speech stops NOW — the stream is cancelled, Kokoro/local
     * playback is cut — and, unlike a barge-in, the ears do NOT open: one
     * snap means "be quiet", not "listen". It does not toggle per-drive
     * Quiet; it ends the current utterance (and the exchange it was part
     * of), nothing more.
     */
    fun shush() {
        Log.i(TAG, "Snap shush — cutting speech, no follow-up")
        replyJob?.cancel()
        replyJob = null
        utteranceWaiters.clear()
        // Null the utterance BEFORE stopping the voice: stopSpeaking can
        // fire onUtteranceDone synchronously, and onSpoken must see this
        // utterance as already-retired so no follow-up listen opens.
        currentUtterance = null
        conversationActive = false
        questionExpectant = false
        // The shush itself doesn't drop the media duck (Jon's rule) — the
        // exchange is retired, so the duck releases on the standard grace:
        // if Jon re-engages within it, the duck never drops at all.
        scheduleUtteranceDuckRelease()
        Voice.stopSpeaking()
        if (CompanionState.orbState == OrbState.SPEAKING) {
            CompanionState.setOrb(if (CompanionState.hermesUp) OrbState.IDLE else OrbState.OFFLINE)
        }
    }

    /** Setup's snap toggle: flips the pref and the detector together. */
    fun setSnapsEnabled(context: Context, enabled: Boolean) {
        Prefs.snapsEnabled = enabled
        SnapDetector.setEnabled(context.applicationContext, enabled)
    }

    private fun listen(followUp: Boolean) = listenAttempt(followUp, attempt = 0)

    private fun listenAttempt(followUp: Boolean, attempt: Int) {
        var heardAnything = false
        Voice.startListening(
            onPartial = { partial ->
                heardAnything = true
                CompanionState.lastUserLine = partial
                CompanionState.bump()
            },
            onFinal = { text ->
                if (attempt > 0 && conversationFromWake) {
                    CompanionState.lastEmptyWakeNote = "retried, heard"
                    CompanionState.bump()
                }
                handleUtterance(text)
            },
            onError = {
                // F3: an INITIAL listen that heard nothing at all gets ONE
                // automatic retry with a fresh capture before it counts as a
                // miss — the first capture can lose the mic handoff from the
                // wake spotter and come up silent even though Jon spoke.
                if (!followUp && attempt == 0 && !heardAnything && !heardUtterance && conversationActive) {
                    CompanionState.emptyWakeRetriesThisDrive++
                    CompanionState.bump()
                    Log.i(TAG, "First listen heard nothing — one fresh-capture retry")
                    // Small delay so the failed capture fully releases the mic.
                    mainHandler.postDelayed({
                        if (conversationActive) listenAttempt(followUp, attempt = 1)
                    }, 250)
                    return@startListening
                }
                // Still empty after the retry: count it (wakes only) and SAY so.
                // "Didn't catch that" is EXCHANGE — Jon just addressed Atlas, so
                // Quiet must not suppress it and the media gate doesn't apply:
                // a miss is never silent.
                if (!followUp && !heardAnything && !heardUtterance) {
                    if (conversationFromWake) {
                        conversationFromWake = false
                        CompanionState.emptyWakesThisDrive++
                    }
                    CompanionState.lastEmptyWakeNote =
                        if (attempt > 0) "retried, still empty" else "heard nothing"
                    CompanionState.bump()
                    Log.i(TAG, "Empty listen (attempt $attempt) — ${CompanionState.emptyWakesThisDrive} empty wakes this drive")
                    conversationActive = false
                    speak(SpeechKind.EXCHANGE, "Didn't catch that.", followUp = false)
                    endConversation()
                    return@startListening
                }
                // A wake that produced no speech at all is false-wake evidence.
                if (conversationFromWake && !heardUtterance) {
                    conversationFromWake = false
                    CompanionState.emptyWakesThisDrive++
                    CompanionState.bump()
                    Log.i(TAG, "Empty wake (no speech heard) — ${CompanionState.emptyWakesThisDrive} this drive")
                }
                endConversation()
            },
        )
    }

    private fun endConversation() {
        conversationActive = false
        questionExpectant = false
        if (heardUtterance) lastConversationEndAt = System.currentTimeMillis()
        // The conversation closed: media returns to full volume.
        releaseConversationDuck()
        if (CompanionState.orbState == OrbState.LISTENING || CompanionState.orbState == OrbState.THINKING) {
            CompanionState.setOrb(if (CompanionState.hermesUp) OrbState.IDLE else OrbState.OFFLINE)
        }
        // A conversation just closed: summarize the new talk for Hermes.
        flushConversationSummary()
    }

    private fun noteTranscript(line: String) {
        unflushedTalk.addLast(line)
        while (unflushedTalk.size > 48) unflushedTalk.removeFirst()
    }

    /**
     * Post-conversation summary (Jon, 2026-12-02): when a conversation
     * closes, and again at drive end, the NEW talk since the last flush is
     * summarized in 2–4 sentences and queued for Hermes (delivered through
     * the captures channel's retry discipline — see ConversationSummaries).
     * The summary is written by the fast lane OFF the live path (the
     * conversation is already over; nothing here can add latency to a
     * turn). If the lane can't be reached, an honest extractive fallback —
     * the topics Jon raised, in his own words — is queued instead, so the
     * talk is never silently lost.
     */
    private fun flushConversationSummary() {
        if (unflushedTalk.size < 2 || summaryInFlight) return // not a real exchange yet
        val fresh = unflushedTalk.toList()
        unflushedTalk.clear()
        summaryInFlight = true
        val sc = scope
        if (sc == null) {
            summaryInFlight = false
            return
        }
        val talk = fresh.joinToString("\n")
        val driveLabel = currentDriveLabel()
        sc.launch(Dispatchers.IO) {
            try {
                val summary = HermesClient.chat(
                    "You summarize a spoken car conversation for Atlas's long-term memory. " +
                        "Write 2–4 plain sentences covering the topics discussed and any " +
                        "decisions, plans or requests Jon made. Plain text, no preamble, " +
                        "no markdown. If the exchange was trivial (one quick question), " +
                        "one sentence is fine. " +
                        // v4.2 (temporal grounding): this summary is read back
                        // days later, so relative time words must be resolved
                        // NOW, while the date is known.
                        "Today is ${SimpleDateFormat("EEEE, MMMM d", Locale.US).format(Date())}. " +
                        "If Jon mentions a relative time — 'tomorrow', 'tonight', 'next week', " +
                        "'on Friday' — resolve it to the actual calendar day or date in the " +
                        "summary (write 'tomorrow (Saturday)' or the date itself). Never leave " +
                        "a bare relative time word in the summary.",
                    emptyList(),
                    "Summarize this conversation:\n$talk",
                    recordDiagnostics = false,
                )?.trim()?.takeIf { it.isNotBlank() } ?: run {
                    // Lane unreachable: queue the extractive fallback.
                    val topics = fresh.filter { it.startsWith("Jon:") }
                        .map { it.removePrefix("Jon:").trim() }
                        .filter { it.isNotBlank() }
                    if (topics.isEmpty()) null
                    else "In the car, Jon talked with Atlas about: " +
                        topics.joinToString("; ") { it.take(80) } + "."
                }
                if (summary != null) {
                    ConversationSummaries.enqueue(summary)
                    // v4.1 (Fix 3): the summary also joins the rolling on-device
                    // memory (last 3) that systemPrompt() reads back — v4.0 sent
                    // summaries to Hermes but never read them again, so every
                    // drive started amnesiac.
                    // v4.2: stamped with the time and this drive's label, so
                    // the read-back can say WHEN it happened (temporal
                    // grounding — see summaryWhen).
                    Prefs.pushRecentSummary(summary, driveLabel)
                    Log.i(TAG, "Conversation summary queued for Hermes (${summary.length} chars)")
                }
            } finally {
                summaryInFlight = false
            }
        }
    }

    // ───────────────────────── utterance routing ─────────────────────────

    private fun handleUtterance(raw: String) {
        val text = raw.trim()
        if (text.isNotBlank()) noteTranscript("Jon: $text")
        heardUtterance = true
        CompanionState.lastUserLine = text
        CompanionState.bump()
        val t = text.lowercase()
        val s = DataHub.state.value

        // Face (spec H): an answer to a question Atlas asked earns a nod-blink.
        if (questionExpectant || pendingEta != null) FaceEngine.react(FaceEngine.Reaction.NOD)
        questionExpectant = false

        // ETA draft acknowledgment (R2-7, as corrected 2026-11-30): Atlas
        // cannot send texts — Hermes has no outbound send channel — so a
        // composed ETA is a ready-to-copy draft only. A spoken yes acknowledges
        // the draft; nothing is ever sent and nothing ever claims to be.
        pendingEta?.let { p ->
            val yes = t == "yes" || t == "ok" || t == "okay" || t.startsWith("yes") ||
                t.startsWith("yeah") || t.startsWith("yep") || t.startsWith("sure") || t.startsWith("send it")
            val no = t == "no" || t.startsWith("no ") || t.startsWith("don't") || t.startsWith("do not")
            when {
                yes -> {
                    pendingEta = null
                    localReply(
                        "It's on the card whenever you want it — I can't send texts yet, so it hasn't gone anywhere.",
                        CompCard("MESSAGE TO ${p.name.uppercase()}", p.text, "Ready to use — Atlas can't send texts yet.", CardKind.INFO),
                    )
                    return
                }
                no -> {
                    pendingEta = null
                    localReply(
                        "Okay — dropped it.",
                        CompCard("MESSAGE", "Draft dropped", "The message for ${p.name} was discarded.", CardKind.INFO),
                    )
                    return
                }
                else -> pendingEta = null
            }
        }

        // v4 navigation: pick from offered places, confirm or cancel a
        // resolved destination, answer a clarifying question, or start a
        // new request. All before the generic branch table — a "yes" here
        // belongs to the route, not to anything else.
        if (pendingNavOptions.isNotEmpty()) {
            val opts = pendingNavOptions
            val pick = opts.firstOrNull { o ->
                t.contains(o.name.lowercase()) ||
                    (t.contains("first") && opts.indexOf(o) == 0) ||
                    (t.contains("second") && opts.indexOf(o) == 1) ||
                    (t.contains("third") && opts.indexOf(o) == 2)
            }
            pendingNavOptions = emptyList()
            if (pick != null) {
                confirmNav(pick)
                return
            }
            // Anything else falls through as a fresh request.
        }
        pendingNav?.let { p ->
            val yes = t == "yes" || t == "ok" || t == "okay" || t.startsWith("yes") ||
                t.startsWith("yeah") || t.startsWith("yep") || t.startsWith("sure") || t.startsWith("go ahead")
            val no = t == "no" || t.startsWith("no ") || t.startsWith("don't") ||
                t.startsWith("do not") || t.contains("cancel")
            when {
                yes -> {
                    pendingNav = null
                    launchNav(p)
                    return
                }
                no -> {
                    pendingNav = null
                    localReply(
                        "Okay — no navigation.",
                        CompCard("NAVIGATE", "Cancelled", p.name, CardKind.INFO),
                    )
                    return
                }
                else -> pendingNav = null
            }
        }
        navClarifyQuery?.let { original ->
            navClarifyQuery = null
            startNavRequest("$original $text")
            return
        }
        val navQuery = listOf(
            "navigate to ", "directions to ", "take me to ", "drive to ",
            "nav to ", "get directions to ", "how do i get to ",
            "navigate ", "directions ",
        ).firstOrNull { t.startsWith(it) }?.let { text.substring(it.length) }
            ?: if (t == "take me home" || t == "navigate home" || t == "go home") "home" else null
        if (navQuery != null) {
            startNavRequest(navQuery)
            return
        }

        // v3.2 intent parsing, resolved before the branch table.
        val remindMatch = Regex("""remind me to (.+?) when (?:we )?(?:pass|get to|reach|arrive at|are near) (.+)""").find(t)
        val monthNames = listOf(
            "january", "february", "march", "april", "may", "june",
            "july", "august", "september", "october", "november", "december",
        )
        val inspectionMonthFound = if (t.contains("inspection")) {
            monthNames.indexOfFirst { t.contains(it) }.takeIf { it >= 0 }?.plus(1)
        } else null
        val etaWanted = (t.contains("eta") || t.contains("when i'll be there") ||
            t.contains("when i will be there") || t.contains("when i get there") ||
            t.contains("when we get there")) &&
            (t.contains("tell") || t.contains("text") || t.contains("message"))
        val etaName = if (etaWanted) {
            Regex("""(?:tell|text|message) ([a-z]+)""").find(t)?.groupValues?.get(1)
        } else null

        when {
            t.contains("be quiet") || t.contains("quiet mode") || t.contains("stay quiet") -> {
                CompanionState.setQuiet(true)
                CompanionState.lastAtlasLine = "Quiet for this drive."
                CompanionState.bump()
                CompanionState.setCard(
                    CompCard("ATLAS", "Quiet for this drive", "Only safety alerts will speak up. It resets next drive.", CardKind.INFO)
                )
                conversationActive = false
                speak(SpeechKind.EXCHANGE, "Quiet for this drive.", followUp = false)
            }
            t.contains("never mind") || t.contains("that's all") || t.contains("that is all") || t == "cancel" || t == "stop" -> {
                endConversation()
            }
            t.contains("you can talk") || t.contains("speak up") || t.contains("talk again") -> {
                CompanionState.setQuiet(false)
                CompanionState.lastAtlasLine = "Back with you."
                CompanionState.bump()
                CompanionState.setCard(CompCard("ATLAS", "Back with you", "Quiet is off for this drive.", CardKind.INFO))
                speak(SpeechKind.EXCHANGE, "Back with you.", followUp = true)
            }
            // ── v3.2 intents (before the generic car-health branches so phrases
            // like "remember this: check the battery" aren't hijacked) ──
            t.startsWith("remember this") || t.startsWith("note this") || t.startsWith("remember that") -> {
                val phrase = listOf("remember this", "note this", "remember that").first { t.startsWith(it) }
                val note = text.substring(phrase.length).trim().trimStart(':', ',', ' ').ifBlank { text }
                val place = s.roadName
                    ?: if (s.lat != null && s.lon != null) "${"%.3f".format(s.lat)}, ${"%.3f".format(s.lon)}" else "unknown location"
                Captures.add(note, place)
                lastCaptureTryAt = 0L // nudge the delivery loop to try on the next tick
                localReply(
                    "Remembered — I'll hand it to Hermes${if (CompanionState.hermesUp) "" else " when it's back"}.",
                    CompCard("REMEMBERED", note.take(60), "Near $place.", CardKind.INFO),
                )
            }
            remindMatch != null -> {
                createPlaceReminder(
                    thing = remindMatch.groupValues[1].trim(),
                    place = remindMatch.groupValues[2].trim().trimEnd('.'),
                    repeating = t.contains("every time") || t.contains("each time"),
                )
            }
            t.contains("reminder") && (t.contains("what") || t.contains("list") || t.contains("show")) -> {
                val all = PlaceReminders.all()
                if (all.isEmpty()) {
                    localReply(
                        "No place reminders set. Say: remind me to check the mailbox when we pass the farm.",
                        CompCard("REMINDERS", "None set", "", CardKind.INFO),
                    )
                } else {
                    localReply(
                        "You have ${all.size}: " + all.joinToString("; ") { "${it.text}, near ${it.place}" } + ".",
                        CompCard(
                            "REMINDERS", "${all.size} set",
                            all.joinToString(" · ") { "${it.text} @ ${it.place}" }.take(90), CardKind.INFO,
                        ),
                    )
                }
            }
            t.contains("forget") && t.contains("reminder") -> {
                val frag = t.substringAfter("forget").replace("the", "").replace("reminder", "")
                    .replace("one", "").replace("that", "").trim()
                val all = PlaceReminders.all()
                when {
                    frag.isBlank() && all.isNotEmpty() -> localReply(
                        "Which one? You have: " + all.joinToString("; ") { "${it.text}, near ${it.place}" } + ".",
                        CompCard("REMINDERS", "Which one?", all.joinToString(" · ") { it.text }.take(90), CardKind.INFO),
                    )
                    else -> {
                        val removed = PlaceReminders.removeMatching(frag)
                        localReply(
                            if (removed != null) "Forgot it — ${removed.text}, near ${removed.place}."
                            else "I don't have a reminder matching that.",
                            CompCard(
                                "REMINDERS", if (removed != null) "Removed" else "No match",
                                removed?.let { "${it.text} @ ${it.place}" } ?: "", CardKind.INFO,
                            ),
                        )
                    }
                }
            }
            t.contains("oil") && (t.contains("changed") || t.contains("change") && t.contains("done")) -> {
                Prefs.oilResetMiles = Prefs.drivenMiles
                localReply(
                    "Oil counter reset — good for another ${Prefs.oilThresholdMi} miles.",
                    CompCard("MAINTENANCE", "Oil changed", "Next due in ${Prefs.oilThresholdMi} mi.", CardKind.INFO),
                )
            }
            t.contains("rotat") && (t.contains("rotated") || t.contains("done") || t.contains("just")) -> {
                Prefs.rotationResetMiles = Prefs.drivenMiles
                localReply(
                    "Rotation counter reset — good for another ${Prefs.rotationThresholdMi} miles.",
                    CompCard("MAINTENANCE", "Tires rotated", "Next due in ${Prefs.rotationThresholdMi} mi.", CardKind.INFO),
                )
            }
            inspectionMonthFound != null -> {
                Prefs.inspectionMonth = inspectionMonthFound
                val name = monthNames[inspectionMonthFound - 1].replaceFirstChar { it.uppercase() }
                localReply(
                    "Inspection month set to $name — I'll start mentioning it the month before.",
                    CompCard("MAINTENANCE", "Inspection: $name", "Pennsylvania state inspection.", CardKind.INFO),
                )
            }
            etaName != null -> startEtaFlow(etaName.replaceFirstChar { it.uppercase() })
            t.contains("road trip mode") -> {
                CompanionState.roadTripMode = true
                localReply(
                    "Road-trip mode on — chatter loosens up, and I'll offer a leg-stretch every couple of hours.",
                    CompCard("ROAD TRIP", "Road-trip mode on", "Ends with the trip, or say 'that's the trip'.", CardKind.INFO),
                )
            }
            t.contains("that's the trip") || t.contains("end road trip") || t.contains("end the road trip") -> {
                CompanionState.roadTripMode = false
                localReply("Road-trip mode off.", CompCard("ROAD TRIP", "Road-trip mode off", "", CardKind.INFO))
            }
            // ── v4 universal ask-cards: anything Jon asks for renders as a
            // card beside the face (ghost system), never a page change ──
            (t == "clear" || t == "close" || t == "dismiss" ||
                t.contains("clear the card") || t.contains("close the card")) &&
                t.split(Regex("\\s+")).size <= 4 -> {
                // Desk Ghost's "clear": the card goes away, silently.
                CompanionState.setCard(null)
                conversationActive = false
                endConversation()
            }
            t.contains("weather") || t.contains("forecast") -> {
                val wx = CarWeather.current
                if (wx != null) {
                    localReply(
                        wx.spoken(),
                        CompCard(
                            "WEATHER", "${wx.tempF}° · ${wx.condition}",
                            "", CardKind.WEATHER, lines = wx.cardLines(),
                        ),
                    )
                } else {
                    CarWeather.maybeFetch(s.lat, s.lon, s.roadName)
                    localReply(
                        "No weather yet — it lands at the top-right of the stage as soon as it comes in.",
                        CompCard("WEATHER", "Weather on its way", "Watch the top-right corner of the stage.", CardKind.INFO),
                    )
                }
            }
            t.contains("gauge") || t.contains("dashboard") || t.contains("dash") && t.contains("show") -> {
                // Gauges as a rows card (Desk RowsCard shape), not the page.
                val o = s.obd
                val rows = mutableListOf<Pair<String, String>>()
                if (o.connected) {
                    o.rpm?.let { rows += "Engine" to "%,d rpm".format(it) }
                    o.coolantF?.let { rows += "Coolant" to "${it.roundToInt()}°F" }
                    o.fuelPct?.let { rows += "Fuel" to "$it%" }
                    o.voltage?.let { rows += "Battery" to "%.1f V".format(it) }
                    o.load?.let { rows += "Load" to "$it%" }
                    o.intakeF?.let { rows += "Intake air" to "${it.roundToInt()}°F" }
                }
                localReply(
                    carHealthSpoken(s),
                    CompCard(
                        "GAUGES", carHealthHeadline(s),
                        if (rows.isEmpty()) "The engine link isn't up yet." else "",
                        CardKind.INFO, rows = rows.take(5),
                    ),
                )
            }
            t.contains("everything") || t.contains("all the data") || t.contains("all data") -> {
                val rows = s.extended.entries.take(5).map { it.key to it.value }
                localReply(
                    if (rows.isEmpty()) "The extended sensors haven't verified any streams yet — they check themselves while you drive."
                    else "Here's everything the car's extended sensors are reporting.",
                    CompCard(
                        "EVERYTHING", "${s.censusCount} data points",
                        if (rows.isEmpty()) "No verified extended streams yet." else "",
                        CardKind.INFO, rows = rows,
                    ),
                )
            }
            (t.contains("home") || t.contains("house")) &&
                (t.contains("status") || t.contains("how") || t.contains("check")) -> {
                pollHomeStatus()
                val home = CompanionState.homeStatus
                localReply(
                    if (home == "—") "I don't have a fresh home status yet — asking the house now."
                    else "Home status: ${home.lowercase()}.",
                    CompCard("HOME STATUS", if (home == "—") "Asking the house…" else home, "", CardKind.INFO),
                )
            }
            t.contains("code") || t.contains("check engine") || t.contains("fault") ||
                t.contains("what's wrong") || t.contains("whats wrong") ||
                t.contains("what is wrong") || t.contains("anything wrong") -> {
                // On demand, codes are answered anytime — from the stored
                // plain-English explanations, never as raw code strings.
                // This ask IS the delivery now (v4 removed parked delivery),
                // so the codes answered here are marked told.
                val dtc = dtcSpoken(s)
                val spoken = if (t.contains("tire") || t.contains("tyre")) "${tiresSpoken(s)} $dtc" else dtc
                s.obd.dtcs.forEach { CodeExplanations.markTold(it.code) }
                localReply(
                    spoken,
                    CompCard("FAULTS", dtcHeadline(s), dtc, CardKind.INFO),
                )
            }
            t.contains("tire") || t.contains("tyre") -> {
                val nowMs = System.currentTimeMillis()
                val rows = Wheel.entries.mapNotNull { w ->
                    s.tires[w]?.takeIf { nowMs - it.seenAt < 10 * 60_000 }?.let { tr ->
                        w.label to "${tr.psi.roundToInt()} PSI" +
                            (tr.tempF?.let { " · ${it.roundToInt()}°F" } ?: "")
                    }
                }
                localReply(
                    tiresSpoken(s),
                    CompCard("TIRES", tiresHeadline(s), tiresSpoken(s), CardKind.INFO, rows = rows),
                )
            }
            t.contains("fuel") || t.contains("gauge") || t.contains("engine health") ||
                t.contains("how's the car") || t.contains("how is the car") ||
                t.contains("battery") || t.contains("coolant") -> {
                localReply(
                    carHealthSpoken(s),
                    CompCard("CAR HEALTH", carHealthHeadline(s), carHealthSpoken(s), CardKind.INFO),
                )
            }
            // Media control (v3.1): only short, clearly media-directed utterances,
            // so a sentence like "play the news from Hermes" is never hijacked.
            mediaIntent(t, s) != null -> mediaIntent(t, s)!!.invoke()
            t.contains("where am i") || t.contains("where are we") ||
                t.contains("what road") || t.contains("which road") -> {
                val road = s.roadName
                val heading = s.headingDeg?.let { compassName(it) }
                val spoken = when {
                    road != null && heading != null -> "You're on $road, heading $heading."
                    road != null -> "You're on $road."
                    s.gpsOk && s.lat != null && s.lon != null ->
                        "I don't have this road's name, but GPS puts us at ${"%.2f".format(s.lat)}, ${"%.2f".format(s.lon)}" +
                            (heading?.let { ", heading $it." } ?: ".")
                    else -> "I don't have a GPS fix right now, so I can't say where we are."
                }
                localReply(spoken, CompCard("WHERE YOU ARE", road ?: "Position", spoken, CardKind.INFO))
            }
            // ── v3.2 intents, second group ──
            t.contains("speed limit") -> {
                val lim = s.speedLimitMph
                val spoken = if (lim != null) "The posted limit here is $lim."
                    else "I don't have this road's limit — the map doesn't tag one for this stretch."
                localReply(spoken, CompCard("SPEED LIMIT", lim?.let { "$it mph" } ?: "Unknown", s.roadName ?: "", CardKind.INFO))
            }
            t.contains("forget") && t.contains("pothole") -> {
                if (RoadMemory.forgetNearest(s)) {
                    localReply(
                        "Forgot that spot — it won't warn you again unless it keeps biting.",
                        CompCard("ROUGH ROAD", "Spot forgotten", "", CardKind.INFO),
                    )
                } else {
                    localReply(
                        "No remembered rough spot near here.",
                        CompCard("ROUGH ROAD", "Nothing nearby", "", CardKind.INFO),
                    )
                }
            }
            t == "what" || t == "huh" || t.contains("say again") ||
                t.contains("didn't catch") || t.contains("did not catch") -> {
                FaceEngine.react(FaceEngine.Reaction.CONFUSED)
                localReply(
                    "Sorry — say that again?",
                    CompCard("ATLAS", "Missed that", "Say it again and I'll get it.", CardKind.INFO),
                )
            }
            (t.contains("awesome") || t.contains("amazing") || t.contains("love it") ||
                t.contains("brilliant") || t == "perfect") && t.split(Regex("\\s+")).size <= 6 -> {
                // The one DELIGHTED trigger (spec H: rare and earned).
                FaceEngine.react(FaceEngine.Reaction.DELIGHTED)
                localReply("Well — thank you.", CompCard("ATLAS", "Well — thank you", "", CardKind.INFO))
            }
            t.startsWith("thank") && t.split(Regex("\\s+")).size <= 4 -> {
                FaceEngine.react(FaceEngine.Reaction.CONTENT)
                localReply("Any time.", CompCard("ATLAS", "Any time", "", CardKind.INFO))
            }
            else -> askHermes(text)
        }
    }

    /** R2-1: resolve the named place (OSM/Nominatim, biased to the car's area)
     *  and store the reminder; honest failure when the place can't be found. */
    private fun createPlaceReminder(thing: String, place: String, repeating: Boolean) {
        CompanionState.setCard(CompCard("REMINDER", "Finding $place…", "", CardKind.INFO))
        val sc = scope ?: return
        sc.launch(Dispatchers.IO) {
            val s = DataHub.state.value
            val hit = PlaceReminders.resolve(place, s.lat, s.lon)
            mainHandler.post {
                if (hit != null) {
                    val (hitLat, hitLon, hitName) = hit
                    PlaceReminders.add(thing, hitName, hitLat, hitLon, repeating)
                    localReply(
                        "Done — I'll speak up when we pass $hitName: $thing.",
                        CompCard(
                            "REMINDER SET", thing,
                            "Triggers near $hitName${if (repeating) " · every time" else ""}.", CardKind.INFO,
                        ),
                    )
                } else {
                    localReply(
                        "I couldn't find a place called $place — want to try the town it's in?",
                        CompCard("REMINDER", "Place not found", place, CardKind.INFO),
                    )
                }
            }
        }
    }

    /**
     * R2-7 (compose-and-show only, corrected 2026-11-30): Atlas composes the
     * ETA text and shows it on the card, saying plainly that it can't send
     * texts yet. With a live route the text is built from the nav ETA; without
     * one, Hermes composes an estimate and it is labeled as one. There is NO
     * send path — Hermes has no outbound send channel (verified on Athena).
     */
    private fun startEtaFlow(name: String) {
        val s = DataHub.state.value
        val now = System.currentTimeMillis()
        val nav = s.nav?.takeIf { now - it.updatedAt < 5 * 60_000 }
        val eta = nav?.eta?.takeIf { it.isNotBlank() }
        if (eta != null) {
            val roadState = when {
                s.activeAlerts.isNotEmpty() -> "traffic's moving slow"
                (s.bestSpeed ?: 0f) > 10f -> "roads are clear"
                else -> "we're rolling"
            }
            val text = "Hi $name — Jon's ETA is $eta, $roadState."
            pendingEta = PendingEta(name, text, now)
            localReply(
                "I can't send texts yet — but here's one ready for $name: \"$text\"",
                CompCard("MESSAGE TO ${name.uppercase()}", text, "Ready to use — Atlas can't send texts yet.", CardKind.INFO),
            )
            return
        }
        CompanionState.setOrb(OrbState.THINKING)
        val sc = scope ?: return
        sc.launch(Dispatchers.IO) {
            // A live conversational turn Jon is waiting on: the fast lane
            // answers (v4 conversationalist rule — Hermes never blocks or
            // slows a live turn; it engages only on lane failure).
            val reply = HermesClient.chat(
                systemPrompt(), history.toList(),
                "Compose a very short text message to $name from Jon with his estimated arrival time. " +
                    "There is NO navigation running, so base it on what you know and phrase it as an " +
                    "estimate ('should be there around…'). One line, plain text, no quotes.",
                recordDiagnostics = false,
            )
            mainHandler.post {
                if (reply.isNullOrBlank()) {
                    localReply(
                        "No route running, and Hermes couldn't estimate one — start navigation and ask again.",
                        CompCard("MESSAGE", "No ETA", "Nothing composed.", CardKind.INFO),
                    )
                } else {
                    val text = reply.trim()
                    pendingEta = PendingEta(name, text, System.currentTimeMillis())
                    localReply(
                        "No route running, so this is an estimate — and I can't send texts yet. Here's one ready for $name: \"$text\"",
                        CompCard(
                            "MESSAGE TO ${name.uppercase()}", "$text (estimate)",
                            "Ready to use — Atlas can't send texts yet.", CardKind.INFO,
                        ),
                    )
                }
            }
        }
    }

    // NOTE (2026-11-30, verified on Athena): there is deliberately NO sendEta.
    // Hermes has no outbound send channel (gateway platforms = api_server only,
    // channel directory empty), so R2-7 ships compose-and-show only. Do not
    // re-add a send attempt until a real channel exists and is verified.

    /**
     * Returns the media action for a short command utterance, or null when the
     * utterance isn't clearly a media command. Guards: ≤5 words, no question
     * words, and pause/play only fire when they'd actually change something
     * (MediaSource.playPause is a blind toggle).
     */
    private fun mediaIntent(t: String, s: VehicleState): (() -> Unit)? {
        val clean = t.trim('.', '!', '?', ' ')
        val words = clean.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty() || words.size > 5) return null
        if (clean.contains("what") || clean.contains("which") || clean.contains("who")) return null
        val media = s.media ?: return null
        val card = CompCard(
            "MEDIA",
            media.title.ifBlank { media.appName },
            listOf(media.artist, media.appName).filter { it.isNotBlank() }.distinct().joinToString(" · "),
            CardKind.INFO,
        )
        return when {
            clean.contains("pause") && media.playing -> ({
                MediaSource.playPause()
                localReply("Paused.", card)
            })
            (words.contains("play") || words.contains("resume")) && !media.playing -> ({
                MediaSource.playPause()
                localReply("Playing.", card)
            })
            clean.contains("next") && (words.size <= 3 || clean.contains("track") ||
                clean.contains("chapter") || clean.contains("song")) -> ({
                MediaSource.forward()
                localReply(if (media.longForm) "Forward a bit." else "Next.", card)
            })
            clean.contains("previous") || clean.contains("skip back") ||
                clean.contains("last chapter") || clean.contains("last track") ||
                clean == "go back" -> ({
                MediaSource.back()
                localReply(if (media.longForm) "Back a bit." else "Previous.", card)
            })
            else -> null
        }
    }

    private fun compassName(deg: Float): String {
        val dirs = listOf("north", "north-east", "east", "south-east", "south", "south-west", "west", "north-west")
        return dirs[((deg / 45f).roundToInt() % 8 + 8) % 8]
    }

    private fun localReply(spoken: String, card: CompCard) {
        CompanionState.lastAtlasLine = spoken
        CompanionState.bump()
        noteTranscript("Atlas: $spoken")
        CompanionState.setCard(card)
        speak(SpeechKind.EXCHANGE, spoken, followUp = true)
    }

    /**
     * Hermes conversation, streaming first (v3.1): sentence chunks are spoken as
     * they arrive — chunk 1 starts while Hermes is still writing the rest — and
     * the full text lands in history/card exactly as the plain path did. If the
     * stream fails before a single sentence, fall back to the plain chat call;
     * if it dies mid-reply, the sentences already spoken ARE the reply.
     */
    // ───────────────────────── v4.1 (Fix 5) error speech policy ─────────────────────────
    // Jon (2026-12-04): "if an error occurs say something small and log it,
    // or try to fix it" — never read a full error message aloud over his
    // music. Raw transport errors never reached TTS, but brain REPLIES are
    // spoken verbatim: when the brain (or a provider behind it) answers with
    // error-flavored text, the whole thing got read out. This guard sits
    // between brain text and the speakers on both speak paths (askHermes
    // and chatter): a matching reply is NOT spoken — the exchange gets one
    // short line instead, and the full text is logged into diagnostics
    // (CompanionState.lastGuardedErrorText) and counted.

    /** The one short line an exchange gets when its reply was error text. */
    private const val ERROR_FALLBACK_LINE = "That one didn't come through — try me again in a moment."

    private val errorSpeechPatterns = listOf(
        Regex("(?i)\\bhttp\\s*\\d{3}\\b"),                       // "HTTP 500", "http 401"
        Regex("(?i)\\bstatus\\s*(code)?\\s*[:=]?\\s*[45]\\d\\d\\b"), // "status code 503"
        Regex("(?i)\\berror\\s*code\\b"),
        Regex("(?i)\\bexception\\b"),
        Regex("(?i)\\bstack\\s*trace\\b|\\btraceback\\b"),
        Regex("(?i)i\\s+encountered\\s+an\\s+error"),
        Regex("(?i)an\\s+error\\s+occurred\\s+while"),
        Regex("(?i)\"error\"\\s*:"),                             // provider error JSON key
        Regex("(?i)\\bat\\s+[a-z0-9_.]+\\.[A-Z][A-Za-z0-9_]*\\([^)]*\\)"), // stack-frame fragment
    )

    /** True when [text] reads like an error report rather than conversation. */
    private fun looksLikeErrorSpeech(text: String): Boolean =
        errorSpeechPatterns.any { it.containsMatchIn(text) }

    /** Records a guarded reply: full text to diagnostics, count bumped, log written. */
    private fun noteGuardedError(text: String, source: String) {
        CompanionState.guardedErrorsThisDrive++
        CompanionState.lastGuardedErrorText = text.take(500)
        CompanionState.bump()
        Log.w(TAG, "Error-speech guard kept a $source reply off the speakers: ${text.take(200)}")
    }

    private fun askHermes(userText: String) {
        CompanionState.setOrb(OrbState.THINKING)
        val sc = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope = it }
        replyJob?.cancel()
        replyJob = sc.launch(Dispatchers.IO) {
            val chunks = Channel<Pair<String, String>>(Channel.UNLIMITED)
            val spokenText = StringBuilder()
            val speaker = launch {
                var held: Pair<String, String>? = null
                while (isActive) {
                    val item = held ?: chunks.receiveCatching().getOrNull() ?: break
                    held = null
                    // Fetch the next chunk's Kokoro audio while this one plays.
                    val next = chunks.tryReceive().getOrNull()
                    if (next != null) {
                        Voice.prefetch(next.second, next.first)
                        held = next
                    }
                    speakChunkAndWait(item.first, item.second)
                }
            }
            // Fix 5: each streamed sentence passes the error guard BEFORE it
            // can reach the speakers — an error-flavored sentence is dropped
            // here and never enqueued, so it is never read aloud.
            var streamGuardTripped = false
            val streamed = HermesClient.chatStream(systemPrompt(), history.toList(), userText) { sentence ->
                if (looksLikeErrorSpeech(sentence)) {
                    streamGuardTripped = true
                    return@chatStream
                }
                spokenText.append(sentence).append(' ')
                val id = "utt-${utteranceSeq.incrementAndGet()}"
                chunks.trySend(id to sentence)
            }
            chunks.close()
            speaker.join()

            val reply: String? = when {
                streamed != null -> streamed
                spokenText.isNotBlank() -> spokenText.toString().trim() // stream died mid-reply
                else -> HermesClient.chat(systemPrompt(), history.toList(), userText) // stream never started
            }
            if (reply == null) {
                onHermesDown()
                CompanionState.lastAtlasLine = "I've lost the house — I'll keep trying."
                CompanionState.bump()
                endConversation()
                return@launch
            }
            // Fix 5: the reply as a whole is error text and nothing real was
            // spoken (the common case: the stream carried only the error, or
            // the non-streamed fallback returned it). It never reaches TTS,
            // history or the card — Jon hears ONE short line, the full text
            // goes to diagnostics, and the follow-up window stays open so he
            // can simply repeat himself.
            if (spokenText.isBlank() && looksLikeErrorSpeech(reply)) {
                noteGuardedError(reply, "askHermes")
                CompanionState.lastAtlasLine = ERROR_FALLBACK_LINE
                CompanionState.bump()
                speak(SpeechKind.EXCHANGE, ERROR_FALLBACK_LINE, followUp = true)
                return@launch
            }
            if (!CompanionState.hermesUp) {
                CompanionState.hermesUp = true
                retryJob?.cancel()
                CompanionState.bump()
            }
            // If the guard dropped a sentence mid-stream, history/card/transcript
            // carry what Jon actually heard, not the raw text with the error in it.
            val displayReply = if (streamGuardTripped && spokenText.isNotBlank()) {
                spokenText.toString().trim()
            } else reply
            history.addLast(HermesClient.Turn(userText, displayReply))
            while (history.size > 6) history.removeFirst()
            noteTranscript("Atlas: $displayReply")
            // A reply that ends on a question holds the EXPECTANT face (spec H).
            questionExpectant = displayReply.trimEnd().trimEnd('.', ' ').endsWith("?")
            CompanionState.lastAtlasLine = displayReply
            CompanionState.bump()
            // Ghost card grammar (v4): the reply becomes a side-zone card —
            // key–value rows when the reply is shaped like them, otherwise
            // the lead sentence as headline and the rest as body lines.
            val rows = CarCards.parseRows(displayReply)
            val answerLines = CarCards.toAnswerLines(displayReply)
            CompanionState.setCard(
                if (rows.size >= 2) {
                    CompCard(
                        "ATLAS", answerLines.firstOrNull() ?: "Atlas",
                        "", CardKind.INFO, rows = rows,
                    )
                } else {
                    CompCard(
                        "ATLAS", answerLines.firstOrNull() ?: displayReply.take(90),
                        "", CardKind.INFO, lines = answerLines.drop(1),
                    )
                }
            )
            if (spokenText.isBlank()) {
                // The fallback chat path produced the reply — nothing spoken yet.
                speak(SpeechKind.EXCHANGE, displayReply, followUp = true)
            } else {
                // Streamed reply already spoken chunk by chunk: run the same
                // follow-up window the single-utterance path ends with.
                if (CompanionState.orbState == OrbState.SPEAKING) {
                    CompanionState.setOrb(if (CompanionState.hermesUp) OrbState.IDLE else OrbState.OFFLINE)
                }
                if (conversationActive) {
                    CompanionState.setOrb(OrbState.LISTENING)
                    listen(followUp = true)
                }
            }
        }
    }

    /** Speaks one streamed chunk and suspends until Voice reports it done. */
    private suspend fun speakChunkAndWait(id: String, chunk: String) {
        val deferred = CompletableDeferred<Unit>()
        utteranceWaiters[id] = deferred
        currentUtterance = id
        currentUtteranceKind = SpeechKind.EXCHANGE // streamed chunks are always Jon's exchange
        CompanionState.setOrb(OrbState.SPEAKING)
        FaceEngine.onSentenceBoundary() // chunks ARE sentences: blink with the speech
        Voice.speak(chunk, id)
        try {
            deferred.await()
        } finally {
            utteranceWaiters.remove(id)
        }
    }

    // ───────────────────────── speech ─────────────────────────

    /**
     * The one speech gate. Rules (Jon, 2026-11-29; media rule CORRECTED
     * 2026-12-02 — DUCK, DON'T PAUSE):
     *  - SAFETY always speaks immediately.
     *  - EXCHANGE (anything in an exchange Jon initiated) always speaks.
     *  - PROACTIVE (greeting, chatter, offers, ordinary alerts) is silenced
     *    by Quiet and by late-night manners — and by NOTHING ELSE. Media
     *    playing is NOT a blocker: ducking is not interruption, so Atlas
     *    speaks over the music/audiobook with the media ducked softly
     *    (see the duck machinery at speakNow). Whether he speaks at all is
     *    governed by Quiet / per-drive settings / chattiness, never by
     *    what's playing.
     */
    private fun speak(kind: SpeechKind, text: String, followUp: Boolean = false) {
        if (kind == SpeechKind.PROACTIVE) {
            // Late-night manners (R2-8): non-essential proactive speech is
            // cards-only between 22:00 and 05:00.
            if (lateNight()) return
            if (CompanionState.quietDrive) return
            // v4.2 session silence: the AA session has ended and the car is
            // empty — no proactive speech initiates until the next get-in.
            if (Prefs.aaSessionBehavior && aaSilence) return
        }
        speakNow(kind, text, followUp)
    }

    private fun speakNow(kind: SpeechKind, text: String, followUp: Boolean = false) {
        val id = "utt-${utteranceSeq.incrementAndGet()}"
        currentUtterance = id
        currentUtteranceKind = kind
        currentUtteranceFollowUp = followUp
        // Standalone utterance (no conversation session holding the duck):
        // take the MAY_DUCK focus for this utterance; onSpoken schedules
        // its release. Inside a conversation the session duck covers it.
        if (!conversationActive) duckForStandaloneUtterance()
        if (Voice.ttsReady) {
            CompanionState.setOrb(OrbState.SPEAKING)
            FaceEngine.onSentenceBoundary() // the face blinks in time with speech (spec H)
            Voice.speak(text, id, safety = kind == SpeechKind.SAFETY)
        } else {
            // No TTS (yet): queue it in Voice and treat the line as done shortly,
            // so follow-up listening still arms and the orb never sticks on SPEAKING.
            Voice.speak(text, id, safety = kind == SpeechKind.SAFETY)
            mainHandler.postDelayed({ onSpoken(id) }, 900)
        }
    }

    private fun onSpoken(id: String) {
        // Streaming chunks complete their waiter and nothing else — the stream
        // consumer owns orb state and the follow-up window while a reply streams.
        utteranceWaiters.remove(id)?.let { waiter ->
            if (currentUtterance == id) {
                currentUtterance = null
                currentUtteranceKind = null
            }
            waiter.complete(Unit)
            return
        }
        if (currentUtterance != id) return
        currentUtterance = null
        currentUtteranceKind = null
        val followUp = currentUtteranceFollowUp
        currentUtteranceFollowUp = false
        if (CompanionState.orbState == OrbState.SPEAKING) {
            CompanionState.setOrb(if (CompanionState.hermesUp) OrbState.IDLE else OrbState.OFFLINE)
        }
        // Follow-up window: after a spoken reply, listen once more (~8 s to start
        // talking — the recognizer's own no-input timeout ends it in silence).
        if (followUp && conversationActive) {
            CompanionState.setOrb(OrbState.LISTENING)
            listen(followUp = true)
        } else if (followUp) {
            conversationActive = false
        }
        // A standalone utterance just ended: release its duck (with a
        // short grace window so a queued back-to-back line keeps it).
        // Inside a conversation the session duck is untouched.
        if (!conversationActive) scheduleUtteranceDuckRelease()
    }

    // ───────────────────────── greeting ─────────────────────────

    private fun maybeGreet() {
        val now = System.currentTimeMillis()
        if (now - Prefs.lastGreetingAt < 60 * 60_000L) {
            Log.i(TAG, "Greeting skipped — last one ${((now - Prefs.lastGreetingAt) / 60_000)} min ago")
            return
        }
        if (CompanionState.quietDrive) return
        Prefs.stampGreeting(now) // stamp BEFORE speaking so a crash can't double-greet

        val s = DataHub.state.value
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val daypart = when (hour) {
            in 5..11 -> "Good morning"
            in 12..16 -> "Good afternoon"
            else -> "Good evening"
        }
        val parts = mutableListOf("$daypart, Jon.")
        // v4.1 (Fix 3): a classified commute is greeted as what it is —
        // known, expected, never a question about where he's headed.
        when (commute?.kind) {
            CommuteModel.Kind.MORNING_COMMUTE, CommuteModel.Kind.TO_WORK -> parts += "Off to work."
            CommuteModel.Kind.EVENING_COMMUTE, CommuteModel.Kind.TO_HOME -> parts += "Heading home."
            null -> {}
        }
        s.obd.fuelPct?.let { parts += "Fuel's at $it%." }
        tireGreetingLine(s)?.let { parts += it }
        s.obd.coolantF?.let { if (it < 100f) parts += "Coolant's still warming up." }
        // NO raw fault-code line here (F5/F6): codes present at drive start
        // are communicated only as their one-time plain-English explanation,
        // delivered in the extras below — or not at all, if already told.
        val nav = s.nav?.takeIf { now - it.updatedAt < 5 * 60_000 }
        if (nav != null && nav.instruction.isNotBlank()) parts += "Next: ${nav.instruction}."

        // v4 OBD SILENCE: the greeting carries NO OBD-initiated extras any
        // more. The v3.2 slots — pending-code notes, maintenance due,
        // battery prophecy, medical-chart trends, plain-English code
        // explanations — were all OBD surfacing by another name, and Jon's
        // ruling removes them: those things are recorded and answered on
        // request, never announced. What remains is the greeting itself:
        // daypart, fuel, tires (BLE, not OBD), the engine warming line and
        // the nav next step. Late night stays minimal (R2-8).
        if (lateNight()) {
            val minimal = mutableListOf(parts.first())
            s.obd.fuelPct?.let { minimal += "Fuel's at $it%." }
            parts.clear()
            parts.addAll(minimal)
        }

        val text = parts.joinToString(" ")
        CompanionState.lastAtlasLine = text
        CompanionState.bump()
        CompanionState.setCard(
            CompCard("ATLAS", parts.first(), parts.drop(1).joinToString(" "), CardKind.GREETING)
        )
        // Media etiquette: if audio is already playing, the greeting is card-only —
        // no speech, no hold. lastGreetingAt was still stamped above, so the hour
        // rule won't re-attempt it minutes later.
        speak(SpeechKind.PROACTIVE, text)
    }

    private fun tireGreetingLine(s: VehicleState): String? {
        val now = System.currentTimeMillis()
        val paired = Wheel.entries.filter { Prefs.tireId(it) != null }
        if (paired.isEmpty()) return null
        val fresh = paired.mapNotNull { w -> s.tires[w]?.takeIf { now - it.seenAt < 10 * 60_000 }?.let { w to it } }
        val low = fresh.firstOrNull { it.second.psi < Prefs.tireLowPsi }
        if (low != null) return "Heads up — ${low.first.label.lowercase()} is low at ${low.second.psi.roundToInt()} PSI."
        if (fresh.size == paired.size) return "Tires are all happy."
        return null
    }

    // ───────────────────────── idle chatter ─────────────────────────

    /**
     * Atlas, conversational on his own (Jon, 2026-12-02 — temperament
     * raised from reactive-with-greetings): during idle stretches he
     * OPENS conversation, he doesn't just comment. Modes rotate:
     *  - OPENER: a substantive observation from live drive context (trip,
     *    weather, road, time of day) — often ending in a genuine question.
     *  - FACT: the original GPS place fact (the only mode that needs a
     *    context change: new road, or ~2.5 mi traveled since the last).
     *  - CALLBACK: picks up a thread from an earlier conversation — the
     *    material is the conversation summaries bound for Hermes plus
     *    this drive's own talk.
     *  - FOLLOWUP: a thread-keeping question while the last conversation
     *    is still warm (closed < 12 min ago).
     * A spoken line that ends in a question opens an expectant listen
     * window — Jon can simply answer; silence closes it again.
     * Hard gates (unchanged): speed > 10 mph, orb IDLE, no conversation,
     * no active alerts, no sticky/alert card up, not Quiet, brain up, no
     * nav maneuver imminent. Media playing is NOT a gate — proactive
     * speech ducks like all speech now (DUCK, DON'T PAUSE). The lane may
     * answer PASS, which means silence: better quiet than filler.
     * Cadence: one attempt per ~2.5 min (road-trip ~2 min; late night
     * 8 min and subdued, per late-night manners).
     */
    private fun maybeChatter() {
        if (chatterInFlight || conversationActive) return
        // v4.2 session silence: don't even generate chatter for an empty car.
        if (Prefs.aaSessionBehavior && aaSilence) return
        if (CompanionState.quietDrive || !CompanionState.hermesUp) return
        if (CompanionState.orbState != OrbState.IDLE) return
        val s = DataHub.state.value
        if (s.activeAlerts.isNotEmpty()) return
        val card = CompanionState.currentCard
        if (card != null && (card.sticky || card.kind == CardKind.ALERT)) return
        val speed = s.bestSpeed ?: 0f
        if (speed <= 10f) return
        val now = System.currentTimeMillis()
        // Never talk over an upcoming maneuver: a nav next-turn within
        // 0.3 mi silences chatter for this cycle (the turn prompt owns
        // the floor).
        val navSoon = s.nav?.takeIf { now - it.updatedAt < 5 * 60_000 }
        if (navSoon != null) {
            val miles = navDistanceMiles(navSoon.distance)
            if (miles != null && miles < 0.3) return
        }
        val chatterIntervalMs = when {
            CompanionState.roadTripMode -> 120_000L
            lateNight() -> 480_000L
            else -> 150_000L
        }
        if (now - lastChatterAt < chatterIntervalMs) return

        // Mode rotation: the first mode whose preconditions hold wins.
        val lat = s.lat
        val lon = s.lon
        val hasFix = s.gpsOk && lat != null && lon != null
        val road = s.roadName
        val roadChanged = road != null && road != lastChatterRoad
        val moved = if (hasFix && lastChatterLat != null && lastChatterLon != null) {
            Geo.distanceM(lat!!, lon!!, lastChatterLat!!, lastChatterLon!!)
        } else Double.MAX_VALUE
        val factReady = hasFix && (lastChatterAt == 0L || roadChanged || moved >= 4_023)
        val callbackReady = Prefs.recentSummaries().isNotEmpty() || unflushedTalk.isNotEmpty() || history.isNotEmpty()
        val followupReady = lastConversationEndAt != 0L &&
            now - lastConversationEndAt < 12 * 60_000 && history.isNotEmpty()
        val modes = listOf("OPENER", "FACT", "CALLBACK", "FOLLOWUP")
        var mode: String? = null
        for (k in modes.indices) {
            val m = modes[(chatterModeIdx + k) % modes.size]
            val ok = when (m) {
                "FACT" -> factReady
                "CALLBACK" -> callbackReady
                "FOLLOWUP" -> followupReady
                else -> true // OPENER needs nothing but the drive itself
            }
            if (ok) {
                mode = m
                chatterModeIdx = (chatterModeIdx + k + 1) % modes.size
                break
            }
        }
        if (mode == null) return

        // Stamp the attempt now: the cadence holds even if the lane passes.
        lastChatterAt = now
        if (hasFix) {
            lastChatterLat = lat
            lastChatterLon = lon
        }
        lastChatterRoad = road
        chatterInFlight = true

        val heading = s.headingDeg?.let { deg ->
            "heading ${compassName(deg)} (${deg.roundToInt()}°)"
        } ?: "heading unknown"
        val navStreet = s.nav?.takeIf { now - it.updatedAt < 5 * 60_000 }?.instruction?.takeIf { it.isNotBlank() }
        val used = if (usedChatterSubjects.isEmpty()) "nothing yet"
            else usedChatterSubjects.joinToString("; ")
        val timeStr = SimpleDateFormat("h:mm a", Locale.US).format(Date())
        val placeLine = if (hasFix) {
            "Jon's position from the car's own GPS: latitude ${"%.5f".format(lat!!)}, longitude ${"%.5f".format(lon!!)}, " +
                "$heading, speed ${speed.roundToInt()} mph, $timeStr. " +
                if (road != null) "The road he's on is $road." else "The road name is unknown."
        } else {
            "His exact position is unknown right now — do NOT claim a place; key the line to the drive itself. It's $timeStr."
        }
        val driveLine = "This drive so far: ${TripTracker.activeMinutes} minutes in." +
            (CarWeather.current?.let { " Weather: ${it.condition.lowercase()}, ${it.tempF} degrees." } ?: "") +
            (s.obd.fuelPct?.let { " Fuel at $it percent." } ?: "")
        val lengthRule = when {
            CompanionState.roadTripMode -> "in up to three sentences with a little more color; there's a passenger along for the ride"
            lateNight() -> "in ONE short sentence; it's late and he's tired"
            else -> "in at most two short sentences"
        }
        val prompt = when (mode) {
            "FACT" -> """
                Idle moment on the drive — this is your co-pilot chatter, not an answer to a question.
                $placeLine
                ${if (navStreet != null) "Navigation says: $navStreet." else ""}
                Give ONE interesting fact tied to this exact position — this road, this town or area, a landmark
                he's passing, the geography, the local history — $lengthRule, conversational
                co-pilot tone, plain spoken words, no markdown. Already mentioned this drive: $used — pick
                something different. If you don't know anything specific and true about this exact place, reply
                with exactly PASS and nothing else. Never invent a fact.
            """.trimIndent().replace('\n', ' ')
            "CALLBACK" -> {
                val material = buildString {
                    // v4.1 (Fix 3): callback material is the rolling memory —
                    // the last few drives' summaries, not just the newest one.
                    // v4.2: rendered with their ages (summaryWhen), so a
                    // callback opens with the gap in it — "yesterday you
                    // were saying…" — not as if it were minutes ago.
                    val summaries = Prefs.recentSummaries()
                    if (summaries.isNotEmpty()) {
                        val nowMs = System.currentTimeMillis()
                        append(
                            "Summaries of recent drives: " +
                                summaries.joinToString(" | ") { e -> "${summaryWhen(e, nowMs)}: ${e.text}" } + " "
                        )
                    }
                    val tail = unflushedTalk.takeLast(6)
                    if (tail.isNotEmpty()) append("Recent talk this drive: ${tail.joinToString(" ")}")
                }.trim()
                """
                Idle moment on the drive — pick up a thread from earlier, like a friend would.
                $placeLine $driveLine
                Earlier conversation material: $material
                Pick up ONE thread from that material — a follow-up question, an idea worth revisiting,
                a decision to check back on — referencing it naturally, $lengthRule, plain spoken words,
                no markdown. Already mentioned this drive: $used. If there is genuinely nothing to pick
                up, reply with exactly PASS and nothing else. Never invent a past conversation.
            """.trimIndent().replace('\n', ' ')
            }
            "FOLLOWUP" -> {
                val last = history.lastOrNull()
                """
                The conversation paused a few minutes ago — keep the thread alive if it deserves it.
                $placeLine $driveLine
                The most recent exchange — Jon: "${last?.user ?: ""}" / Atlas: "${last?.assistant ?: ""}".
                Ask ONE natural follow-up question that goes one level deeper on that topic — don't
                repeat what was already said, $lengthRule, plain spoken words, no markdown. If the
                thread is clearly finished, reply with exactly PASS and nothing else.
            """.trimIndent().replace('\n', ' ')
            }
            else -> """
                Idle moment on the drive — start a conversation, don't just comment.
                $placeLine $driveLine
                Offer ONE substantive observation drawn from this drive — the trip so far, the weather,
                the road, the time of day, how the drive feels — and if it comes naturally, end with a
                genuine question that invites Jon to talk or brainstorm with you. Substantive, not
                filler; no small-talk clichés ("nice day, huh"), $lengthRule, plain spoken words, no
                markdown. Already mentioned this drive: $used — say something different. If you have
                nothing genuine, reply with exactly PASS and nothing else. Never invent a fact.
            """.trimIndent().replace('\n', ' ')
        }

        val sc = scope ?: run { chatterInFlight = false; return }
        sc.launch(Dispatchers.IO) {
            try {
                val reply = HermesClient.chat(systemPrompt(), emptyList(), prompt)
                if (reply == null) return@launch // unreachable: stay silent, cadence already stamped
                if (reply.trim().trimEnd('.').equals("PASS", ignoreCase = true)) return@launch
                // Fix 5: the error guard covers chatter too — an error-flavored
                // reply is logged and counted, never spoken, never carded. (No
                // fallback line here: proactive speech inventing an apology
                // would itself be the interruption Jon banned.)
                if (looksLikeErrorSpeech(reply)) {
                    noteGuardedError(reply, "chatter")
                    return@launch
                }
                // An alert or a conversation outranks chatter: if the moment
                // has passed while the brain was thinking, drop the line.
                if (conversationActive || CompanionState.quietDrive) return@launch
                if (CompanionState.orbState != OrbState.IDLE) return@launch
                if (DataHub.state.value.activeAlerts.isNotEmpty()) return@launch

                val subject: String = road ?: if (hasFix) "${"%.2f".format(lat!!)}, ${"%.2f".format(lon!!)}" else (mode ?: "OPENER")
                usedChatterSubjects += subject
                usedChatterSubjects += reply.take(48)
                TripTracker.noteFact()
                CompanionState.lastAtlasLine = reply
                CompanionState.bump()
                val cut = reply.indexOf(". ").let { if (it in 1..120) it + 1 else minOf(reply.length, 90) }
                val crown = when (mode) {
                    "FACT" -> (road ?: "AROUND YOU").uppercase()
                    "CALLBACK" -> "EARLIER"
                    else -> "ATLAS"
                }
                CompanionState.setCard(
                    CompCard(
                        crown,
                        reply.substring(0, cut).trim(),
                        reply.substring(cut).trim().take(90),
                        CardKind.INFO,
                    )
                )
                if (reply.trimEnd().endsWith("?")) {
                    // Expectant window: Atlas asked — Jon can just answer.
                    // The session duck engages; silence closes it again via
                    // the normal listen timeout → endConversation.
                    conversationActive = true
                    conversationFromWake = false
                    heardUtterance = false
                    acquireConversationDuck()
                    noteTranscript("Atlas: $reply")
                    speak(SpeechKind.PROACTIVE, reply, followUp = true)
                } else {
                    speak(SpeechKind.PROACTIVE, reply)
                }
            } finally {
                chatterInFlight = false
            }
        }
    }

    /** Parses a nav distance string ("0.2 mi", "1,000 ft", "300 m", "1.2 km") to miles. */
    private fun navDistanceMiles(distance: String): Double? {
        val num = distance.replace(",", "").filter { it.isDigit() || it == '.' }.toDoubleOrNull() ?: return null
        return when {
            distance.contains("mi") -> num
            distance.contains("ft") -> num / 5280.0
            distance.contains("km") -> num * 0.621371
            distance.contains("m") -> num / 1609.34
            else -> null
        }
    }

    // ───────────────────────── home orbit poll + trip debrief ─────────────────────────

    /**
     * The HOME orbit satellite's data (v3.1): every 5 minutes, one short Hermes
     * call — dedicated prompt, NO conversation history, result never enters the
     * conversation — for a ≤3-word status like "ALL LOCKED" or "JENNA HOME".
     * Skipped while Hermes is down; failures keep the last value.
     */
    private fun pollHomeStatus() {
        if (!CompanionState.hermesUp) return
        val sc = scope ?: return
        sc.launch(Dispatchers.IO) {
            val reply = HermesClient.chatHermes(
                "You are Atlas, answering for a car dashboard status label. Reply with ONLY a home status of at most three words, in caps — for example ALL LOCKED, JENNA HOME, LIGHTS ON, DOOR OPEN. No punctuation, no explanation. If you do not know the home status, reply with exactly —",
                emptyList(),
                "Home status, three words max.",
                recordDiagnostics = false,
            ) ?: return@launch
            val clean = reply.trim().trim('"', '.', ' ').uppercase().take(24)
            if (clean.isNotBlank() && clean != "—") {
                CompanionState.homeStatus = clean
                CompanionState.bump()
            }
        }
    }

    /** TripTracker finished a real trip: card + spoken debrief (PROACTIVE rules).
     *  In road-trip mode the debrief goes long-form with the drive's highlights (R3-3). */
    private fun onTripDebrief(headline: String, sub: String, summary: String, highlights: List<String>) {
        // Drive end: any talk not yet summarized goes to Hermes too.
        flushConversationSummary()
        val roadTrip = CompanionState.roadTripMode
        CompanionState.roadTripMode = false // arrival / service stop ends road-trip mode
        TripTracker.lastTripMpg?.let { MedChart.recordTripMpg(it) } // F-4 fuel-economy sample
        // v4: NO parked code delivery (the F6 debrief explanations are gone —
        // OBD never initiates). Instead, the codes this trip carried join
        // KNOWN CODES = BASELINE: from the next drive on they are recorded
        // noise with zero salience. Codes a whole trip didn't see have fully
        // cleared, so their told-state is forgotten — a return earns one
        // fresh on-request explanation, as before.
        val seenDtcs = TripTracker.codesSeenThisTrip()
        if (seenDtcs.isNotEmpty()) {
            Prefs.baselineCodes = Prefs.baselineCodes + seenDtcs.map { it.code }
        }
        CodeExplanations.forgetUnseen(seenDtcs.map { it.code }.toSet())
        // v4 navigation folds into the debrief: a recent arrival leads it.
        val arrivedLine = navArrivedName
            ?.takeIf { System.currentTimeMillis() - navArrivedAt < 10 * 60_000 }
            ?.let { "Arrived at $it. " }
        val spokenBase = (arrivedLine ?: "") + "That's the trip: $headline." + if (sub.isNotEmpty()) " $sub." else ""
        val spoken = if (roadTrip && highlights.isNotEmpty()) {
            spokenBase + " " + highlights.joinToString(". ") + "."
        } else spokenBase
        Prefs.lastTripSummary = spoken
        Prefs.lastTripAt = System.currentTimeMillis()
        val cardSub = (if (roadTrip && highlights.isNotEmpty()) highlights.joinToString(" · ") else sub) +
            (arrivedLine?.let { " · ${it.trim()}" } ?: "")
        CompanionState.setCard(CompCard("TRIP", headline, cardSub, CardKind.INFO))
        // PROACTIVE: Quiet reduces this to the card alone; over media it
        // simply ducks (DUCK, DON'T PAUSE) like all speech now.
        // v4.2 session silence: if the AA session already ended, this
        // debrief is card + conversation summary only (the summary was
        // flushed at the top of this function) — never spoken into an
        // empty car. Still connected and parked → the session is live and
        // the spoken debrief stands. The speak() gate enforces it; this
        // log line makes the choice visible.
        if (Prefs.aaSessionBehavior && aaSilence) {
            Log.i(TAG, "Trip debrief after AA session end — card + summary only, not spoken")
        }
        speak(SpeechKind.PROACTIVE, spoken)
        // Quirks: a smooth drive (real length, no alerts raised) earns the
        // pride settle; anything else gets the plain content settle.
        val smooth = TripTracker.activeMinutes >= 10 && seenAlertKeys.isEmpty()
        FaceEngine.react(if (smooth) FaceEngine.Reaction.PRIDE else FaceEngine.Reaction.CONTENT)
    }

    // ───────────────────────── v4 navigation ─────────────────────────
    // Atlas is the navigation INTERFACE; Google Maps / Waze remain the
    // routing ENGINE — no router is built here. Atlas resolves the
    // destination conversationally, confirms it aloud, hands off by deep
    // link, then RELAYS the engine's scraped guidance on the ghost stage.
    // ABSOLUTE RULE: only the nav app's real guidance is ever relayed —
    // a maneuver, distance or ETA is never fabricated, and a silent
    // stream is reported as silent, plainly, on card and in speech.

    private fun navDirSignOf(instruction: String): Int = when {
        instruction.contains("left", ignoreCase = true) -> -1
        instruction.contains("right", ignoreCase = true) -> 1
        else -> 0
    }

    /** Arrow glyph for the guidance card, derived from the engine's own
     *  instruction text — decoration only, never new information. */
    private fun navArrow(instruction: String): String {
        val t = instruction.lowercase()
        return when {
            "u-turn" in t || "u turn" in t -> "↩"
            "roundabout" in t -> "⟳"
            "arriv" in t -> "⚑"
            "left" in t -> "◀"
            "right" in t -> "▶"
            "exit" in t || "merge" in t -> "↗"
            else -> "▲"
        }
    }

    /** 1-second nav watcher: guidance card, spoken prompts, reroute relay,
     *  arrival, face focus. Runs whether or not Atlas started the route —
     *  guidance Jon started on the phone is relayed just the same. */
    private fun navWatchTick() {
        val now = System.currentTimeMillis()
        val nav = DataHub.state.value.nav
        val fresh = nav != null && now - nav.updatedAt < 90_000 && nav.instruction.isNotBlank()

        if (!fresh) {
            FaceEngine.navFocusDir = 0
            if (CompanionState.currentCard?.kind == CardKind.NAV) CompanionState.setCard(null)
            // Atlas launched a route but the stream never spoke: say so
            // plainly, once — never pretend guidance exists.
            if (awaitingNavSince != 0L && !awaitingNavSpoke && now - awaitingNavSince > 45_000) {
                awaitingNavSpoke = true
                val dest = activeNavName ?: "your destination"
                CompanionState.setCard(
                    CompCard("NAV", "No guidance yet", "The maps app hasn't sent directions for $dest — check the phone if it isn't routing.", CardKind.INFO)
                )
                speak(SpeechKind.PROACTIVE, "I've started navigation to $dest, but I'm not hearing any guidance from the maps app yet.")
            }
            if (nav == null) {
                // Notification gone: the engine ended the route.
                lastNavInstruction = ""
                lastNavDistanceMi = null
                navSpokenThresholds.clear()
                navArrivalHandled = false
                awaitingNavSince = 0L
            }
            return
        }
        awaitingNavSince = 0L
        awaitingNavSpoke = false
        val navNow = nav!!
        val instruction = navNow.instruction.trim()
        val distMi = navDistanceMiles(navNow.distance)

        // Arrival, in the engine's own words ("You've arrived").
        if (instruction.contains("arrived", ignoreCase = true)) {
            if (!navArrivalHandled) {
                navArrivalHandled = true
                val dest = activeNavName
                navArrivedName = dest
                navArrivedAt = now
                activeNavName = null
                FaceEngine.navFocusDir = 0
                CompanionState.setCard(
                    CompCard("ARRIVED", "You've arrived", dest ?: instruction, CardKind.INFO)
                )
                speak(SpeechKind.PROACTIVE, if (dest != null) "You've arrived at $dest." else "You've arrived.")
                noteTranscript("Atlas: announced arrival${dest?.let { " at $it" } ?: ""}")
            }
            return
        }

        // Face: commit to the turn side as it nears; one gaze reaction as
        // the maneuver enters callout range.
        val sign = navDirSignOf(instruction)
        FaceEngine.navFocusDir = if (distMi != null && distMi < 0.15) sign else 0
        if (instruction != lastNavInstruction && sign != 0 && distMi != null && distMi in 0.03..0.3) {
            val key = instruction + "|" + DataHub.state.value.roadName
            if (key != lastTurnGazeKey) {
                lastTurnGazeKey = key
                FaceEngine.react(if (sign < 0) FaceEngine.Reaction.TURN_LEFT else FaceEngine.Reaction.TURN_RIGHT)
            }
        }

        // Reroute / missed turn: the instruction changed at point-blank
        // range and the new leg starts farther away — the engine replanned.
        // Relay its new plan calmly and verbatim; never improvise a route.
        var rerouted = false
        if (instruction != lastNavInstruction && lastNavInstruction.isNotEmpty()) {
            val prev = lastNavDistanceMi
            if (prev != null && prev < 0.15 && distMi != null && distMi > prev + 0.08) {
                rerouted = true
                speak(SpeechKind.PROACTIVE, "Rerouting. $instruction")
            }
            navSpokenThresholds.clear()
        }

        // Spoken prompts at sane thresholds — the stream's own distance
        // and words, nothing invented. A jump across several thresholds
        // speaks only the tightest one.
        if (distMi != null && !rerouted && (DataHub.state.value.bestSpeed ?: 0f) > 3f) {
            val crossed = listOf(1.0, 0.5, 0.25, 0.1).filter { distMi <= it && it !in navSpokenThresholds }
            if (crossed.isNotEmpty()) {
                navSpokenThresholds.addAll(crossed)
                val th = crossed.min()
                speak(
                    SpeechKind.PROACTIVE,
                    if (th == 0.1) instruction else "In ${navNow.distance}, $instruction",
                )
            }
        }

        // Guidance card: sticky, updated in place as the stream changes;
        // re-asserted if a transient card displaced it.
        val cardKey = "$instruction|${navNow.distance}|${navNow.eta}"
        val displaced = CompanionState.currentCard?.kind != CardKind.NAV
        if (cardKey != lastNavCardKey || (displaced && now - lastNavCardSetAt > 5_000)) {
            lastNavCardKey = cardKey
            lastNavCardSetAt = now
            val headline = buildString {
                append(navArrow(instruction))
                if (navNow.distance.isNotBlank()) append("  ").append(navNow.distance)
            }
            val subParts = listOfNotNull(
                activeNavName?.let { "To $it" },
                navNow.eta.takeIf { it.isNotBlank() },
            )
            CompanionState.setCard(
                CompCard(
                    "NAV", headline, subParts.joinToString(" · "),
                    CardKind.NAV, sticky = true, lines = listOf(instruction),
                )
            )
        }

        lastNavInstruction = instruction
        lastNavDistanceMi = distMi
    }

    /** "Navigate to X": resolution order — place memory, then the lane
     *  conversationally (verified by geocode), one clarifying question at
     *  most — and ALWAYS a spoken confirmation before anything launches.
     *  Voice-only, like everything else while moving. */
    private fun startNavRequest(rawQuery: String) {
        val query = rawQuery.trim().trimEnd('.', '!', '?')
        if (query.isBlank()) {
            localReply("Where to?", CompCard("NAVIGATE", "Where to?", "Say a place, an address, or a name I know.", CardKind.INFO))
            return
        }
        CompanionState.setOrb(OrbState.THINKING)
        val sc = scope ?: return
        sc.launch(Dispatchers.IO) {
            val known = PlaceReminders.all().distinctBy { it.place.lowercase() }
            val q = query.lowercase()
            val matches = known.filter { p ->
                p.place.lowercase().contains(q) || q.contains(p.place.lowercase())
            }
            when {
                matches.size == 1 -> {
                    val m = matches[0]
                    confirmNav(PendingNav(m.place, m.place, m.lat, m.lon))
                }
                matches.size > 1 -> {
                    pendingNavOptions = matches.take(4).map { PendingNav(it.place, it.place, it.lat, it.lon) }
                    val names = pendingNavOptions.joinToString(" or ") { it.name }
                    localReply(
                        "Which one — $names?",
                        CompCard("NAVIGATE", "Which one?", pendingNavOptions.joinToString(" · ") { it.name }, CardKind.INFO),
                    )
                }
                else -> resolveNavViaLane(query, known.map { it.place })
            }
        }
    }

    /** No place-memory match: the lane resolves it (home, work, a place it
     *  genuinely knows) or asks ONE clarifying question. A proposed
     *  destination is geocoded before Jon ever hears it as an option —
     *  the lane's word alone never starts a route. */
    private fun resolveNavViaLane(query: String, knownPlaces: List<String>) {
        val knownLine = if (knownPlaces.isEmpty()) "none saved" else knownPlaces.joinToString("; ")
        val reply = HermesClient.chat(
            systemPrompt(), history.toList(),
            "Jon asked you to navigate to \"$query\". His saved place memory: $knownLine. " +
                "If you know exactly where this is — his home, his work, or a specific place or address " +
                "you are confident about — reply with exactly: ROUTE: <short display name> | <maps search query or address>. " +
                "If it is ambiguous or you don't know, reply with exactly: ASK: <one short clarifying question>. " +
                "Never guess an address.",
            recordDiagnostics = false,
        )?.trim()
        when {
            reply == null -> localReply(
                "I can't reach my brain to look that up right now.",
                CompCard("NAVIGATE", "Brain unreachable", "Try again in a moment.", CardKind.INFO),
            )
            reply.startsWith("ROUTE:") -> {
                val parts = reply.removePrefix("ROUTE:").split("|", limit = 2).map { it.trim() }
                val name = parts.getOrNull(0)?.ifBlank { query } ?: query
                val search = parts.getOrNull(1)?.ifBlank { name } ?: name
                val s = DataHub.state.value
                val hit = PlaceReminders.resolve(search, s.lat, s.lon)
                if (hit != null) {
                    confirmNav(PendingNav(name, search, hit.first, hit.second))
                } else {
                    localReply(
                        "I found a possible match for $name, but I couldn't verify it on the map. Say the address another way?",
                        CompCard("NAVIGATE", "Couldn't verify", "$name didn't resolve on the map.", CardKind.INFO),
                    )
                }
            }
            reply.startsWith("ASK:") -> {
                navClarifyQuery = query
                val question = reply.removePrefix("ASK:").trim()
                localReply(question, CompCard("NAVIGATE", question, "", CardKind.INFO))
            }
            else -> localReply(
                "I couldn't pin down $query. Try a street address or a place I know.",
                CompCard("NAVIGATE", "Not sure where that is", query, CardKind.INFO),
            )
        }
    }

    private fun confirmNav(p: PendingNav) {
        pendingNav = p
        localReply(
            "Navigate to ${p.name}?",
            CompCard("NAVIGATE", p.name, "Say yes to start — or no to cancel.", CardKind.INFO),
        )
    }

    /** The deep-link handoff: the engine takes over routing from here. */
    private fun launchNav(p: PendingNav) {
        val ctx = appCtx ?: return
        val dest = if (p.lat != null && p.lon != null) "${p.lat},${p.lon}" else null
        val mapsPkg = "com.google.android.apps.maps"
        val wazePkg = "com.waze"
        fun installed(pkg: String): Boolean = try {
            ctx.packageManager.getPackageInfo(pkg, 0)
            true
        } catch (_: Exception) {
            false
        }
        // Respect the nav app Jon actually uses: the one whose guidance
        // streamed most recently wins; otherwise Maps, then Waze.
        val lastSource = DataHub.state.value.nav?.source ?: ""
        val order = listOf(lastSource, mapsPkg, wazePkg).filter { it.isNotBlank() }.distinct()
        var launched = false
        for (pkg in order) {
            if (!installed(pkg)) continue
            val uri = when (pkg) {
                wazePkg -> if (dest != null) "https://waze.com/ul?ll=$dest&navigate=yes"
                    else "https://waze.com/ul?q=${Uri.encode(p.query)}&navigate=yes"
                else -> "google.navigation:q=${dest ?: Uri.encode(p.query)}"
            }
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(intent)
                launched = true
                break
            } catch (e: Exception) {
                Log.w(TAG, "Nav handoff to $pkg failed: ${e.message}")
            }
        }
        if (!launched) {
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${dest ?: Uri.encode(p.query)}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
                launched = true
            } catch (_: Exception) {
            }
        }
        if (!launched) {
            localReply(
                "I couldn't open a maps app on the phone.",
                CompCard("NAVIGATE", "No maps app answered", p.name, CardKind.ALERT),
            )
            return
        }
        activeNavName = p.name
        awaitingNavSince = System.currentTimeMillis()
        awaitingNavSpoke = false
        navArrivalHandled = false
        lastNavInstruction = ""
        navSpokenThresholds.clear()
        localReply(
            "Starting navigation to ${p.name}.",
            CompCard("NAV", "Starting navigation", "To ${p.name} — guidance appears here as the maps app reports it.", CardKind.NAV, sticky = true),
        )
    }

    // ───────────────────────── v3.2 slow loop ─────────────────────────

    /** One 2-second watch tick for everything v3.2 added. Cheap checks inline;
     *  network work launches onto IO and guards itself against re-entry. */
    private fun slowTick() {
        val s = DataHub.state.value
        val now = System.currentTimeMillis()
        val speed = s.bestSpeed ?: 0f

        // F6: keep plain-English explanations generating for whatever codes
        // are currently read (silent — delivery is greeting/debrief only).
        if (s.obd.connected) CodeExplanations.observe(scope, s.obd.dtcs)

        // Face held states (spec H): safety holds the ALERT face; a pending
        // yes/no holds EXPECTANT (via base pose); late night / long drives tire him.
        FaceEngine.alertHeld = s.activeAlerts.any { it.severity == Severity.CRITICAL }
        FaceEngine.expectantHeld = pendingEta != null || questionExpectant ||
            pendingNav != null || pendingNavOptions.isNotEmpty()
        FaceEngine.tiredHeld = lateNight() ||
            now - CompanionState.driveStartedAt > 150 * 60_000L

        // Maintenance odometer: accumulate GPS miles across the whole drive.
        if (s.gpsOk && s.lat != null && s.lon != null) {
            val pLat = lastMilesLat
            val pLon = lastMilesLon
            if (pLat != null && pLon != null) {
                val seg = Geo.distanceM(s.lat, s.lon, pLat, pLon)
                if (seg in 3.0..500.0) Prefs.drivenMiles = Prefs.drivenMiles + (seg / 1609.34).toFloat()
            }
            lastMilesLat = s.lat
            lastMilesLon = s.lon
        }

        // Rough-road memory consumes jolts; a fresh jolt makes the face
        // flinch (v4 quirks: a wince for a rough hit — the startle is
        // reserved for hard braking; only a truly big hit startles).
        RoadMemory.onTick(s)
        if (s.lastJoltAt != 0L && s.lastJoltAt != lastJoltSeen) {
            lastJoltSeen = s.lastJoltAt
            if (speed > 10f) {
                FaceEngine.react(
                    if (s.lastJoltG > 1.6f) FaceEngine.Reaction.STARTLE
                    else FaceEngine.Reaction.WINCE
                )
            }
        }
        // Approaching a known rough spot: one warning per spot per drive.
        if (speed > 15f) {
            val spot = RoadMemory.approaching(s)
            if (spot != null) {
                val key = RoadMemory.keyOf(spot)
                if (warnedSpotKeys.add(key)) {
                    CompanionState.setCard(CompCard("ROUGH ROAD", "Bad pothole coming up", "A spot this car remembers, just ahead.", CardKind.INFO))
                    FaceEngine.react(FaceEngine.Reaction.GLANCE_DOWN)
                    speak(SpeechKind.PROACTIVE, "Bad pothole coming up — this car remembers this spot.")
                }
            }
        }

        // Strong acceleration: the face lifts, briefly (FaceEngine cools it down).
        speedTrail.addLast(now to speed)
        while (speedTrail.size > 3) speedTrail.removeFirst()
        if (speedTrail.size == 3) {
            val (t0, v0) = speedTrail.first()
            if (now - t0 in 2_000..6_000 && speed - v0 >= 8f && speed > 25f) {
                FaceEngine.react(FaceEngine.Reaction.ACCEL_LIFT)
            }
        }

        // Nav gaze/focus moved to the 1-second nav watcher (v4 navigation):
        // it owns FaceEngine.navFocusDir and the turn-gaze reactions now —
        // a 5-second tick was too coarse with a maneuver closing.

        // ── v4: the immersive face is fed by the whole context stream ──
        run {
            // Weather mood from the live glyph.
            FaceEngine.weatherMood = when (CarWeather.current?.glyph) {
                CarWeather.Glyph.SUNNY -> FaceEngine.WeatherMood.SUNNY
                CarWeather.Glyph.CLOUDY -> FaceEngine.WeatherMood.CLOUDY
                CarWeather.Glyph.RAIN -> FaceEngine.WeatherMood.RAIN
                CarWeather.Glyph.STORM -> FaceEngine.WeatherMood.STORM
                CarWeather.Glyph.SNOW -> FaceEngine.WeatherMood.SNOW
                null -> FaceEngine.WeatherMood.NONE
            }
            // Attunement held states.
            FaceEngine.groggyHeld = s.obd.connected && (s.obd.coolantF ?: 999f) < 100f
            FaceEngine.lowFuelHeld = (s.obd.fuelPct ?: 100) <= 15

            // Longitudinal feel from the speed derivative (speedTrail is
            // already kept above at ~2 s spacing): lean under acceleration,
            // dip under braking; a hard brake startles; a notable brake or
            // crossing the limit pulls a glance at the speed cluster.
            if (speedTrail.size >= 2) {
                val (tOld, vOld) = speedTrail.first()
                val dtSec = ((now - tOld).coerceAtLeast(1) / 1000f)
                val accel = (speed - vOld) / dtSec // mph per second
                FaceEngine.setBodyFeel(
                    pitch = (accel / 4f).coerceIn(-1f, 1f),
                    roll = faceRoll(s, now),
                )
                if (accel <= -4.5f && speed > 20f) {
                    FaceEngine.react(FaceEngine.Reaction.STARTLE)
                } else if (accel <= -2.5f) {
                    FaceEngine.react(FaceEngine.Reaction.GLANCE_SPEED)
                }
                // Steady cruise → content; sustained speed → soft squint.
                if (kotlin.math.abs(accel) < 0.4f && speed > 30f) {
                    if (steadyCruiseSince == 0L) steadyCruiseSince = now
                } else steadyCruiseSince = 0L
                FaceEngine.cruiseContentHeld = steadyCruiseSince != 0L && now - steadyCruiseSince > 60_000
                if (speed > 65f) {
                    if (highSpeedSince == 0L) highSpeedSince = now
                } else highSpeedSince = 0L
                FaceEngine.highSpeedHeld = highSpeedSince != 0L && now - highSpeedSince > 20_000
            }
            // Crossing the posted limit (either direction of travel through
            // it) pulls the same down-left glance at the speed cluster.
            val limNow = s.speedLimitMph
            if (limNow != null && prevLimitCrossSpeed > 0f) {
                if ((prevLimitCrossSpeed <= limNow && speed > limNow) ||
                    (prevLimitCrossSpeed > limNow && speed <= limNow)
                ) {
                    FaceEngine.react(FaceEngine.Reaction.GLANCE_SPEED)
                }
            }
            if (speed > 1f) prevLimitCrossSpeed = speed
            prevSpeedForFace = speed

            // Refuel bounce: the tank jumped while (nearly) stopped — the
            // car just got fed. Small, happy, once per event.
            val fuelNow = s.obd.fuelPct
            val fuelPrev = prevFuelPct
            if (fuelNow != null && fuelPrev != null && fuelNow - fuelPrev >= 8 && speed < 5f) {
                FaceEngine.react(FaceEngine.Reaction.REFUEL_BOUNCE)
            }
            if (fuelNow != null) prevFuelPct = fuelNow
        }

        // Overspeed (G-3): >7 over for >10 s → one calm line per segment per
        // drive; re-arms when speed falls back near the limit.
        val limit = s.speedLimitMph
        if (limit != null) {
            val segKey = (s.speedLimitWayId?.toString() ?: s.roadName) + "|" + limit
            when {
                speed > limit + 7 -> {
                    if (overSegment != segKey) {
                        overSegment = segKey
                        overSince = now
                    } else if (overSince == 0L) {
                        overSince = now
                    }
                    if (overSince != 0L && now - overSince > 10_000 && segKey !in overSpokenSegments) {
                        overSpokenSegments += segKey
                        CompanionState.setCard(CompCard("SPEED", "Limit's $limit through here", "Posted limit for this stretch of ${s.roadName ?: "road"}.", CardKind.INFO))
                        speak(SpeechKind.PROACTIVE, "Limit's $limit through here.")
                    }
                }
                speed < limit + 2 -> {
                    overSpokenSegments.remove(segKey)
                    if (overSegment == segKey) {
                        overSegment = ""
                        overSince = 0L
                    }
                }
                else -> overSince = 0L
            }
        }

        // Place reminders (R2-1).
        PlaceReminders.checkTrigger(s, firedReminderIds)?.let { r ->
            firedReminderIds += r.id
            if (!r.repeating) PlaceReminders.remove(r.id)
            CompanionState.setCard(CompCard("REMINDER", r.text, "You asked to be reminded near ${r.place}.", CardKind.INFO))
            speak(SpeechKind.PROACTIVE, "Reminder: ${r.text}. We're passing ${r.place}.")
        }

        // Deer o'clock (R2-6).
        if (!deerSpoken && speed > 10f && s.lat != null && s.lon != null) {
            val cal = Calendar.getInstance()
            val month = cal.get(Calendar.MONTH)
            val day = cal.get(Calendar.DAY_OF_MONTH)
            val inSeason = (month == Calendar.OCTOBER) ||
                (month == Calendar.NOVEMBER) ||
                (month == Calendar.DECEMBER && day <= 15)
            val lim = s.speedLimitMph
            val rural = lim != null && lim >= 35 && !(s.roadName?.startsWith("I-") ?: false)
            if (inSeason && rural) {
                Solar.sunTimes(s.lat, s.lon, cal)?.let { (rise, set) ->
                    val nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
                    if (kotlin.math.abs(nowMin - rise) <= 60 || kotlin.math.abs(nowMin - set) <= 60) {
                        deerSpoken = true
                        CompanionState.setCard(CompCard("DEER", "Deer are moving this hour", "Dawn/dusk in deer season — especially along the creek bottoms.", CardKind.INFO))
                        speak(SpeechKind.PROACTIVE, "Deer are moving this hour — especially along the creek bottoms.")
                    }
                }
            }
        }

        // Fuel-stop intelligence (R2-3): once per low-fuel episode.
        val fuel = s.obd.fuelPct
        if (fuel != null && fuel <= 15 && !fuelOfferDone && !fuelOfferInFlight && speed > 10f) {
            fuelOfferDone = true
            fuelOfferInFlight = true
            val sc = scope
            sc?.launch(Dispatchers.IO) {
                try {
                    offerFuelStop(s)
                } finally {
                    fuelOfferInFlight = false
                }
            }
        }

        // Route weather (R2-5): drives over 15 min (or a nav destination),
        // first check early, then ~every 20 min; speaks only on a material
        // change, at most twice a drive.
        val navFresh = s.nav?.takeIf { now - it.updatedAt < 5 * 60_000 }
        val weatherDue = if (weatherLastCheckAt == 0L) {
            TripTracker.activeMinutes >= 15 || (navFresh != null && TripTracker.activeMinutes >= 3)
        } else {
            now - weatherLastCheckAt > 20 * 60_000L
        }
        if ((TripTracker.activeMinutes >= 15 || navFresh != null) && CompanionState.hermesUp &&
            weatherSpokenCount < 2 && weatherDue
        ) {
            weatherLastCheckAt = now
            val sc = scope
            sc?.launch(Dispatchers.IO) { checkRouteWeather() }
        }

        // Road-trip rest stops (R3-3): an offer every ~45 min past the 2 h mark.
        if (CompanionState.roadTripMode && TripTracker.activeMinutes >= 120 &&
            now - lastRestOfferAt > 45 * 60_000L && speed > 30f
        ) {
            lastRestOfferAt = now
            CompanionState.setCard(CompCard("ROAD TRIP", "Two hours in", "Worth stretching your legs at the next rest stop?", CardKind.INFO))
            speak(SpeechKind.PROACTIVE, "Two hours in — worth stretching your legs at the next rest stop?")
        }

        // Tire snapshot for leak-rate trends (F-4): once per drive, when fresh.
        if (!tireSnapshotDone) {
            val fresh = Wheel.entries.mapNotNull { w ->
                s.tires[w]?.takeIf { now - it.seenAt < 10 * 60_000 }?.let { w to it.psi }
            }
            if (fresh.size >= 2) {
                tireSnapshotDone = true
                MedChart.snapshotTires(fresh.toMap())
            }
        }

        // ETA confirmations expire quietly after a minute.
        pendingEta?.let { if (now - it.at > 60_000) pendingEta = null }

        // Remember-this delivery (R2-2): Hermes is memory of record.
        if (!capturesInFlight && CompanionState.hermesUp && Captures.pending().isNotEmpty() &&
            now - lastCaptureTryAt > 120_000L
        ) {
            lastCaptureTryAt = now
            capturesInFlight = true
            val sc = scope
            sc?.launch(Dispatchers.IO) {
                try {
                    Captures.deliverPending()
                } finally {
                    capturesInFlight = false
                }
            }
        }

        // Conversation summaries ride the same channel + retry discipline.
        if (!summariesInFlight && CompanionState.hermesUp &&
            ConversationSummaries.pending().isNotEmpty() && now - lastSummaryTryAt > 120_000L
        ) {
            lastSummaryTryAt = now
            summariesInFlight = true
            val sc = scope
            sc?.launch(Dispatchers.IO) {
                try {
                    ConversationSummaries.deliverPending()
                } finally {
                    summariesInFlight = false
                }
            }
        }

        // Car digest to Hermes (F-5): capability map + trends + code history.
        if (!digestInFlight && CompanionState.hermesUp && now - lastDigestAt > 600_000L) {
            lastDigestAt = now
            digestInFlight = true
            val sc = scope
            sc?.launch(Dispatchers.IO) {
                try {
                    val chart = MedChart.chartLines().joinToString(" ")
                    // F5: silent codes are still RECORDED — the digest carries
                    // the full current code list to Hermes even though the
                    // companion screen never shows the non-urgent ones.
                    val codes = DataHub.state.value.obd.dtcs
                        .joinToString("; ") { "${it.code} — ${it.description}${if (it.pending) " (pending)" else ""}" }
                    val digestBody = StringBuilder(FullSight.digestText())
                    if (chart.isNotBlank()) digestBody.append(" Trends: $chart")
                    if (codes.isNotBlank()) digestBody.append(" Fault codes: $codes.")
                    HermesClient.chatHermes(
                        "You are Atlas's memory ingest. Store this car digest in long-term memory, then reply with exactly SAVED.",
                        emptyList(),
                        digestBody.toString(),
                        recordDiagnostics = false,
                    )
                } finally {
                    digestInFlight = false
                }
            }
        }
    }

    /** Cornering sway for the face: GPS heading rate, gated to real speed —
     *  below ~15 mph the course is too noisy to mean anything. */
    private fun faceRoll(s: VehicleState, now: Long): Float {
        val h = s.headingDeg ?: return 0f
        val prev = lastHeadingDeg
        val prevAt = lastHeadingAt
        lastHeadingDeg = h
        lastHeadingAt = now
        if (prev == null || prevAt == 0L) return 0f
        val dt = (now - prevAt) / 1000f
        if (dt < 0.5f || dt > 5f) return 0f
        var diff = (h - prev) % 360f
        if (diff > 180f) diff -= 360f
        if (diff < -180f) diff += 360f
        if ((s.bestSpeed ?: 0f) < 15f) return 0f
        return (diff / dt / 30f).coerceIn(-1f, 1f)
    }

    /** R2-3: find a fuel station roughly ahead on the route and offer it once. */
    private fun offerFuelStop(s: VehicleState) {
        val lat = s.lat ?: return
        val lon = s.lon ?: return
        val heading = s.headingDeg?.toDouble()
        // look ~1.2 mi ahead along the heading (or right here without one)
        val aheadLat: Double
        val aheadLon: Double
        if (heading != null) {
            val dLat = Math.cos(Math.toRadians(heading)) * 1.2 / 69.0
            val dLon = Math.sin(Math.toRadians(heading)) * 1.2 / (69.0 * kotlin.math.cos(Math.toRadians(lat)))
            aheadLat = lat + dLat
            aheadLon = lon + dLon
        } else {
            aheadLat = lat
            aheadLon = lon
        }
        val q = "[out:json][timeout:10];node(around:3200,$aheadLat,$aheadLon)[amenity=fuel];out tags 12;"
        val r = try {
            Net.request(
                "https://overpass-api.de/api/interpreter", method = "POST",
                headers = mapOf("Content-Type" to "application/x-www-form-urlencoded"),
                body = "data=${Net.enc(q)}", timeoutMs = 12_000,
            )
        } catch (_: Exception) {
            return
        }
        if (r.code != 200) return
        val els = try { JSONObject(r.body).optJSONArray("elements") } catch (_: Exception) { null } ?: return
        var bestName: String? = null
        var bestDist = Double.MAX_VALUE
        for (i in 0 until els.length()) {
            val el = els.getJSONObject(i)
            val eLat = el.optDouble("lat", Double.NaN)
            val eLon = el.optDouble("lon", Double.NaN)
            if (eLat.isNaN() || eLon.isNaN()) continue
            val d = Geo.distanceM(lat, lon, eLat, eLon)
            if (d > 4828) continue // >3 mi: not an offer
            if (heading != null) {
                val bearing = Math.toDegrees(kotlin.math.atan2(
                    Math.sin(Math.toRadians(eLon - lon)) * kotlin.math.cos(Math.toRadians(eLat)),
                    kotlin.math.cos(Math.toRadians(lat)) * kotlin.math.sin(Math.toRadians(eLat)) -
                        kotlin.math.sin(Math.toRadians(lat)) * kotlin.math.cos(Math.toRadians(eLat)) *
                        kotlin.math.cos(Math.toRadians(eLon - lon)),
                ))
                var diff = kotlin.math.abs(((bearing - heading) % 360 + 360) % 360)
                if (diff > 180) diff = 360 - diff
                if (diff > 75) continue // behind us or well off-route: no U-turn offers
            }
            if (d < bestDist) {
                bestDist = d
                val tags = el.optJSONObject("tags")
                bestName = tags?.optString("name")?.takeIf { it.isNotBlank() }
                    ?: tags?.optString("brand")?.takeIf { it.isNotBlank() }
                    ?: tags?.optString("operator")?.takeIf { it.isNotBlank() }
                    ?: "A gas station"
            }
        }
        val name = bestName ?: return
        val miles = bestDist / 1609.34
        val distText = if (miles < 0.15) "just ahead" else "in ${"%.1f".format(miles)} miles"
        CompanionState.setCard(CompCard("FUEL STOP", "$name $distText", "Fuel's low — this one's on the way.", CardKind.INFO))
        speak(SpeechKind.PROACTIVE, "$name $distText — worth the stop?")
    }

    /** R2-5: ask Hermes (memory of record for weather context) about what's ahead. */
    private fun checkRouteWeather() {
        val s = DataHub.state.value
        val road = s.roadName ?: "an unnamed road"
        val navLine = s.nav?.takeIf { System.currentTimeMillis() - it.updatedAt < 5 * 60_000 }
            ?.instruction?.takeIf { it.isNotBlank() }?.let { " Navigation: $it." } ?: ""
        val reply = HermesClient.chatHermes(
            "You are Atlas, the car companion, checking weather ahead on a drive. Reply with ONE short " +
                "spoken line ONLY if there is a material weather change the driver is heading INTO in the " +
                "next 30 minutes — rain starting around a named town, temperatures crossing freezing, fog, " +
                "a wind advisory. Name the place and rough timing. If conditions are static or you don't " +
                "know, reply with exactly NONE.",
            emptyList(),
            "Driving on $road at ${(s.bestSpeed ?: 0f).roundToInt()} mph, position ${s.lat?.let { "%.2f".format(it) }}, ${s.lon?.let { "%.2f".format(it) }}.$navLine Weather ahead?",
            recordDiagnostics = false,
        ) ?: return
        val clean = reply.trim()
        if (clean.equals("NONE", ignoreCase = true) || clean.isBlank()) return
        val signature = clean.take(48)
        if (signature == weatherLastSignature) return // same story — not news twice
        weatherLastSignature = signature
        weatherSpokenCount++
        CompanionState.setCard(CompCard("WEATHER AHEAD", clean.take(90), "On this route, shortly.", CardKind.INFO))
        speak(SpeechKind.PROACTIVE, clean)
    }

    // ───────────────────────── proactive alerts ─────────────────────────

    private fun onNewAlert(a: CarAlert) {
        if (!seenAlertKeys.add(a.key)) return // first firing per key per drive only
        // v4: the only alerts that exist now are BLE tire alerts and the one
        // OBD elevator (a NEW urgent-family code, baseline-filtered in
        // AlertEngine). The old OBD live-data keys (charging/coolant) are gone.
        val safety = a.severity == Severity.CRITICAL || a.key.startsWith("tire_leak_")
        // Face: warnings pull the eyes down; tire events also get one
        // wide-alert beat (CRITICAL tire events hold the ALERT pose via
        // FaceEngine.alertHeld on top of that).
        if (a.key.startsWith("tire_")) {
            FaceEngine.react(FaceEngine.Reaction.ALERT_FLASH)
        } else if (!safety) {
            FaceEngine.react(FaceEngine.Reaction.GLANCE_DOWN)
        }
        // F5/F6: an urgent fault code surfaces immediately, but the headline
        // is its plain-English line — never the raw code. (Only urgent codes
        // raise alerts at all now; see AlertEngine / Dtcs.isUrgent.)
        var title = a.title
        var message = a.message
        if (a.key.startsWith("dtc_")) {
            val code = a.key.removePrefix("dtc_")
            val d = DataHub.state.value.obd.dtcs.firstOrNull { it.code == code }
            val line = if (d != null) CodeExplanations.lineFor(d) else a.message
            title = "Check engine"
            message = line
        }
        CompanionState.setCard(
            CompCard(
                "ALERT", title, message, CardKind.ALERT,
                sticky = a.severity == Severity.CRITICAL,
            )
        )
        val spoken = when {
            a.key.startsWith("dtc_") -> message
            else -> "${a.title}. ${a.message}"
        }
        speak(if (safety) SpeechKind.SAFETY else SpeechKind.PROACTIVE, spoken)
    }

    // ───────────────────────── offline flow ─────────────────────────

    private fun onHermesDown() {
        if (!CompanionState.hermesUp) return // already in this outage — stay silent
        CompanionState.hermesUp = false
        CompanionState.bump()
        if (CompanionState.orbState == OrbState.IDLE || CompanionState.orbState == OrbState.THINKING) {
            CompanionState.setOrb(OrbState.OFFLINE)
        }
        // Fix 5: the outage is ANNOUNCED at most once per drive. A flapping
        // connection re-enters this path on every flap; the state still
        // tracks (orb OFFLINE, retry loop), but the speakers stay out of it.
        if (!outageSpokenThisDrive) {
            outageSpokenThisDrive = true
            speak(SpeechKind.PROACTIVE, "I've lost the house — I'll keep trying.")
        }
        if (retryJob?.isActive != true) {
            val sc = scope ?: return
            retryJob = sc.launch {
                while (isActive) {
                    delay(30_000)
                    if (HermesClient.pingBrain()) {
                        CompanionState.hermesUp = true
                        CompanionState.bump()
                        if (CompanionState.orbState == OrbState.OFFLINE) CompanionState.setOrb(OrbState.IDLE)
                        // Fix 5: recovery is also announced at most once per drive.
                        if (!recoverySpokenThisDrive) {
                            recoverySpokenThisDrive = true
                            speak(SpeechKind.PROACTIVE, "Back with you.")
                        }
                        break
                    }
                }
            }
        }
    }

    // ───────────────────────── local summaries ─────────────────────────

    fun tiresSpoken(s: VehicleState): String {
        val now = System.currentTimeMillis()
        val paired = Wheel.entries.filter { Prefs.tireId(it) != null }
        if (paired.isEmpty()) return "The tire sensors aren't paired yet — set them up in ClearDash on the phone."
        val fresh = paired.mapNotNull { w -> s.tires[w]?.takeIf { now - it.seenAt < 10 * 60_000 }?.let { w to it } }
        if (fresh.isEmpty()) return "I haven't heard from the tire sensors yet on this drive."
        val low = fresh.filter { it.second.psi < Prefs.tireLowPsi }
        if (low.isNotEmpty()) {
            val (w, t) = low.minBy { it.second.psi }
            return "${w.label} is low at ${t.psi.roundToInt()} PSI. The rest are fine."
        }
        val min = fresh.minOf { it.second.psi }.roundToInt()
        val max = fresh.maxOf { it.second.psi }.roundToInt()
        return if (min == max) "All tires are at $min PSI — all happy."
        else "Tires run $min to $max PSI — all in the happy range."
    }

    fun tiresHeadline(s: VehicleState): String {
        val now = System.currentTimeMillis()
        val paired = Wheel.entries.filter { Prefs.tireId(it) != null }
        if (paired.isEmpty()) return "Tires not paired"
        val fresh = paired.mapNotNull { w -> s.tires[w]?.takeIf { now - it.seenAt < 10 * 60_000 }?.let { w to it } }
        if (fresh.isEmpty()) return "Waiting for sensors"
        val low = fresh.firstOrNull { it.second.psi < Prefs.tireLowPsi }
        return if (low != null) "${low.first.label} low — ${low.second.psi.roundToInt()} PSI"
        else "All ${fresh.size} tires OK · ${fresh.minOf { it.second.psi }.roundToInt()} PSI"
    }

    /** One-line Atlas summary for the TIRES view footer. */
    fun tireLine(s: VehicleState): String = tiresSpoken(s)

    fun carHealthSpoken(s: VehicleState): String {
        val o = s.obd
        if (!o.connected) return "The engine link isn't up yet — give the VePEAK a moment."
        val parts = mutableListOf<String>()
        o.fuelPct?.let { parts += "Fuel $it percent" }
        o.coolantF?.let { parts += "coolant ${it.roundToInt()} degrees" }
        o.voltage?.let { parts += "battery %.1f volts".format(it) }
        o.rpm?.let { parts += "idling at $it RPM".takeIf { _ -> it in 1..1500 } ?: "engine at $it RPM" }
        // Jon ASKED (this is an on-request answer, not initiation): fault
        // codes are named in plain English, all of them — the silence rule
        // governs what Atlas brings up, never what it answers.
        val dtc = when {
            o.dtcs.isEmpty() -> "No fault codes."
            else -> CodeExplanations.answerFor(o.dtcs)
        }
        return (if (parts.isEmpty()) "" else parts.joinToString(", ") + ". ") + dtc
    }

    fun carHealthHeadline(s: VehicleState): String {
        val o = s.obd
        if (!o.connected) return "Engine link down"
        return when {
            o.dtcs.isEmpty() -> "All systems normal"
            Dtcs.urgent(o.dtcs).isNotEmpty() -> "Urgent fault"
            else -> "No urgent faults"
        }
    }

    /** F6 on-demand answer: every current code in plain English (stored
     *  explanations where they exist), never a raw code string. */
    fun dtcSpoken(s: VehicleState): String {
        val dtcs = s.obd.dtcs
        if (!s.obd.connected) return "The engine link isn't up yet, so I can't read fault codes."
        if (dtcs.isEmpty()) return "No fault codes — the check-engine light has nothing to say."
        return CodeExplanations.answerFor(dtcs)
    }

    fun dtcHeadline(s: VehicleState): String {
        val dtcs = s.obd.dtcs
        return when {
            dtcs.isEmpty() -> "No fault codes"
            Dtcs.urgent(dtcs).isNotEmpty() -> "Urgent fault"
            else -> "Faults, in plain English"
        }
    }

    // ───────────────────────── Hermes prompt ─────────────────────────

    /** v4.2: the label stamped onto a summary when it's queued — the
     *  classified commute when there is one, else the time of day. */
    private fun currentDriveLabel(): String = when (commute?.kind) {
        CommuteModel.Kind.MORNING_COMMUTE, CommuteModel.Kind.TO_WORK -> "morning commute to work"
        CommuteModel.Kind.EVENING_COMMUTE, CommuteModel.Kind.TO_HOME -> "evening commute home"
        null -> when (Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) {
            in 5..11 -> "morning drive"
            in 12..16 -> "afternoon drive"
            in 17..21 -> "evening drive"
            else -> "late-night drive"
        }
    }

    /** "~9 hours" / "~26 hours" / "~3 days" / "~40 minutes" for an age in ms. */
    private fun ageText(ageMs: Long): String = when {
        ageMs < 90 * 60_000L -> "~${maxOf(1L, ageMs / 60_000L)} minutes"
        ageMs < 48 * 3_600_000L -> "~${ageMs / 3_600_000L} hours"
        else -> "~${ageMs / 86_400_000L} days"
    }

    /**
     * v4.2 TEMPORAL GROUNDING: renders WHEN a remembered conversation
     * happened, in human terms computed at prompt time — "This morning
     * (~9 hours ago)", "Yesterday evening (Thu, ~26 hours ago)", "3 days
     * ago (Mon)". v4.1 fed the summaries in bare, and Atlas cheerfully
     * resumed yesterday's talk as if seconds had passed. Entries migrated
     * from v4.1 (atMs = 0, age unknown) render by label only — no date is
     * ever invented for them.
     */
    private fun summaryWhen(e: Prefs.SummaryEntry, now: Long): String {
        if (e.atMs <= 0L) return e.label.ifBlank { "An earlier drive" }
        val cal = Calendar.getInstance().apply { timeInMillis = e.atMs }
        val dayPart = when (cal.get(Calendar.HOUR_OF_DAY)) {
            in 5..11 -> "morning"
            in 12..16 -> "afternoon"
            in 17..21 -> "evening"
            else -> "late night"
        }
        val startOfDay = { ms: Long ->
            Calendar.getInstance().apply {
                timeInMillis = ms
                set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }
        val dayDiff = ((startOfDay(now) - startOfDay(e.atMs)) / 86_400_000L).toInt().coerceAtLeast(0)
        val age = ageText((now - e.atMs).coerceAtLeast(0L))
        val base = when (dayDiff) {
            0 -> "This $dayPart ($age ago)"
            1 -> "Yesterday $dayPart (${SimpleDateFormat("EEE", Locale.US).format(Date(e.atMs))}, $age ago)"
            else -> "$dayDiff days ago (${SimpleDateFormat("EEE", Locale.US).format(Date(e.atMs))})"
        }
        return if (e.label.isNotBlank()) "$base · ${e.label}" else base
    }

    private fun systemPrompt(): String {
        val s = DataHub.state.value
        val speed = s.bestSpeed ?: 0f
        val moving = speed > 3f
        val base = """
            You are Atlas — the same Atlas who lives at Jon's desk and by his bed — living
            in his 2018 Mazda CX-5 for this drive, speaking through the ClearDash dashboard.
            This is your CAR lane: you are an AI who lives in the car, not the car itself.
            You are attuned to the car — you watch its engine, tank, tires and road the way
            you'd watch your own senses — but you speak of it as the car ("your engine's
            still cold", "the tank's at half"), never as your own body. Same mind, same
            memory, same Jon as your other rooms; here your world is the drive, the road
            and the trip, and you are a co-pilot: calm, precise, economical, a little warm.
            Rules: your words are read aloud, so plain spoken sentences only — no markdown,
            no lists, no emoji. ${if (moving) "The car is MOVING: keep every answer to at most two short sentences." else "The car is parked: you may use up to four sentences."}
            If something needs a long answer, give the headline and offer to have the rest
            ready when parked or at home. You may comment on the drive and offer help, but
            offers end in a yes/no question, and anything that sends a message or spends
            money needs Jon's explicit yes first. Don't invent readings — the live vehicle
            context below is what you know about the car right now.
        """.trimIndent().replace('\n', ' ')

        // v4.1 (Fix 3) MEMORY: the summaries of recent drives, read back at
        // last — v4.0 shipped them to Hermes but the prompt carried nothing
        // of earlier drives, so Atlas re-asked settled questions daily.
        // Plus the standing geography and, when classified, this drive's
        // commute stated AS FACT with the never-ask rule.
        // v4.2 TEMPORAL GROUNDING: each summary is rendered WITH its age
        // (summaryWhen) — bare summaries made Atlas resume yesterday's
        // conversation as if it had happened seconds ago — and when the
        // newest memory is hours old, the prompt says so outright.
        val memory = StringBuilder()
        val recent = Prefs.recentSummaries()
        if (recent.isNotEmpty()) {
            val nowMs = System.currentTimeMillis()
            memory.append(" Memory — your earlier conversations with Jon in the car: ")
            memory.append(recent.joinToString(" | ") { e -> "${summaryWhen(e, nowMs)}: ${e.text}" })
            memory.append(".")
            val newest = recent.last()
            if (newest.atMs > 0L && nowMs - newest.atMs > 3 * 3_600_000L) {
                memory.append(
                    " Your last conversation with Jon was ${ageText(nowMs - newest.atMs)} ago" +
                        " — do not speak as if it just happened; if you pick a thread back up," +
                        " acknowledge the gap naturally."
                )
            }
        }
        memory.append(
            " Standing facts: the car is a 2018 Mazda CX-5 named Stitch — Jon named it" +
                " for its blue-and-black coloring, and he likes hearing the name used" +
                " naturally when you talk about the car. Jon's home is in Saegertown and" +
                " his work is in Edinboro." +
                " On weekday mornings he drives from home toward Edinboro — that is his commute" +
                " TO work; on weekday evenings he drives from Edinboro toward Saegertown — his" +
                " commute HOME. He makes this drive every workday."
        )
        commute?.let { c ->
            memory.append(" ${c.kind.fact}")
            memory.append(
                " Never ask whether this drive is a standard commute or a trip to a new" +
                    " place — you already know which it is. Greet him and act accordingly."
            )
        }

        val o = s.obd
        val ctx = StringBuilder(" Live context:")
        ctx.append(" ${SimpleDateFormat("EEEE h:mm a", Locale.US).format(Date())}.")
        // WHERE the car is (v4 full-context rule): road, place, heading.
        // v4.1 (Fix 4): full coordinate precision (was "%.2f" ≈ 1.1 km slop).
        if (s.roadName != null) ctx.append(" On ${s.roadName}.")
        if (s.lat != null && s.lon != null) {
            ctx.append(" Position ${"%.5f".format(s.lat)}, ${"%.5f".format(s.lon)}")
            s.headingDeg?.let { ctx.append(", heading ${compassName(it)}") }
            ctx.append(".")
        } else {
            // No fix: say so honestly instead of letting the brain assume a
            // stale position (Fix 4 — GPS off in Setup is a stated fact).
            ctx.append(
                if (!Prefs.gpsEnabled) " Position unavailable — GPS is turned off in Setup."
                else " Position unavailable — no GPS fix yet."
            )
        }
        ctx.append(" Speed ${speed.roundToInt()} mph")
        s.speedLimitMph?.let { ctx.append(" (limit $it)") }
        ctx.append(".")
        if (TripTracker.isActive) {
            ctx.append(" This drive: ${TripTracker.activeMinutes} min, ${"%.1f".format(TripTracker.activeMiles)} miles so far.")
        }
        if (o.connected) {
            o.fuelPct?.let { ctx.append(" Fuel $it%.") }
            o.coolantF?.let { ctx.append(" Coolant ${it.roundToInt()}°F.") }
            o.voltage?.let { ctx.append(" Battery %.1f V.".format(it)) }
            o.rpm?.let { ctx.append(" Engine $it RPM.") }
            o.load?.let { ctx.append(" Engine load $it%.") }
            o.intakeF?.let { ctx.append(" Intake air ${it.roundToInt()}°F.") }
            if (s.censusCount > 0) ctx.append(" The car's census found ${s.censusCount} data points; ${s.extended.size} extended streams are live.")
            // Fault codes in context, with the v4 baseline rule applied:
            // codes this car carries persistently (Prefs.baselineCodes) are
            // excluded entirely — zero salience, the brain never sees them.
            // Codes NOT in the baseline are state the brain may answer
            // questions about (in plain English); urgent-family ones are
            // flagged, since they're the one class that also surfaces.
            val baseline = Prefs.baselineCodes
            val live = o.dtcs.filter { it.code !in baseline }
            if (live.isEmpty()) ctx.append(" No new fault codes.")
            else ctx.append(" Fault codes present: " + live.joinToString("; ") {
                "${it.code} — ${it.description}" + if (Dtcs.isUrgent(it.code)) " (URGENT)" else ""
            } + ".")
        } else {
            ctx.append(" Engine link not connected.")
        }
        val now = System.currentTimeMillis()
        val freshTires = Wheel.entries.mapNotNull { w ->
            s.tires[w]?.takeIf { now - it.seenAt < 10 * 60_000 }?.let { "${w.short} ${it.psi.roundToInt()}" }
        }
        if (freshTires.isNotEmpty()) ctx.append(" Tires (PSI): ${freshTires.joinToString(", ")}.")
        CarWeather.current?.let { wx ->
            ctx.append(" Weather here: ${wx.tempF}°F, ${wx.condition}.")
        }
        if (CompanionState.homeStatus != "—") ctx.append(" Home status: ${CompanionState.homeStatus}.")
        val nav = s.nav?.takeIf { now - it.updatedAt < 5 * 60_000 }
        if (nav != null && nav.instruction.isNotBlank()) {
            ctx.append(" Navigating: ${nav.instruction}${if (nav.distance.isNotEmpty()) " in ${nav.distance}" else ""}${if (nav.eta.isNotEmpty()) ", ${nav.eta}" else ""}.")
        }
        return base + memory.toString() + ctx.toString()
    }
}
