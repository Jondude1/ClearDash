package com.jondude1.cleardash.companion

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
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
 * the phone; nothing is even recorded beyond the rolling feature window. On "Atlas"
 * or "Hey Atlas" it hands off to Companion.startConversation() — the user-initiated
 * path, so the media gate doesn't apply and Quiet (if on) resumes after the exchange.
 *
 * It coexists with SpeechRecognizer by simply not capturing while a conversation is
 * live (orb LISTENING/THINKING/SPEAKING): one mic consumer at a time.
 */
object WakeSpotter {
    private const val TAG = "WakeSpotter"

    /** "listening", "paused: conversation", "off — mic permission needed", … */
    val state = MutableStateFlow("off")

    @Volatile private var running = false
    private var thread: Thread? = null
    private var spotter: KeywordSpotter? = null

    fun start(ctx: Context) {
        if (running) return
        running = true
        val app = ctx.applicationContext
        thread = Thread({ loop(app) }, "cleardash-wake").also { it.isDaemon = true; it.start() }
        Log.i(TAG, "Wake spotter thread started")
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
        state.value = "off"
        Log.i(TAG, "Wake spotter stopped")
    }

    private fun micAllowed(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun spotter(ctx: Context): KeywordSpotter? = spotter ?: try {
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
                keywordsFile = "kws/keywords.txt",
                keywordsScore = 1.0f,
                keywordsThreshold = 0.1f,
                numTrailingBlanks = 1,
            ),
        ).also { spotter = it }
    } catch (e: Throwable) {
        state.value = "unavailable: ${e.message ?: "the wake model didn't load"}"
        Log.e(TAG, "KeywordSpotter init failed", e)
        null
    }

    @SuppressLint("MissingPermission")
    private fun loop(ctx: Context) {
        while (running) {
            // No mic permission: stay off, but keep checking — granting it in Setup
            // turns the wake word on without a service restart.
            if (!micAllowed(ctx)) {
                state.value = "off — mic permission needed"
                sleep(3_000)
                continue
            }
            // A conversation owns the mic (SpeechRecognizer) and the floor (TTS):
            // don't capture while Atlas is listening, thinking or speaking.
            val orb = CompanionState.orbState
            if (orb == OrbState.LISTENING || orb == OrbState.THINKING || orb == OrbState.SPEAKING) {
                state.value = "paused: conversation"
                sleep(400)
                continue
            }
            val kws = spotter(ctx) ?: run { sleep(10_000); null } ?: continue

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
                continue
            }

            state.value = "listening"
            val stream = kws.createStream()
            val buf = ShortArray(1600) // 100 ms at 16 kHz
            var heard: String? = null
            try {
                rec.startRecording()
                while (running && heard == null) {
                    // bail out promptly when a conversation starts (mic handoff)
                    val o = CompanionState.orbState
                    if (o == OrbState.LISTENING || o == OrbState.THINKING || o == OrbState.SPEAKING) break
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
                stream.release()
            }

            if (heard != null) {
                Log.i(TAG, "Wake word detected: '$heard' — starting conversation")
                state.value = "woke: $heard"
                // Same flow as the WAKE broadcast / knob press: user-initiated, so
                // the media gate is exempt and Quiet resumes after the exchange.
                Companion.startConversation()
                sleep(1_200) // let the conversation take the mic before we re-arm
            }
        }
        state.value = "off"
    }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }
}
