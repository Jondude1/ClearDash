package com.jondude1.cleardash.companion

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.util.Log
import androidx.core.content.ContextCompat
import com.jondude1.cleardash.data.Prefs
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The "Atlas" wake word, spotted INSIDE ClearDash (Jon, 2026-11-29: "this is not a
 * glasses or buds app anymore, just the car" — no reliance on the Atlas app).
 *
 * A sherpa-onnx keyword spotter (zipformer, 3.3M params, English gigaspeech model —
 * the same artifact + assets the Atlas app ships, copied verbatim) listens to the
 * PHONE mic at 16 kHz mono on its own thread while DataService runs. Nothing leaves
 * the phone; nothing is even recorded beyond the rolling feature window.
 *
 * v3.1:
 *  • Sensitivity is Jon's choice (Setup): Low/Medium/High map to KWS thresholds
 *    0.30/0.18/0.08 (higher threshold = LESS sensitive) via per-sensitivity keyword
 *    files, and changing it restarts the spotter. v3 shipped a fixed 0.1.
 *  • A wake plays a short, quiet confirmation earcon (~150 ms, ToneGenerator at
 *    volume 30 on the music stream) so Jon knows he was heard. The earcon — like
 *    all companion audio — NEVER changes any volume level (Jon's rule).
 *  • Every wake is counted into CompanionState (last wake, wakes this drive) as
 *    false-wake evidence for the Setup diagnostics.
 *  • While Atlas is SPEAKING, a second spotter instance (HEY_ATLAS only, raised
 *    threshold 0.35) keeps watch on the same mic for voice barge-in. Echo risk is
 *    real — the car's speakers are playing Atlas' own voice into the cabin — so
 *    the barge spotter demands the full "Hey Atlas" at a much stricter threshold,
 *    and Atlas never says "Hey Atlas" in a reply.
 */
object WakeSpotter {
    private const val TAG = "WakeSpotter"
    private const val BARGE_THRESHOLD = 0.35f

    /** "listening", "paused: conversation", "off — mic permission needed", … */
    val state = MutableStateFlow("off")

    @Volatile private var running = false
    private var thread: Thread? = null
    private var appCtx: Context? = null
    private var mainSpotter: KeywordSpotter? = null
    private var heySpotter: KeywordSpotter? = null

    fun start(ctx: Context) {
        if (running) return
        running = true
        appCtx = ctx.applicationContext
        val app = ctx.applicationContext
        thread = Thread({ loop(app) }, "cleardash-wake").also { it.isDaemon = true; it.start() }
        Log.i(TAG, "Wake spotter thread started (threshold ${Prefs.wakeThreshold})")
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
        state.value = "off"
        Log.i(TAG, "Wake spotter stopped")
    }

    /** Rebuilds the spotters with the current sensitivity (Setup calls this on change). */
    fun restart(ctx: Context) {
        val wasRunning = running
        stop()
        synchronized(this) {
            mainSpotter = null
            heySpotter = null
        }
        if (wasRunning) start(ctx)
    }

    private fun micAllowed(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun buildSpotter(ctx: Context, keywordsFile: String, threshold: Float): KeywordSpotter? = try {
        KeywordSpotter(
            ctx.assets,
            KeywordSpotterConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = "kws/encoder.int8.onnx",
                        decoder = "kws/decoder.int8.onnx",
                        joiner = "kws/joiner.int8.onnx",
                    ),
                    tokens = "kws/tokens.txt",
                    numThreads = 1,
                    modelType = "zipformer2",
                ),
                keywordsFile = keywordsFile,
                keywordsScore = 1.0f,
                keywordsThreshold = threshold,
                numTrailingBlanks = 1,
            ),
        )
    } catch (e: Throwable) {
        state.value = "unavailable: ${e.message ?: "the wake model didn't load"}"
        Log.e(TAG, "KeywordSpotter init failed ($keywordsFile)", e)
        null
    }

    @Synchronized
    private fun mainSpotter(ctx: Context): KeywordSpotter? =
        mainSpotter ?: buildSpotter(ctx, Prefs.wakeKeywordsFile, Prefs.wakeThreshold)?.also { mainSpotter = it }

    @Synchronized
    private fun heySpotter(ctx: Context): KeywordSpotter? =
        heySpotter ?: buildSpotter(ctx, "kws/kw_hey.txt", BARGE_THRESHOLD)?.also { heySpotter = it }

    /**
     * The wake confirmation: two short rising tones, ~150 ms total, at a modest
     * fixed relative level (ToneGenerator volume 30 of 100) on the music stream.
     * It is a signal, not an announcement — and per Jon's rule it never touches
     * the stream's actual volume setting.
     */
    private fun playEarcon() {
        Thread {
            var tg: ToneGenerator? = null
            try {
                tg = ToneGenerator(AudioManager.STREAM_MUSIC, 30)
                tg.startTone(ToneGenerator.TONE_DTMF_1, 60)
                Thread.sleep(90)
                tg.startTone(ToneGenerator.TONE_DTMF_3, 60)
                Thread.sleep(80)
            } catch (_: Exception) {
            } finally {
                try { tg?.release() } catch (_: Exception) {}
            }
        }.apply { isDaemon = true; start() }
    }

    private fun loop(ctx: Context) {
        while (running) {
            // No mic permission: stay off, but keep checking — granting it in Setup
            // turns the wake word on without a service restart.
            if (!micAllowed(ctx)) {
                state.value = "off — mic permission needed"
                sleep(3_000)
                continue
            }
            when (CompanionState.orbState) {
                // A conversation owns the mic (SpeechRecognizer) while listening /
                // thinking: don't capture.
                OrbState.LISTENING, OrbState.THINKING -> {
                    state.value = "paused: conversation"
                    sleep(400)
                }
                // While Atlas speaks, only the strict HEY_ATLAS barge spotter listens.
                OrbState.SPEAKING -> {
                    state.value = "paused: speaking (barge-in armed)"
                    val kws = heySpotter(ctx) ?: run { sleep(3_000); null }
                    if (kws != null) captureSession(kws, barge = true)
                }
                else -> {
                    state.value = "listening"
                    val kws = mainSpotter(ctx) ?: run { sleep(10_000); null }
                    if (kws != null) captureSession(kws, barge = false)
                }
            }
        }
        state.value = "off"
    }

    /**
     * One mic capture session against [kws]. Runs until the orb state leaves the
     * session's territory (conversation start for the main spotter; speech end for
     * the barge spotter) or a keyword is heard.
     */
    @SuppressLint("MissingPermission")
    private fun captureSession(kws: KeywordSpotter, barge: Boolean) {
        val rec = try {
            val min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min, 3200) * 2,
            )
        } catch (_: Exception) {
            null
        }
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            rec?.release()
            state.value = "unavailable: mic busy"
            sleep(3_000)
            return
        }
        val stream = kws.createStream()
        val buf = ShortArray(1600) // 100 ms at 16 kHz
        var heard: String? = null
        try {
            rec.startRecording()
            MicArbiter.spotterAcquired()
            while (running && heard == null) {
                val o = CompanionState.orbState
                if (barge) {
                    if (o != OrbState.SPEAKING) break
                } else {
                    if (o == OrbState.LISTENING || o == OrbState.THINKING || o == OrbState.SPEAKING) break
                }
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) {
                    sleep(40)
                    continue
                }
                val f = FloatArray(n) { buf[it] / 32768f }
                stream.acceptWaveform(f, 16000)
                while (kws.isReady(stream)) {
                    kws.decode(stream)
                    val kw = kws.getResult(stream).keyword
                    if (kw.isNotBlank()) {
                        kws.reset(stream)
                        heard = kw
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "capture loop error: ${e.message}")
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
            MicArbiter.spotterReleased()
            stream.release()
        }

        if (heard == null) return
        if (barge) {
            Log.i(TAG, "Barge-in wake detected: '$heard' — cutting speech, listening")
            Companion.bargeIn()
        } else {
            Log.i(TAG, "Wake word detected: '$heard' — starting conversation")
            state.value = "woke: $heard"
            val now = System.currentTimeMillis()
            CompanionState.lastWakeAt = now
            CompanionState.lastWakeKeyword = heard
            CompanionState.wakesThisDrive++
            CompanionState.bump()
            Prefs.lastWakeAt = now
            playEarcon()
            // Same flow as the WAKE broadcast / knob press: user-initiated, so
            // the media gate is exempt and Quiet resumes after the exchange.
            Companion.startConversation(fromWake = true)
        }
        sleep(1_200) // let the conversation take the mic before we re-arm
    }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }
}

/**
 * Mic handoff arbitration between the wake spotter and the ASR (v3.2.2, F3).
 * Both open an AudioRecord on the same microphone (both VOICE_RECOGNITION,
 * 16 kHz). An ASR capture opened while the spotter's record is still being
 * released by the audio HAL can initialize "successfully" yet deliver pure
 * silence — the classic "woke, heard nothing" empty wake. The spotter stamps
 * its acquire/release here; LocalAsr waits for a ~150 ms settle after the
 * spotter lets go before opening its own record.
 */
object MicArbiter {
    @Volatile var spotterHolding: Boolean = false
        private set
    @Volatile private var spotterReleasedAt: Long = 0L

    fun spotterAcquired() {
        spotterHolding = true
    }

    fun spotterReleased() {
        spotterHolding = false
        spotterReleasedAt = System.currentTimeMillis()
    }

    // v4: the snap detector is a third mic client on the same discipline —
    // its record gets the same acquire/release stamps, and the ASR settle
    // wait below covers it too.
    @Volatile var snapHolding: Boolean = false
        private set
    @Volatile private var snapReleasedAt: Long = 0L

    fun snapAcquired() {
        snapHolding = true
    }

    fun snapReleased() {
        snapHolding = false
        snapReleasedAt = System.currentTimeMillis()
    }

    /** Blocks until every other mic client has been off the mic for ~150 ms
     *  (waits at most ~2 s). */
    fun awaitSpotterSettled() {
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline) {
            val now = System.currentTimeMillis()
            if (!spotterHolding && now - spotterReleasedAt >= 150 &&
                !snapHolding && now - snapReleasedAt >= 150
            ) return
            try {
                Thread.sleep(25)
            } catch (_: InterruptedException) {
                return
            }
        }
    }
}
