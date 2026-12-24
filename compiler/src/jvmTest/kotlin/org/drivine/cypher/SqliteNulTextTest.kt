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

    /** Each stored text's id and what [expression] of it, `n.k`, gives, in the order of the ids. */
    private fun each(expression: String, parameters: Map<String, Any?> = emptyMap()) =
        ids("MATCH (n:T) WHERE n.id IN ['a', 'b', 'c'] RETURN [n.id, $expression] ORDER BY n.id", parameters)

    @Test
    fun `size, substring, left, right and replace count a NUL as Neo4j does`() {
        // Neo4j 2026.10.1's rows, over 'a\u0000b', '\u0000' and 'ab'; SQLite's own functions stopped at the NUL.
        assertEquals("""[["a",3],["b",1],["c",2]]""", each("size(n.k)").replace(" ", ""))
        // isEmpty() of a text is its size() of 0: a NUL alone is not empty.
        assertEquals("""[["a",false],["b",false],["c",false]]""", each("isEmpty(n.k)").replace(" ", ""))
        assertEquals("""[["a","\u0000b"],["b",""],["c","b"]]""", each("substring(n.k, 1)").replace(" ", ""))
        assertEquals("""[["a","\u0000"],["b",""],["c","b"]]""", each("substring(n.k, 1, 1)").replace(" ", ""))
        assertEquals("""[["a","a\u0000"],["b","\u0000"],["c","ab"]]""", each("left(n.k, 2)").replace(" ", ""))
        assertEquals("""[["a","\u0000b"],["b","\u0000"],["c","ab"]]""", each("right(n.k, 2)").replace(" ", ""))
        assertEquals("""[["a","aXb"],["b","X"],["c","ab"]]""", each("replace(n.k, \$nul, 'X')", mapOf("nul" to "\u0000")).replace(" ", ""))
    }

    @Test
    fun `a NUL in what to replace or what with is replaced as any other character`() {
        assertEquals("""[["a","Yb"],["b","\u0000"],["c","ab"]]""", each("replace(n.k, \$s, 'Y')", mapOf("s" to "a\u0000")).replace(" ", ""))
        assertEquals("""[["a","\u0000\u0000b"],["b","\u0000"],["c","\u0000b"]]""", each("replace(n.k, 'a', \$r)", mapOf("r" to "\u0000")).replace(" ", ""))
    }

    @Test
    fun `a NUL past what substring and left take leaves them as SQLite's own give them`() {
        // Of 'a\u0000b', only 'a' is taken, so the NUL past it is not searched for; of '\u0000', the NUL is taken.
        assertEquals("""[["a","a"],["b","\u0000"],["c","a"]]""", each("left(n.k, 1)").replace(" ", ""))
        assertEquals("""[["a","a"],["b","\u0000"],["c","a"]]""", each("substring(n.k, 0, 1)").replace(" ", ""))
        // A NUL before the start, which SQLite's own stops at while it skips to the start, is searched for.
        assertEquals("""[["a","b"],["b",""],["c",""]]""", each("substring(n.k, 2, 1)").replace(" ", ""))
    }

    @Test
    fun `right past a text's length or of none, and a null text, hold where a NUL is searched for`() {
        assertEquals("""[["a","a\u0000b"],["b","\u0000"],["c","ab"]]""", each("right(n.k, 5)").replace(" ", ""))
        assertEquals("""[["a",""],["b",""],["c",""]]""", each("right(n.k, 0)").replace(" ", ""))
        assertEquals(
            """[[null,null,null,null,null,null,null,null]]""",
            ids("RETURN size(\$n), substring(\$n, 1), substring(\$n, 1, 1), left(\$n, 1), right(\$n, 1), replace(\$n, \$p, 'X'), replace(\$n, 'a', \$p), replace(\$p, 'a', \$n)", mapOf("n" to null, "p" to "\u0000")).replace(" ", ""),
        )
    }

    @Test
    fun `drivine_text reads substr's start and length as SQLite's own substr does`() = SqliteStore().use { store ->
        // Of texts with no NUL, where SQLite's own counts every character: each start and length, negative ones among them.
        val wrong = mutableListOf<String>()
        for (text in listOf("", "a", "abc", "a\uD83D\uDE00b", "héllo")) {
            val quoted = "'" + text.replace("'", "''") + "'"
            for (start in -6..6) {
                for (length in listOf<Int?>(null) + (-6..6)) {
                    val tail = length?.let { ", $it" } ?: ""
                    val (own, ours) = store.sql("SELECT substr($quoted, $start$tail), drivine_text('substr', $quoted, $start$tail)").single()
                    if (own != ours) wrong += "substr('$text', $start$tail): SQLite's '$own', ours '$ours'"
                }
            }
            val (length, ourLength) = store.sql("SELECT length($quoted), drivine_text('length', $quoted)").single()
            if (length != ourLength) wrong += "length('$text'): SQLite's $length, ours $ourLength"
        }
        assertEquals(emptyList(), wrong)
    }
}
