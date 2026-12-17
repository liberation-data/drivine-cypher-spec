package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Postgres keys a group, a `DISTINCT` and a `count(DISTINCT …)` whose key may be a number, or a list or a map that holds one,
 * by its exact value, as Neo4j's `=` compares it (drivine-cypher-spec#683): its rows grouped first by the key's `jsonb` text,
 * which no two values Cypher finds unequal share, then those groups by their values, each aggregate worked out again over its
 * group's parts. Not where the statement knows the key's kind, nor where a value may be NaN, which is equal to nothing.
 */
class TextGroupedFirstTest {

    private val postgres = PostgresCypherCompiler("g")

    /** Whether [sql] groups its rows first by a key's text: a `GROUP BY` or a `SELECT DISTINCT` of it. */
    private fun textGrouped(sql: String) = Regex("""(GROUP BY|SELECT DISTINCT) CAST\(NULLIF\(CAST\(""").containsMatchIn(sql)

    private fun compiled(cypher: String, parameters: Map<String, Any?> = emptyMap()) = postgres.compile(cypher, parameters).sql

    @Test
    fun `a key that may be a number, a list or a map is grouped by its text first, under each aggregate`() {
        listOf(
            "MATCH (a:A) WITH a.n AS k, count(*) AS c RETURN k, c",
            "MATCH (a:A) WITH a.n AS k, count(a.w) AS c, sum(a.w) AS s RETURN k, c, s",
            "MATCH (a:A) WITH a.n AS k, min(a.w) AS mn, max(a.w) AS mx RETURN k, mn, mx",
            "MATCH (a:A) WITH a.n AS k, avg(a.w) AS v RETURN k, v",
            "MATCH (a:A) WITH a.n AS k, collect(a.w) AS ws RETURN k, size(ws)",
            "MATCH (a:A) WITH a.l AS k, count(*) AS c RETURN c",
            "MATCH (a:A) WITH {a: a.n} AS k, count(*) AS c RETURN c",
            "MATCH (a:A) WITH a.g AS k, count(DISTINCT a.n) AS c RETURN k, c",
            "MATCH (a:A) RETURN count(DISTINCT a.n)",
            "MATCH (a:A) RETURN count(DISTINCT a.l)",
            "MATCH (a:A) RETURN DISTINCT a.n",
            "MATCH (a:A) WITH DISTINCT a.l AS l RETURN count(*)",
            "MATCH (a:A) RETURN a.n AS k, count(*) AS c ORDER BY a.n + count(*)",
            // An order term's aggregate that no item is, worked out over each group's parts too.
            "MATCH (a:A) RETURN a.n AS k, count(*) AS c ORDER BY sum(a.w) DESC",
            "MATCH (a:A) RETURN DISTINCT a.n AS k ORDER BY count(*)",
            // An order its aggregates don't see.
            "MATCH (a:A) WITH a ORDER BY a.w WITH a.n AS k, count(*) AS c, sum(a.w) AS s RETURN k, c, s",
        ).forEach { cypher -> assertTrue(textGrouped(compiled(cypher)), "$cypher\n${compiled(cypher)}") }
        // A key held first, a parameter's, read by its column in an order term that names it too ([heldFirst]). A text: a number
        // added to, and added to again, may be an infinity worked out, and NaN of it, which keeps no key by its text (#809).
        val held = compiled("MATCH (a:A) RETURN a.n + \$p AS k, count(*) AS c ORDER BY a.n + \$p + count(*)", mapOf("p" to "x"))
        assertTrue(textGrouped(held), held)
    }

    @Test
    fun `a key whose kind the statement knows is grouped as before, at one level`() {
        listOf(
            "MATCH (a:A) WITH toString(a.n) AS k, count(*) AS c RETURN k, c",
            "MATCH (a:A) WITH a.n > 1 AS k, count(*) AS c RETURN k, c",
            "MATCH (a:A) WITH id(a) AS k, count(*) AS c RETURN k, c",
            "UNWIND [1, 2, 1] AS x WITH x, count(*) AS c RETURN x, c",
            "MATCH (a:A) RETURN count(DISTINCT toString(a.n))",
            "MATCH (a:A) RETURN DISTINCT toString(a.n)",
        ).forEach { cypher ->
            val sql = compiled(cypher)
            assertFalse(textGrouped(sql), "$cypher\n$sql")
            // Nor are its rows numbered to read the first of each kind, which a key that is no number has one of (drivine-cypher-spec#683).
            assertFalse("ROW_NUMBER()" in sql || "lpad(" in sql, "$cypher\n$sql")
        }
    }

    @Test
    fun `a value that may be NaN, a DISTINCT whose order is seen and a collect of nodes or in an order are keyed as each row comes`() {
        val nan = mapOf("l" to listOf(Double.NaN, 1.0))
        // By its text two NaNs were one; NaN is equal to nothing.
        assertFalse(textGrouped(compiled("UNWIND \$l AS x RETURN count(DISTINCT x)", nan)))
        assertFalse(textGrouped(compiled("UNWIND \$l AS x WITH x, count(*) AS c RETURN c", nan)))
        // Each row kept where the first of its kind came, its order seen by the LIMIT.
        assertFalse(textGrouped(compiled("MATCH (a:A) WITH a ORDER BY a.w WITH DISTINCT a.n AS n LIMIT 2 RETURN n")))
        // A list of nodes is read otherwise than a JSON value its groups' parts could be joined from.
        assertFalse(textGrouped(compiled("MATCH (a:A) WITH a.n AS k, collect(a) AS c RETURN k, size(c)")))
        // A collect of rows that come in an order: each group's list keeps it, the lists joined in no order would not.
        assertFalse(textGrouped(compiled("MATCH (a:A) WITH a ORDER BY a.w WITH a.n AS k, collect(a.w) AS ws RETURN k, ws")))
        assertFalse(textGrouped(compiled("MATCH (a:A) WITH a ORDER BY a.w RETURN a.n AS k, collect(a.w) AS ws")))
        // An aggregate of an aggregate's group, a DISTINCT one but count's, is worked out over each row's exact key.
        assertFalse(textGrouped(compiled("MATCH (a:A) WITH a.n AS k, collect(DISTINCT a.w) AS ws, sum(DISTINCT a.w) AS s RETURN k, ws, s")))
        // An aggregate of an aggregate has no parts to join.
        assertFalse(textGrouped(compiled("MATCH (a:A) RETURN a.n AS k, sum(count(*)) AS c")))
        // So is one whose order term holds such an aggregate.
        assertFalse(textGrouped(compiled("MATCH (a:A) RETURN a.n AS k, count(*) AS c ORDER BY sum(DISTINCT a.w)")))
    }

    @Test
    fun `a DISTINCT kept by value reads each item of the first row of its kind, ordered by the rows' numbers`() {
        // At scale Postgres sorts each group by its key alone, keeping no order of the rows equal by it: an unordered first item
        // was any row's, 1.0 where Neo4j keeps the 1 that came first (drivine-cypher-spec#683; Oracle's is drivine-cypher-spec#721).
        val cypher = "UNWIND [1, 1.0, 2.0, 2] AS x WITH x WITH DISTINCT x LIMIT 4 RETURN x"
        val sql = compiled(cypher)
        assertTrue(Regex("""CAST\(NULLIF\(substr\(min\(lpad\(CAST\(q(\d+)\.rn AS text\), 20, '0'\) \|\| COALESCE\(CAST\(q\1\.c1 AS text\), ''\) COLLATE "C"\), 21\), ''\) AS jsonb\) AS c1""").containsMatchIn(sql), sql)
        assertFalse(Regex("""\(array_agg\(q\d+\.c1\)\)\[1\] AS c1""").containsMatchIn(sql), sql)
        // A list that may hold one too, `[1]` before `[1.0]` (drivine-cypher-spec#587).
        val lists = compiled("UNWIND [[1], [1.0]] AS l WITH l WITH DISTINCT l LIMIT 2 RETURN l")
        assertTrue(Regex("""min\(lpad\(CAST\(q(\d+)\.rn AS text\), 20, '0'\) \|\| COALESCE\(CAST\(q\1\.c1 AS text\), ''\) COLLATE "C"\)""").containsMatchIn(lists), lists)
    }

    @Test
    fun `a DISTINCT kept by value and sorted, its rows numbered as they come, reads the first row of each kind too`() {
        // A value that may be NaN isn't grouped by its text first: its rows are numbered in no order of the DISTINCT's own, as
        // they come, and each kind is still read of its first row (drivine-cypher-spec#683).
        val sql = compiled("UNWIND [1, 1.0, 0.0/0.0] AS x WITH DISTINCT x ORDER BY x RETURN x")
        assertFalse(textGrouped(sql), sql)
        assertTrue(Regex("""CAST\(NULLIF\(substr\(min\(lpad\(CAST\(q(\d+)\.rn AS text\), 20, '0'\) \|\| COALESCE\(CAST\(q\1\.c1 AS text\), ''\) COLLATE "C"\), 21\), ''\) AS jsonb\) AS c1""").containsMatchIn(sql), sql)
    }

    @Test
    fun `grouped by its text first, each key is read again of the first row of its kind, as the rows came`() {
        // Grouped by their texts, 1 and 1.0 are two groups, which come in no order: each carries the number of its first row, so
        // the one read again is the first that came, as Neo4j keeps it (drivine-cypher-spec#683).
        val pick = Regex("""CAST\(NULLIF\(substr\(min\(lpad\(CAST\(""")
        listOf(
            "MATCH (a:A) WITH DISTINCT a.n AS n ORDER BY n RETURN n",
            "MATCH (a:A) RETURN DISTINCT a.n AS n",
            "MATCH (a:A) WITH a.n AS n, count(*) AS c RETURN n, c",
            "MATCH (a:A) WITH a ORDER BY a.w WITH a.n AS n, sum(a.w) AS s RETURN n, s",
        ).forEach { cypher ->
            val sql = compiled(cypher)
            assertTrue(textGrouped(sql), sql)
            assertTrue(pick.containsMatchIn(sql), sql)
            // The rows numbered as they came: in the order a WITH gave them, where one did.
            if ("ORDER BY a.w" in cypher) assertTrue("ROW_NUMBER() OVER (ORDER BY " in sql, sql)
            else assertTrue("ROW_NUMBER() OVER ()" in sql, sql)
        }
    }

    @Test
    fun `a key held first is read again of the first row too, by the number read as a SQL number, and count(DISTINCT …) alone numbers no rows`() {
        // A list's or a map's key is held first ([heldFirst]) and still read of its first row, not of any row's.
        val number = """CASE WHEN jsonb_typeof\((\w+)\.c\d+\) = 'number' THEN CAST\(\1\.c\d+ #>> '\{\}' AS numeric\) END"""
        listOf("MATCH (a:A) WITH a.l AS l, count(*) AS c RETURN l, c", "MATCH (a:A) WITH {a: a.n} AS k, count(*) AS c RETURN k, c").forEach { cypher ->
            val sql = compiled(cypher)
            assertTrue(Regex("""CAST\(NULLIF\(substr\(min\(lpad\(CAST\($number AS text\), 20, '0'\)""").containsMatchIn(sql), sql)
            assertFalse("(array_agg(" in sql, sql)
        }
        // Each group's first row's number, the least of its rows' as a SQL number, and a DISTINCT's `rn` read so of it.
        val distinct = compiled("MATCH (a:A) RETURN DISTINCT a.n AS n")
        assertTrue(Regex("""to_jsonb\(MIN\($number\)\) AS c\d+""").containsMatchIn(distinct), distinct)
        assertTrue(Regex("""$number AS rn""").containsMatchIn(distinct), distinct)
        // Counted whatever their kinds, the values are read again by no item: the rows aren't numbered.
        listOf("MATCH (a:A) RETURN count(DISTINCT a.n)", "MATCH (a:A) WITH toString(a.g) AS k, count(DISTINCT a.n) AS c RETURN k, c").forEach { cypher ->
            val sql = compiled(cypher)
            assertFalse("ROW_NUMBER()" in sql || "lpad(" in sql, sql)
        }
    }

    @Test
    fun `Oracle and SQLite read a DISTINCT's item kept by value as each keeps it`() {
        val cypher = "UNWIND [1, 1.0, 2.0, 2] AS x WITH x WITH DISTINCT x LIMIT 4 RETURN x"
        // Oracle's is worked out of the group's keys, its NUMBER the first row's by rn (drivine-cypher-spec#721), not its JSON
        // read of the first row; SQLite's read as it is, beside MIN(rn).
        val oracle = OracleCypherCompiler("g").compile(cypher, emptyMap()).sql
        assertFalse(Regex("""KEEP \(DENSE_RANK FIRST ORDER BY q\d+\.rn\) AS c1""").containsMatchIn(oracle), oracle)
        assertTrue(Regex("""MIN\((q\d+)\.c1g2\) KEEP \(DENSE_RANK FIRST ORDER BY \1\.rn\)""").containsMatchIn(oracle), oracle)
        val sqlite = SqliteCypherCompiler("g").compile(cypher, emptyMap()).sql
        assertTrue(Regex("""SELECT q\d+\.c1 AS c1, MIN\(q\d+\.rn\) AS o1""").containsMatchIn(sqlite), sqlite)
    }

    @Test
    fun `only Postgres groups by the text first`() {
        val cypher = "MATCH (a:A) WITH a.n AS k, count(*) AS c RETURN k, c"
        assertFalse(textGrouped(OracleCypherCompiler("g").compile(cypher).sql))
        assertFalse(textGrouped(SqliteCypherCompiler("g").compile(cypher).sql))
    }

    @Test
    fun `a call's DISTINCT of what it imports numbers its rows with the import read from the row the call is in`() {
        listOf(
            "UNWIND [1, 1.0] AS r CALL (r) { WITH DISTINCT r RETURN r AS j } RETURN j",
            "UNWIND [1, 1.0] AS r CALL (r) { RETURN DISTINCT r AS j } RETURN j",
            "UNWIND [{a: 1}, {a: 1.0}] AS r CALL (r) { WITH DISTINCT r RETURN r.a AS j } RETURN j",
            "UNWIND [1, 1.0] AS r CALL (r) { MATCH (a:A) WITH DISTINCT r RETURN r AS j } RETURN j",
            "UNWIND [1, 1.0] AS r CALL (r) { MATCH (a:A) WITH r, count(*) AS c RETURN r AS j, c } RETURN j, c",
            // Each way a query reads the row it is in: a star's import, an optional or a nested call, a union's part, a COUNT { … }
            // or an EXISTS { … }, and a node imported, read by its property.
            "UNWIND [1, 1.0] AS r CALL (*) { WITH DISTINCT r RETURN r AS j } RETURN j",
            "UNWIND [1, 1.0] AS r OPTIONAL CALL (r) { WITH DISTINCT r RETURN r AS j } RETURN j",
            "UNWIND [1, 1.0] AS r CALL (r) { CALL (r) { WITH DISTINCT r RETURN r AS k } RETURN k AS j } RETURN j",
            "UNWIND [1, 1.0] AS r CALL (r) { WITH DISTINCT r RETURN r AS j UNION WITH DISTINCT r RETURN r AS j } RETURN j",
            "UNWIND [1, 1.0] AS r RETURN COUNT { WITH DISTINCT r RETURN r } AS j",
            "UNWIND [1, 1.0] AS r RETURN EXISTS { WITH DISTINCT r WHERE r > 0 RETURN r } AS j",
            "MATCH (a:A) CALL (a) { WITH DISTINCT a.n AS k RETURN k AS j } RETURN j",
        ).forEach { cypher ->
            val sql = compiled(cypher)
            assertTrue(textGrouped(sql), "$cypher\n$sql")
            assertTrue("min(lpad(" in sql, "$cypher\n$sql")
        }
    }

    @Test
    fun `a key held first carries each UUID made first, made once for each row`() {
        // Postgres holds a key read by a subquery first, in a WITH * of its own, which gave no UUID made first: the
        // key that reads it, `toUpper(#anew2)`, was refused as not defined (drivine-cypher-spec#767). An aggregate's
        // argument calls none, refused as in Neo4j.
        val uuid = mapOf("postgres" to Regex("""gen_random_uuid\("""), "oracle" to Regex("""\bUUID\("""), "sqlite" to Regex("""drivine_uuid\("""))
        listOf(
            "MATCH (a:A) WITH a.v AS v, toUpper(randomUUID()) AS id, count(*) AS c RETURN v, id, c",
            "MATCH (a:A) WITH a.v AS v, randomUUID() + 'a' AS id, count(*) AS c RETURN v, c",
            "MATCH (a:A) WITH a.n AS k, toUpper(randomUUID()) AS id, sum(a.w) AS s RETURN size(id), s ORDER BY s",
            "MATCH (a:A) WITH a.v AS v, toUpper(randomUUID()) AS id, count(*) AS c RETURN v, c",
        ).forEach { cypher ->
            listOf("postgres" to postgres, "oracle" to OracleCypherCompiler("g"), "sqlite" to SqliteCypherCompiler("g")).forEach { (store, compiler) ->
                val sql = compiler.compile(cypher, emptyMap()).sql
                // One UUID, made in the query that reads each node, not again in a group. Not Oracle's key of a NaN, a UUID of
                // its own in a GROUP BY, as NaN is equal to nothing.
                val lines = sql.lines().filterNot { it.trim().startsWith("GROUP BY ") }
                assertEquals(1, lines.sumOf { uuid.getValue(store).findAll(it).count() }, "$store: $cypher\n$sql")
                val made = lines.indexOfFirst { uuid.getValue(store).containsMatchIn(it) }
                assertTrue(lines.drop(made).first { it.trim().startsWith("FROM") }.contains("node"), "$store: $cypher\n$sql")
            }
            assertTrue(textGrouped(compiled(cypher)), cypher)
        }
    }
}
