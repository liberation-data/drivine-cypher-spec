package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `toString()` of the least or greatest of values the statement works out as temporal values, `min(n.born + duration(…))`,
 * writes no list's text in case it is one, as `toString()` of such a value writes none: it is a temporal value or null. On an
 * Oracle store without its function of a list's text, that text, written out around the value's read, made Oracle plan the
 * statement for about 16 minutes each time it ran (liberation-data/drivine-cypher-spec#888). The answers are the spec's
 * (temporal.yaml, "Stored moments moved by a duration, taken least, greatest, in order and summed up").
 */
class ExtremeOfMovedTextTest {

    /** Compiled as drivine4j compiles for a store without the era functions, which leaves the store's list text uncallable too. */
    private val bare = OracleCypherCompiler("g", true, false, emptySet(), null, false, false, false, false)
    private val full = OracleCypherCompiler("g", true, false, emptySet(), null, false, false, false, true)

    private fun sql(compiler: OracleCypherCompiler, cypher: String) = compiler.compile(cypher, emptyMap()).sql

    @Test
    fun `toString of min or max of a moved value writes no list's text, as toString of the value writes none`() {
        listOf(
            "MATCH (n:N) WITH n.born + duration('P1DT2H') AS x RETURN [toString(min(x)), toString(max(x))]",
            "MATCH (n:N) WITH n.born + duration('P1DT2H') AS x RETURN toString(min(x))",
            "MATCH (n:N) WITH n.born + duration('P1DT2H') AS x WITH min(x) AS a, max(x) AS b RETURN [toString(a), toString(b)]",
            "MATCH (n:N) WITH n, n.born + duration('P1DT2H') AS x WITH n.g AS g, max(x) AS m RETURN [toString(min(m)), toString(max(m))]",
        ).forEach { cypher ->
            // Without the store's function of a list's text, the SQL is as long as with it: no list's text is written out.
            assertEquals(sql(full, cypher).length, sql(bare, cypher).length, cypher)
        }
    }

    @Test
    fun `a WITH carries the least of moved values whole, so each read of it reads its key, not one worked out again`() {
        // A read more, whole or compared, costs as much SQL as one of the least of stored values, which a WITH carries whole too.
        fun more(x: String, one: String, two: String) = "MATCH (n:N) WITH $x AS x WITH min(x) AS m ".let { with ->
            sql(bare, with + two).length - sql(bare, with + one).length
        }
        listOf("RETURN m < m" to "RETURN m < m AND m > m", "RETURN [m]" to "RETURN [m, m]").forEach { (one, two) ->
            assertEquals(more("n.born", one, two), more("n.born + duration('P1DT2H')", one, two), two)
        }
    }

    @Test
    fun `on SQLite the least and greatest of moved values are as Neo4j gives them, read, compared, carried, grouped, ordered and null`() = SqliteStore().use { store ->
        store.rows(
            "CREATE (:N {g: 'p', born: localdatetime('2024-03-05T10:11:12.123456')}), (:N {g: 'p', born: localdatetime('2024-01-31T23:00:00')}), " +
                "(:N {g: 'q', born: localdatetime('2024-02-29T12:00:00')})",
        )
        val x = "MATCH (n:N) WITH n, n.born + duration('P1DT2H') AS x "
        listOf(
            x + "RETURN [toString(min(x)), toString(max(x))]" to "[[\"2024-02-02T01:00:00\",\"2024-03-06T12:11:12.123456\"]]",
            x + "WITH min(x) AS a, max(x) AS b RETURN [toString(a), toString(b)]" to "[[\"2024-02-02T01:00:00\",\"2024-03-06T12:11:12.123456\"]]",
            x + "RETURN toString(min(x) + duration('P1D'))" to "[\"2024-02-03T01:00:00\"]",
            x + "WITH min(x) AS m RETURN toString(m + duration('PT1H'))" to "[\"2024-02-02T02:00:00\"]",
            x + "RETURN [min(x) = max(x), min(x) < max(x)]" to "[[false,true]]",
            x + "WITH min(x) AS m RETURN m = localdatetime('2024-02-02T01:00')" to "[true]",
            x + "RETURN [min(x).year, min(x).day]" to "[[2024,2]]",
            x + "WITH min(x) AS m RETURN collect(toString(m))" to "[[\"2024-02-02T01:00:00\"]]",
            x + "WITH min(x) AS a WHERE a > localdatetime('2024-02-01T00:00') RETURN toString(a)" to "[\"2024-02-02T01:00:00\"]",
            x + "WITH min(x) AS a WHERE a > localdatetime('2024-03-01T00:00') RETURN toString(a)" to "[]",
            x + "WITH n.g AS g, min(x) AS m RETURN [g, toString(m)] ORDER BY g" to "[[\"p\",\"2024-02-02T01:00:00\"], [\"q\",\"2024-03-01T14:00:00\"]]",
            x + "WITH n.g AS g, min(x) AS m ORDER BY m DESC RETURN g" to "[\"q\", \"p\"]",
            x + "WITH n.g AS g, max(x) AS m RETURN [toString(min(m)), toString(max(m))]" to "[[\"2024-03-01T14:00:00\",\"2024-03-06T12:11:12.123456\"]]",
            x + "WITH n.g AS g, max(x) AS m WITH m, count(*) AS c RETURN [toString(m), c] ORDER BY m" to "[[\"2024-03-01T14:00:00\",1], [\"2024-03-06T12:11:12.123456\",1]]",
            x + "WITH min(x) AS m, collect(x) AS xs RETURN [m IN xs, m IN [localdatetime('2024-02-02T01:00')]]" to "[[true,true]]",
            "MATCH (n:N) WITH n.none + duration('P1D') AS x WITH min(x) AS m RETURN [m IS NULL, toString(m), m = m]" to "[[true,null,null]]",
        ).forEach { (cypher, expected) -> assertEquals(expected, store.run(cypher), cypher) }
    }

    @Test
    fun `toString of min of a stored value still writes a list's text, as a stored value may be a list`() {
        val cypher = "MATCH (n:N) RETURN toString(min(n.born))"
        assertTrue(sql(bare, cypher).length > sql(full, cypher).length, cypher)
    }

    @Test
    fun `on SQLite the query that moves the values min() reads is kept apart, as a stored value's is not`() {
        // Flattened into the min()'s query, the moved value was written out at each of its reads there: SQLite took 85 s to
        // prepare this statement, and some 1.2 s without the WHERE (#514's on Oracle; #255 made each read longer).
        val sqlite = org.drivine.cypher.sql.SqliteCypherCompiler("g")
        fun of(x: String) = sqlite.compile("MATCH (n:N) WITH $x AS x WITH min(x) AS a WHERE a > localdatetime('2024-02-01T00:00') RETURN toString(a)", emptyMap()).sql
        assertTrue("AS MATERIALIZED" in of("n.born + duration('P1DT2H')"))
        assertTrue("AS MATERIALIZED" !in of("n.born"))
    }
}
