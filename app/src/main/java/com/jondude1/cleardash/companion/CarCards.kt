package com.jondude1.cleardash.companion

/**
 * The ghost card grammar for the car, ported from Desk Ghost's DeskCards
 * (which itself adapted Bedside's card model):
 *
 *  • ONE card at a time in the side zone; a new card replaces, never stacks.
 *  • The card IS the reply: its hold is reading time, not a fixed timeout —
 *    14 s + 0.25 s per word, clamped to 15–30 s (DeskCards CardHold,
 *    DESIGN §4.4 numbers verbatim).
 *  • Text wraps into crisp lines: the first sentence is the lead, the rest
 *    wraps as body at ~36–38 chars (DeskCardParser.toLines grammar).
 *  • "Label: value" replies parse into key–value rows for ask-cards.
 */
object CarCards {

    const val MIN_HOLD_MS = 15_000L
    const val MAX_HOLD_MS = 30_000L

    fun holdMs(wordCount: Int): Long =
        (14_000L + 250L * wordCount.coerceAtLeast(0)).coerceIn(MIN_HOLD_MS, MAX_HOLD_MS)

    fun holdMsFor(card: CompCard): Long {
        var words = 0
        fun count(text: String) {
            words += text.split(Regex("\\s+")).count { it.isNotEmpty() }
        }
        count(card.headline)
        count(card.sub)
        card.lines.forEach { count(it) }
        card.rows.forEach { (k, v) -> count(k); count(v) }
        return holdMs(words)
    }

    /** Splits arbitrary text into at most [maxLines] crisp lines (Desk grammar). */
    fun toLines(text: String, maxLines: Int = 3, maxCharsPerLine: Int = 38): List<String> {
        val clean = text
            .replace(Regex("[*_#`>]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isEmpty()) return emptyList()
        val sentences = clean.split(Regex("(?<=[.!?])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val out = ArrayList<String>(maxLines)
        for (s in sentences) {
            if (out.size >= maxLines) break
            if (s.length <= maxCharsPerLine) {
                out.add(s)
            } else {
                val words = s.split(' ')
                var cur = StringBuilder()
                for (w in words) {
                    if (out.size >= maxLines) break
                    if (cur.isNotEmpty() && cur.length + 1 + w.length > maxCharsPerLine) {
                        if (out.size == maxLines - 1) {
                            cur.append(' ').append(w)
                        } else {
                            out.add(cur.toString().trim())
                            cur = StringBuilder(w)
                        }
                    } else {
                        if (cur.isNotEmpty()) cur.append(' ')
                        cur.append(w)
                    }
                }
                if (cur.isNotEmpty() && out.size < maxLines) {
                    val line = cur.toString().trim()
                    out.add(if (line.length > maxCharsPerLine + 4) line.take(maxCharsPerLine + 1).trimEnd() + "…" else line)
                }
            }
        }
        return out.take(maxLines)
    }

    /** Answer-card lines: at most 4 — first sentence is the lead, rest body. */
    fun toAnswerLines(text: String): List<String> = toLines(text, maxLines = 4, maxCharsPerLine = 36)

    private val rowSplitRe = Regex("^\\s*[-•*]?\\s*([^:—-]{2,40})\\s*(?:[:]|—|-)\\s*(.+?)\\s*$")

    /** Parses "Label: value" / "Label — value" lines into at most [maxRows] rows. */
    fun parseRows(replyText: String, maxRows: Int = 5): List<Pair<String, String>> {
        val rows = ArrayList<Pair<String, String>>()
        for (rawLine in replyText.lines()) {
            if (rows.size >= maxRows) break
            val m = rowSplitRe.find(rawLine.trim()) ?: continue
            val label = m.groupValues[1].trim().trimEnd('.', ',')
            val value = m.groupValues[2].trim().trimEnd('.')
            if (label.isNotEmpty() && value.isNotEmpty()) rows.add(label to value)
        }
        return rows
    }
}
