package org.drivine.cypher.text

import org.drivine.cypher.SqliteStore
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.store.ddl.PostgresDdl
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A map's key as `toString()` writes it, as Neo4j 2026.11.0 writes it in `cypher-shell` (liberation-data/drivine-cypher-spec#966):
 * each case's answer is Neo4j's, of `toString()` of a map with the key.
 */
class MapKeyTextTest {

    @Test
    fun `a key that is an identifier is written as it is`() {
        for (key in listOf("a", "_", "_x", "a_b", "a1", "Ab", "MATCH", "true", "null", "é", "日本", "x́")) {
            assertEquals(key, MapKeyText.of(key), key)
        }
    }

    @Test
    fun `a key that is no identifier is written between backticks`() {
        val cases = mapOf(
            "" to "``",
            "\$n" to "`\$n`",
            "1a" to "`1a`",
            "a b" to "`a b`",
            "a-b" to "`a-b`",
            "a.b" to "`a.b`",
            "ab\$" to "`ab\$`",
            "a·" to "`a·`",
            "·a" to "`·a`",
            "a‍b" to "`a‍b`",
            "́x" to "`́x`",
            "١" to "`١`",
            "😀" to "`😀`",
        )
        for ((key, text) in cases) assertEquals(text, MapKeyText.of(key), key)
    }

    @Test
    fun `a backtick in a key is doubled and a backslash written as the six characters of its escape`() {
        assertEquals("`a``b`", MapKeyText.of("a`b"))
        assertEquals("`a\\u005cb`", MapKeyText.of("a\\b"))
        assertEquals("`a\\u005c\\u005cb`", MapKeyText.of("a\\\\b"))
    }

    @Test
    fun `a character past the Basic Multilingual Plane is in no identifier, as Neo4j's tables hold none`() {
        assertEquals(false, MapKeyText.isIdentifier("a𐵰"))
        assertEquals(true, (MapKeyText.startRanges + MapKeyText.partRanges).all { it.last <= 0xFFFF })
    }

    /** Each character of the Basic Multilingual Plane but the surrogates, which no text a store holds has alone. */
    private val bmp = (0..0xFFFF).filter { it !in 0xD800..0xDFFF }

    @Test
    fun `Postgres's key text pattern tells an identifier as the tables do, each character escaped where its bracket reads it`() {
        val made = PostgresDdl("g").ddl.single { it.startsWith("CREATE OR REPLACE FUNCTION g_key_text(") }
        val pattern = Regex("k ~ ''\\^(.*)\\$'' THEN").find(made)!!.groupValues[1].replace("''", "'")
        // Java reads a bracket's escapes and code-point ranges as Postgres's advanced patterns do.
        val (start, part) = Regex("^(\\[.*?[^\\\\]\\])(\\[.*\\])\\*$").find(pattern)!!.destructured
        val starts = Regex(start)
        val parts = Regex(part)
        for (cp in bmp) {
            val c = cp.toChar().toString()
            assertEquals(MapKeyText.isIdentifier(c), starts.matches(c), "U+%04X first".format(cp))
            assertEquals(MapKeyText.isIdentifier("a$c"), parts.matches(c), "U+%04X after".format(cp))
        }
        assertTrue("replace(replace(k, ''\\'', ''\\u005c''), ''`'', ''``'')" in made, made)
    }

    @Test
    fun `Oracle's key text tables are the ranges in order, four hexadecimal digits each end, as its search by halves reads them`() {
        val made = OracleCypherCompiler.keyTextFunction("g")
        fun table(name: String): List<IntRange> {
            val hex = Regex("$name CONSTANT VARCHAR2\\(32767\\) := '([0-9a-f]*)';").find(made)!!.groupValues[1]
            assertEquals(0, hex.length % 8, name)
            return hex.chunked(8).map { it.substring(0, 4).toInt(16)..it.substring(4).toInt(16) }
        }
        val starts = table("starts")
        val parts = table("parts")
        assertEquals(MapKeyText.startRanges, starts)
        assertEquals(MapKeyText.partRanges, parts)
        for (ranges in listOf(starts, parts)) assertTrue(ranges.zipWithNext().all { (a, b) -> a.last < b.first } && ranges.all { it.first <= it.last })
        // The function's search, as it reads the ranges.
        fun holds(t: List<IntRange>, v: Int): Boolean {
            var lo = 0
            var hi = t.size - 1
            while (lo <= hi) {
                val m = (lo + hi) / 2
                if (v < t[m].first) hi = m - 1 else if (v > t[m].last) lo = m + 1 else return true
            }
            return false
        }
        for (cp in bmp) {
            val c = cp.toChar().toString()
            assertEquals(MapKeyText.isIdentifier(c), holds(starts, cp), "U+%04X first".format(cp))
            assertEquals(MapKeyText.isIdentifier("a$c"), holds(parts, cp), "U+%04X after".format(cp))
        }
    }

    @Test
    fun `a map read as it runs writes each key by the store's function, on Oracle where the session may call it and else as it is`() {
        val cypher = "WITH \$m AS m RETURN toString(m.a)"
        val parameters = mapOf("m" to mapOf("a" to mapOf("b" to 1)))
        // Postgres calls its function whether or not it calls the list's (#566): it is inlined, so JIT has no call to compile.
        for (listTextStored in listOf(false, true)) {
            assertContains(PostgresCypherCompiler("g", null, listTextStored = listTextStored).compile(cypher, parameters).sql, "g_key_text(")
        }
        val stored = OracleCypherCompiler("g")
        assertContains(stored.compile(cypher, parameters).sql, "g_key_text(")
        assertTrue(stored.callsStoredTemporalArithmetic)
        val without = OracleCypherCompiler("g", true, true, emptySet(), null, false, false, false, temporalArithmeticStored = false)
        val sql = without.compile(cypher, parameters).sql
        assertFalse("g_key_text(" in sql, sql)
        // Still the map's text, entry by entry, each key as it is.
        assertContains(sql, " || ': ' || ")
        assertFalse(without.callsStoredTemporalArithmetic)
    }

    @Test
    fun `a key is written as Neo4j writes it on SQLite whether the statement writes the map's entries or reads them as it runs`() = SqliteStore().use { store ->
        // Entries the statement writes, of a parameter, a variable and a value worked out: none constant.
        assertEquals(
            listOf("\"{`\$n`: X, `a b`: 1, `a``b`: 3, k: 2}\""),
            store.rows("WITH 2 AS v RETURN toString({`a b`: \$p, k: v, `\$n`: toUpper('x'), `a``b`: v + 1})", mapOf("p" to 1)),
        )
        // Read as it runs, a map in a list in a map, its keys SQL reads as more than text, unescaped as the store holds them first.
        assertEquals(
            listOf("\"{`\$a`: [{`%_`: 3, `'`: 2, `x\\\\u005cy`: 1}], `a\\nb`: 1}\""),
            store.rows(
                "WITH \$m AS m RETURN toString(m.a)",
                mapOf("m" to mapOf("a" to mapOf("\$a" to listOf(mapOf("x\\y" to 1, "'" to 2, "%_" to 3)), "a\nb" to 1))),
            ),
        )
    }
}
