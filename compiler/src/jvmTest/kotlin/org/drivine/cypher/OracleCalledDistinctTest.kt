package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Oracle, a `CALL { … }` query that keeps its rows distinct is not decorrelated (`NO_DECORRELATE`): so rewritten, a value of
 * the row's own `UNWIND` it kept distinct was read as null (drivine4j#502). What the stores give is the spec's, in
 * `queries.yaml` ("DISTINCT in a CALL").
 */
class OracleCalledDistinctTest {

    /** The hints of each `CALL { … }` query of [sql], the outermost first. */
    private fun calledHints(sql: String) = Regex("""LATERAL \(\n\s*SELECT /\*\+ (.*?) \*/ \* FROM \(""").findAll(sql).map { it.groupValues[1] }.toList()

    @Test
    fun `a CALL that keeps its rows distinct is not decorrelated, one in it too`() {
        listOf(
            "UNWIND [1, 1, 2] AS i CALL (i) { WITH DISTINCT i RETURN i AS j } RETURN i, j" to listOf("NO_MERGE NO_DECORRELATE"),
            "UNWIND [1, 1, 2] AS i CALL (i) { RETURN DISTINCT i AS j } RETURN i, j" to listOf("NO_MERGE NO_DECORRELATE"),
            "UNWIND [1, 1, 2] AS i OPTIONAL CALL (i) { UNWIND [i, i] AS y WITH DISTINCT y RETURN y AS j } RETURN i, j" to listOf("NO_MERGE NO_DECORRELATE"),
            // Its `SELECT DISTINCT` holds a hint of its own: `SELECT /*+ CARDINALITY(u2 10) */ DISTINCT`.
            "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y MATCH (n:Person) WHERE id(n) = y RETURN DISTINCT y AS j } RETURN i, j" to
                listOf("NO_MERGE NO_DECORRELATE"),
            "UNWIND [1, 1, 2] AS i CALL (i) { CALL (i) { WITH DISTINCT i RETURN i AS j } RETURN j } RETURN i, j" to
                listOf("NO_MERGE NO_DECORRELATE", "NO_MERGE NO_DECORRELATE"),
            "UNWIND [1, 1, 2] AS i CALL (i) { CALL (i) { WITH DISTINCT i RETURN i AS j } RETURN j } CALL (i) { RETURN i AS k } RETURN i, j, k" to
                listOf("NO_MERGE NO_DECORRELATE", "NO_MERGE NO_DECORRELATE", "NO_MERGE"),
            "UNWIND [1, 1, 2] AS i CALL (i) { WITH DISTINCT i RETURN i AS j UNION WITH DISTINCT i RETURN i * 10 AS j } RETURN i, j" to
                listOf("NO_MERGE NO_DECORRELATE"),
        ).forEach { (cypher, hints) -> assertEquals(hints, calledHints(OracleCypherCompiler("g").compile(cypher).sql), cypher) }
    }

    @Test
    fun `a CALL whose DISTINCT keeps the order of its rows is not decorrelated`() {
        // drivine-cypher-spec#316 numbers such rows and groups them, in no SELECT DISTINCT: that is told by its text too.
        listOf(
            "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y WITH DISTINCT y RETURN y AS j } RETURN i, j" to listOf("NO_MERGE NO_DECORRELATE"),
            "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y RETURN DISTINCT y AS j } RETURN i, j" to listOf("NO_MERGE NO_DECORRELATE"),
            "UNWIND [1, 1, 2] AS i CALL (i) { CALL (i) { UNWIND [i, i] AS y WITH DISTINCT y RETURN y AS j } RETURN j } CALL (i) { RETURN i AS k } RETURN i, j, k" to
                listOf("NO_MERGE NO_DECORRELATE", "NO_MERGE NO_DECORRELATE", "NO_MERGE"),
            "UNWIND [1, 1, 2] AS i CALL (i) { RETURN i AS j, COUNT { UNWIND [i, i] AS y WITH DISTINCT y LIMIT 1 RETURN y } AS n } RETURN i, j, n" to
                listOf("NO_MERGE NO_DECORRELATE"),
        ).forEach { (cypher, hints) ->
            val sql = OracleCypherCompiler("g").compile(cypher).sql
            assertTrue("ROW_NUMBER() OVER (ORDER BY" in sql, cypher)
            assertFalse(Regex("""\bSELECT (?:/\*\+ .*? \*/ )?DISTINCT\b""").containsMatchIn(sql), cypher)
            assertEquals(hints, calledHints(sql), cypher)
        }
    }

    @Test
    fun `a query kept apart that holds a DISTINCT keeping its order deeper in is not decorrelated either`() {
        // The WITH that passes the path on is kept apart, its query holding the numbered DISTINCT before it, as one holding a
        // SELECT DISTINCT at any depth is hinted.
        val cypher = "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y WITH DISTINCT y MATCH p = (n) WHERE id(n) = y WITH p, y RETURN y AS j } RETURN i, j"
        val sql = OracleCypherCompiler("g").compile(cypher).sql
        val hints = Regex("""SELECT /\*\+ (NO_MERGE.*?) \*/ \* FROM \(""").findAll(sql).map { it.groupValues[1] }.toList()
        assertEquals(listOf("NO_MERGE NO_DECORRELATE", "NO_MERGE NO_DECORRELATE"), hints, sql)
    }

    @Test
    fun `a CALL that keeps a row whose item may be NaN apart is not decorrelated either`() {
        // drivine4j#685 numbers such a row apart beside its SELECT DISTINCT: the hint is kept.
        val nan = mapOf("p" to Double.NaN)
        listOf(
            "UNWIND [\$p, \$p, 1.0] AS i CALL (i) { WITH DISTINCT i RETURN i AS j } RETURN i, j",
            "UNWIND [0.0, 0.0, 1.0] AS z CALL (z) { RETURN DISTINCT z / z AS v } RETURN z, v",
            "UNWIND [0.0, 1.0] AS z CALL (z) { UNWIND [z / z, z / z] AS y WITH DISTINCT y RETURN count(*) AS c } RETURN z, c",
        ).forEach { cypher ->
            val sql = OracleCypherCompiler("g").compile(cypher, nan).sql
            // Or, kept by its value in a GROUP BY of its items, by a key of its own (drivine-cypher-spec#547).
            assertTrue(" AS d1" in sql || "RAWTOHEX(UUID())" in sql.substringAfter("GROUP BY"), cypher)
            assertEquals(listOf("NO_MERGE NO_DECORRELATE"), calledHints(sql), cypher)
            // Whether the row is NaN binds no value in a subquery: one so bound beside the DISTINCT read the outer row's
            // values as null on Oracle, hinted or not, as `RETURN DISTINCT z / z AS v` did.
            // Kept by its value, where it may be a number, the row's d1 is read again by the query that groups the rows.
            sql.lines().filter { " AS d1" in it }.forEach { assertFalse(Regex("""\) sh\d+\)""").containsMatchIn(it), cypher) }
        }
    }

    /**
     * The hints of each `SELECT` of [sql] that joins a `CALL { … }`'s lateral query, the outermost first: those of the `SELECT`
     * whose `FROM` the `LATERAL` join stands in, empty where it has none.
     */
    private fun joiningHints(sql: String): List<String> {
        val lines = sql.lines()
        return lines.indices.filter { lines[it].trim().let { line -> line == "CROSS JOIN LATERAL (" || line == "LEFT JOIN LATERAL (" } }.map { at ->
            val indent = lines[at].takeWhile { it == ' ' }
            val head = lines.subList(0, at).last { it.startsWith("${indent}SELECT ") }
            Regex("""^\s*SELECT /\*\+ (.*?) \*/""").find(head)?.groupValues?.get(1) ?: ""
        }
    }

    @Test
    fun `the rows a CALL that compares its rows is called for are not merged into the SELECT that joins it`() {
        // Merged into it, the rows of the UNWIND or of the WITH before were read as null by a CALL query that keeps its rows
        // distinct or groups them, where it holds a value bound in a subquery, on Oracle (23.26): k in the first three (#837),
        // j in the rest (#835). The rows of the WITH before are a derived table, w3.
        listOf(
            "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y WITH y * 2 * 3 AS k WITH DISTINCT k RETURN k } RETURN i, k" to "u1",
            "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y WITH y + 2 + 3 AS k WITH DISTINCT k RETURN k } RETURN i, k" to "u1",
            "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y WITH y + 2 + 3 + 4 + 5 AS k WITH DISTINCT k RETURN k } RETURN i, k" to "u1",
            "UNWIND [1, 1, 2] AS i CALL (i) { WITH DISTINCT i, i / 0.0 * 0.0 AS k RETURN i AS j, k } RETURN i, j, k" to "u1",
            "UNWIND [1, 1, 2] AS i CALL (i) { WITH DISTINCT i, (-2.0 * i) ^ 0.5 AS k RETURN i AS j, k } RETURN i, j, k" to "u1",
            "UNWIND [1, 1, 2] AS i CALL { WITH * UNWIND [5, 5] AS k WITH i, i + k + 2 + 3 + 4 + 5 AS x WITH DISTINCT i, x RETURN i AS j, x } RETURN i, j, x" to "u1",
            "UNWIND [1, 1, 2] AS i WITH i * 1 AS i CALL (i) { WITH DISTINCT i, (-2.0 * i) ^ 0.5 AS k RETURN i AS j, k } RETURN i, j, k" to "w3",
            "UNWIND [1, 1, 2] AS i OPTIONAL CALL (i) { UNWIND [i, i] AS y RETURN y * 2 * 3 AS k, count(*) AS c } RETURN i, k, c" to "u1",
            "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y RETURN y * 2 * 3 AS k UNION RETURN i AS k } RETURN i, k" to "u1",
            // An UNWIND of a list that holds a subquery, or temporal values, reads its items from a lateral view: u4, u1.
            "MATCH (n:Person) UNWIND [(n)-->(m) | m.age] AS i CALL (i) { WITH DISTINCT i, i * 2 AS k RETURN i AS j, k } RETURN i, j, k" to "u4",
            "UNWIND [date('2020-01-01'), date('2020-01-01')] AS d CALL (d) { WITH DISTINCT d, d + duration('P1D') AS e RETURN d AS f, e } RETURN d, f, e" to "u1",
        ).forEach { (cypher, rows) ->
            val sql = OracleCypherCompiler("g").compile(cypher).sql
            assertEquals("NO_MERGE($rows)", joiningHints(sql).first(), "$cypher\n$sql")
        }
        // Each row source of the joining SELECT is hinted, and only those: two UNWINDs' both, and an UNWIND's alone beside the
        // tables of a MATCH, or the lateral query of an OPTIONAL MATCH.
        listOf(
            "UNWIND [1, 2] AS a UNWIND [3, 4] AS b CALL (a, b) { WITH DISTINCT a, b, a * b AS k RETURN k } RETURN a, b, k" to "NO_MERGE(u1) NO_MERGE(u2)",
            "MATCH (n:Person)-[:KNOWS]->(m:Person) UNWIND [1, 2] AS i CALL (i) { WITH DISTINCT i, i * 2 AS k RETURN i AS j, k } RETURN i, j, k" to "NO_MERGE(u4)",
            "UNWIND [1, 2] AS i OPTIONAL MATCH (n:Person {age: i}) CALL (i) { WITH DISTINCT i, i * 2 AS k RETURN i AS j, k } RETURN i, j, k" to "NO_MERGE(u1)",
        ).forEach { (cypher, hints) ->
            val sql = OracleCypherCompiler("g").compile(cypher).sql
            assertEquals(hints, joiningHints(sql).last(), "$cypher\n$sql")
        }
    }

    @Test
    fun `the rows a CALL is called for are not merged where a CALL within it compares its rows`() {
        // The inner CALL's lateral reads i through the outer CALL's, so with u1 merged into the outer joining SELECT it read
        // j or k as null on Oracle (23.26) just as an outer CALL that compares rows did, though the outer CALL compares none
        // (#835, #837). So the outer joining SELECT is hinted too, the CALL within it in any part of a UNION or at any depth;
        // and an inner CALL after rows of the outer's own keeps its own hint, u2 in the last.
        listOf(
            "UNWIND [1, 1, 2] AS i CALL (i) { CALL (i) { WITH DISTINCT i, i / 0.0 * 0.0 AS k RETURN i AS j, k } RETURN j, k } RETURN i, j, k",
            "UNWIND [1, 1, 2] AS i CALL (i) { CALL (i) { UNWIND [i, i] AS y WITH y * 2 * 3 AS k WITH DISTINCT k RETURN k } RETURN k } RETURN i, k",
            "UNWIND [1, 1, 2] AS i CALL (i) { CALL (i) { UNWIND [i, i] AS y WITH y + 2 + 3 + 4 + 5 AS k WITH DISTINCT k RETURN k } RETURN k } RETURN i, k",
            "UNWIND [1, 1, 2] AS i CALL (i) { CALL (i) { WITH DISTINCT i, (-2.0 * i) ^ 0.5 AS k RETURN i AS j, k } RETURN j, k } RETURN i, j, k",
            "UNWIND [1, 1, 2] AS i CALL (i) { CALL (i) { CALL (i) { WITH DISTINCT i, i * 2 AS k RETURN k } RETURN k } RETURN k } RETURN i, k",
            "UNWIND [1, 1, 2] AS i CALL (i) { RETURN i AS k UNION ALL CALL (i) { WITH DISTINCT i, i * 2 AS k RETURN k } RETURN k } RETURN i, k",
        ).forEach { cypher ->
            val sql = OracleCypherCompiler("g").compile(cypher).sql
            assertEquals("NO_MERGE(u1)", joiningHints(sql).first(), "$cypher\n$sql")
        }
        val nested = "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y CALL (y) { WITH DISTINCT y RETURN y * 2 * 3 AS k } RETURN k } RETURN i, k"
        assertEquals(listOf("NO_MERGE(u1)", "NO_MERGE(u2)"), joiningHints(OracleCypherCompiler("g").compile(nested).sql).map { h -> h.split(' ').filter { "NO_MERGE(" in it }.joinToString(" ") }, nested)
    }

    @Test
    fun `the rows of a CALL that compares none, or of a table, are merged as before`() {
        // A table of the graph is read where it is; and a CALL whose query compares no rows read the row it is called for
        // right, so its SELECT is written as before, as `UNWIND [1] AS i CALL { WITH * UNWIND [5] AS k WITH * RETURN i + k AS x }
        // RETURN x`'s, which gave [6] (#822). Nor is the SQL of the other stores hinted.
        listOf(
            "MATCH (n:Person) CALL (n) { WITH DISTINCT n RETURN n.name AS m } RETURN m",
            "UNWIND [1] AS i CALL { WITH * UNWIND [5] AS k WITH * RETURN i + k AS x } RETURN x",
            "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y RETURN y * 2 * 3 AS k } RETURN DISTINCT i, k",
            "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y RETURN y * 2 * 3 AS k UNION ALL RETURN i AS k } RETURN i, k",
            "UNWIND [1, 1, 2] AS i CALL (i) { CALL (i) { UNWIND [i, i] AS y RETURN y * 2 * 3 AS k } RETURN k } RETURN i, k",
        ).forEach { cypher ->
            val sql = OracleCypherCompiler("g").compile(cypher).sql
            assertFalse("NO_MERGE(" in sql, "$cypher\n$sql")
        }
        val distinct = "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y WITH y * 2 * 3 AS k WITH DISTINCT k RETURN k } RETURN i, k"
        listOf(PostgresCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler -> assertFalse("NO_MERGE(" in compiler.compile(distinct).sql, distinct) }
    }

    @Test
    fun `integer arithmetic in a CALL that compares its rows is tested, and the SELECT that joins it is hinted`() {
        // Its test of a long's range, bound in a subquery, read the row's i as null on Oracle while the CALL's outer rows were
        // merged into the SELECT that joins it: `WITH DISTINCT i, i * 2 AS k` gave j null in the first row, and `WITH y * 2 AS k
        // WITH DISTINCT k` k null on each (drivine-cypher-spec#822). Kept apart by NO_MERGE, it is bound as anywhere else; an
        // item the rows are compared by is still tested where it is written ([rangeOfCompared]).
        listOf(
            "UNWIND [1, 1, 2] AS i CALL (i) { WITH DISTINCT i, i * 2 AS k RETURN i AS j, k } RETURN i, j, k",
            "UNWIND [1, 1, 2] AS i CALL (i) { RETURN DISTINCT i + 1 AS j } RETURN i, j",
            "UNWIND [1, 1, 2] AS i CALL (i) { RETURN DISTINCT -i AS j } RETURN i, j",
            "UNWIND [1, 1, 2] AS i CALL (i) { RETURN DISTINCT abs(i) AS j } RETURN i, j",
            "UNWIND [1, 1, 2] AS i CALL (i) { RETURN DISTINCT i / i AS j } RETURN i, j",
            "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y WITH DISTINCT y * 2 AS z RETURN z AS j } RETURN i, j",
            "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y WITH y * 2 AS k WITH DISTINCT k RETURN k } RETURN i, k",
            "UNWIND [1, 1, 2] AS i CALL (i) { WITH i * 2 AS k WITH DISTINCT k RETURN k } RETURN i, k",
            "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y WITH y - 1 AS k RETURN k, count(*) AS c } RETURN i, k, c",
            "UNWIND [1, 1, 2] AS i CALL (i) { CALL (i) { UNWIND [i, i] AS y WITH y + 1 AS k RETURN k } RETURN DISTINCT k } RETURN i, k",
        ).forEach { cypher ->
            val sql = OracleCypherCompiler("g").compile(cypher).sql
            assertTrue("NOT BETWEEN -9223372036854775808 AND 9223372036854775807" in sql, cypher)
            assertEquals("NO_MERGE(u1)", joiningHints(sql).first(), "$cypher\n$sql")
            if ("DISTINCT" in cypher) assertEquals("NO_MERGE NO_DECORRELATE", calledHints(sql).first(), cypher)
        }
    }

    @Test
    fun `a CALL that groups a value that may be a number by its value is not decorrelated either`() {
        // Its item worked out of its group, a DISTINCT written as a GROUP BY or a group, is told by its text (drivine-cypher-spec#547).
        listOf(
            "MATCH (n:K) CALL (n) { MATCH (m:K) WHERE m.i = n.i RETURN DISTINCT m.k AS k } RETURN n.i, k",
            "MATCH (n:K) CALL (n) { MATCH (m:K) WHERE m.i = n.i RETURN m.k AS k, count(*) AS c } RETURN n.i, k, c",
        ).forEach { cypher ->
            val sql = OracleCypherCompiler("g").compile(cypher).sql
            assertTrue(" IS NOT NULL THEN CASE WHEN MIN(" in sql, cypher)
            assertEquals(listOf("NO_MERGE NO_DECORRELATE"), calledHints(sql), cypher)
        }
    }

    @Test
    fun `a CALL that keeps nothing distinct, or only what it counts, is decorrelated as before`() {
        listOf(
            "UNWIND [1, 1, 2] AS i CALL (i) { WITH i AS v RETURN v AS j } RETURN i, j",
            "UNWIND [1, 1, 2] AS i CALL (i) { RETURN count(DISTINCT i) AS j } RETURN i, j",
            "MATCH (p:Person) CALL (p) { MATCH (p)-[:KNOWS]->(f) RETURN f.name AS friend } RETURN p.name, friend",
        ).forEach { cypher -> assertEquals(listOf("NO_MERGE"), calledHints(OracleCypherCompiler("g").compile(cypher).sql), cypher) }
    }

    @Test
    fun `Postgres and SQLite give no hint`() {
        val cypher = "UNWIND [1, 1, 2] AS i CALL (i) { WITH DISTINCT i RETURN i AS j } RETURN i, j"
        listOf(PostgresCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            assertFalse("NO_DECORRELATE" in compiler.compile(cypher).sql, compiler::class.simpleName)
        }
    }
}
