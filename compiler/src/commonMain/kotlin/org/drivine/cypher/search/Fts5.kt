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

    private const val HEX = "0123456789abcdef"
}
