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
import com.jondude1.cleardash.data.Geo
import com.jondude1.cleardash.data.MediaSource
import com.jondude1.cleardash.data.Prefs
import com.jondude1.cleardash.data.Severity
import com.jondude1.cleardash.data.VehicleState
import com.jondude1.cleardash.data.Wheel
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
 * Started by DataService, stopped with it. Owns: the startup greeting (real telemetry,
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

    /** Full start: voice + wake word + watchers. Called from DataService.onCreate. Idempotent. */
    fun start(context: Context) {
        if (started) return
        started = true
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
        CompanionState.lastWakeAt = Prefs.lastWakeAt
        CompanionState.lastWakeKeyword = ""
        CompanionState.homeStatus = "—"
        conversationFromWake = false
        heardUtterance = false
        TripTracker.reset()
        TripTracker.onTripEnd = { headline, sub, summary -> onTripDebrief(headline, sub, summary) }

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
        // Low-fuel line: once per drive at the ≤15% crossing (re-arms after a refuel).
        sc.launch {
            while (isActive) {
                // Media etiquette: deliver a held proactive line if the audio has
                // paused inside its 60 s window; drop it silently after that.
                pendingSpeech?.let { p ->
                    when {
                        System.currentTimeMillis() > p.deadlineMs -> pendingSpeech = null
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

    private fun listen(followUp: Boolean) {
        Voice.startListening(
            onPartial = { partial ->
                CompanionState.lastUserLine = partial
                CompanionState.bump()
            },
            onFinal = { text -> handleUtterance(text) },
            onError = {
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
            t.contains("code") || t.contains("check engine") || t.contains("fault") -> {
                val dtc = dtcSpoken(s)
                val spoken = if (t.contains("tire") || t.contains("tyre")) "${tiresSpoken(s)} $dtc" else dtc
                localReply(
                    spoken,
                    CompCard("FAULT CODES", dtcHeadline(s), dtc, CardKind.INFO),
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
            else -> askHermes(text)
        }
    }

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
        s.obd.dtcs.firstOrNull()?.let { d ->
            parts += "One thing: ${d.description.replaceFirstChar { ch -> ch.lowercase() }}."
        }
        val nav = s.nav?.takeIf { now - it.updatedAt < 5 * 60_000 }
        if (nav != null && nav.instruction.isNotBlank()) parts += "Next: ${nav.instruction}."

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
        if (now - lastChatterAt < 240_000L) return // ~4-minute cap between attempts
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
            he's passing, the geography, the local history — in at most two short sentences, conversational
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
            val reply = HermesClient.chat(
                "You are Atlas, answering for a car dashboard orbit label. Reply with ONLY a home status of at most three words, in caps — for example ALL LOCKED, JENNA HOME, LIGHTS ON, DOOR OPEN. No punctuation, no explanation. If you do not know the home status, reply with exactly —",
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

    /** TripTracker finished a real trip: card + one spoken line (PROACTIVE rules). */
    private fun onTripDebrief(headline: String, sub: String, summary: String) {
        Prefs.lastTripSummary = summary
        Prefs.lastTripAt = System.currentTimeMillis()
        CompanionState.setCard(CompCard("TRIP", headline, sub, CardKind.INFO))
        val spoken = "That's the trip: $headline." + if (sub.isNotEmpty()) " $sub." else ""
        // PROACTIVE: Quiet reduces this to the card alone; the media gate holds
        // or drops the line — the card already conveyed it either way.
        speak(SpeechKind.PROACTIVE, spoken)
    }

    // ───────────────────────── proactive alerts ─────────────────────────

    private fun onNewAlert(a: CarAlert) {
        if (!seenAlertKeys.add(a.key)) return // first firing per key per drive only
        val safety = a.severity == Severity.CRITICAL ||
            a.key == "charging" || a.key == "coolant" || a.key.startsWith("tire_leak_")
        CompanionState.setCard(
            CompCard(
                "ALERT", a.title, a.message, CardKind.ALERT,
                sticky = a.severity == Severity.CRITICAL,
            )
        )
        val spoken = when {
            a.key.startsWith("dtc_") -> "New fault code: ${a.message}"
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
                    if (HermesClient.ping()) {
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
        val dtc = if (o.dtcs.isEmpty()) "No fault codes." else "${o.dtcs.size} fault code${if (o.dtcs.size > 1) "s" else ""} stored."
        return (if (parts.isEmpty()) "" else parts.joinToString(", ") + ". ") + dtc
    }

    fun carHealthHeadline(s: VehicleState): String {
        val o = s.obd
        if (!o.connected) return "Engine link down"
        return if (o.dtcs.isEmpty()) "All systems normal" else "${o.dtcs.size} fault code${if (o.dtcs.size > 1) "s" else ""}"
    }

    fun dtcSpoken(s: VehicleState): String {
        val dtcs = s.obd.dtcs
        if (!s.obd.connected) return "The engine link isn't up yet, so I can't read fault codes."
        if (dtcs.isEmpty()) return "No fault codes — the check-engine light has nothing to say."
        val first = dtcs.first()
        val base = "${first.code}: ${first.description}."
        return if (dtcs.size > 1) "$base Plus ${dtcs.size - 1} more — they're on the Gauges view in Setup on the phone."
        else base
    }

    fun dtcHeadline(s: VehicleState): String {
        val dtcs = s.obd.dtcs
        return if (dtcs.isEmpty()) "No fault codes" else dtcs.joinToString(" · ") { it.code }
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
            if (o.dtcs.isEmpty()) ctx.append(" No fault codes.")
            else ctx.append(" Fault codes: " + o.dtcs.joinToString("; ") { "${it.code} — ${it.description}" } + ".")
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
