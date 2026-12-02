package com.jondude1.cleardash.companion

import com.jondude1.cleardash.data.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Post-conversation summaries to Hermes (Jon, 2026-12-02).
 *
 * Live conversation stays on the fast car-brain lane; Hermes is memory of
 * record. So when a conversation closes — and again at drive end — the
 * talk itself is summarized (2–4 sentences: topics, decisions) and handed
 * to Hermes. ("Remember this" captures are separate and verbatim; this is
 * the conversation, digested.)
 *
 * Delivery uses the captures channel's discipline exactly: a persistent
 * on-device queue (Prefs), delivered to Hermes via chatHermes with an
 * ingest prompt, one at a time, stopping at the first failure so nothing
 * is lost offline — the rest retry on a later tick or a later drive.
 * Every delivered summary is explicitly marked as a conversation summary
 * from the car.
 */
object ConversationSummaries {

    data class Pending(val at: Long, val text: String)

    fun pending(): List<Pending> {
        val out = mutableListOf<Pending>()
        try {
            val arr = JSONArray(Prefs.pendingSummariesJson)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out += Pending(o.getLong("at"), o.getString("text"))
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun save(list: List<Pending>) {
        val arr = JSONArray()
        for (p in list) arr.put(JSONObject().put("at", p.at).put("text", p.text))
        Prefs.pendingSummariesJson = arr.toString()
    }

    fun enqueue(text: String) {
        val clean = text.trim()
        if (clean.isBlank()) return
        save(pending() + Pending(System.currentTimeMillis(), clean))
    }

    /**
     * Delivers queued summaries to Hermes — ALWAYS Hermes (memory of
     * record), never the conversation lane. Returns how many landed.
     * Blocking: IO thread.
     */
    fun deliverPending(): Int {
        var delivered = 0
        for (p in pending()) {
            val when_ = SimpleDateFormat("EEEE h:mm a", Locale.US).format(Date(p.at))
            val reply = HermesClient.chatHermes(
                "You are Atlas's long-term memory ingest. The following is a CONVERSATION " +
                    "SUMMARY FROM THE CAR (ClearDash) — a digest of a spoken conversation " +
                    "between Jon and Atlas while driving, NOT a verbatim note. Store it in " +
                    "long-term memory as a car conversation summary, then reply with exactly SAVED.",
                emptyList(),
                "[Car conversation summary · $when_] ${p.text}",
                recordDiagnostics = false,
            )
            if (reply == null) break // still offline — keep the rest queued
            save(pending().filter { it.at != p.at || it.text != p.text })
            Prefs.summariesDelivered = Prefs.summariesDelivered + 1
            delivered++
        }
        return delivered
    }
}
