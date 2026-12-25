package com.miss.ga.data.util

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight

data class TextMatchSpan(
    val start: Int,
    val end: Int // exclusive
)

object SearchTextUtils {

    private const val ZWNJ = '\u200C'
    private const val ZWJ = '\u200D'
    private const val TATWEEL = '\u0640'
    private const val SOFT_HYPHEN = '\u00AD'
    private const val NBSP = '\u00A0'
    private const val MAX_LIKE_VARIANTS = 12
    private const val MAX_RECENT_SEARCHES = 10
    private val WHITESPACE_RUN_REGEX = Regex("\\s+")

    private class NormalizedText(
        val value: String,
        val origStarts: IntArray,
        val origEnds: IntArray
    )

    private fun normalizeChar(ch: Char): Char? {
        return when (ch) {
            // Persian & Arabic-Indic digits -> ASCII
            in '۰'..'۹' -> ('0' + (ch - '۰'))
            in '٠'..'٩' -> ('0' + (ch - '٠'))
            // Arabic -> Persian letters & common equivalence forms
            'ي', 'ى', 'ێ' -> 'ی'
            'ك' -> 'ک'
            'أ', 'إ', 'ٱ', 'آ' -> 'ا'
            'ة', 'ۀ' -> 'ه'
            'ؤ' -> 'و'
            // Tatweel & Arabic diacritics (harakat)
            TATWEEL, SOFT_HYPHEN -> null
            in '\u064B'..'\u065F', '\u0670', in '\u06D6'..'\u06ED' -> null
            // Non-breaking space -> regular space
            NBSP -> ' '
            else -> ch.lowercaseChar()
        }
    }

    private fun normalizeWithMap(input: String, stripZwnj: Boolean, collapseSpaces: Boolean): NormalizedText {
        val sb = StringBuilder(input.length)
        val starts = IntArray(input.length)
        val ends = IntArray(input.length)
        var outLen = 0
        var prevWasSpace = false

        for (i in input.indices) {
            val raw = input[i]
            val mapped = when {
                raw == ZWNJ || raw == ZWJ -> if (stripZwnj) null else ' '
                raw.isWhitespace() -> ' '
                else -> normalizeChar(raw)
            } ?: continue

            if (mapped == ' ') {
                if (collapseSpaces && prevWasSpace) {
                    // Extend previous space end index so highlighting stays contiguous if matched
                    if (outLen > 0) ends[outLen - 1] = i + 1
                    continue
                }
                prevWasSpace = true
            } else {
                prevWasSpace = false
            }

            sb.append(mapped)
            starts[outLen] = i
            ends[outLen] = i + 1
            outLen++
        }

        return NormalizedText(
            value = sb.toString(),
            origStarts = starts.copyOf(outLen),
            origEnds = ends.copyOf(outLen)
        )
    }

    fun normalize(input: String): String {
        return normalizeWithMap(input.trim(), stripZwnj = false, collapseSpaces = true).value
    }

    fun containsNormalized(text: String, query: String): Boolean {
        val trimmedQuery = query.trim()
        if (trimmedQuery.isEmpty()) return false
        return findMatchSpans(text, trimmedQuery).isNotEmpty()
    }

    /**
     * Finds all matching spans in [text] for [query], returning sorted non-overlapping
     * [TextMatchSpan] ranges with indices referring directly to the original [text].
     *
     * Handles:
     * - Case-insensitive matching without multi-char lowercase offset bugs (e.g. Turkish 'İ')
     * - Persian/Arabic letter normalization (ی/ي, ک/ك, آ/أ/إ/ا, ة/ۀ/ه, diacritics, tatweel)
     * - Persian/Arabic-Indic/Latin digits equivalence
     * - ZWNJ (half-space) equivalence with space or joined forms
     */
    fun findMatchSpans(text: String, query: String): List<TextMatchSpan> {
        val trimmedQuery = query.trim()
        if (text.isEmpty() || trimmedQuery.isEmpty()) return emptyList()

        // Pass 1: ZWNJ folded to space, consecutive spaces collapsed
        val normText = normalizeWithMap(text, stripZwnj = false, collapseSpaces = true)
        val normQuery = normalizeWithMap(trimmedQuery, stripZwnj = false, collapseSpaces = true).value
        if (normQuery.isEmpty()) return emptyList()

        val spans = collectSpans(normText, normQuery)
        if (spans.isNotEmpty()) return spans

        // Pass 2: if ZWNJ/ZWJ is involved (e.g. "میشود" vs "می‌شود"), retry with ZWNJ/ZWJ stripped
        if (text.indexOf(ZWNJ) >= 0 || text.indexOf(ZWJ) >= 0 || trimmedQuery.indexOf(ZWNJ) >= 0 || trimmedQuery.indexOf(ZWJ) >= 0) {
            val strippedText = normalizeWithMap(text, stripZwnj = true, collapseSpaces = true)
            val strippedQuery = normalizeWithMap(trimmedQuery, stripZwnj = true, collapseSpaces = true).value
            if (strippedQuery.isNotEmpty()) {
                val zwnjSpans = collectSpans(strippedText, strippedQuery)
                if (zwnjSpans.isNotEmpty()) return zwnjSpans
            }
        }

        // Pass 3: allow space-separated Persian/Arabic prefix or compound query (e.g. "می شود")
        // to match joined form ("میشود") without collapsing ordinary spaces between Latin words.
        if (normQuery.indexOf(' ') >= 0 && containsArabicOrPersianScript(trimmedQuery)) {
            val strippedText = normalizeWithMap(text, stripZwnj = true, collapseSpaces = true)
            val collapsedQuery = normQuery.replace(" ", "")
            if (collapsedQuery.isNotEmpty()) {
                val compactSpans = collectSpans(strippedText, collapsedQuery)
                if (compactSpans.isNotEmpty()) return compactSpans
            }
        }

        return emptyList()
    }

    private fun collectSpans(normText: NormalizedText, normQuery: String): List<TextMatchSpan> {
        if (normText.value.isEmpty() || normQuery.isEmpty()) return emptyList()
        val results = mutableListOf<TextMatchSpan>()
        var searchFrom = 0
        while (searchFrom <= normText.value.length - normQuery.length) {
            val idx = normText.value.indexOf(normQuery, startIndex = searchFrom)
            if (idx == -1) break
            val endNormIdx = idx + normQuery.length - 1
            val origStart = normText.origStarts[idx]
            val origEnd = normText.origEnds[endNormIdx]
            if (origStart < origEnd) {
                if (results.isNotEmpty() && origStart <= results.last().end) {
                    val prev = results.removeAt(results.lastIndex)
                    results.add(TextMatchSpan(prev.start, maxOf(prev.end, origEnd)))
                } else {
                    results.add(TextMatchSpan(origStart, origEnd))
                }
            }
            searchFrom = idx + normQuery.length
        }
        return results
    }

    /**
     * Escapes SQLite LIKE special characters (`\`, `%`, `_`) using `\` as the escape character.
     */
    fun escapeLikePattern(query: String): String {
        val sb = StringBuilder(query.length + 4)
        for (ch in query) {
            when (ch) {
                '\\', '%', '_' -> {
                    sb.append('\\')
                    sb.append(ch)
                }
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun containsArabicOrPersianScript(input: String): Boolean {
        return input.any { it in '\u0600'..'\u06FF' || it in '\uFB50'..'\uFDFF' || it in '\uFE70'..'\uFEFF' }
    }

    private fun stripDiacriticsAndTatweel(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            val skip = ch == TATWEEL || ch == SOFT_HYPHEN ||
                ch in '\u064B'..'\u065F' || ch == '\u0670' || ch in '\u06D6'..'\u06ED'
            if (!skip) sb.append(ch)
        }
        return sb.toString()
    }

    private fun replaceWordInitialAlefWithMadda(input: String): String {
        val sb = StringBuilder(input.length)
        for (i in input.indices) {
            val ch = input[i]
            val atWordStart = i == 0 || input[i - 1].isWhitespace() || input[i - 1] == ZWNJ
            if (ch == 'ا' && atWordStart) {
                sb.append('آ')
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Generates a small deduplicated list of query variants for SQLite LIKE queries so
     * Persian/Arabic letter forms, diacritics, digits (Latin/Persian/Arabic-Indic), and
     * ZWNJ variations are found by the provider.
     */
    fun buildLikeVariants(query: String): List<String> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        val variants = LinkedHashSet<String>()
        variants.add(trimmed)

        val noDiacritics = stripDiacriticsAndTatweel(trimmed)
        if (noDiacritics.isNotEmpty()) variants.add(noDiacritics)

        val persianLetters = noDiacritics
            .replace('ي', 'ی')
            .replace('ى', 'ی')
            .replace('ێ', 'ی')
            .replace('ك', 'ک')
            .replace('ة', 'ه')
            .replace('ۀ', 'ه')
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('ٱ', 'ا')
            .replace('آ', 'ا')
            .replace('ؤ', 'و')
        variants.add(persianLetters)

        val arabicLetters = persianLetters
            .replace('ی', 'ي')
            .replace('ک', 'ك')
        variants.add(arabicLetters)

        val latinDigits = PhoneNumberKeys.toLatinDigits(persianLetters)
        variants.add(latinDigits)

        val persianDigits = toPersianDigits(latinDigits)
        variants.add(persianDigits)

        val arabicIndicDigits = toArabicIndicDigits(latinDigits)
        variants.add(arabicIndicDigits)

        if (noDiacritics.indexOf(ZWNJ) >= 0) {
            variants.add(persianLetters.replace(ZWNJ, ' '))
            variants.add(persianLetters.replace(ZWNJ.toString(), ""))
        } else if (noDiacritics.indexOf(' ') >= 0) {
            variants.add(persianLetters.replace(' ', ZWNJ))
        }

        // Cover common Persian words typed with plain Alef instead of Alef-Madda (e.g. "اماده" -> "آماده")
        val alefMaddaVariant = replaceWordInitialAlefWithMadda(persianLetters)
        if (alefMaddaVariant != persianLetters) {
            variants.add(alefMaddaVariant)
        }

        // Also cover Arabic letter forms with Latin digits and Persian digits with ZWNJ
        variants.add(PhoneNumberKeys.toLatinDigits(arabicLetters))
        if (noDiacritics.indexOf(ZWNJ) >= 0 && persianDigits != persianLetters) {
            variants.add(persianDigits.replace(ZWNJ, ' '))
            variants.add(persianDigits.replace(ZWNJ.toString(), ""))
        } else if (noDiacritics.indexOf(' ') >= 0 && persianDigits != persianLetters) {
            variants.add(persianDigits.replace(' ', ZWNJ))
        }

        return variants.filter { it.isNotEmpty() }.take(MAX_LIKE_VARIANTS)
    }

    fun toPersianDigits(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                in '0'..'9' -> sb.append(('۰' + (ch - '0')))
                in '٠'..'٩' -> sb.append(('۰' + (ch - '٠')))
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun toArabicIndicDigits(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                in '0'..'9' -> sb.append(('٠' + (ch - '0')))
                in '۰'..'۹' -> sb.append(('٠' + (ch - '۰')))
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Extracts a readable excerpt window centered around the first match in [body],
     * adding leading/trailing ellipses when truncated so the keyword is always visible.
     */
    fun extractSnippetWindow(
        body: String,
        query: String,
        maxChars: Int = 110,
        leadingContext: Int = 36
    ): String {
        val normalizedBody = body.replace(WHITESPACE_RUN_REGEX, " ").trim()
        if (normalizedBody.length <= maxChars || query.isBlank()) return normalizedBody

        val spans = findMatchSpans(normalizedBody, query)
        val firstMatch = spans.firstOrNull()
        if (firstMatch == null || firstMatch.end <= maxChars - 12) {
            return normalizedBody.take(maxChars).trimEnd() + "…"
        }

        val start = (firstMatch.start - leadingContext).coerceAtLeast(0)
        val end = (start + maxChars).coerceAtMost(normalizedBody.length)
        var actualStart = if (end == normalizedBody.length) {
            (end - maxChars).coerceAtLeast(0)
        } else {
            start
        }
        if (actualStart > 0) {
            // Try to snap to a nearby whitespace boundary for cleaner readability
            val spaceIdx = normalizedBody.indexOf(' ', startIndex = actualStart)
            if (spaceIdx in actualStart..(actualStart + 14) && spaceIdx < firstMatch.start) {
                actualStart = spaceIdx + 1
            }
        }

        val slice = normalizedBody.substring(actualStart, end).trim()
        val prefix = if (actualStart > 0) "…" else ""
        val suffix = if (end < normalizedBody.length) "…" else ""
        return "$prefix$slice$suffix"
    }

    /**
     * Builds an [AnnotatedString] highlighting all normalized matches for [query].
     */
    fun buildHighlightedText(
        text: String,
        query: String,
        highlightColor: Color,
        highlightBackground: Color = highlightColor.copy(alpha = 0.2f),
        fontWeight: FontWeight = FontWeight.ExtraBold
    ): AnnotatedString {
        if (query.isBlank() || text.isEmpty()) return AnnotatedString(text)
        val spans = findMatchSpans(text, query)
        if (spans.isEmpty()) return AnnotatedString(text)

        return buildAnnotatedString {
            append(text)
            val style = SpanStyle(
                color = highlightColor,
                fontWeight = fontWeight,
                background = highlightBackground
            )
            for (span in spans) {
                if (span.start in 0 until span.end && span.end <= text.length) {
                    addStyle(style = style, start = span.start, end = span.end)
                }
            }
        }
    }

    /**
     * Layers search highlights onto an existing [AnnotatedString] while preserving
     * existing styles and clickable [androidx.compose.ui.text.LinkAnnotation]s.
     */
    fun applySearchHighlights(
        source: AnnotatedString,
        query: String,
        highlightBackground: Color,
        highlightTextColor: Color? = null,
        highlightFontWeight: FontWeight? = FontWeight.Bold
    ): AnnotatedString {
        if (query.isBlank() || source.text.isEmpty()) return source
        val spans = findMatchSpans(source.text, query)
        if (spans.isEmpty()) return source

        return buildAnnotatedString {
            append(source)
            val style = SpanStyle(
                background = highlightBackground,
                color = highlightTextColor ?: Color.Unspecified,
                fontWeight = highlightFontWeight
            )
            for (span in spans) {
                if (span.start in 0 until span.end && span.end <= source.text.length) {
                    addStyle(style = style, start = span.start, end = span.end)
                }
            }
        }
    }

    /**
     * Updates a recent-searches list: trims, ignores queries shorter than 2 chars,
     * deduplicates case-insensitively (moving latest to front), and caps at [maxItems].
     */
    fun addRecentSearch(
        existing: List<String>,
        query: String,
        maxItems: Int = MAX_RECENT_SEARCHES
    ): List<String> {
        val trimmed = query.trim()
        if (trimmed.length < 2) return existing
        val normNew = normalize(trimmed)
        val filtered = existing.filter { normalize(it) != normNew }
        return (listOf(trimmed) + filtered).take(maxItems)
    }

    /**
     * Serializes recent searches safely using ASCII unit separator (`\u001F`).
     */
    fun serializeRecentSearches(items: List<String>): String {
        return items.joinToString("\u001F") { it.replace("\u001F", " ") }
    }

    fun deserializeRecentSearches(raw: String?): List<String> {
        if (raw.isNullOrEmpty()) return emptyList()
        return raw.split("\u001F").map { it.trim() }.filter { it.isNotEmpty() }
    }
}
