package com.jondude1.cleardash.companion

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.jondude1.cleardash.data.Prefs
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Atlas' ears and mouth in the car.
 *
 * EARS — two recognizers behind one contract (partials stream into
 * CompanionState.lastUserLine; a final delivers the utterance; any error ends the
 * pass quietly):
 *  • LocalAsr, the on-device sherpa recognizer (v3.1) — the DEFAULT ear since
 *    v4.1 (Fix 1). It's the path with full MicArbiter discipline and it works
 *    offline. (v4.0 preferred the platform recognizer whenever Hermes was up,
 *    with NO settle wait — while the snap detector still held its AudioRecord
 *    open, so the platform recognizer initialized against a busy mic and
 *    captured silence at every wake for days. Its empty results also bypassed
 *    the error counter, so the broken path never flipped.)
 *  • the platform SpeechRecognizer (Google's, usually online) — fallback only,
 *    after 2 consecutive local failures, and it now goes through the same
 *    settle discipline (snap release awaited + spotter settle) before opening.
 * Empty results count as failures on WHICHEVER path produced them.
 *
 * MOUTH — two engines:
 *  • Kokoro via Atlas Desk (Prefs.ttsUrl): POST {"input"} → MP3, played with a
 *    MediaPlayer. A failed fetch latches Kokoro down so lines don't stall one
 *    by one — but since v3.2.2 (F4) the latch is NOT for the whole drive: a
 *    watchdog probes Kokoro with a real tiny synthesis at companion start and
 *    re-probes every ~2 minutes while latched, un-latching on success. (The
 *    old latch-forever logic plus a tight 1.5 s connect timeout meant one bad
 *    tailnet moment at drive start silently muted the home voice for the
 *    entire day, with zero requests ever reaching the Nexus logs.)
 *  • the local Android TTS — fallback for any line, and the immediate engine for
 *    SAFETY lines until Kokoro has proven itself this drive (safety never waits
 *    on a network).
 *
 * VOLUME RULE (Jon, 2026-11-29, binding): the companion NEVER changes any volume
 * level — no setStreamVolume, no KEY_PARAM_VOLUME, no boost-and-restore. Speech is
 * pinned to the MEDIA audio channel (TTS audio attributes USAGE_MEDIA, MediaPlayer
 * the same) and plays at whatever volume the car/phone is already set to. The last
 * generation's Callouts routed TTS to USAGE_ASSISTANCE_NAVIGATION_GUIDANCE — the
 * navigation channel, which lives at its own, much louder level on the CX-5 — and
 * that is why Jon heard speech "way up all the time". Never route speech there.
 */
object Voice {
    private const val TAG = "Voice"
    private val main = Handler(Looper.getMainLooper())

    private var appCtx: Context? = null

    // ── local TTS ──
    private var tts: TextToSpeech? = null
    @Volatile var ttsReady = false
        private set
    private var pending: Pair<String, String>? = null // text, utteranceId

    // ── Kokoro ──
    private val fetchExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cleardash-kokoro").apply { isDaemon = true }
    }
    @Volatile private var kokoroDown = false
    @Volatile private var kokoroProvenUp = false
    /** Last Kokoro failure reason ("HTTP 500", exception text) for diagnostics. */
    @Volatile private var lastKokoroError: String = ""
    private var kokoroWatchdog: java.util.concurrent.ScheduledExecutorService? = null
    private var player: MediaPlayer? = null
    @Volatile private var kokoroUtterance: String? = null
    @Volatile private var fetchToken = 0
    private val prefetched = HashMap<String, File>()

    // ── recognizers ──
    private var recognizer: SpeechRecognizer? = null
    @Volatile private var listening = false
    @Volatile private var platformErrors = 0
    /** v4.1 (Fix 1): consecutive failures on the LOCAL path — 2 in a row is
     *  what earns the platform recognizer a turn. Reset by any local success. */
    @Volatile private var localErrors = 0
    /** Mic-settle prep for the platform path (blocking waits stay off main). */
    private val listenExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cleardash-listen-prep").apply { isDaemon = true }
    }

    /** Fired on the main thread when an utterance finishes (or errors). */
    var onUtteranceDone: ((String) -> Unit)? = null
    /** Fired once when local TTS becomes usable. */
    var onTtsReady: (() -> Unit)? = null

    fun init(context: Context) {
        appCtx = context.applicationContext
        LocalAsr.init(context)
        if (tts != null) return
        tts = TextToSpeech(appCtx) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
                // Pin speech to the media channel at the car's current volume —
                // see the VOLUME RULE above. Never a volume/stream override param.
                try {
                    tts?.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "setAudioAttributes failed: ${e.message}")
                }
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { id?.let { onUtteranceDone?.invoke(it) } }
                    @Deprecated("legacy") override fun onError(id: String?) { id?.let { onUtteranceDone?.invoke(it) } }
                    override fun onError(id: String?, code: Int) { id?.let { onUtteranceDone?.invoke(it) } }
                })
                ttsReady = true
                pending?.let { (text, id) -> speakLocalNow(text, id) }
                pending = null
                onTtsReady?.invoke()
            } else {
                Log.w(TAG, "TTS init failed: $status")
            }
        }
    }

    // ───────────────────────── speech out ─────────────────────────

    /**
     * Speaks [text] and fires onUtteranceDone([utteranceId]) exactly once when the
     * line ends (or fails). Engine choice per the class doc; [safety] lines go
     * local unless Kokoro has already proven up this drive.
     */
    fun speak(text: String, utteranceId: String, safety: Boolean = false) {
        val kokoroEligible = Prefs.ttsUrl.isNotBlank() && !kokoroDown && (!safety || kokoroProvenUp)
        if (kokoroEligible) {
            speakKokoro(text, utteranceId)
        } else {
            speakLocal(text, utteranceId)
        }
    }

    private fun speakLocal(text: String, utteranceId: String) {
        CompanionState.voiceEngine = "Local TTS"
        CompanionState.bump()
        if (!ttsReady) {
            pending = text to utteranceId
            return
        }
        speakLocalNow(text, utteranceId)
    }

    private fun speakLocalNow(text: String, utteranceId: String) {
        // null params, always: no KEY_PARAM_VOLUME, no KEY_PARAM_STREAM — the
        // system plays it on the media channel at the current volume.
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    /** Fetches a line's MP3 ahead of time (streaming replies fetch chunk N+1 while N plays). */
    fun prefetch(text: String, utteranceId: String) {
        if (Prefs.ttsUrl.isBlank() || kokoroDown) return
        val token = fetchToken
        fetchExec.execute {
            val f = fetchKokoro(text, utteranceId, readTimeoutMs = 8_000) ?: return@execute
            synchronized(prefetched) {
                if (token == fetchToken) prefetched[utteranceId] = f else f.delete()
            }
        }
    }

    private fun speakKokoro(text: String, utteranceId: String) {
        val cached = synchronized(prefetched) { prefetched.remove(utteranceId) }
        if (cached != null) {
            playKokoro(cached, utteranceId, text)
            return
        }
        val token = ++fetchToken
        fetchExec.execute {
            val f = fetchKokoro(text, utteranceId, readTimeoutMs = 4_000)
            main.post {
                if (token != fetchToken) {
                    // Stopped/barge-in while fetching: discard the audio but still
                    // close the utterance so no waiter hangs (stale ids are ignored).
                    f?.delete()
                    onUtteranceDone?.invoke(utteranceId)
                    return@post
                }
                if (f == null) {
                    // Kokoro failure: latch down so lines don't stall one by one,
                    // and local voice takes this line. The F4 watchdog keeps
                    // re-probing and un-latches when Kokoro answers again.
                    kokoroDown = true
                    Log.w(TAG, "Kokoro unreachable — local TTS until a probe succeeds")
                    speakLocal(text, utteranceId)
                } else {
                    playKokoro(f, utteranceId, text)
                }
            }
        }
    }

    /** Blocking fetch; returns the MP3 file or null on any failure. Every
     *  outcome is recorded into CompanionState.kokoroStatus (F4 diagnostics). */
    private fun fetchKokoro(
        text: String,
        utteranceId: String,
        readTimeoutMs: Int,
        connectTimeoutMs: Int = 3_000,
    ): File? {
        val ctx = appCtx ?: return null
        return try {
            val conn = URL(Prefs.ttsUrl).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            val body = org.json.JSONObject().put("input", text).toString()
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "Kokoro replied ${conn.responseCode}")
                noteKokoroResult("HTTP ${conn.responseCode}")
                return null
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            if (bytes.size < 100) {
                noteKokoroResult("empty audio")
                return null
            }
            val dir = File(ctx.cacheDir, "kokoro").apply { mkdirs() }
            noteKokoroResult("")
            File(dir, "$utteranceId.mp3").apply { writeBytes(bytes) }
        } catch (e: Exception) {
            Log.w(TAG, "Kokoro fetch failed: ${e.message}")
            noteKokoroResult(e.message ?: e.javaClass.simpleName)
            null
        }
    }

    private fun noteKokoroResult(error: String) {
        lastKokoroError = error
        CompanionState.kokoroStatus = if (error.isEmpty()) "reachable" else error.take(60)
        CompanionState.bump()
    }

    /**
     * F4 watchdog: probe Kokoro with a REAL lightweight synthesis (tiny input)
     * as soon as the companion starts, then re-probe every ~2 minutes while
     * latched to local, un-latching on success. Idempotent; safe to call on
     * every Companion.start.
     */
    fun beginKokoroProbing() {
        synchronized(this) {
            val existing = kokoroWatchdog
            if (existing != null && !existing.isShutdown) return
            val ex = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "cleardash-kokoro-probe").apply { isDaemon = true }
            }
            kokoroWatchdog = ex
            ex.scheduleWithFixedDelay(
                {
                    try {
                        if (kokoroDown || !kokoroProvenUp) probeKokoro()
                    } catch (e: Exception) {
                        Log.w(TAG, "Kokoro probe failed: ${e.message}")
                    }
                },
                0, 120, java.util.concurrent.TimeUnit.SECONDS,
            )
        }
    }

    /** One real probe: synthesize a two-letter line; success proves the whole path. */
    private fun probeKokoro() {
        if (Prefs.ttsUrl.isBlank()) {
            CompanionState.kokoroStatus = "no URL set"
            CompanionState.bump()
            return
        }
        val f = fetchKokoro("Hi.", "probe", readTimeoutMs = 10_000) ?: return
        f.delete()
        val wasDown = kokoroDown
        kokoroDown = false
        // A synthesized probe IS Kokoro proving itself: SAFETY lines may use it now.
        kokoroProvenUp = true
        if (wasDown) Log.i(TAG, "Kokoro probe OK — home voice restored")
    }

    private fun playKokoro(file: File, utteranceId: String, text: String) {
        main.post {
            releasePlayer()
            kokoroProvenUp = true
            CompanionState.voiceEngine = "Kokoro"
            CompanionState.bump()
            val mp = MediaPlayer()
            player = mp
            kokoroUtterance = utteranceId
            try {
                // Media channel, current volume, and deliberately NO setVolume()
                // call and NO audio-focus request — see the VOLUME RULE.
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                mp.setDataSource(file.absolutePath)
                mp.setOnCompletionListener {
                    if (kokoroUtterance == utteranceId) {
                        kokoroUtterance = null
                        onUtteranceDone?.invoke(utteranceId)
                    }
                    file.delete()
                }
                mp.setOnErrorListener { _, _, _ ->
                    if (kokoroUtterance == utteranceId) {
                        kokoroUtterance = null
                        // A fetched file that won't play: say the line locally
                        // instead of losing it.
                        speakLocal(text, utteranceId)
                    }
                    file.delete()
                    true
                }
                mp.prepareAsync()
                mp.setOnPreparedListener { it.start() }
            } catch (e: Exception) {
                Log.w(TAG, "Kokoro play failed: ${e.message}")
                kokoroUtterance = null
                file.delete()
                speakLocal(text, utteranceId)
            }
        }
    }

    private fun releasePlayer() {
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        player = null
    }

    fun stopSpeaking() {
        fetchToken++ // in-flight fetches discard their results
        synchronized(prefetched) {
            prefetched.values.forEach { it.delete() }
            prefetched.clear()
        }
        val inFlight = kokoroUtterance
        kokoroUtterance = null
        main.post { releasePlayer() }
        tts?.stop()
        // MediaPlayer.stop() doesn't reliably fire completion; unblock any waiter.
        if (inFlight != null) onUtteranceDone?.invoke(inFlight)
    }

    // ───────────────────────── speech in ─────────────────────────

    val recognizerAvailable: Boolean
        get() = appCtx?.let { SpeechRecognizer.isRecognitionAvailable(it) } ?: false

    /** True when either ear can plausibly work (platform, or the local model). */
    val canListen: Boolean
        get() = recognizerAvailable || LocalAsr.modelUsable()

    /**
     * Starts one recognition pass. [onPartial] streams the live transcript, [onFinal]
     * delivers the finished utterance, [onError] fires for no-match / no-input /
     * network errors (callers treat all of them as "conversation over, quietly").
     * Engine choice per the class doc; CompanionState.recognizerMode tracks it.
     */
    fun startListening(onPartial: (String) -> Unit, onFinal: (String) -> Unit, onError: (Int) -> Unit) {
        val ctx = appCtx ?: run { onError(SpeechRecognizer.ERROR_CLIENT); return }
        // Fix 1 (arbiter completeness): before ANY listen starts, the snap
        // detector is COMMANDED off the mic and its release awaited (bounded
        // ~300 ms inside stopNow) — the same discipline the spotter gets.
        // Whichever recognizer opens next does so against a free mic.
        SnapDetector.stopNow()
        // Every exit from this listen hands the mic back to snap detection.
        val doneFinal: (String) -> Unit = { t -> SnapDetector.resume(); onFinal(t) }
        val doneError: (Int) -> Unit = { e -> SnapDetector.resume(); onError(e) }

        val platformOk = SpeechRecognizer.isRecognitionAvailable(ctx)
        // Local ASR is the default ear. The platform recognizer earns a turn
        // only after 2 consecutive local failures (or when no local model
        // can run at all); if the platform is unavailable, local is used
        // regardless of its counter — a degraded ear beats none.
        val useLocal = LocalAsr.modelUsable() && (localErrors < 2 || !platformOk)
        if (useLocal) {
            setRecognizerMode("Local ASR")
            listening = true
            LocalAsr.start(
                onPartial = onPartial,
                onFinal = { t ->
                    listening = false
                    if (t.isNotBlank()) {
                        localErrors = 0
                        doneFinal(t)
                    } else {
                        // Fix 1 (empty-result accounting): an empty final is
                        // a failure on this path too — no counter bypass.
                        localErrors = minOf(localErrors + 1, 10)
                        doneError(SpeechRecognizer.ERROR_NO_MATCH)
                    }
                },
                onError = { e ->
                    listening = false
                    localErrors = minOf(localErrors + 1, 10)
                    doneError(e)
                },
            )
            return
        }
        if (!platformOk) {
            // The local model failed to load (sticky) and there is no
            // platform recognizer either — report the client error.
            doneError(SpeechRecognizer.ERROR_CLIENT)
            return
        }
        setRecognizerMode("Online")
        startPlatformListening(ctx, onPartial, doneFinal, doneError)
    }

    private fun setRecognizerMode(mode: String) {
        if (CompanionState.recognizerMode != mode) {
            CompanionState.recognizerMode = mode
            CompanionState.bump()
        }
    }

    private fun startPlatformListening(
        ctx: Context,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (Int) -> Unit,
    ) {
        // Fix 1: the platform path takes the SAME settle discipline as the
        // local path — wait (off the main thread) until the spotter and the
        // snap detector have both been off the mic for ~150 ms before the
        // recognizer opens. v4.0 skipped this entirely, which is how the
        // platform recognizer kept initializing into a busy mic and hearing
        // nothing at every wake.
        listenExec.execute {
            MicArbiter.awaitSpotterSettled()
            main.post { startPlatformListeningSettled(ctx, onPartial, onFinal, onError) }
        }
    }

    private fun startPlatformListeningSettled(
        ctx: Context,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (Int) -> Unit,
    ) {
        main.post {
            try {
                if (recognizer == null) recognizer = SpeechRecognizer.createSpeechRecognizer(ctx)
                val rec = recognizer!!
                rec.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                    override fun onPartialResults(partialResults: Bundle?) {
                        val t = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                        if (!t.isNullOrBlank()) onPartial(t)
                    }
                    override fun onResults(results: Bundle?) {
                        listening = false
                        val t = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                        if (!t.isNullOrBlank()) {
                            platformErrors = 0
                            onFinal(t)
                        } else {
                            // Fix 1 (empty-result accounting): v4.0 called
                            // onError(ERROR_NO_MATCH) directly here, BYPASSING
                            // platformErrors — so a recognizer that captured
                            // silence at every wake never accumulated the
                            // failures that would have flipped the engine.
                            // An empty result IS a failure on this path.
                            platformErrors = minOf(platformErrors + 1, 10)
                            onError(SpeechRecognizer.ERROR_NO_MATCH)
                        }
                    }
                    override fun onError(error: Int) {
                        listening = false
                        platformErrors = minOf(platformErrors + 1, 10)
                        onError(error)
                    }
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    putExtra(
                        RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2_500L
                    )
                }
                listening = true
                rec.startListening(intent)
            } catch (e: Exception) {
                Log.w(TAG, "startListening failed: ${e.message}")
                listening = false
                platformErrors = minOf(platformErrors + 1, 10)
                onError(SpeechRecognizer.ERROR_CLIENT)
            }
        }
    }

    fun stopListening() {
        LocalAsr.stop()
        // The listen is over either way: snap detection re-arms.
        SnapDetector.resume()
        main.post {
            try { recognizer?.stopListening() } catch (_: Exception) {}
            listening = false
        }
    }

    fun destroy() {
        LocalAsr.stop()
        listenExec.shutdownNow()
        synchronized(this) {
            kokoroWatchdog?.shutdownNow()
            kokoroWatchdog = null
        }
        main.post {
            try { recognizer?.destroy() } catch (_: Exception) {}
            recognizer = null
        }
        fetchToken++
        releasePlayer()
        tts?.stop()
        tts?.shutdown()
        tts = null
        ttsReady = false
        pending = null
    }
}
