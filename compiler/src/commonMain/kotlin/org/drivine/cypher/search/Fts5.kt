package org.drivine.cypher.search

import org.drivine.cypher.text.SearchText

/**
 * The words a SQLite FTS5 index of a full-text index holds, and the query that asks it, so that FTS5 finds exactly the nodes
 * a term's expression ([TextQuery]) matches (liberation-data/drivine-cypher-spec#834).
 *
 * FTS5's own tokenizers split and fold text otherwise than [TextQuery] does, so the index is never given the text. It is
 * given [words]: the text's words as [TextQuery] reads them, each as a token none of FTS5's tokenizers splits or folds, the
 * lower-case hex of its UTF-8. A term's words are written so too ([token]), so a word's token is matched whole, and the
 * start of a word, a prefix term, is the start of its token: hex takes four bits a character, so a prefix of a word's
 * bytes is a prefix of its token exactly (base32's five bits a character make it one only at five bytes).
 */
internal object Fts5 {

    /** [text]'s words, lower-cased as a term's are, each as its [token], separated by spaces: what the index holds of a node. */
    fun words(text: String): String = TextQuery.words(SearchText.lowercase(text)).joinToString(" ") { token(it) }

    /** [word] as the index holds it: the lower-case hex of its UTF-8. */
    fun token(word: String): String {
        val bytes = word.encodeToByteArray()
        val hex = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val b = byte.toInt() and 0xFF
            hex.append(HEX[b shr 4]).append(HEX[b and 0xF])
        }
        return hex.toString()
    }

    /**
     * The longest token FTS5 keeps whole, in bytes (`FTS5_MAX_TOKEN_SIZE`): it keeps the first 32,768 bytes of a longer
     * one, as it is written and as it is asked, so the index holds a word of more than half as many bytes cut.
     */
    const val LONGEST_TOKEN = 32768

    /**
     * Whether the index answers for [word] as a term's expression does: its [token] shorter than [LONGEST_TOKEN], so never
     * the same as a longer word's, cut. A word of 16,384 bytes or more is counted in the text.
     */
    fun asks(word: String): Boolean = word.encodeToByteArray().size * 2 < LONGEST_TOKEN

    private const val HEX = "0123456789abcdef"
}
