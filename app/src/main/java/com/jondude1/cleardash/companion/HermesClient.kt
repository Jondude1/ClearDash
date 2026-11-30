package com.jondude1.cleardash.companion

import android.util.Log
import com.jondude1.cleardash.data.Net
import com.jondude1.cleardash.data.Prefs
import org.json.JSONArray
import org.json.JSONObject

/**
 * Talks to Hermes — the one brain every Atlas surface shares (Jon's Hermes-only rule).
 * Hermes exposes an OpenAI-compatible chat endpoint on the home tailnet; ClearDash is
 * just another client of it, with a car-scoped system prompt (see Companion).
 */
object HermesClient {
    private const val TAG = "HermesClient"

    /** One past exchange, oldest first. */
    data class Turn(val user: String, val assistant: String)

    /**
     * Sends one user message and returns Hermes' reply text, or null on any failure
     * (unreachable, timeout, non-2xx, unparseable) — callers run the offline flow.
     * Blocking: call from a background thread.
     */
    fun chat(systemPrompt: String, history: List<Turn>, userText: String): String? {
        val base = Prefs.hermesUrl.trimEnd('/')
        val payload = JSONObject().apply {
            put("model", "hermes")
            val msgs = JSONArray()
            msgs.put(JSONObject().put("role", "system").put("content", systemPrompt))
            for (t in history) {
                msgs.put(JSONObject().put("role", "user").put("content", t.user))
                msgs.put(JSONObject().put("role", "assistant").put("content", t.assistant))
            }
            msgs.put(JSONObject().put("role", "user").put("content", userText))
            put("messages", msgs)
        }
        return try {
            val res = Net.request(
                "$base/chat/completions",
                method = "POST",
                headers = mapOf("Content-Type" to "application/json"),
                body = payload.toString(),
                timeoutMs = 25_000,
            )
            if (res.code !in 200..299) {
                Log.w(TAG, "Hermes replied ${res.code}")
                return null
            }
            val content = JSONObject(res.body)
                .getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content")
            content.trim().ifEmpty { null }
        } catch (e: Exception) {
            Log.w(TAG, "Hermes unreachable: ${e.message}")
            null
        }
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
