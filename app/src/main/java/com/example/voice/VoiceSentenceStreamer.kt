package com.example.voice

/**
 * Splits a progressively streaming LLM response into ready-to-speak natural phrases
 * so Gemini Natural Voice starts speaking the very first opening clause immediately
 * while later sentences are still streaming from the model.
 */
class VoiceSentenceStreamer(
    private val minSentenceChars: Int = 5,
    private val firstClauseMinChars: Int = 16
) {
    private var emittedCount = 0
    private var lastPrefix = ""
    private var emittedAnyChunk = false

    fun extractReadySentences(accumulated: String): List<String> {
        if (accumulated.isBlank()) return emptyList()

        // Guard against failover resetting the accumulated buffer
        if (accumulated.length < emittedCount ||
            (emittedCount > 0 && !accumulated.startsWith(lastPrefix.take(minOf(lastPrefix.length, 16))))
        ) {
            if (emittedCount > 0) {
                return emptyList()
            }
            emittedCount = 0
        }

        val pending = accumulated.substring(emittedCount)
        if (pending.isBlank()) return emptyList()

        val ready = mutableListOf<String>()
        var cursor = 0
        var i = 0
        while (i < pending.length) {
            val ch = pending[i]
            val isSentenceBoundary = ch == '।' || ch == '?' || ch == '!' || ch == '\n' ||
                (ch == '.' && (i + 1 >= pending.length || pending[i + 1].isWhitespace()))
            val isFirstClauseBoundary = !emittedAnyChunk && ready.isEmpty() &&
                (ch == ',' || ch == ';' || ch == '—' || ch == '–' || ch == ':')

            if (isSentenceBoundary) {
                val candidateRaw = pending.substring(cursor, i + 1)
                val cleaned = cleanForSpeech(candidateRaw)
                if (cleaned.length >= minSentenceChars) {
                    ready.add(cleaned)
                    cursor = i + 1
                    emittedAnyChunk = true
                }
            } else if (isFirstClauseBoundary) {
                val candidateRaw = pending.substring(cursor, i + 1)
                val cleaned = cleanForSpeech(candidateRaw)
                if (cleaned.length >= firstClauseMinChars) {
                    ready.add(cleaned)
                    cursor = i + 1
                    emittedAnyChunk = true
                }
            }
            i++
        }

        if (cursor > 0) {
            emittedCount += cursor
            lastPrefix = accumulated.substring(0, emittedCount)
        }
        return ready
    }

    fun flushRemaining(finalText: String): String? {
        if (finalText.isBlank()) return null
        if (finalText.length <= emittedCount) return null
        val tail = cleanForSpeech(finalText.substring(emittedCount))
        emittedCount = finalText.length
        lastPrefix = finalText
        if (tail.isNotBlank()) emittedAnyChunk = true
        return tail.takeIf { it.isNotBlank() }
    }

    fun reset() {
        emittedCount = 0
        lastPrefix = ""
        emittedAnyChunk = false
    }

    private fun cleanForSpeech(raw: String): String = raw
        .replace(Regex("[*`#>]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
}
