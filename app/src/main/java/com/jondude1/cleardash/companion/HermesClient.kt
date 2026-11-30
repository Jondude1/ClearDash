package com.jondude1.cleardash.companion

import android.util.Log
import com.jondude1.cleardash.data.Net
import com.jondude1.cleardash.data.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Talks to the brains. Two of them, both on Athena, both reached ONLY via the
 * car-brain host (Jon's Hermes-only rule, transport corrected 2026-11-30):
 *  • CONVERSATION defaults to the lean car-brain proxy (Claude subscription,
 *    compact prompt) — Hermes takes ~17k tokens of context per turn and
 *    answers too slowly for a driving conversation.
 *  • HERMES is reached through car-brain's passthrough route
 *    (Prefs.hermesUrl = …:8643/hermes/v1): Hermes' API server enforces an API
 *    key, the app holds no key (public repo), the proxy injects it server-side.
 *    NOTHING in the app addresses the Hermes gateway directly any more.
 * MEMORY/ACTION traffic (remember-this, digests, home status) always goes to
 * Hermes via [chatHermes] — Hermes stays the memory of record.
 *
 * v3.1: every call records its latency / last error into CompanionState (the
 * Setup diagnostics are Jon's evidence channel), and [chatStream] streams
 * replies sentence-by-sentence so Atlas can start talking while the brain is
 * still thinking.
 *
 * v3.2.2 fallback rules (F2 — learned from Jon's first drives, where the app
 * timed out on slow-but-fine first turns, latched onto a Hermes that only
 * ever answered 401, and reported "No call yet" while the server log showed
 * completed turns): a turn FAILS only on an HTTP error status, a connection
 * failure, or a stream that closes with zero content — slow-but-delivering
 * is SUCCESS. The fallback brain is latched only after a real probe call
 * returns actual content; if the probe fails the app stays on the primary
 * and says so in diagnostics. A latched fallback that fails a turn triggers
 * a re-probe of the primary and conversation resumes on whichever answers.
 */
object HermesClient {
    private const val TAG = "HermesClient"

    /** One past exchange, oldest first. */
    data class Turn(val user: String, val assistant: String)

    // ── brain transport ──
    private enum class Brain { CLAUDE, HERMES }

    private fun primaryBrain(): Brain = if (Prefs.brainMode == "claude") Brain.CLAUDE else Brain.HERMES
    private fun otherBrain(b: Brain): Brain = if (b == Brain.CLAUDE) Brain.HERMES else Brain.CLAUDE
    private fun brainName(b: Brain): String = if (b == Brain.CLAUDE) "Claude" else "Hermes"
    private fun usesHermes(b: Brain): Boolean = b == Brain.HERMES

    /** The fallback brain currently latched for conversation; null = on the primary. */
    @Volatile private var latchedBrain: Brain? = null
    /** The fallback was probed and did NOT answer — diagnostics must say so. */
    @Volatile private var fallbackUnreachable = false
    private var primaryFailures = 0

    /** True while conversation is latched onto Hermes because Claude-direct failed. */
    @Volatile var hermesFallbackActive: Boolean = false
        private set

    private fun activeBrain(): Brain = latchedBrain ?: primaryBrain()
    private fun conversationUsesHermes(): Boolean = activeBrain() == Brain.HERMES

    fun resetDriveBrain() {
        latchedBrain = null
        fallbackUnreachable = false
        primaryFailures = 0
        hermesFallbackActive = false
        updateBrainLabel()
    }

    fun brainLabel(): String {
        val primary = if (primaryBrain() == Brain.CLAUDE) "Claude direct" else "Hermes"
        return when {
            latchedBrain != null ->
                if (primaryBrain() == Brain.CLAUDE) "Claude direct (Hermes fallback active)"
                else "Hermes (Claude fallback active)"
            fallbackUnreachable -> "$primary — ${brainName(otherBrain(primaryBrain()))} unreachable, staying"
            else -> primary
        }
    }

    private fun updateBrainLabel() {
        CompanionState.brainLabel = brainLabel()
        CompanionState.bump()
    }

    private fun noteBrainSuccess(b: Brain) {
        if (b == primaryBrain()) {
            primaryFailures = 0
            if (fallbackUnreachable) {
                fallbackUnreachable = false
                updateBrainLabel()
            }
        }
    }

    /**
     * A conversation turn on [failed] produced nothing. Decides — by PROBING,
     * never on hope — whether the turn should be retried on the other brain,
     * and returns that brain, or null to let the turn fail. Latching requires
     * the probe to return actual content; a failed probe leaves the app on its
     * current brain with [fallbackUnreachable] set for diagnostics.
     */
    private fun onBrainFailure(failed: Brain): Brain? {
        if (failed != activeBrain()) return null // stale result from a superseded brain
        if (latchedBrain != null) {
            // Riding the FALLBACK and it just failed: re-probe the primary and
            // resume there if it answers; otherwise stay latched, turn fails.
            val p = primaryBrain()
            if (!probe(p)) return null
            latchedBrain = null
            hermesFallbackActive = false
            primaryFailures = 0
            fallbackUnreachable = false
            Log.i(TAG, "Fallback ${brainName(failed)} failed a turn; primary ${brainName(p)} probed OK — resuming on primary")
            updateBrainLabel()
            return p
        }
        primaryFailures++
        if (primaryFailures < 2) {
            updateBrainLabel()
            return null
        }
        val fb = otherBrain(primaryBrain())
        return if (probe(fb)) {
            latchedBrain = fb
            hermesFallbackActive = fb == Brain.HERMES
            fallbackUnreachable = false
            Log.w(TAG, "${brainName(primaryBrain())} failed $primaryFailures turns — ${brainName(fb)} probed OK, fallback latched")
            updateBrainLabel()
            fb
        } else {
            fallbackUnreachable = true
            Log.w(TAG, "${brainName(fb)} probe failed — staying on ${brainName(primaryBrain())}")
            updateBrainLabel()
            null
        }
    }

    /** Minimal REAL chat call: a brain counts as alive only if it answers with content. */
    private fun probe(b: Brain): Boolean {
        val reply = chatOnce(
            usesHermes(b),
            "You are Atlas, the car companion. This is a connection check, not a conversation.",
            emptyList(),
            "Connection check — reply with the single word: ready",
            recordDiagnostics = false,
            timeoutMs = 60_000,
        )
        return !reply.isNullOrBlank()
    }

    /** URL for a call: car-brain serves /chat + /chat/stream; the Hermes
     *  passthrough (Prefs.hermesUrl) serves /chat/completions. */
    private fun endpoint(useHermes: Boolean, stream: Boolean): String = if (useHermes) {
        "${Prefs.hermesUrl.trimEnd('/')}/chat/completions"
    } else {
        "${Prefs.carBrainUrl.trimEnd('/')}${if (stream) "/chat/stream" else "/chat"}"
    }

    /** Last-turn latency = the last SUCCESSFUL turn on either brain. */
    private fun recordOk(latencyMs: Long) {
        CompanionState.lastHermesLatencyMs = latencyMs
        CompanionState.lastHermesError = ""
        CompanionState.brainLabel = brainLabel()
        CompanionState.bump()
    }

    /** Brain last error = WHICH brain + what error. */
    private fun recordError(brain: Brain, what: String) {
        CompanionState.lastHermesError = "${brainName(brain)}: $what".take(80)
        CompanionState.bump()
    }

    private fun payload(systemPrompt: String, history: List<Turn>, userText: String, stream: Boolean): JSONObject =
        JSONObject().apply {
            put("model", "hermes")
            if (stream) put("stream", true)
            val msgs = JSONArray()
            msgs.put(JSONObject().put("role", "system").put("content", systemPrompt))
            for (t in history) {
                msgs.put(JSONObject().put("role", "user").put("content", t.user))
                msgs.put(JSONObject().put("role", "assistant").put("content", t.assistant))
            }
            msgs.put(JSONObject().put("role", "user").put("content", userText))
            put("messages", msgs)
        }

    /**
     * Conversation chat: routed to the active brain (the Setup choice, or the
     * probed-and-latched fallback). A failed turn may be retried once on the
     * other brain when [onBrainFailure] proves that brain alive. Blocking:
     * call from a background thread.
     */
    fun chat(
        systemPrompt: String,
        history: List<Turn>,
        userText: String,
        recordDiagnostics: Boolean = true,
    ): String? {
        val first = activeBrain()
        val out = chatOnce(usesHermes(first), systemPrompt, history, userText, recordDiagnostics)
        if (out != null) {
            noteBrainSuccess(first)
            return out
        }
        val retryOn = onBrainFailure(first) ?: return null
        val retried = chatOnce(usesHermes(retryOn), systemPrompt, history, userText, recordDiagnostics)
        if (retried != null) noteBrainSuccess(retryOn)
        return retried
    }

    /** Memory/action chat: ALWAYS Hermes (via the passthrough), whatever the conversation brain is. */
    fun chatHermes(
        systemPrompt: String,
        history: List<Turn>,
        userText: String,
        recordDiagnostics: Boolean = true,
    ): String? = chatOnce(true, systemPrompt, history, userText, recordDiagnostics)

    private fun chatOnce(
        useHermes: Boolean,
        systemPrompt: String,
        history: List<Turn>,
        userText: String,
        recordDiagnostics: Boolean = true,
        // Generous on purpose (F2): a slow-but-delivering brain is a WORKING
        // brain. Hermes with its full context can legitimately take a minute+.
        timeoutMs: Int = if (useHermes) 100_000 else 45_000,
    ): String? {
        val brain = if (useHermes) Brain.HERMES else Brain.CLAUDE
        val startedAt = System.currentTimeMillis()
        return try {
            val res = Net.request(
                endpoint(useHermes, stream = false),
                method = "POST",
                headers = mapOf("Content-Type" to "application/json"),
                body = payload(systemPrompt, history, userText, stream = false).toString(),
                timeoutMs = timeoutMs,
            )
            if (res.code !in 200..299) {
                Log.w(TAG, "${brainName(brain)} replied ${res.code}")
                if (recordDiagnostics) recordError(brain, "HTTP ${res.code}")
                return null
            }
            val content = JSONObject(res.body)
                .getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content")
            val out = content.trim().ifEmpty { null }
            if (out != null && recordDiagnostics) recordOk(System.currentTimeMillis() - startedAt)
            out
        } catch (e: Exception) {
            Log.w(TAG, "${brainName(brain)} unreachable: ${e.message}")
            if (recordDiagnostics) recordError(brain, e.message ?: e.javaClass.simpleName)
            null
        }
    }

    /**
     * Streaming variant: POSTs with stream=true and reads the SSE feed, invoking
     * [onSentence] (on this calling thread) with sentence-sized chunks as they
     * complete — a chunk is emitted at a sentence boundary (. ! ?) once it holds
     * at least ~40 characters, so TTS gets speakable pieces early without chopping
     * every tiny sentence. Returns the full accumulated reply. Per the F2 rules a
     * stream that delivered content and then dropped is a SUCCESS with the
     * partial text; null means the turn failed (HTTP error, connection failure,
     * or a stream that closed with zero content) and the fallback machinery in
     * [onBrainFailure] decides what happens next. Blocking: background thread.
     */
    fun chatStream(
        systemPrompt: String,
        history: List<Turn>,
        userText: String,
        onSentence: (String) -> Unit,
    ): String? {
        val first = activeBrain()
        var emitted = 0
        val out = chatStreamOnce(usesHermes(first), systemPrompt, history, userText) { s ->
            emitted++
            onSentence(s)
        }
        if (out != null) {
            noteBrainSuccess(first)
            return out
        }
        // Sentences were already spoken: never re-stream the turn on the other
        // brain (Jon would hear it twice). The caller uses what was spoken.
        if (emitted > 0) return null
        val retryOn = onBrainFailure(first) ?: return null
        val retried = chatStreamOnce(usesHermes(retryOn), systemPrompt, history, userText, onSentence)
        if (retried != null) noteBrainSuccess(retryOn)
        return retried
    }

    private fun chatStreamOnce(
        useHermes: Boolean,
        systemPrompt: String,
        history: List<Turn>,
        userText: String,
        onSentence: (String) -> Unit,
    ): String? {
        val brain = if (useHermes) Brain.HERMES else Brain.CLAUDE
        val startedAt = System.currentTimeMillis()
        var conn: HttpURLConnection? = null
        val full = StringBuilder()
        val pending = StringBuilder()
        fun flushPending() {
            val rest = pending.toString().trim()
            pending.setLength(0)
            if (rest.isNotEmpty()) onSentence(rest)
        }
        try {
            conn = URL(endpoint(useHermes, stream = true)).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            // One read timeout governs both budgets (F2): the wait for the FIRST
            // chunk and the idle gap between chunks are each ≥30 s — a brain
            // thinking for 40 s before its first token is slow, not dead.
            conn.readTimeout = 45_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("User-Agent", "ClearDash/3.2 (Android)")
            conn.outputStream.use {
                it.write(payload(systemPrompt, history, userText, stream = true).toString().toByteArray(Charsets.UTF_8))
            }
            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "${brainName(brain)} stream replied ${conn.responseCode}")
                recordError(brain, "HTTP ${conn.responseCode} (stream)")
                return null
            }
            val reader = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
            var sawContent = false
            var firstChunkAt = 0L
            while (true) {
                val line = reader.readLine() ?: break
                if (!line.startsWith("data:")) continue
                val data = line.substring(5).trim()
                if (data.isEmpty() || data == "[DONE]") continue
                val delta = try {
                    JSONObject(data).getJSONArray("choices").getJSONObject(0)
                        .optJSONObject("delta")?.optString("content") ?: ""
                } catch (_: Exception) {
                    ""
                }
                if (delta.isEmpty()) continue
                if (!sawContent) {
                    sawContent = true
                    firstChunkAt = System.currentTimeMillis()
                    Log.i(TAG, "${brainName(brain)} stream first chunk after ${firstChunkAt - startedAt} ms")
                }
                full.append(delta)
                pending.append(delta)
                // Emit complete, speakable chunks as they form.
                while (true) {
                    val cut = sentenceCut(pending)
                    if (cut < 0) break
                    val chunk = pending.substring(0, cut).trim()
                    pending.delete(0, cut)
                    if (chunk.isNotEmpty()) onSentence(chunk)
                }
            }
            flushPending()
            if (!sawContent) {
                recordError(brain, "Empty stream")
                return null
            }
            recordOk(System.currentTimeMillis() - startedAt)
            return full.toString().trim().ifEmpty { null }
        } catch (e: Exception) {
            // Dropped mid-stream AFTER content arrived: the partial reply is the
            // reply (F2) — flush its last sentence and record a successful turn
            // with its real latency. Zero content = a failed turn.
            val partial = full.toString().trim()
            if (partial.isNotEmpty()) {
                flushPending()
                Log.w(TAG, "${brainName(brain)} stream dropped mid-reply (${e.message}) — keeping the partial")
                recordOk(System.currentTimeMillis() - startedAt)
                return partial
            }
            Log.w(TAG, "${brainName(brain)} stream failed: ${e.message}")
            recordError(brain, e.message ?: e.javaClass.simpleName)
            return null
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Index just past the first sentence end in [buf] when the sentence is at least
     * ~40 chars (so TTS isn't fed fragments), or -1 if there's no complete chunk yet.
     */
    private fun sentenceCut(buf: StringBuilder): Int {
        for (i in 0 until buf.length) {
            val c = buf[i]
            if (c == '.' || c == '!' || c == '?') {
                val end = i + 1
                if (end >= 40 && (end >= buf.length || buf[end] == ' ' || buf[end] == '\n')) return end
            }
        }
        return -1
    }

    /**
     * Cheap liveness probe for the Hermes path. The passthrough carries ONLY
     * chat/completions (every other hermes path on it 404s), so Hermes
     * liveness is read off car-brain's /health, which reports whether the
     * proxy route is armed. Blocking: background thread.
     */
    fun ping(): Boolean {
        return try {
            val res = Net.request("${Prefs.carBrainUrl.trimEnd('/')}/health", timeoutMs = 8_000)
            res.code in 200..299 && JSONObject(res.body).optBoolean("hermes_proxy", false)
        } catch (_: Exception) {
            false
        }
    }

    /** Liveness of the active CONVERSATION brain (what the retry loop waits on). */
    fun pingBrain(): Boolean {
        if (conversationUsesHermes()) return ping()
        return try {
            Net.request("${Prefs.carBrainUrl.trimEnd('/')}/health", timeoutMs = 8_000).code in 200..299
        } catch (_: Exception) {
            false
        }
    }
}
