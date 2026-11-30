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
 * Talks to Hermes — the one brain every Atlas surface shares (Jon's Hermes-only rule).
 * Hermes exposes an OpenAI-compatible chat endpoint on the home tailnet; ClearDash is
 * just another client of it, with a car-scoped system prompt (see Companion).
 *
 * v3.1: every call records its latency / last error into CompanionState (the Setup
 * diagnostics are Jon's evidence channel), and [chatStream] streams replies
 * sentence-by-sentence so Atlas can start talking while Hermes is still thinking.
 */
object HermesClient {
    private const val TAG = "HermesClient"

    /** One past exchange, oldest first. */
    data class Turn(val user: String, val assistant: String)

    private fun recordOk(latencyMs: Long) {
        CompanionState.lastHermesLatencyMs = latencyMs
        CompanionState.lastHermesError = ""
        CompanionState.bump()
    }

    private fun recordError(what: String) {
        CompanionState.lastHermesError = what.take(80)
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
     * Sends one user message and returns Hermes' reply text, or null on any failure
     * (unreachable, timeout, non-2xx, unparseable) — callers run the offline flow.
     * Blocking: call from a background thread.
     */
    fun chat(
        systemPrompt: String,
        history: List<Turn>,
        userText: String,
        recordDiagnostics: Boolean = true,
    ): String? {
        val base = Prefs.hermesUrl.trimEnd('/')
        val startedAt = System.currentTimeMillis()
        return try {
            val res = Net.request(
                "$base/chat/completions",
                method = "POST",
                headers = mapOf("Content-Type" to "application/json"),
                body = payload(systemPrompt, history, userText, stream = false).toString(),
                timeoutMs = 25_000,
            )
            if (res.code !in 200..299) {
                Log.w(TAG, "Hermes replied ${res.code}")
                if (recordDiagnostics) recordError("HTTP ${res.code}")
                return null
            }
            val content = JSONObject(res.body)
                .getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content")
            val out = content.trim().ifEmpty { null }
            if (out != null && recordDiagnostics) recordOk(System.currentTimeMillis() - startedAt)
            out
        } catch (e: Exception) {
            Log.w(TAG, "Hermes unreachable: ${e.message}")
            if (recordDiagnostics) recordError(e.message ?: e.javaClass.simpleName)
            null
        }
    }

    /**
     * Streaming variant: POSTs with stream=true and reads the SSE feed, invoking
     * [onSentence] (on this calling thread) with sentence-sized chunks as they
     * complete — a chunk is emitted at a sentence boundary (. ! ?) once it holds
     * at least ~40 characters, so TTS gets speakable pieces early without chopping
     * every tiny sentence. Returns the full accumulated reply, or the partial text
     * if the connection dropped mid-stream, or null if the request failed before
     * any content arrived. Blocking: background thread.
     */
    fun chatStream(
        systemPrompt: String,
        history: List<Turn>,
        userText: String,
        onSentence: (String) -> Unit,
    ): String? {
        val base = Prefs.hermesUrl.trimEnd('/')
        val startedAt = System.currentTimeMillis()
        var conn: HttpURLConnection? = null
        try {
            conn = URL("$base/chat/completions").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = 60_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("User-Agent", "ClearDash/3.1 (Android)")
            conn.outputStream.use {
                it.write(payload(systemPrompt, history, userText, stream = true).toString().toByteArray(Charsets.UTF_8))
            }
            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "Hermes stream replied ${conn.responseCode}")
                recordError("HTTP ${conn.responseCode} (stream)")
                return null
            }
            val full = StringBuilder()
            val pending = StringBuilder()
            val reader = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
            var sawContent = false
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
                sawContent = true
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
            val rest = pending.toString().trim()
            if (rest.isNotEmpty()) onSentence(rest)
            if (!sawContent) {
                recordError("Empty stream")
                return null
            }
            recordOk(System.currentTimeMillis() - startedAt)
            return full.toString().trim().ifEmpty { null }
        } catch (e: Exception) {
            Log.w(TAG, "Hermes stream failed: ${e.message}")
            recordError(e.message ?: e.javaClass.simpleName)
            // Partial text (if any was accumulated before the drop) is lost to this
            // scope — callers treat null as "try the plain chat path".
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

    /** Cheap liveness probe for the offline retry loop. Blocking: background thread. */
    fun ping(): Boolean {
        val base = Prefs.hermesUrl.trimEnd('/')
        return try {
            Net.request("$base/models", timeoutMs = 8_000).code in 200..299
        } catch (_: Exception) {
            false
        }
    }
}
