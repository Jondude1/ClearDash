package com.jondude1.cleardash.companion

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File
import java.io.FileOutputStream

/**
 * On-device speech recognition (v3.1 "offline ears"): a sherpa-onnx streaming
 * zipformer transducer (English 20M-class, int8 — assets in assets/asr/) fed from
 * the phone mic. Nothing leaves the phone and nothing needs a network, so the
 * companion can still hear Jon in a dead zone, where Google's recognizer can't.
 *
 * The 42.8 MB encoder is too large to ship through the GitHub API as one blob,
 * so it lives in assets as four byte-split parts (see assets/asr/MODEL-README.md).
 * On first use the model is materialized into filesDir/asr/ — encoder parts
 * concatenated in order, decoder/joiner/tokens copied — the reassembled size is
 * verified, and the recognizer loads from those real files. Any failure makes
 * local ASR quietly unavailable; it never crashes the companion.
 *
 * One capture session at a time, on its own thread; endpointing comes from the
 * recognizer's own endpoint rules (≈1.2 s of trailing silence after speech).
 * Callbacks fire on the capture thread — callers hop threads as needed.
 */
object LocalAsr {
    private const val TAG = "LocalAsr"

    /** Peak amplitude below this (≈ −54 dBFS) is a dead capture, not quiet. */
    private const val SILENT_PEAK = 0.002f

    /** Exact size of the reassembled encoder; anything else is a corrupt copy. */
    private const val ENCODER_SIZE = 42_845_182L
    private const val ENCODER_PARTS = 4

    private var appCtx: Context? = null
    private var recognizer: OnlineRecognizer? = null
    @Volatile private var loadFailed = false

    @Volatile private var capturing = false
    private var thread: Thread? = null
    @Volatile private var stopRequested = false

    fun init(context: Context) {
        appCtx = context.applicationContext
    }

    /** False only once a load attempt has actually failed; true if loaded or untried. */
    fun modelUsable(): Boolean = !loadFailed

    /**
     * Materializes the ASR model as real files under filesDir/asr/ and returns
     * that directory, or null if it can't be made whole. The encoder ships in
     * assets as encoder.int8.onnx.part0..part3 (byte-split for transport) and is
     * concatenated back in order; decoder/joiner/tokens are plain copies. The
     * reassembled encoder's size is verified against [ENCODER_SIZE] — a mismatch
     * deletes the file and fails. Runs on the caller's thread; the only caller
     * path is the capture thread (via [isAvailable]), never the main thread.
     */
    private fun ensureModelDir(ctx: Context): File? {
        return try {
            val dir = File(ctx.filesDir, "asr")
            if (!dir.exists() && !dir.mkdirs()) return null
            val encoder = File(dir, "encoder.int8.onnx")
            if (!encoder.isFile || encoder.length() != ENCODER_SIZE) {
                val buf = ByteArray(64 * 1024)
                FileOutputStream(encoder).use { out ->
                    for (part in 0 until ENCODER_PARTS) {
                        ctx.assets.open("asr/encoder.int8.onnx.part$part").use { input ->
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
                if (encoder.length() != ENCODER_SIZE) {
                    Log.e(TAG, "Reassembled encoder size ${encoder.length()} != $ENCODER_SIZE — discarding")
                    encoder.delete()
                    return null
                }
                Log.i(TAG, "ASR encoder reassembled into filesDir (${encoder.length()} bytes)")
            }
            for (name in listOf("decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")) {
                val target = File(dir, name)
                if (!target.isFile) {
                    ctx.assets.open("asr/$name").use { input ->
                        FileOutputStream(target).use { input.copyTo(it) }
                    }
                }
            }
            dir
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to materialize ASR model files", e)
            null
        }
    }

    /** True when the model loads. Tries once; a failure is sticky for the process. */
    @Synchronized
    fun isAvailable(): Boolean {
        if (loadFailed) return false
        if (recognizer != null) return true
        val ctx = appCtx ?: return false
        val modelDir = ensureModelDir(ctx) ?: run {
            loadFailed = true
            Log.e(TAG, "ASR model files unavailable — local ASR disabled")
            return false
        }
        return try {
            recognizer = OnlineRecognizer(
                null,
                OnlineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                    modelConfig = OnlineModelConfig(
                        transducer = OnlineTransducerModelConfig(
                            encoder = File(modelDir, "encoder.int8.onnx").absolutePath,
                            decoder = File(modelDir, "decoder.int8.onnx").absolutePath,
                            joiner = File(modelDir, "joiner.int8.onnx").absolutePath,
                        ),
                        tokens = File(modelDir, "tokens.txt").absolutePath,
                        numThreads = 2,
                        modelType = "zipformer",
                    ),
                    endpointConfig = EndpointConfig(
                        rule1 = EndpointRule(mustContainNonSilence = false, minTrailingSilence = 2.4f, minUtteranceLength = 0f),
                        rule2 = EndpointRule(mustContainNonSilence = true, minTrailingSilence = 1.2f, minUtteranceLength = 0f),
                        rule3 = EndpointRule(mustContainNonSilence = false, minTrailingSilence = 0f, minUtteranceLength = 20f),
                    ),
                    enableEndpoint = true,
                    decodingMethod = "greedy_search",
                ),
            )
            Log.i(TAG, "Local ASR model loaded")
            true
        } catch (e: Throwable) {
            loadFailed = true
            Log.e(TAG, "Local ASR model failed to load", e)
            false
        }
    }

    /**
     * Starts one recognition pass. Mirrors the Voice contract: [onPartial] streams
     * the live transcript, [onFinal] delivers the finished utterance, [onError]
     * (SpeechRecognizer error codes) means no usable speech.
     */
    fun start(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (Int) -> Unit,
    ) {
        val ctx = appCtx ?: run { onError(SpeechRecognizer.ERROR_CLIENT); return }
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
            return
        }
        if (capturing) {
            // Serialize captures (F3): let the previous session release its
            // AudioRecord before the new one opens — two live records on the
            // same mic is how a fresh listen comes up silent.
            stop()
            val old = thread
            if (old != null && old !== Thread.currentThread()) {
                try { old.join(600) } catch (_: InterruptedException) {}
            }
        }
        stopRequested = false
        capturing = true
        thread = Thread({ capture(onPartial, onFinal, onError) }, "cleardash-asr").also {
            it.isDaemon = true
            it.start()
        }
    }

    /** Ends the current pass; the capture thread delivers final-or-error as it exits. */
    fun stop() {
        stopRequested = true
    }

    /** Outcome of one capture session (v4.1, Fix 1). SILENT is distinct from
     *  EMPTY: EMPTY heard real acoustic energy but no words; SILENT's peak
     *  level was ~0 — the record opened against a mic that delivered digital
     *  silence, the initialized-but-silent failure. */
    private sealed interface CaptureOutcome {
        data class Text(val text: String) : CaptureOutcome
        object Empty : CaptureOutcome
        object Silent : CaptureOutcome
        data class Failed(val code: Int) : CaptureOutcome
    }

    private fun capture(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (Int) -> Unit,
    ) {
        var attempt = 0
        while (true) {
            when (val r = captureOnce(onPartial)) {
                is CaptureOutcome.Text -> {
                    onFinal(r.text)
                    return
                }
                is CaptureOutcome.Failed -> {
                    onError(r.code)
                    return
                }
                CaptureOutcome.Empty -> {
                    onError(SpeechRecognizer.ERROR_NO_MATCH)
                    return
                }
                CaptureOutcome.Silent -> {
                    // Fix 1 (silent-capture detection): count it so the
                    // failure is measurable in Setup diagnostics, and retry
                    // ONCE with a fresh record (the F3 remedy) before the
                    // empty result is allowed to stand.
                    CompanionState.silentCapturesThisDrive++
                    CompanionState.bump()
                    if (attempt == 0) {
                        attempt++
                        Log.i(TAG, "Silent capture (peak ≈ 0) — one fresh-record retry")
                        try { Thread.sleep(200) } catch (_: InterruptedException) {}
                        continue
                    }
                    Log.w(TAG, "Silent capture again after retry — reporting no-match")
                    onError(SpeechRecognizer.ERROR_NO_MATCH)
                    return
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun captureOnce(onPartial: (String) -> Unit): CaptureOutcome {
        // Model load happens here, on the capture thread — never on the caller's.
        if (!isAvailable()) {
            capturing = false
            return CaptureOutcome.Failed(SpeechRecognizer.ERROR_CLIENT)
        }
        val rec = recognizer ?: run { capturing = false; return CaptureOutcome.Failed(SpeechRecognizer.ERROR_CLIENT) }
        // F3: wait for the wake spotter to fully let go of the mic (~150 ms
        // settle) before opening our record — see MicArbiter. Capture config is
        // explicit: VOICE_RECOGNITION source at 16 kHz mono PCM16.
        MicArbiter.awaitSpotterSettled()
        val audio = try {
            val min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min, 3200) * 2,
            )
        } catch (_: Exception) {
            null
        }
        if (audio == null || audio.state != AudioRecord.STATE_INITIALIZED) {
            audio?.release()
            capturing = false
            return CaptureOutcome.Failed(SpeechRecognizer.ERROR_AUDIO)
        }
        val stream = rec.createStream()
        val buf = ShortArray(1600) // 100 ms at 16 kHz
        var lastText = ""
        var heardSpeech = false
        var peakAbs = 0f
        val startedAt = System.currentTimeMillis()
        var outcome: CaptureOutcome = CaptureOutcome.Empty
        try {
            audio.startRecording()
            while (!stopRequested) {
                val now = System.currentTimeMillis()
                // Overall caps: 7 s of total silence, or a 30 s utterance, ends the pass.
                if (!heardSpeech && now - startedAt > 7_000) break
                if (now - startedAt > 30_000) break
                val n = audio.read(buf, 0, buf.size)
                if (n <= 0) {
                    Thread.sleep(30)
                    continue
                }
                val f = FloatArray(n) { buf[it] / 32768f }
                for (v in f) {
                    val a = if (v < 0) -v else v
                    if (a > peakAbs) peakAbs = a
                }
                stream.acceptWaveform(f, 16000)
                while (rec.isReady(stream)) rec.decode(stream)
                val text = rec.getResult(stream).text.trim()
                if (text.isNotEmpty()) {
                    heardSpeech = true
                    if (text != lastText) {
                        lastText = text
                        onPartial(text)
                    }
                }
                if (rec.isEndpoint(stream)) break
            }
            // Flush the tail so the last syllables land in the result.
            stream.inputFinished()
            while (rec.isReady(stream)) rec.decode(stream)
            val finalText = rec.getResult(stream).text.trim()
            outcome = when {
                finalText.isNotBlank() -> CaptureOutcome.Text(finalText)
                // Fix 1: no words AND a ~0 peak means the capture itself was
                // dead — digital silence from a mic handoff that never
                // landed — not a quiet room. (A working mic in a quiet car
                // still shows a noise floor well above this.)
                peakAbs < SILENT_PEAK -> CaptureOutcome.Silent
                else -> CaptureOutcome.Empty
            }
        } catch (e: Exception) {
            Log.w(TAG, "capture error: ${e.message}")
            outcome = CaptureOutcome.Failed(SpeechRecognizer.ERROR_AUDIO)
        } finally {
            try { audio.stop() } catch (_: Exception) {}
            audio.release()
            stream.release()
            capturing = false
        }
        return outcome
    }
}
