package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * drivine4j#420: a value whose kind the statement leaves open, read as a predicate (a WHERE, NOT, XOR, a CASE's WHEN, a list's
 * filter or a quantifier's) where it turns out no truth value, fails the statement as it runs, as Neo4j fails it ("Don't know how
 * to treat that as a predicate"): a number, a text or a temporal value, where the SQL stores gave null. Null stays null, a list is
 * read as whether it holds an item, as Neo4j reads it, a map is null (drivine-cypher-spec#445), and a side of AND or
 * OR is not tested, as Neo4j tests none. writes.yaml pins it on each store; this runs it on SQLite in memory, items read off a
 * list of two kinds, and checks a condition the statement makes is compiled as before.
 */
class PredicateOfOpenKindTest {

    /** SqlCypherCompiler.NOT_A_CONDITION, which its protected companion holds. */
    private val notACondition = "A condition takes a truth value or null, as in Neo4j, not a value of the JSON type"

    /** What [cypher] gives on SQLite in memory: its rows' first values as JSON text, or `fails` and the message. */
    private fun sqlite(cypher: String): String = SqliteHost.connection().use { c ->
        runCatching {
            c.createStatement().use { s ->
                s.executeQuery(SqliteCypherCompiler("g").compile(cypher).sql).use { r -> generateSequence { if (r.next()) r.getString(1) ?: "null" else null }.toList().toString() }
            }
        }.getOrElse { e -> "fails: ${e.message}" }
    }

    @Test
    fun `a predicate of open kind that turns out no truth value fails by name`() {
        for (cypher in listOf(
            "UNWIND [true, 1] AS x WITH x WHERE x RETURN x",
            "UNWIND [true, 'a'] AS x RETURN NOT x",
            "UNWIND [true, 'b'] AS x RETURN x XOR true",
            "UNWIND [true, date('2024-01-01')] AS x RETURN NOT x",
            "UNWIND [true, duration('PT0S')] AS x RETURN NOT x",
            "UNWIND [true, 1.5] AS x RETURN CASE WHEN x THEN 1 ELSE 0 END",
            // NaN, which SQLite's JSON holds as an object, is a number, not a map.
            "UNWIND [true, 0.0 / 0.0] AS x RETURN NOT x",
            "WITH [true, 1] AS l RETURN [x IN l WHERE x]",
            "WITH [1, true] AS l RETURN any(x IN l WHERE x)",
            "WITH [1, false] AS l RETURN all(x IN l WHERE x)",
            "WITH [1, true] AS l UNWIND [0] AS i WITH i, l WHERE any(x IN l WHERE x) RETURN i",
        )) {
            val got = sqlite(cypher)
            assertTrue(notACondition in got, "$cypher: $got")
        }
    }

    @Test
    fun `null, a truth value, a list and a map read as a predicate do not fail, and AND and OR test no kind`() {
        val cases = listOf(
            "UNWIND [true, false, null, 'a'] AS x WITH x WHERE x RETURN x" to "fails",
            // A side of OR is no predicate, so a list there is null, as a number is.
            "UNWIND [true, false, null, [1]] AS x WITH x WHERE x IS NULL OR x RETURN x" to "[true, null]",
            "UNWIND [true, false, null, [1], [], {a: 1}] AS x WITH x WHERE x RETURN x" to "[true, [1]]",
            "UNWIND [true, [null], [1], []] AS x RETURN CASE WHEN x THEN 1 ELSE 0 END" to "[1, 1, 1, 0]",
            "UNWIND [1] AS y RETURN [x IN [true, [1], [], {a: 1}] WHERE x]" to "[[true,[1]]]",
            // A list known to be one the statement makes, Neo4j refuses as it plans: null here, as before.
            "UNWIND [{a: 1}] AS m RETURN NOT keys(m)" to "[null]",
            "UNWIND [1] AS y RETURN NOT range(1, 3)" to "[null]",
            "UNWIND [1] AS y RETURN NOT ([y] + ['a'])" to "[null]",
            "UNWIND [1, 2] AS y RETURN NOT collect(y)" to "[null]",
            "UNWIND [{l: [1, 2]}] AS m RETURN NOT m.l[0..1]" to "[null]",
            "UNWIND [[1, 2]] AS l RETURN NOT [x IN l | x]" to "[null]",
            "UNWIND [{a: 1}] AS m WITH keys(m) AS k RETURN CASE WHEN k THEN 1 ELSE 0 END" to "[0]",
            "UNWIND [{a: 1}] AS m WITH m WHERE keys(m) RETURN 1" to "[]",
            "UNWIND [true, false, null, [1]] AS x RETURN NOT x" to "[false, true, null, false]",
            "UNWIND [true, []] AS x RETURN NOT x" to "[false, true]",
            "UNWIND [true, {a: 1}, {}] AS x RETURN NOT x" to "[false, null, null]",
            "UNWIND [[1], {a: 1}] AS x RETURN x XOR true" to "[false, null]",
            "UNWIND [null, 1] AS x WITH x LIMIT 1 RETURN CASE WHEN x THEN 1 ELSE 0 END" to "[0]",
            "UNWIND [null, 1] AS x WITH x LIMIT 1 RETURN [y IN [x] WHERE y]" to "[[]]",
            "UNWIND [1, 'a', {a: 1}, true] AS x RETURN x AND true" to "[null, null, null, true]",
            "UNWIND [1, 'a', {a: 1}, false] AS x RETURN x OR false" to "[null, null, null, false]",
        )
        for ((cypher, expected) in cases) {
            val got = sqlite(cypher)
            if (expected == "fails") assertTrue(notACondition in got, "$cypher: $got")
            else assertEquals(expected, got, cypher)
        }
    }

    @Test
    fun `a condition the statement makes is tested no differently`() {
        for (compiler in listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))) {
            for (cypher in listOf(
                "MATCH (n) WHERE n.a = 1 AND n.b > 2 OR NOT n.c STARTS WITH 'x' RETURN n",
                "MATCH (n) WHERE n.a AND n.b OR n.c RETURN n",
                "MATCH (n) RETURN CASE WHEN n.a = 1 THEN 1 END, [x IN n.l WHERE x > 1], any(x IN n.l WHERE x = 1)",
            )) {
                val sql = compiler.compile(cypher).sql
                assertFalse(notACondition.replace("'", "''") in sql, "${compiler::class.simpleName}, $cypher: $sql")
            }
        }
    }

    @Test
    fun `a list a function gives of a node is read by no length wherever a predicate is, and a stored one is`() {
        // What the statement makes a list, Neo4j refuses as it plans: null, as before. A stored list, read as it runs, is not.
        val length = Regex("jsonb_array_length\\([^()]*(\\([^()]*\\)[^()]*)*\\) > 0|size\\(\\)' RETURNING NUMBER\\) > 0|json_array_length\\([^()]*(\\([^()]*\\)[^()]*)*\\) > 0")
        val places = listOf("RETURN NOT %s", "RETURN %s XOR true", "WITH n WHERE %s RETURN 1", "RETURN CASE WHEN %s THEN 1 END", "RETURN [x IN [1] WHERE %s]", "RETURN none(x IN [1] WHERE %s)", "RETURN all(x IN [1] WHERE %s)")
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            for (place in places) {
                for (made in listOf("labels(n)", "keys(n)")) {
                    val sql = compiler.compile("MATCH (n:N) " + place.replace("%s", made)).sql
                    assertFalse(length.containsMatchIn(sql), "${compiler::class.simpleName}, ${place.replace("%s", made)}: $sql")
                }
                val stored = compiler.compile("MATCH (n:N) " + place.replace("%s", "n.tags")).sql
                assertTrue(length.containsMatchIn(stored), "${compiler::class.simpleName}, ${place.replace("%s", "n.tags")}: $stored")
            }
        }
    }
}
