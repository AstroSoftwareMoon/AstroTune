package com.opentune.data.lyrics

import java.text.Normalizer

/**
 * Puts back the spaces a source lost ("Yhoy,otrodíaenlaplazadelpueblotirao").
 * Some send whole lines run together, others the pieces of each line with
 * nothing between them, where a piece can be a word or a syllable of one. The
 * other sources' copies of the song say where its words really begin; failing
 * those, the words the song itself and the language use do.
 */
internal object LyricsSpacing {
    /** This many letters with no space among them aren't one word. */
    private const val LONG_RUN = 18
    /** Pieces of a line this long with no space among them have lost it. */
    private const val LONG_LINE = 16
    private const val LONGEST_WORD = 22

    /** Whether [text] has words run together: a longer run of letters than any word, in a script that puts spaces between them. */
    fun runTogether(text: String): Boolean = text.split(SPACES).any { token ->
        token.length >= LONG_RUN && '-' !in token && '/' !in token && !HELD.containsMatchIn(token) &&
            token.count { it.isLetter() } >= LONG_RUN && usesSpaces(token)
    }

    /** Whether a good part of [lyrics] came run together, as the source sent them. */
    fun glued(lyrics: Lyrics): Boolean {
        val lines = when (lyrics) {
            is Lyrics.Plain -> lyrics.text.lines().filter { it.isNotBlank() }.map { runTogether(it) }
            is Lyrics.Synced -> lyrics.lines.map { runTogether(it.text) && (it.words.size < 2 || it.words.none { w -> w.text.any(Char::isWhitespace) }) }
        }
        val bad = lines.count { it }
        return bad >= 2 && bad * 6 >= lines.size || (bad > 0 && lines.size <= 3)
    }

    /**
     * Lines whose pieces came with nothing between them get a space after each: from the line's
     * own text where it has them, and otherwise when the song has none at all, when several of
     * its lines are plainly run together, or for the one line that is.
     */
    fun spaced(lines: List<LyricLine>): List<LyricLine> {
        fun bare(l: LyricLine) = l.wordSynced && l.words.size >= 2 && l.words.none { w -> w.text.any(Char::isWhitespace) }
        if (lines.none(::bare)) return lines
        fun long(l: LyricLine) = l.words.size >= 3 && l.text.none(Char::isWhitespace) && l.text.count(Char::isLetter) >= LONG_LINE && !HELD.containsMatchIn(l.text) && '-' !in l.text
        val songHasSpaces = lines.any { l -> l.words.any { w -> w.text.trim().any(Char::isWhitespace) || w.text.lastOrNull()?.isWhitespace() == true } || (!bare(l) && l.text.any(Char::isWhitespace)) }
        val spacedScript = usesSpaces(lines.joinToString("") { it.text })
        val lost = !songHasSpaces || lines.count { bare(it) && long(it) } >= 3
        return lines.map { line ->
            if (!bare(line)) return@map line
            realign(line.words, line.text)?.let { return@map line.copy(words = it) }
            if (!spacedScript || !(lost || long(line))) return@map line
            val words = line.words.mapIndexed { i, w -> if (i < line.words.lastIndex) w.copy(text = w.text + " ") else w }
            line.copy(words = words, text = words.joinToString("") { it.text }.trim())
        }
    }

    /** [words] with the spaces [text] has between them, or null when the two don't spell the same thing. */
    private fun realign(words: List<LyricWord>, text: String): List<LyricWord>? {
        if (text.none(Char::isWhitespace)) return null
        var at = 0
        while (at < text.length && text[at].isWhitespace()) at++
        val out = ArrayList<LyricWord>(words.size)
        for (w in words) {
            if (!text.regionMatches(at, w.text, 0, w.text.length, ignoreCase = true)) return null
            at += w.text.length
            var gap = false
            while (at < text.length && text[at].isWhitespace()) { at++; gap = true }
            out += if (gap) w.copy(text = w.text + " ") else w
        }
        return out.takeIf { at >= text.length }
    }

    /**
     * [lyrics], which came run together, with their words told apart: a line another source has
     * takes its spaces from there; any other is split into words the [references], the rest of
     * the song or the language know. A line none of that fits stays as it is. Of [onlyWorst], just
     * the lines plainly run together are touched, and only from another source.
     */
    fun mend(lyrics: Lyrics, references: List<String>, onlyWorst: Boolean = false): Lyrics {
        val good = references.filterNot { it.lines().count(::runTogether) * 6 > it.lines().size }.map(::Reference)
        val own = when (lyrics) {
            is Lyrics.Plain -> lyrics.text
            // Not the lines sent in pieces: theirs may be syllables.
            is Lyrics.Synced -> lyrics.lines.filterNot { it.wordSynced }.joinToString("\n") { it.text }
        }
        val fromSources = good.flatMapTo(HashSet()) { it.words }
        val here = own.split(SPACES).filterNot(::runTogether).mapNotNullTo(HashSet()) { t -> letters(t).takeIf { it.length in 3..12 } }
        // One language at a time: the little words of one cut the longer ones of the other to pieces.
        val vocabularies = if (fromSources.size >= 20) listOf(fromSources + here) else listOf(LyricsWords.spanish, LyricsWords.english).map { it + here + fromSources }
        fun starts(text: String): BooleanArray? {
            if (onlyWorst && !runTogether(text)) return null
            val key = letters(text)
            if (key.isEmpty()) return null
            good.firstNotNullOfOrNull { it.startsIn(key) }?.let { return it }
            if (onlyWorst) return null
            // Pieces that were syllables, with a space after each, are mostly not words either.
            fun broken(v: Set<String>) = text.split(SPACES).map(::letters).filter { it.isNotEmpty() }.let { t -> t.size >= 3 && t.count { it !in v } * 4 >= t.size }
            if (!runTogether(text) && vocabularies.any { !broken(it) }) return null
            return vocabularies.mapNotNull { split(key, it) }.minByOrNull { it.cost }?.starts
        }
        return when (lyrics) {
            is Lyrics.Plain -> lyrics.copy(text = lyrics.text.lines().joinToString("\n") { line ->
                if (!runTogether(line)) line else starts(line)?.let { rebuild(line, it) } ?: line
            })
            is Lyrics.Synced -> lyrics.copy(lines = lyrics.lines.map { line -> starts(line.text)?.let { rebuild(line, it) } ?: line })
        }
    }

    /** A source's text as its letters alone, with where its words begin among them. */
    private class Reference(text: String) {
        private val key: String
        private val begins: BooleanArray
        val words: Set<String>

        init {
            val sb = StringBuilder()
            val at = ArrayList<Boolean>()
            var fresh = true
            for (c in text) {
                if (c.isWhitespace()) { fresh = true; continue }
                val n = letter(c) ?: continue
                sb.append(n)
                at += fresh
                fresh = false
            }
            key = sb.toString()
            begins = at.toBooleanArray()
            words = text.split(SPACES).mapNotNullTo(HashSet()) { t -> letters(t).takeIf { it.isNotEmpty() && it.length <= LONGEST_WORD } }
        }

        /** Where words begin in [line] (its letters alone), when this source has it whole, from one word's start to another's end. */
        fun startsIn(line: String): BooleanArray? {
            var from = key.indexOf(line)
            while (from >= 0) {
                val end = from + line.length
                if (begins[from] && (end == key.length || begins[end])) return begins.copyOfRange(from, end)
                from = key.indexOf(line, from + 1)
            }
            return null
        }
    }

    internal class Cut(val starts: BooleanArray, val cost: Double)

    /**
     * [key] cut into words in [known], the fewest and longest that fit, letters no word covers
     * costing the most; null when too much of it would be left over to believe the cut.
     */
    internal fun split(key: String, known: Set<String>): Cut? {
        val n = key.length
        val cost = DoubleArray(n + 1) { Double.MAX_VALUE }
        val from = IntArray(n + 1)
        val unknown = BooleanArray(n + 1)
        cost[0] = 0.0
        for (i in 0 until n) {
            if (cost[i] == Double.MAX_VALUE) continue
            for (len in 1..minOf(LONGEST_WORD, n - i)) {
                val word = key.substring(i, i + len)
                val isKnown = word in known && (len > 1 || word in SINGLE)
                val c = cost[i] + if (isKnown) (if (len == 1) 2.5 else if (len == 2) 1.8 else 1.0) else 2.5 + 0.8 * len
                if (c < cost[i + len]) { cost[i + len] = c; from[i + len] = i; unknown[i + len] = !isKnown }
            }
        }
        val out = BooleanArray(n)
        var left = 0
        var at = n
        while (at > 0) {
            val start = from[at]
            out[start] = true
            if (unknown[at]) left += at - start
            at = start
        }
        return if (left * 10 <= n * 4 && out.count { it } > 1) Cut(out, cost[n]) else null
    }

    /** [text] with its spaces put where the words of its letters begin. */
    private fun rebuild(text: String, starts: BooleanArray): String = place(text, starts).second

    private fun rebuild(line: LyricLine, starts: BooleanArray): LyricLine {
        val (cuts, text) = place(line.text, starts)
        val pieces = line.words.map { it.text.filterNot(Char::isWhitespace) }
        // Pieces that don't spell the line can't be cut where it is.
        if (!line.wordSynced || pieces.joinToString("") != line.text.filterNot(Char::isWhitespace))
            return line.copy(text = text, words = LrcParser.spreadWords(text, line.startMs, line.endMs), wordSynced = false)
        var at = 0
        val words = line.words.mapIndexed { i, w ->
            val piece = pieces[i]
            val sb = StringBuilder()
            for (c in piece) {
                if (at in cuts && sb.isNotEmpty()) sb.append(' ')
                sb.append(c)
                at++
            }
            if (at in cuts) sb.append(' ')
            w.copy(text = sb.toString())
        }.filter { it.text.isNotBlank() }
        return line.copy(text = text, words = words)
    }

    /**
     * Where spaces go in [text], as places among its characters other than spaces, and the text
     * with them there. Closing punctuation stays with the word before, opening with the one after.
     */
    private fun place(text: String, starts: BooleanArray): Pair<Set<Int>, String> {
        val tight = text.filterNot(Char::isWhitespace)
        val cuts = HashSet<Int>()
        var n = 0
        for (i in tight.indices) {
            if (letter(tight[i]) == null) continue
            if (n in 1 until starts.size && starts[n]) {
                var cut = i
                while (cut > 0 && tight[cut - 1] in OPENING) cut--
                if (cut > 0) cuts += cut
            }
            n++
        }
        val out = StringBuilder()
        for (i in tight.indices) {
            if (i in cuts) out.append(' ')
            out.append(tight[i])
        }
        return cuts to out.toString()
    }

    /** The letters and digits of [text], lower case and without accents. */
    internal fun letters(text: String): String = buildString { for (c in text) letter(c)?.let(::append) }

    private fun letter(c: Char): Char? {
        if (!c.isLetterOrDigit()) return null
        val low = c.lowercaseChar()
        if (low.code < 0x80) return low
        return Normalizer.normalize(low.toString(), Normalizer.Form.NFD).first()
    }

    /** Whether most letters in [text] are in a script written with spaces between words (not Chinese, Japanese, Thai...). */
    fun usesSpaces(text: String): Boolean {
        var spaced = 0
        var unspaced = 0
        for (c in text) {
            if (!c.isLetter()) continue
            when (Character.UnicodeScript.of(c.code)) {
                Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA,
                Character.UnicodeScript.THAI, Character.UnicodeScript.LAO, Character.UnicodeScript.KHMER,
                Character.UnicodeScript.MYANMAR, Character.UnicodeScript.TIBETAN -> unspaced++
                else -> spaced++
            }
        }
        return spaced > unspaced
    }

    private val SPACES = Regex("\\s+")
    /** A letter held ("aaaaah") makes a long run that is one word. */
    private val HELD = Regex("(\\p{L})\\1{3,}", RegexOption.IGNORE_CASE)
    private val SINGLE = setOf("y", "a", "o", "e", "u", "i")
    private const val OPENING = "¿¡([{«“‘\""
}
