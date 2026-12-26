package org.drivine.cypher.text

/**
 * A map's key as `toString()` writes it in a map's text, as Neo4j writes it (`org.neo4j.util.Stringifier.backtick`,
 * liberation-data/drivine-cypher-spec#966): as it is where it is an identifier in every Cypher version Neo4j reads, else
 * between backticks, a backtick in it doubled and a backslash written as the six characters `\u005c`. A key is an identifier
 * where its first character starts one and each after it may follow, by the tables measured in Neo4j's own classes
 * ([CommonUnicode.isIdentifierStart], [CommonUnicode.isIdentifierPart]); those hold no character past the Basic Multilingual
 * Plane, so a key with one is always quoted, as Neo4j quotes it. The empty key is quoted too: ``` `` ```.
 */
internal object MapKeyText {

    fun of(key: String): String = if (isIdentifier(key)) key else "`" + key.replace("\\", "\\u005c").replace("`", "``") + "`"

    /** The ranges of code points a key may start with, unquoted, as the tables hold them: for the stores' own functions. */
    val startRanges: List<IntRange> by lazy { ranges(UnicodeTables.IDENTIFIER_START) }

    /** The ranges of code points a key may hold after its first, unquoted. */
    val partRanges: List<IntRange> by lazy { ranges(UnicodeTables.IDENTIFIER_PART) }

    private fun ranges(table: String): List<IntRange> = table.split(' ').filter { it.isNotEmpty() }.map { range ->
        range.substringBefore('-').toInt(16)..range.substringAfter('-').toInt(16)
    }

    fun isIdentifier(key: String): Boolean {
        if (key.isEmpty()) return false
        val cps = CommonUnicode.codePoints(key)
        return CommonUnicode.isIdentifierStart(cps[0]) && (1 until cps.size).all { CommonUnicode.isIdentifierPart(cps[it]) }
    }
}
