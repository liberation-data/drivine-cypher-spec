package org.drivine.cypher

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A text that holds a NUL (U+0000) starts and ends as Neo4j reads it, which counts a NUL as any other character: SQLite's
 * `length()` and `substr()` of a text stop at its first NUL, so `STARTS WITH` and `ENDS WITH` a text that held one kept nothing
 * (liberation-data/drivine-cypher-spec#927). Compared by their bytes, the texts' NULs are counted. The rows are Neo4j
 * 2026.10.1's, and Oracle 23.26 gives the same; Postgres stores no NUL in a text.
 */
class SqliteNulTextTest {
    private val texts = mapOf("a" to "a\u0000b", "b" to "\u0000", "c" to "ab", "d" to "", "e" to "a")

    private fun ids(cypher: String, parameters: Map<String, Any?>, indexed: Boolean = false) = SqliteStore().use { store ->
        if (indexed) store.rangeIndex("T", "k")
        texts.forEach { (id, k) -> store.run("CREATE (:T {id: \$id, k: \$k})", mapOf("id" to id, "k" to k)) }
        store.run(cypher, parameters)
    }

    @Test
    fun `a text that holds a NUL starts and ends as Neo4j reads it`() {
        for (indexed in listOf(false, true)) {
            for ((cypher, given, expected) in listOf(
                Triple("n.k STARTS WITH \$p", "\u0000", """["b"]"""),
                Triple("n.k STARTS WITH \$p", "a\u0000", """["a"]"""),
                Triple("n.k STARTS WITH \$p", "a", """["a", "c", "e"]"""),
                Triple("n.k STARTS WITH \$p", "", """["a", "b", "c", "d", "e"]"""),
                Triple("n.k ENDS WITH \$p", "\u0000b", """["a"]"""),
                Triple("n.k ENDS WITH \$p", "\u0000", """["b"]"""),
                Triple("n.k ENDS WITH \$p", "b", """["a", "c"]"""),
                Triple("n.k ENDS WITH \$p", "", """["a", "b", "c", "d", "e"]"""),
                // A text read from a list given, as a list predicate reads it.
                Triple("any(x IN \$p WHERE n.k STARTS WITH x)", listOf("\u0000", "c"), """["b"]"""),
                Triple("any(x IN \$p WHERE n.k ENDS WITH x)", listOf("\u0000b", "c"), """["a"]"""),
                // A NUL the statement writes itself, as the text compared.
                Triple("('x' + n.k) STARTS WITH 'x\\u0000'", null, """["b"]"""),
            )) assertEquals(expected, ids("MATCH (n:T) WHERE $cypher RETURN n.id ORDER BY n.id", mapOf("p" to given), indexed), "$cypher ${given?.toString()?.map { it.code }} indexed=$indexed")
        }
    }

    @Test
    fun `a text shorter than what it is tested to start or end with does neither, and the empty text starts and ends every text`() {
        assertEquals(
            """[[false,false,false,false,true,true,true,true,true,true,false]]""",
            ids("RETURN '' STARTS WITH 'a', '' ENDS WITH 'a', 'a' STARTS WITH 'abc', 'a' ENDS WITH 'abc', '' STARTS WITH '', '' ENDS WITH '', 'é' STARTS WITH 'é', 'aé' ENDS WITH 'é', \$s STARTS WITH '\uD83D\uDE00', \$s ENDS WITH '\uD83D\uDE01', \$s ENDS WITH '\uD83D\uDE00'", mapOf("s" to "\uD83D\uDE00a\uD83D\uDE01")),
        )
    }

    @Test
    fun `a null or a value not a text on either side is null`() {
        assertEquals(
            """[[null,null,null,null,null,null,null,null]]""",
            ids("RETURN \$n STARTS WITH \$p, \$p STARTS WITH \$n, \$n ENDS WITH \$p, \$p ENDS WITH \$n, 1 STARTS WITH '1', '1' STARTS WITH 1, 12 ENDS WITH '2', '12' ENDS WITH 2", mapOf("n" to null, "p" to "\u0000")),
        )
    }
}
