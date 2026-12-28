package io.github.ealang.agentrelay.telegram

/** Offset is into the original Kotlin string, never a byte or a Telegram entity offset. */
internal data class TelegramPart(val text: String, val nextOffset: Int?) {
    companion object {
        // TDLib's default message_text_length_max, in Unicode code points.
        private const val LIMIT = 4096

        /** Prefer a sentence or word boundary near the end; never split a surrogate pair. */
        fun next(text: String, start: Int, signature: String): TelegramPart? {
            val suffix = if (signature.isEmpty()) "" else "\n$signature"
            val room = LIMIT - suffix.codePointCount(0, suffix.length)
            if (room < 1) return null

            // Preserve short messages exactly, including original formatting.
            if (start == 0 && text.length <= 2 * room && text.codePointCount(0, text.length) <= room) {
                return TelegramPart(text + suffix, null)
            }

            // Bound the lookahead and don't send standalone whitespace between parts.
            val end = text.indexOfLast { !it.isWhitespace() } + 1
            var from = start
            while (from < end && text[from].isWhitespace()) from++
            require(from < end)
            val window = from + minOf(end - from, 2 * LIMIT + 1)
            val count = text.codePointCount(from, window)
            if (count <= room && window == end) {
                return TelegramPart(text.substring(from, end) + suffix, null)
            }

            // Leave some prose with the signature even if the text alone would fit.
            val capacity = if (count > LIMIT) LIMIT else maxOf(count / 2, count - room)
            val hardEnd = text.offsetByCodePoints(from, capacity)
            val searchFrom = from + (hardEnd - from) * 3 / 4
            var cut = -1
            for (i in hardEnd downTo maxOf(searchFrom, from + 1)) {
                if (!text[i].isWhitespace()) continue
                if (text[i - 1] in ".!?。！？" || text[i] == '\n') {
                    cut = i
                    break
                }
                if (cut < 0) cut = i
            }
            if (cut < 0) cut = hardEnd
            return TelegramPart(text.substring(from, cut).trimEnd(), cut)
        }
    }
}
