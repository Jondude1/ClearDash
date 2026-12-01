package com.jondude1.cleardash.companion

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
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

    /** A composed ETA draft on the card, awaiting Jon's acknowledgment.
     *  Compose-and-show only — Atlas cannot send texts (no Hermes send channel). */
    private data class PendingEta(val name: String, val text: String, val at: Long)
    @Volatile private var pendingEta: PendingEta? = null

    /** True while the last spoken reply ended on a question awaiting an answer. */
    @Volatile private var questionExpectant = false

    /** Late-night manners window (R2-8): 22:00–05:00 local. */
    fun lateNight(): Boolean {
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return h >= 22 || h < 5
    }

    // Media etiquette (Jon, 2026-11-29): unprompted speech never talks over Jon's
    // audio. A gated line is held here for up to 60 s and delivered if the media
    // pauses; otherwise it's dropped — the card already conveyed it.
    private data class PendingSpeech(val text: String, val deadlineMs: Long)
    @Volatile private var pendingSpeech: PendingSpeech? = null

    private fun mediaPlaying(): Boolean = DataHub.state.value.media?.playing == true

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

        val sc = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = sc
        // Greeting: first OBD connect of the run, once the telemetry has had a
        // moment to settle, and only if the last greeting was over an hour ago.
        sc.launch {
            var wasConnected = false
            while (isActive) {
                val connected = DataHub.state.value.obd.connected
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
                TripTracker.onTick(DataHub.state.value)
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
        // Low-fuel line: once per drive at the ≤15% crossing (re-arms after a refuel).
        sc.launch {
            while (isActive) {
                // Media etiquette: deliver a held proactive line if the audio has
                // paused inside its 60 s window; drop it silently after that.
                pendingSpeech?.let { p ->
                    when {
                        System.currentTimeMillis() > p.deadlineMs -> pendingSpeech = null
                        lateNight() -> pendingSpeech = null // R2-8: cards only at night
                        !mediaPlaying() && !conversationActive && !CompanionState.quietDrive -> {
                            pendingSpeech = null
                            speakNow(SpeechKind.PROACTIVE, p.text)
                        }
                    }
                }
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
        replyJob?.cancel()
        replyJob = null
        TripTracker.onTripEnd = null
        WakeSpotter.stop()
        retryJob?.cancel()
        retryJob = null
        scope?.cancel()
        scope = null
        Voice.destroy()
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
        CompanionState.lastUserLine = ""
        CompanionState.bump()
        CompanionState.setOrb(OrbState.LISTENING)
        listen(followUp = false)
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
        if (CompanionState.orbState == OrbState.LISTENING || CompanionState.orbState == OrbState.THINKING) {
            CompanionState.setOrb(if (CompanionState.hermesUp) OrbState.IDLE else OrbState.OFFLINE)
        }
    }

    // ───────────────────────── utterance routing ─────────────────────────

    private fun handleUtterance(raw: String) {
        val text = raw.trim()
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
            t.contains("code") || t.contains("check engine") || t.contains("fault") ||
                t.contains("what's wrong") || t.contains("whats wrong") ||
                t.contains("what is wrong") || t.contains("anything wrong") -> {
                // F6: on demand, codes are answered anytime — from the stored
                // plain-English explanations, never as raw code strings.
                val dtc = dtcSpoken(s)
                val spoken = if (t.contains("tire") || t.contains("tyre")) "${tiresSpoken(s)} $dtc" else dtc
                localReply(
                    spoken,
                    CompCard("FAULTS", dtcHeadline(s), dtc, CardKind.INFO),
                )
            }
            t.contains("tire") || t.contains("tyre") -> {
                localReply(
                    tiresSpoken(s),
                    CompCard("TIRES", tiresHeadline(s), tiresSpoken(s), CardKind.INFO),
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
            val reply = HermesClient.chatHermes(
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
            val streamed = HermesClient.chatStream(systemPrompt(), history.toList(), userText) { sentence ->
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
            if (!CompanionState.hermesUp) {
                CompanionState.hermesUp = true
                retryJob?.cancel()
                CompanionState.bump()
            }
            history.addLast(HermesClient.Turn(userText, reply))
            while (history.size > 6) history.removeFirst()
            // A reply that ends on a question holds the EXPECTANT face (spec H).
            questionExpectant = reply.trimEnd().trimEnd('.', ' ').endsWith("?")
            CompanionState.lastAtlasLine = reply
            CompanionState.bump()
            // card: headline = first sentence, sub = the rest
            val cut = reply.indexOf(". ").let { if (it in 1..120) it + 1 else minOf(reply.length, 90) }
            val headline = reply.substring(0, cut).trim()
            val sub = reply.substring(cut).trim().take(90)
            CompanionState.setCard(CompCard("ATLAS", headline, sub, CardKind.INFO))
            if (spokenText.isBlank()) {
                // The fallback chat path produced the reply — nothing spoken yet.
                speak(SpeechKind.EXCHANGE, reply, followUp = true)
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
     * The one speech gate. Rules (Jon, 2026-11-29):
     *  - SAFETY always speaks immediately, even over audio.
     *  - EXCHANGE (anything in an exchange Jon initiated — wake word, knob press, a
     *    question he asked) always speaks; the media gate never applies to it.
     *  - PROACTIVE (greeting, chatter, offers, offline updates, ordinary alerts) is
     *    silenced by Quiet, and while media is PLAYING it does not talk over the
     *    audio: with [holdIfBlocked] the line is parked for up to 60 s and delivered
     *    if the media pauses, else dropped (the card already showed it); without it,
     *    the line is dropped outright.
     */
    private fun speak(kind: SpeechKind, text: String, followUp: Boolean = false, holdIfBlocked: Boolean = true) {
        if (kind == SpeechKind.PROACTIVE) {
            // Late-night manners (R2-8): non-essential proactive speech is
            // cards-only between 22:00 and 05:00.
            if (lateNight()) return
            if (CompanionState.quietDrive) return
            if (mediaPlaying()) {
                if (holdIfBlocked) {
                    pendingSpeech = PendingSpeech(text, System.currentTimeMillis() + 60_000)
                    Log.i(TAG, "Media playing — holding proactive line for up to 60 s")
                } else {
                    Log.i(TAG, "Media playing — dropping proactive line (card only)")
                }
                return
            }
        }
        speakNow(kind, text, followUp)
    }

    private fun speakNow(kind: SpeechKind, text: String, followUp: Boolean = false) {
        val id = "utt-${utteranceSeq.incrementAndGet()}"
        currentUtterance = id
        currentUtteranceFollowUp = followUp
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
            if (currentUtterance == id) currentUtterance = null
            waiter.complete(Unit)
            return
        }
        if (currentUtterance != id) return
        currentUtterance = null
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
        s.obd.fuelPct?.let { parts += "Fuel's at $it%." }
        tireGreetingLine(s)?.let { parts += it }
        s.obd.coolantF?.let { if (it < 100f) parts += "Coolant's still warming up." }
        // NO raw fault-code line here (F5/F6): codes present at drive start
        // are communicated only as their one-time plain-English explanation,
        // delivered in the extras below — or not at all, if already told.
        val nav = s.nav?.takeIf { now - it.updatedAt < 5 * 60_000 }
        if (nav != null && nav.instruction.isNotBlank()) parts += "Next: ${nav.instruction}."

        // v3.2 greeting slots — at most two extras, in priority order: a new
        // pending code (F-3), maintenance (R2-4), battery prophecy (R3-2),
        // one medical-chart trend (F-4). Late night: the greeting stays
        // minimal — daypart and fuel only (R2-8).
        if (lateNight()) {
            val minimal = mutableListOf(parts.first())
            s.obd.fuelPct?.let { minimal += "Fuel's at $it%." }
            parts.clear()
            parts.addAll(minimal)
        } else {
            val extras = mutableListOf<String>()
            // F6 first: one-time plain-English explanations for codes present
            // at drive start (urgent first, max 2 — they head the extras, so
            // the take(2) below always includes them; mark those told).
            val toTell = CodeExplanations.untold(s.obd.dtcs).take(2)
            toTell.forEach { extras += CodeExplanations.lineFor(it) }
            val knownCodes = s.obd.dtcs.map { it.code }.toSet()
            FullSight.drainPendingNotes()
                .firstOrNull { note -> knownCodes.none { note.contains(it) } }
                ?.let { extras += it }
            Maintenance.evaluate()?.let { extras += it }
            if (extras.size < 2) BatteryHealth.evaluate()?.let { extras += it }
            if (extras.size < 2) MedChart.evaluate()?.let { extras += it }
            parts.addAll(extras.take(2))
            toTell.forEach { CodeExplanations.markTold(it.code) }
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
        speak(SpeechKind.PROACTIVE, text, holdIfBlocked = false)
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
     * Occasionally, while cruising, Atlas says one interesting thing about where Jon
     * is — a fact about this road, this town, a landmark, the local history. Keyed to
     * the car's GPS fix ONLY (lat/lon/heading/speed from LocationSource; the OSM road
     * name and nav street are supporting context when present — never IP or network
     * location). Gates: speed > 10 mph, orb IDLE, no conversation, no active alerts,
     * not Quiet, Hermes up. Cadence: at most one attempt per ~4 minutes, and only on
     * a context change — a new road, ~2.5 miles traveled since the last fact, or the
     * first fact of the drive. Hermes may answer PASS, which means silence.
     */
    private fun maybeChatter() {
        if (chatterInFlight || conversationActive) return
        if (CompanionState.quietDrive || !CompanionState.hermesUp) return
        if (CompanionState.orbState != OrbState.IDLE) return
        val s = DataHub.state.value
        if (s.activeAlerts.isNotEmpty()) return
        val card = CompanionState.currentCard
        if (card != null && (card.sticky || card.kind == CardKind.ALERT)) return
        val speed = s.bestSpeed ?: 0f
        if (speed <= 10f) return
        // Media etiquette: chatter is the most skippable speech there is — while
        // audio is playing, skip this cycle entirely (no Hermes call, no card, no
        // queue of facts building up).
        if (s.media?.playing == true) return
        // GPS only: no fix, no chatter — skip rather than invent a location.
        val lat = s.lat
        val lon = s.lon
        if (!s.gpsOk || lat == null || lon == null) return

        val now = System.currentTimeMillis()
        // Never talk over an upcoming maneuver: a nav next-turn within 0.3 mi
        // silences chatter for this cycle (the turn prompt owns the floor).
        val navSoon = s.nav?.takeIf { now - it.updatedAt < 5 * 60_000 }
        if (navSoon != null) {
            val miles = navDistanceMiles(navSoon.distance)
            if (miles != null && miles < 0.3) return
        }
        // Cadence: ~4 min normally; doubled late at night (R2-8); ~2.5 min in
        // road-trip mode (R3-3).
        val chatterIntervalMs = when {
            CompanionState.roadTripMode -> 150_000L
            lateNight() -> 480_000L
            else -> 240_000L
        }
        if (now - lastChatterAt < chatterIntervalMs) return
        val road = s.roadName
        val roadChanged = road != null && road != lastChatterRoad
        val moved = if (lastChatterLat != null && lastChatterLon != null) {
            Geo.distanceM(lat, lon, lastChatterLat!!, lastChatterLon!!)
        } else Double.MAX_VALUE
        if (lastChatterAt != 0L && !roadChanged && moved < 4_023) return // no new context yet

        // Stamp the attempt now: the cadence holds even if Hermes passes or fails.
        lastChatterAt = now
        lastChatterLat = lat
        lastChatterLon = lon
        lastChatterRoad = road
        chatterInFlight = true

        val heading = s.headingDeg?.let { deg ->
            "heading ${compassName(deg)} (${deg.roundToInt()}°)"
        } ?: "heading unknown"
        val navStreet = s.nav?.takeIf { now - it.updatedAt < 5 * 60_000 }?.instruction?.takeIf { it.isNotBlank() }
        val used = if (usedChatterSubjects.isEmpty()) "nothing yet"
            else usedChatterSubjects.joinToString("; ")
        val prompt = """
            Idle moment on the drive — this is your co-pilot chatter, not an answer to a question.
            Jon's position comes from the car's own GPS: latitude ${"%.2f".format(lat)}, longitude ${"%.2f".format(lon)},
            $heading, speed ${speed.roundToInt()} mph, ${SimpleDateFormat("h:mm a", Locale.US).format(Date())}.
            ${if (road != null) "The road he's on is $road." else "The road name is unknown — key the fact to the coordinates: the town, township or area he's passing through."}
            ${if (navStreet != null) "Navigation says: $navStreet." else ""}
            Give ONE interesting fact tied to this exact position — this road, this town or area, a landmark
            he's passing, the geography, the local history — ${
                when {
                    CompanionState.roadTripMode -> "in up to three sentences with a little more color; there's a passenger along for the ride"
                    lateNight() -> "in ONE short sentence; it's late and he's tired"
                    else -> "in at most two short sentences"
                }
            }, conversational
            co-pilot tone, plain spoken words, no markdown. Already mentioned this drive: $used — pick
            something different. If you don't know anything specific and true about this exact place, reply
            with exactly PASS and nothing else. Never invent a fact.
        """.trimIndent().replace('\n', ' ')

        val sc = scope ?: run { chatterInFlight = false; return }
        sc.launch(Dispatchers.IO) {
            try {
                val reply = HermesClient.chat(systemPrompt(), emptyList(), prompt)
                if (reply == null) return@launch // unreachable: stay silent, cadence already stamped
                if (reply.trim().trimEnd('.').equals("PASS", ignoreCase = true)) return@launch
                // An alert or a conversation outranks chatter: if the moment has
                // passed while Hermes was thinking, drop the fact entirely.
                if (conversationActive || CompanionState.quietDrive) return@launch
                if (CompanionState.orbState != OrbState.IDLE) return@launch
                if (DataHub.state.value.activeAlerts.isNotEmpty()) return@launch
                if (DataHub.state.value.media?.playing == true) return@launch // audio started meanwhile

                val subject = road ?: "${"%.2f".format(lat)}, ${"%.2f".format(lon)}"
                usedChatterSubjects += subject
                usedChatterSubjects += reply.take(48)
                TripTracker.noteFact()
                CompanionState.lastAtlasLine = reply
                CompanionState.bump()
                val cut = reply.indexOf(". ").let { if (it in 1..120) it + 1 else minOf(reply.length, 90) }
                CompanionState.setCard(
                    CompCard(
                        (road ?: "AROUND YOU").uppercase(),
                        reply.substring(0, cut).trim(),
                        reply.substring(cut).trim().take(90),
                        CardKind.INFO,
                    )
                )
                speak(SpeechKind.PROACTIVE, reply, holdIfBlocked = false)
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
        val roadTrip = CompanionState.roadTripMode
        CompanionState.roadTripMode = false // arrival / service stop ends road-trip mode
        TripTracker.lastTripMpg?.let { MedChart.recordTripMpg(it) } // F-4 fuel-economy sample
        // F6: codes seen this trip that were never explained get their ONE
        // plain-English explanation here, parked at the end of the drive —
        // spoken and on the card, no raw code strings, never repeated. Codes
        // a whole trip didn't see have fully cleared: forget them, so a
        // return on a later drive earns one fresh explanation.
        val seenDtcs = TripTracker.codesSeenThisTrip()
        val toTell = CodeExplanations.untold(seenDtcs).take(2)
        val codeLines = toTell.map { CodeExplanations.lineFor(it) }
        toTell.forEach { CodeExplanations.markTold(it.code) }
        CodeExplanations.forgetUnseen(seenDtcs.map { it.code }.toSet())
        val spokenBase = "That's the trip: $headline." + if (sub.isNotEmpty()) " $sub." else ""
        var spoken = if (roadTrip && highlights.isNotEmpty()) {
            spokenBase + " " + highlights.joinToString(". ") + "."
        } else spokenBase
        if (codeLines.isNotEmpty()) spoken += " " + codeLines.joinToString(" ")
        Prefs.lastTripSummary = spoken
        Prefs.lastTripAt = System.currentTimeMillis()
        var cardSub = if (roadTrip && highlights.isNotEmpty()) highlights.joinToString(" · ") else sub
        if (codeLines.isNotEmpty()) {
            cardSub = listOf(cardSub, codeLines.joinToString(" ")).filter { it.isNotBlank() }.joinToString(" · ")
        }
        CompanionState.setCard(CompCard("TRIP", headline, cardSub, CardKind.INFO))
        // PROACTIVE: Quiet reduces this to the card alone; the media gate holds
        // or drops the line — the card already conveyed it either way.
        speak(SpeechKind.PROACTIVE, spoken)
        FaceEngine.react(FaceEngine.Reaction.CONTENT)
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
        FaceEngine.expectantHeld = pendingEta != null || questionExpectant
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

        // Rough-road memory consumes jolts; a fresh jolt also startles the face.
        RoadMemory.onTick(s)
        if (s.lastJoltAt != 0L && s.lastJoltAt != lastJoltSeen) {
            lastJoltSeen = s.lastJoltAt
            if (speed > 10f) FaceEngine.react(FaceEngine.Reaction.STARTLE)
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

        // Nav turn: the eyes commit to the direction before the callout.
        val nav = s.nav?.takeIf { now - it.updatedAt < 5 * 60_000 }
        if (nav != null && nav.instruction.isNotBlank()) {
            val miles = navDistanceMiles(nav.distance)
            val dir = when {
                nav.instruction.contains("left", ignoreCase = true) -> FaceEngine.Reaction.TURN_LEFT
                nav.instruction.contains("right", ignoreCase = true) -> FaceEngine.Reaction.TURN_RIGHT
                else -> null
            }
            val key = nav.instruction + "|" + s.roadName
            if (dir != null && miles != null && miles in 0.03..0.3 && key != lastTurnGazeKey) {
                lastTurnGazeKey = key
                FaceEngine.react(dir)
            }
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
        val weatherDue = if (weatherLastCheckAt == 0L) {
            TripTracker.activeMinutes >= 15 || (nav != null && TripTracker.activeMinutes >= 3)
        } else {
            now - weatherLastCheckAt > 20 * 60_000L
        }
        if ((TripTracker.activeMinutes >= 15 || nav != null) && CompanionState.hermesUp &&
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
        val safety = a.severity == Severity.CRITICAL ||
            a.key == "charging" || a.key == "coolant" || a.key.startsWith("tire_leak_")
        // Face (spec H): warnings pull the eyes down toward the relevant pill;
        // safety alerts hold the ALERT pose via FaceEngine.alertHeld.
        if (!safety) FaceEngine.react(FaceEngine.Reaction.GLANCE_DOWN)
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
        speak(SpeechKind.PROACTIVE, "I've lost the house — I'll keep trying.")
        if (retryJob?.isActive != true) {
            val sc = scope ?: return
            retryJob = sc.launch {
                while (isActive) {
                    delay(30_000)
                    if (HermesClient.pingBrain()) {
                        CompanionState.hermesUp = true
                        CompanionState.bump()
                        if (CompanionState.orbState == OrbState.OFFLINE) CompanionState.setOrb(OrbState.IDLE)
                        speak(SpeechKind.PROACTIVE, "Back with you.")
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
        // F5: health summaries name only URGENT faults (in plain English);
        // stored non-urgent codes stay silent here too.
        val urgent = Dtcs.urgent(o.dtcs)
        val dtc = when {
            o.dtcs.isEmpty() -> "No fault codes."
            urgent.isNotEmpty() -> "Urgent fault: ${CodeExplanations.lineFor(urgent.first())}"
            else -> "No urgent fault codes."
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

    private fun systemPrompt(): String {
        val s = DataHub.state.value
        val speed = s.bestSpeed ?: 0f
        val moving = speed > 3f
        val base = """
            You are Atlas, the CAR companion in Jon's 2018 Mazda CX-5, speaking through the
            ClearDash dashboard. You are not the home or VR Atlas wearing a car skin: your
            world is this car, this drive, the road and the trip. You share memory and
            character with the other Atlas surfaces — same Jon, same household — but here
            you are a co-pilot: calm, precise, economical, a little warm.
            Rules: your words are read aloud, so plain spoken sentences only — no markdown,
            no lists, no emoji. ${if (moving) "The car is MOVING: keep every answer to at most two short sentences." else "The car is parked: you may use up to four sentences."}
            If something needs a long answer, give the headline and offer to have the rest
            ready when parked or at home. You may comment on the drive and offer help, but
            offers end in a yes/no question, and anything that sends a message or spends
            money needs Jon's explicit yes first. Don't invent readings — the live vehicle
            context below is what you know about the car right now.
        """.trimIndent().replace('\n', ' ')

        val o = s.obd
        val ctx = StringBuilder(" Live context:")
        ctx.append(" ${SimpleDateFormat("EEEE h:mm a", Locale.US).format(Date())}.")
        ctx.append(" Speed ${speed.roundToInt()} mph")
        s.speedLimitMph?.let { ctx.append(" (limit $it)") }
        ctx.append(".")
        if (o.connected) {
            o.fuelPct?.let { ctx.append(" Fuel $it%.") }
            o.coolantF?.let { ctx.append(" Coolant ${it.roundToInt()}°F.") }
            o.voltage?.let { ctx.append(" Battery %.1f V.".format(it)) }
            o.rpm?.let { ctx.append(" Engine $it RPM.") }
            // F5: the brain hears about URGENT faults only — stored non-urgent
            // codes are silent, and a brain that never sees them can never
            // speak them. (The full list still goes to Hermes in the digest,
            // and the on-demand code intent answers locally in plain English.)
            val urgentDtcs = Dtcs.urgent(o.dtcs)
            if (urgentDtcs.isEmpty()) ctx.append(" No urgent fault codes.")
            else ctx.append(" Urgent fault codes: " + urgentDtcs.joinToString("; ") { "${it.code} — ${it.description}" } + ".")
        } else {
            ctx.append(" Engine link not connected.")
        }
        val now = System.currentTimeMillis()
        val freshTires = Wheel.entries.mapNotNull { w ->
            s.tires[w]?.takeIf { now - it.seenAt < 10 * 60_000 }?.let { "${w.short} ${it.psi.roundToInt()}" }
        }
        if (freshTires.isNotEmpty()) ctx.append(" Tires (PSI): ${freshTires.joinToString(", ")}.")
        val nav = s.nav?.takeIf { now - it.updatedAt < 5 * 60_000 }
        if (nav != null && nav.instruction.isNotBlank()) {
            ctx.append(" Navigating: ${nav.instruction}${if (nav.distance.isNotEmpty()) " in ${nav.distance}" else ""}${if (nav.eta.isNotEmpty()) ", ${nav.eta}" else ""}.")
        }
        return base + ctx.toString()
    }
}
