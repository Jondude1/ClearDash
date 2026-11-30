package com.jondude1.cleardash.companion

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale

/**
 * Atlas' ears and mouth in the car: Android SpeechRecognizer for input (partial results
 * stream into CompanionState.lastUserLine so the Listening screen shows Jon's words as he
 * says them) and TextToSpeech for replies.
 *
 * SpeechRecognizer must be created and driven on the main thread; everything here hops
 * to the main handler. TTS inits asynchronously — a line spoken before the engine is
 * ready is kept as [pending] and flushed the moment init completes.
 */
object Voice {
    private const val TAG = "Voice"
    private val main = Handler(Looper.getMainLooper())

    private var appCtx: Context? = null
    private var tts: TextToSpeech? = null
    @Volatile var ttsReady = false
        private set
    private var pending: Pair<String, String>? = null // text, utteranceId

    private var recognizer: SpeechRecognizer? = null
    @Volatile private var listening = false

    /** Fired on the main thread when an utterance finishes (or errors). */
    var onUtteranceDone: ((String) -> Unit)? = null
    /** Fired once when TTS becomes usable. */
    var onTtsReady: (() -> Unit)? = null

    fun init(context: Context) {
        if (tts != null) return
        appCtx = context.applicationContext
        tts = TextToSpeech(appCtx) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { id?.let { onUtteranceDone?.invoke(it) } }
                    @Deprecated("legacy") override fun onError(id: String?) { id?.let { onUtteranceDone?.invoke(it) } }
                    override fun onError(id: String?, code: Int) { id?.let { onUtteranceDone?.invoke(it) } }
                })
                ttsReady = true
                pending?.let { (text, id) -> speakNow(text, id) }
                pending = null
                onTtsReady?.invoke()
            } else {
                Log.w(TAG, "TTS init failed: $status")
            }
        }
    }

    /** Speaks [text]; if TTS isn't ready yet the line is queued and spoken when it is. */
    fun speak(text: String, utteranceId: String) {
        if (!ttsReady) {
            pending = text to utteranceId
            return
        }
        speakNow(text, utteranceId)
    }

    private fun speakNow(text: String, utteranceId: String) {
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    fun stopSpeaking() {
        tts?.stop()
    }

    val recognizerAvailable: Boolean
        get() = appCtx?.let { SpeechRecognizer.isRecognitionAvailable(it) } ?: false

    /**
     * Starts one recognition pass. [onPartial] streams the live transcript, [onFinal]
     * delivers the finished utterance, [onError] fires for no-match / no-input / network
     * errors (callers treat all of them as "conversation over, quietly").
     */
    fun startListening(onPartial: (String) -> Unit, onFinal: (String) -> Unit, onError: (Int) -> Unit) {
        val ctx = appCtx ?: return
        main.post {
            if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
                onError(SpeechRecognizer.ERROR_CLIENT)
                return@post
            }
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
                        if (!t.isNullOrBlank()) onFinal(t) else onError(SpeechRecognizer.ERROR_NO_MATCH)
                    }
                    override fun onError(error: Int) {
                        listening = false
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
                onError(SpeechRecognizer.ERROR_CLIENT)
            }
        }
    }

    fun stopListening() {
        main.post {
            try { recognizer?.stopListening() } catch (_: Exception) {}
            listening = false
        }
    }

    fun destroy() {
        main.post {
            try { recognizer?.destroy() } catch (_: Exception) {}
            recognizer = null
        }
        tts?.stop()
        tts?.shutdown()
        tts = null
        ttsReady = false
        pending = null
    }
}
