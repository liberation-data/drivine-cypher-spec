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

    /** The code points of [text], a lone surrogate as itself, as Java's `codePoints()` gives them. */
    fun codePoints(text: String): IntArray = CommonUnicode.codePoints(text)
}
