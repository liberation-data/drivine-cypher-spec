package org.drivine.cypher.text

/**
 * The calls on text a full-text query's reading makes of Java (`org.drivine.cypher.search.TextQuery`), as Neo4j's JVM gives
 * them, on every target alike, the JVM's too: [CommonUnicode], from the tables `gen/UnicodeData.java` writes on Neo4j's own
 * JVM. Read from the JVM a library runs on, they would be of that JDK's Unicode release, and a text written by one library
 * would be read otherwise by another (liberation-data/drivine-cypher-spec#939).
 */
internal object SearchText {

    /** Whether [cp] is in a word: Java's `\p{IsAlphabetic}`, `\p{Nd}` or `_`, as the query's `[^\p{IsAlphabetic}\p{Nd}_]` reads it. */
    fun isWordChar(cp: Int): Boolean = CommonUnicode.isWordChar(cp)

    /** As `Character.isLetter`, `isDigit`, or a letter number, a non-spacing or a spacing mark: Oracle's `[[:alnum:]]` as measured. */
    fun isOracleAlnum(cp: Int): Boolean = CommonUnicode.isOracleAlnum(cp)

    /** As Java's `String.toLowerCase(Locale.ROOT)` on Neo4j's JVM: what Neo4j's `toLower()` gives. */
    fun lowercase(text: String): String = CommonUnicode.lowercase(text)

    /** As Java's `String.toUpperCase(Locale.ROOT)` on Neo4j's JVM: what Neo4j's `toUpper()` gives. */
    fun uppercase(text: String): String = CommonUnicode.uppercase(text)

    /**
     * Which tables a text's words are read by: the feature release of the JDK they were written on ([tablesRelease]), then
     * the first 16 hexadecimal digits of the SHA-256 of the tables of a word's characters, of lower case and of the final
     * sigma (`UnicodeTables`), as `25:…`. An FTS5 index's record keeps the version its words were read by, and a search reads
     * them again where its release is earlier, or the same and its tables other, as when Neo4j's JDK moves to another
     * Unicode release; never where it is later, so a library of an earlier version sharing the store leaves a later one's
     * words as they are (liberation-data/drivine-cypher-spec#940).
     */
    val tablesVersion: String by lazy {
        val tables = listOf(UnicodeTables.WORD, UnicodeTables.LOWER, UnicodeTables.CASED, UnicodeTables.BREAK_CLASSES).joinToString("\n")
        "$tablesRelease:" + org.drivine.cypher.json.sha256(tables.encodeToByteArray()).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }.take(16)
    }

    /** The feature release of the JDK the tables were written on: a later one's Unicode is later. */
    val tablesRelease: Int get() = UnicodeTables.JDK_RELEASE

    /** The code points of [text], a lone surrogate as itself, as Java's `codePoints()` gives them. */
    fun codePoints(text: String): IntArray = CommonUnicode.codePoints(text)
}
